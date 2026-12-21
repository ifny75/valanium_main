//! Paired history never uses the rendezvous server. Android accepts a LAN
//! socket, desktop opens it outbound. Discovery has no stable identifier.
//! Only the engine thread touches SQLite, even while the WAN is unavailable.
use super::*;
use std::sync::Mutex;
type Commands = mpsc::WeakUnboundedSender<Command>;
type Work = Box<dyn FnOnce(&Store, &EventSink) + Send>;
pub struct Task(Mutex<Option<Work>>);
impl std::fmt::Debug for Task {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("LanTask")
    }
}
const SETTING: &str = "paired-lan-v1";
const PORT: u16 = 49176;

#[derive(Clone, Serialize, Deserialize, zeroize::ZeroizeOnDrop)]
pub struct Peer {
    pub(super) device: [u8; 32],
    key: [u8; 32],
    pub(super) floor: i64,
    // Observed locally on the authenticated TCP socket. Never sent to a relay.
    #[serde(default)]
    pub(super) address: Option<[u8; 4]>,
}
impl std::fmt::Debug for Peer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("LanPeer")
    }
}
impl Peer {
    pub(super) fn new(store: &Store) -> Result<Self> {
        Ok(Self {
            device: store.load_credentials()?.device_pub(),
            key: crate::crypto::random_bytes(32).try_into().unwrap(),
            floor: store.lan_journal()?,
            address: None,
        })
    }
    pub(super) fn encode(&self) -> Zeroizing<Vec<u8>> {
        let mut bytes = Zeroizing::new(Vec::with_capacity(72));
        bytes.extend(self.device);
        bytes.extend(self.key);
        bytes.extend(self.floor.to_be_bytes());
        bytes
    }
    pub(super) fn decode(bytes: &[u8]) -> Result<Self> {
        if bytes.len() != 72 {
            return Err(bad());
        }
        let floor = i64::from_be_bytes(bytes[64..].try_into().unwrap());
        if floor < 0 {
            return Err(bad());
        }
        Ok(Self {
            device: bytes[..32].try_into().unwrap(),
            key: bytes[32..64].try_into().unwrap(),
            floor,
            address: None,
        })
    }
    // A one-use random challenge, authenticated separately in each direction.
    fn tag(&self, nonce: &[u8], purpose: &[u8]) -> [u8; 16] {
        let mut tag = [0; 16];
        hkdf::Hkdf::<Sha256>::new(Some(nonce), &self.key)
            .expand(purpose, &mut tag)
            .unwrap();
        tag
    }
}

