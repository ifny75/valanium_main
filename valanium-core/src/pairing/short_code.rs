//! An explicit offer can also be found by a new device on the same LAN.
//! UDP advertises only an ephemeral session and a TCP port. The typed code
//! stays on the two devices. SPAKE2 supplies the key for the normal Noise flow.
use super::*;
use rand_core::{OsRng, RngCore};
use spake2::{Ed25519Group, Identity, Password, Spake2};

const PORT: u16 = 49174;
const MAGIC_CODE: &str = "valanium-pair-code-v1";
// Keep receive invitations separate from existing account offers, including
// discovery, port and SPAKE2 identities. Older clients only see offers.
const RECEIVE: &str = "valanium-pair-receive-v1";
fn channel(receiving: bool) -> (&'static str, u16) {
    if receiving { (RECEIVE, PORT + 1) } else { (MAGIC_CODE, PORT) }
}
const ATTEMPTS: usize = 5;
type Connected = (TcpStream, snow::TransportState, String);

pub(super) fn parse(text: &str) -> Option<Zeroizing<String>> {
    if text.len() > 16 || !text.is_ascii() {
        return None;
    }
    let raw = text.trim().to_ascii_uppercase();
    if raw.len() < 8 {
        return None;
    }
    let (letters, digits) = raw.as_bytes().split_at(4);
    let digits = digits.strip_prefix(b"-").unwrap_or(digits);
    if letters.iter().all(u8::is_ascii_uppercase)
        && digits.len() == 4
        && digits.iter().all(u8::is_ascii_digit)
    {
        Some(Zeroizing::new(format!(
            "{}-{}",
            &raw[..4],
            &raw[raw.len() - 4..]
        )))
    } else {
        None
    }
}

pub(super) struct Offer {
    pub code: Zeroizing<String>,
    magic: &'static str,
    socket: UdpSocket,
    listener: TcpListener,
}

impl Offer {
    pub fn bind(receiving: bool) -> Option<Self> {
        let (magic, port) = channel(receiving);
        let socket = std::net::UdpSocket::bind((Ipv4Addr::UNSPECIFIED, port)).ok()?;
        socket.set_nonblocking(true).ok()?;
        let listener = std::net::TcpListener::bind((Ipv4Addr::UNSPECIFIED, 0)).ok()?;
        listener.set_nonblocking(true).ok()?;
        let mut code = Zeroizing::new(String::with_capacity(9));
        for alphabet in [b"ABCDEFGHJKLMNPQRSTUVWXYZ".as_slice(), b"0123456789"] {
            if !code.is_empty() {
                code.push('-');
            }
            for _ in 0..4 {
                let n = alphabet.len() as u32;
                let mut sample = OsRng.next_u32();
                while sample >= u32::MAX - u32::MAX % n {
                    sample = OsRng.next_u32();
                }
                code.push(alphabet[(sample % n) as usize] as char);
            }
        }
        Some(Self {
            code,
            magic,
            socket: UdpSocket::from_std(socket).ok()?,
            listener: TcpListener::from_std(listener).ok()?,
        })
    }

    async fn advertise(&self, id: &str) -> Result<()> {
        let mut buf = [0; 512];
        let port = self.listener.local_addr().map_err(io_error)?.port();
        loop {
            let (n, peer) = self.socket.recv_from(&mut buf).await.map_err(io_error)?;
            let Ok(mut query) = serde_json::from_slice::<Beacon>(&buf[..n]) else {
                continue;
            };
            if query.magic != self.magic
                || query.nonce.len() != 32
                || !query.session.is_empty()
                || !matches!(peer.ip(), std::net::IpAddr::V4(ip) if local_peer(ip))
            {
                continue;
            }
            query.session = id.into();
            query.port = port;
            let _ = self
                .socket
                .send_to(&serde_json::to_vec(&query)?, peer)
                .await;
        }
    }

    async fn authenticate(&self, id: &str) -> Result<Connected> {
        for _ in 0..ATTEMPTS {
            let (stream, peer) = self.listener.accept().await.map_err(io_error)?;
            if !matches!(peer.ip(), std::net::IpAddr::V4(ip) if local_peer(ip)) {
                continue;
            }
            if let Ok(Ok(link)) =
                timeout(IO_TIMEOUT, negotiate(stream, id, &self.code, false, self.magic)).await
            {
                return Ok(link);
            }
        }
        Err(bad())
    }

    pub async fn accept(self, id: &str) -> Result<Connected> {
        tokio::select! {
            result = self.authenticate(id) => result,
            result = self.advertise(id) => { result?; Err(bad()) },
        }
    }
}

async fn negotiate(
    mut stream: TcpStream,
    id: &str,
    code: &str,
    joining: bool,
    magic: &str,
) -> Result<Connected> {
    let _ = stream.set_nodelay(true);
    let password = Password::new(code.as_bytes());
    let a = Identity::new(format!("{magic}:join").as_bytes());
    let b = Identity::new(format!("{magic}:offer:{id}").as_bytes());
    let (state, hello) = if joining {
        Spake2::<Ed25519Group>::start_a(&password, &a, &b)
    } else {
        Spake2::<Ed25519Group>::start_b(&password, &a, &b)
    };
    write_frame(&mut stream, &hello).await?;
    let response = read_frame(&mut stream).await?;
    let shared = Zeroizing::new(state.finish(&response).map_err(|_| bad())?);
    let (noise, check) = exchange_key(&mut stream, id, &shared, joining).await?;
    Ok((stream, noise, check))
}

pub(super) async fn join(code: Zeroizing<String>, sending: bool) -> Result<Connected> {
    let (magic, port) = channel(sending);
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0))
        .await
        .map_err(io_error)?;
    socket.set_broadcast(true).map_err(io_error)?;
    let nonce = hex::encode(crate::crypto::random_bytes(16));
    let bytes = serde_json::to_vec(&Beacon {
        magic: magic.into(),
        nonce: nonce.clone(),
        session: String::new(),
        port: 0,
    })?;
    let mut seen = std::collections::HashSet::new();
    let mut buf = [0; 512];
    let mut destinations: Vec<_> = interfaces().iter().filter_map(|a| a.broadcast).collect();
    destinations.push(Ipv4Addr::BROADCAST);
    #[cfg(test)]
    destinations.push(Ipv4Addr::LOCALHOST);
    for _ in 0..3 {
        for ip in &destinations {
            let _ = socket.send_to(&bytes, (*ip, port)).await;
        }
        let end = Instant::now() + Duration::from_secs(1);
        while let Ok(Ok((n, peer))) = tokio::time::timeout_at(end, socket.recv_from(&mut buf)).await
        {
            let Ok(beacon) = serde_json::from_slice::<Beacon>(&buf[..n]) else {
                continue;
            };
            let std::net::IpAddr::V4(ip) = peer.ip() else {
                continue;
            };
            if beacon.magic != magic
                || beacon.nonce != nonce
                || beacon.port == 0
                || beacon.session.len() != 32
                || !beacon.session.bytes().all(|b| b.is_ascii_hexdigit())
                || !local_peer(ip)
                || !seen.insert(beacon.session.clone())
            {
                continue;
            }
            if seen.len() > 8 {
                return Err(bad());
            }
            let attempt = async {
                let stream = TcpStream::connect((ip, beacon.port))
                    .await
                    .map_err(io_error)?;
                negotiate(stream, &beacon.session, &code, true, magic).await
            };
            if let Ok(Ok(link)) = timeout(Duration::from_secs(3), attempt).await {
                return Ok(link);
            }
        }
    }
    Err(bad())
}
