//! Opt-in QR link over the configured Valanium route. Only the rendezvous ID
//! is sent to the relay. The same Noise handshake, comparison, confirmation,
//! history staging and transactional installation run on either transport.
use super::*;
use crate::client::{open_socket, Socket};
use futures_util::{SinkExt, StreamExt};
use tokio_tungstenite::tungstenite::Message;

const OFFER: &str = "valanium-pair:v3-offer:";
const RECEIVE: &str = "valanium-pair:v3-receive:";
const WINDOW: usize = 256 * 1024;

pub(super) fn parse_or_create(sending: bool, qr: Option<&str>) -> Result<(Invitation, bool)> {
    let (id, secret) = match qr {
        None => (
            hex::encode(crate::crypto::random_bytes(16)),
            hex::encode(crate::crypto::random_bytes(32)),
        ),
        Some(raw) => {
            let code = raw
                .strip_prefix(if sending { RECEIVE } else { OFFER })
                .ok_or_else(bad)?;
            if code.len() != 96 || !code.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(bad());
            }
            (code[..32].to_owned(), code[32..].to_owned())
        }
    };
    Ok((
        Invitation {
            id,
            secret,
            addresses: vec![],
            port: 0,
        },
        qr.is_none(),
    ))
}

async fn wait_for(ws: &mut Socket, expected: u8) -> Result<()> {
    loop {
        tokio::select! {
            frame = ws.next() => match frame {
                Some(Ok(Message::Binary(data))) if data == [expected] => return Ok(()),
                Some(Ok(Message::Pong(_) | Message::Ping(_))) => ws.flush().await.map_err(io_error)?,
                _ => return Err(bad()),
            },
            _ = tokio::time::sleep(Duration::from_secs(20)) =>
                ws.send(Message::Ping(vec![])).await.map_err(io_error)?,
        }
    }
}

async fn open(routes: Vec<String>, id: &str, host: bool) -> Result<Socket> {
    let mut hello = vec![if host { 1 } else { 2 }];
    hello.extend(hex::decode(id).map_err(|_| bad())?);
    for base in routes {
        let attempt = async {
            let mut socket = open_socket(&format!("{base}?pair=1")).await?;
            socket
                .send(Message::Binary(hello.clone()))
                .await
                .map_err(io_error)?;
            wait_for(&mut socket, if host { 1 } else { 2 }).await?;
            Ok::<_, CoreError>(socket)
        };
        if let Ok(Ok(socket)) = timeout(Duration::from_secs(25), attempt).await {
            return Ok(socket);
        }
    }
    Err(io_error("rendezvous"))
}

// Keep the relay's buffer bounded even when the recipient is on a slower route.
// Empty acknowledgements control the byte window only, never account state.
async fn bridge(mut ws: Socket, mut local: tokio::io::DuplexStream) -> Result<()> {
    let mut buf = [0; 16384];
    let (mut sent, mut received) = (0, 0);
    loop {
        tokio::select! {
            read = local.read(&mut buf), if sent < WINDOW => {
                let n = read.map_err(io_error)?;
                if n == 0 { let _ = ws.close(None).await; return Ok(()); }
                sent += n;
                let mut packet = vec![0];
                packet.extend_from_slice(&buf[..n]);
                ws.send(Message::Binary(packet)).await.map_err(io_error)?;
            }
            packet = ws.next() => match packet {
                Some(Ok(Message::Binary(data))) if data == [1] && sent >= WINDOW => sent = 0,
                Some(Ok(Message::Binary(data))) if data.first() == Some(&0) && (2..=16385).contains(&data.len()) => {
                    local.write_all(&data[1..]).await.map_err(io_error)?;
                    received += data.len() - 1;
                    if received >= WINDOW {
                        ws.send(Message::Binary(vec![1])).await.map_err(io_error)?;
                        received = 0;
                    }
                }
                Some(Ok(Message::Ping(_) | Message::Pong(_))) => ws.flush().await.map_err(io_error)?,
                Some(Ok(Message::Close(_))) | None => return Ok(()),
                _ => return Err(bad()),
            },
            _ = tokio::time::sleep(Duration::from_secs(20)) =>
                ws.send(Message::Ping(vec![])).await.map_err(io_error)?,
        }
    }
}

pub(super) async fn run(
    routes: Vec<String>,
    invite: Invitation,
    host: bool,
    sending: bool,
    control: oneshot::Receiver<Option<Export>>,
    commands: mpsc::WeakUnboundedSender<Command>,
    sink: EventSink,
) -> Result<()> {
    let mut ws = open(routes, &invite.id, host).await?;
    if host {
        let qr = format!(
            "{}{}{}",
            if sending { OFFER } else { RECEIVE },
            invite.id,
            invite.secret
        );
        emit(&sink, &invite.id, "listening", "", &qr);
        timeout(LIFETIME, wait_for(&mut ws, 2))
            .await
            .map_err(io_error)??;
    }
    let (mut pipe, remote) = tokio::io::duplex(128 * 1024);
    let account = async move {
        let (noise, code) = exchange(&mut pipe, &invite, !host).await?;
        if sending {
            send_account(pipe, noise, code, invite.id.clone(), control, sink).await
        } else {
            receive_account(
                pipe,
                noise,
                code,
                invite.id.clone(),
                control,
                commands,
                sink,
            )
            .await
        }
    };
    // Finish draining the final installation ACK before closing the WebSocket.
    let (_, result) = tokio::join!(bridge(ws, remote), account);
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn internet_qr_requires_matching_role_and_exact_secret() {
        let raw = format!("{RECEIVE}{}", "aa".repeat(48));
        assert!(parse_or_create(true, Some(&raw)).is_ok());
        assert!(parse_or_create(false, Some(&raw)).is_err());
        assert!(parse_or_create(true, Some(&raw[..raw.len() - 1])).is_err());
        assert!(parse_or_create(true, Some("wss://example.org")).is_err());
    }
}