fn peers(store: &Store) -> Result<Vec<Peer>> {
    match store.load_setting(SETTING)? {
        Some(raw) => Ok(serde_json::from_slice(&Zeroizing::new(raw))?),
        None => Ok(vec![]),
    }
}
pub(super) fn remember(store: &Store, peer: &Peer) -> Result<()> {
    let mut list = peers(store)?;
    list.retain(|p| p.device != peer.device);
    list.push(peer.clone());
    store.atomic(|| {
        store.lan_journal()?;
        store.lan_set_cursor(&peer.device, peer.floor)?;
        store.save_setting(SETTING, &Zeroizing::new(serde_json::to_vec(&list)?))
    })
}
pub(crate) fn forget(store: &Store, sink: &EventSink, device: Option<&str>) -> Result<()> {
    let mut list = peers(store)?;
    let count = list.len();
    list.retain(|p| device.is_some_and(|s| !hex::encode(p.device).eq_ignore_ascii_case(s)));
    if count != list.len() {
        store.save_setting(SETTING, &Zeroizing::new(serde_json::to_vec(&list)?))?;
        refresh(store, sink);
    }
    Ok(())
}
async fn db<T: Send + 'static>(
    tx: &Commands,
    run: impl FnOnce(&Store, &EventSink) -> Result<T> + Send + 'static,
) -> Result<T> {
    let (done, rx) = oneshot::channel();
    let task = Task(Mutex::new(Some(Box::new(move |store, sink| {
        if !done.is_closed() {
            let _ = done.send(run(store, sink));
        }
    }))));
    tx.upgrade()
        .ok_or_else(bad)?
        .send(Command::LanTask { task })
        .map_err(|_| bad())?;
    timeout(Duration::from_secs(60), rx)
        .await
        .map_err(io_error)?
        .map_err(io_error)?
}
pub(super) async fn register(tx: &Commands, peer: Peer) -> Result<()> {
    db(tx, move |store, sink| {
        remember(store, &peer)?;
        refresh(store, sink);
        Ok(())
    })
    .await
}
#[derive(Default)]
pub(super) struct Worker {
    enabled: bool,
    task: Option<JoinHandle<()>>,
    #[cfg(test)]
    listen: bool,
}
impl Drop for Worker {
    fn drop(&mut self) {
        if let Some(t) = self.task.take() {
            t.abort()
        }
    }
}
fn status(sink: &EventSink, state: &str) {
    sink(Event::LanStatus {
        state: state.into(),
    })
}
pub(crate) fn handle(command: &Command, store: &Store, sink: &EventSink) -> bool {
    match command {
        #[cfg(test)]
        Command::LanTestListen => MANAGER.with(|m| m.borrow_mut().lan.listen = true),
        Command::LanTask { task } => {
            if let Some(run) = task.0.lock().ok().and_then(|mut slot| slot.take()) {
                run(store, sink)
            }
        }
        Command::LanSync { enabled } => {
            let changed = MANAGER.with(|m| {
                let mut m = m.borrow_mut();
                let changed = m.lan.enabled != *enabled;
                m.lan.enabled = *enabled;
                changed
            });
            if changed {
                refresh(store, sink);
            }
        }
        _ => return false,
    }
    true
}
pub(crate) fn refresh(store: &Store, sink: &EventSink) {
    let _ = MANAGER.try_with(|m| {
        let mut m = m.borrow_mut();
        if let Some(t) = m.lan.task.take() {
            t.abort();
        }
        if !m.lan.enabled {
            return;
        }
        let Ok(list) = peers(store) else { return };
        if list.is_empty() {
            status(sink, "unlinked");
            return;
        }
        let sink = sink.clone();
        let tx = COMMANDS.with(Clone::clone);
        #[cfg(test)]
        let listen = m.lan.listen;
        #[cfg(not(test))]
        let listen = cfg!(target_os = "android");
        status(&sink, "searching");
        m.lan.task = Some(tokio::spawn(async move {
            if listen {
                loop {
                    let _ = serve(&list, &tx, &sink).await;
                    tokio::time::sleep(Duration::from_secs(4)).await;
                }
            } else {
                let mut tasks = tokio::task::JoinSet::new();
                for peer in list {
                    let (tx, sink) = (tx.clone(), sink.clone());
                    tasks.spawn(async move {
                        let mut last = peer
                            .address
                            .map(|ip| std::net::SocketAddr::from((ip, PORT)));
                        loop {
                            if let Ok(mut stream) = find(&peer, last, PORT).await {
                                let addr = stream.peer_addr().ok();
                                let started = Instant::now();
                                let _ = session(&mut stream, &peer, true, &tx, &sink).await;
                                last = if started.elapsed() >= Duration::from_secs(8) {
                                    addr
                                } else {
                                    None
                                };
                                status(&sink, "searching");
                            }
                            tokio::time::sleep(Duration::from_secs(4)).await;
                        }
                    });
                }
                while tasks.join_next().await.is_some() {}
            }
        }));
    });
}
fn local(addr: std::net::SocketAddr) -> bool {
    matches!(addr.ip(),std::net::IpAddr::V4(ip) if local_peer(ip))
}
fn probe(peer: &Peer) -> Vec<u8> {
    let mut buf = crate::crypto::random_bytes(16);
    buf.extend(peer.tag(&buf, b"lan-query-v1"));
    buf
}
fn identify<'a>(peers: &'a [Peer], buf: &[u8]) -> Option<&'a Peer> {
    if buf.len() != 32 {
        return None;
    }
    peers
        .iter()
        .find(|p| p.tag(&buf[..16], b"lan-query-v1") == buf[16..])
}
async fn serve(list: &[Peer], tx: &Commands, sink: &EventSink) -> Result<()> {
    let tcp = TcpListener::bind((Ipv4Addr::UNSPECIFIED, PORT))
        .await
        .map_err(io_error)?;
    let udp = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, PORT))
        .await
        .map_err(io_error)?;
    let mut buf = [0; 64];
    let mut active = tokio::task::JoinSet::new();
    loop {
        tokio::select! {
            result=udp.recv_from(&mut buf)=>{
                let (len,addr)=result.map_err(io_error)?;
                if len==32 && local(addr){
                    if let Some(peer)=identify(list,&buf[..len]){
                        let _=udp.send_to(&peer.tag(&buf[..16],b"lan-answer-v1"),addr).await;
                    }
                }
            }
            result=tcp.accept()=>{
                let (mut stream,addr)=result.map_err(io_error)?;
                if !local(addr)||active.len()>=12{continue}
                let (peers,tx,sink)=(list.to_vec(),tx.clone(),sink.clone());
                active.spawn(async move{
                    let mut buf=[0;32];
                    if !matches!(timeout(Duration::from_secs(3),stream.read_exact(&mut buf)).await,Ok(Ok(_))){return}
                    if let Some(peer)=identify(&peers,&buf){
                        let _=session(&mut stream,peer,false,&tx,&sink).await;
                        status(&sink,"searching");
                    }
                });
            }
            Some(_)=active.join_next()=>{}
        }
    }
}
async fn find(peer: &Peer, last: Option<std::net::SocketAddr>, port: u16) -> Result<TcpStream> {
    if let Some(addr) = last.filter(|a| local(*a)) {
        if let Ok(Ok(stream)) = timeout(Duration::from_secs(2), TcpStream::connect(addr)).await {
            return Ok(stream);
        }
    }
    let request = probe(peer);
    let response = peer.tag(&request[..16], b"lan-answer-v1");
    let mut attempts = tokio::task::JoinSet::new();
    let mut targets: Vec<_> = interfaces()
        .into_iter()
        .map(|a| {
            (
                a.ip,
                Ipv4Addr::from(u32::from(a.ip) | !u32::from(a.netmask)),
            )
        })
        .collect();
    #[cfg(test)]
    targets.push((Ipv4Addr::LOCALHOST, Ipv4Addr::LOCALHOST));
    for (ip, dest) in targets.drain(..) {
        let probe = request.clone();
        attempts.spawn(async move {
            let socket = UdpSocket::bind((ip, 0)).await.ok()?;
            socket.set_broadcast(true).ok()?;
            socket.send_to(&probe, (dest, port)).await.ok()?;
            let mut answer = [0; 32];
            let (n, addr) = socket.recv_from(&mut answer).await.ok()?;
            if !local(addr) || addr.port() != port || answer[..n] != response {
                return None;
            }
            TcpStream::connect(addr).await.ok()
        });
    }
    timeout(Duration::from_secs(3), async {
        while let Some(attempt) = attempts.join_next().await {
            if let Ok(Some(stream)) = attempt {
                return Ok(stream);
            }
        }
        Err(bad())
    })
    .await
    .map_err(io_error)?
}
// On public Windows network profiles inbound TCP can be blocked. The QR host
// can instead open an outbound connection, after an authenticated UDP answer.
// Keep the original QR roles and Noise handshake in either direction.
fn reverse_key(invite: &Invitation) -> Result<Peer> {
    let mut key = [0; 32];
    let secret = Zeroizing::new(hex::decode(&invite.secret).map_err(|_| bad())?);
    hkdf::Hkdf::<Sha256>::new(Some(invite.id.as_bytes()), &secret)
        .expand(b"reverse-pair-v1", &mut key)
        .map_err(|_| bad())?;
    Ok(Peer {
        device: [0; 32],
        key,
        floor: 0,
        address: None,
    })
}
pub(super) async fn reverse_host(invite: &Invitation) -> Result<(TcpStream, Channel, String)> {
    let peer = reverse_key(invite)?;
    loop {
        if let Ok(mut stream) = find(&peer, None, invite.port).await {
            let _ = stream.set_nodelay(true);
            if let Ok((noise, code)) = exchange(&mut stream, invite, false).await {
                return Ok((stream, noise, code));
            }
        }
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
}
pub(super) async fn reverse_scan(invite: &Invitation) -> Result<(TcpStream, Channel, String)> {
    let peer = reverse_key(invite)?;
    let addr = (Ipv4Addr::UNSPECIFIED, invite.port);
    let tcp = TcpListener::bind(addr).await.map_err(io_error)?;
    let udp = UdpSocket::bind(addr).await.map_err(io_error)?;
    let mut buf = [0; 64];
    timeout(Duration::from_secs(14),async{
        loop{
            tokio::select!{
                result=udp.recv_from(&mut buf)=>{
                    let (len,addr)=result.map_err(io_error)?;
                    if len==32 && local(addr) && invite.addresses.contains(&match addr.ip(){std::net::IpAddr::V4(ip)=>ip,_=>continue})
                        && identify(std::slice::from_ref(&peer),&buf[..len]).is_some(){
                        let _=udp.send_to(&peer.tag(&buf[..16],b"lan-answer-v1"),addr).await;
                    }
                }
                result=tcp.accept()=>{
                    let (mut stream,addr)=result.map_err(io_error)?;
                    if !local(addr)||!matches!(addr.ip(),std::net::IpAddr::V4(ip) if invite.addresses.contains(&ip)){continue}
                    let _=stream.set_nodelay(true);
                    if let Ok(Ok((noise,code)))=timeout(Duration::from_secs(3),exchange(&mut stream,invite,true)).await{
                        return Ok((stream,noise,code))
                    }
                }
            }
        }
    }).await.map_err(io_error)?
}

async fn session(
    stream: &mut TcpStream,
    peer: &Peer,
    client: bool,
    tx: &Commands,
    sink: &EventSink,
) -> Result<()> {
    stream.set_nodelay(true).map_err(io_error)?;
    if client {
        stream.write_all(&probe(peer)).await.map_err(io_error)?;
    }
    let (channel, _) = timeout(
        Duration::from_secs(5),
        exchange_key(stream, "lan-sync-v1", &peer.key, client),
    )
    .await
    .map_err(io_error)??;
    let mut noise = channel.transport;
    let device = peer.device;
    let mut cursor = db(tx, move |store, _| store.lan_cursor(&device)).await?;
    status(sink, "connected");
    loop {
        let mut busy = false;
        for push in [client, !client] {
            if push {
                let plain = receive(stream, &mut noise).await?;
                let after = i64::from_be_bytes(plain.as_slice().try_into().map_err(|_| bad())?);
                if after < 0 {
                    return Err(bad());
                }
                let bytes = db(tx, move |store, _| store.lan_next(&device, after)).await?;
                if bytes.is_empty() {
                    send(stream, &mut noise, &0u32.to_be_bytes()).await?
                } else {
                    send_payload(stream, &mut noise, &bytes).await?;
                    busy = true;
                }
            } else {
                send(stream, &mut noise, &cursor.to_be_bytes()).await?;
                let bytes = receive_payload(stream, &mut noise).await?;
                if !bytes.is_empty() {
                    cursor = db(tx, move |store, sink| {
                        if let Some((conversation, removed)) = store.lan_apply(&device, &bytes)? {
                            sink(Event::LanChanged {
                                conversation,
                                removed,
                            });
                        }
                        store.lan_cursor(&device)
                    })
                    .await?;
                    busy = true;
                }
            }
        }
        if !busy && client {
            tokio::time::sleep(Duration::from_millis(1400)).await
        }
    }
}
