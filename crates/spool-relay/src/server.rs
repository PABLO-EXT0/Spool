//! Blind TCP relay server tuned for encrypted video streaming.

use crate::wire::{self, Key, GREETING};
use std::collections::HashMap;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpSocket, TcpStream};
use tokio::sync::{mpsc, oneshot, Semaphore};

/// OS socket send/receive buffer size applied to the relay listener.
pub const SOCKET_BUFFER: u32 = 256 * 1024;

/// Copy buffer size per direction for blind byte piping.
const COPY_BUFFER: usize = 64 * 1024;

/// Operational limits and timeouts for the relay server.
#[derive(Debug, Clone)]
pub struct Limits {
    pub auth: Duration,
    pub data: Duration,
    pub ping: Duration,
    pub silent: Duration,
    pub idle: Duration,
    pub strangers: usize,
    pub strangers_per_address: usize,
    pub waiting: usize,
    pub open: usize,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            auth: Duration::from_secs(5),
            data: Duration::from_secs(8),
            ping: Duration::from_secs(25),
            silent: Duration::from_secs(60),
            idle: Duration::from_secs(120),
            strangers: 64,
            strangers_per_address: 16,
            waiting: 32,
            open: 64,
        }
    }
}

struct ActiveHost {
    id: u64,
    tx: mpsc::Sender<String>,
}

struct SharedState {
    host_key: Key,
    phone_key: Key,
    limits: Limits,
    next_host_id: AtomicU64,
    host: Mutex<Option<ActiveHost>>,
    waiting: Mutex<HashMap<String, oneshot::Sender<TcpStream>>>,
    strangers: Mutex<StrangerCounts>,
    open_slots: Arc<Semaphore>,
}

#[derive(Default)]
struct StrangerCounts {
    total: usize,
    per_addr: HashMap<IpAddr, usize>,
}

impl SharedState {
    fn try_admit_stranger(self: &Arc<Self>, ip: IpAddr) -> Option<StrangerGuard> {
        let mut counts = self.strangers.lock().ok()?;
        if counts.total >= self.limits.strangers {
            return None;
        }
        let addr_count = counts.per_addr.get(&ip).copied().unwrap_or(0);
        if addr_count >= self.limits.strangers_per_address {
            return None;
        }
        counts.total += 1;
        *counts.per_addr.entry(ip).or_insert(0) += 1;
        Some(StrangerGuard {
            state: Arc::clone(self),
            ip,
        })
    }

    fn install_host(&self, tx: mpsc::Sender<String>) -> u64 {
        let id = self.next_host_id.fetch_add(1, Ordering::Relaxed) + 1;
        if let Ok(mut slot) = self.host.lock() {
            // Dropping the previous sender signals the old host control loop to exit.
            *slot = Some(ActiveHost { id, tx });
        }
        id
    }

    fn clear_host(&self, id: u64) {
        if let Ok(mut slot) = self.host.lock() {
            if slot.as_ref().is_some_and(|h| h.id == id) {
                *slot = None;
            }
        }
    }

    fn current_host(&self) -> Option<mpsc::Sender<String>> {
        self.host.lock().ok()?.as_ref().map(|h| h.tx.clone())
    }
}

struct StrangerGuard {
    state: Arc<SharedState>,
    ip: IpAddr,
}

impl Drop for StrangerGuard {
    fn drop(&mut self) {
        if let Ok(mut counts) = self.state.strangers.lock() {
            counts.total = counts.total.saturating_sub(1);
            if let Some(c) = counts.per_addr.get_mut(&self.ip) {
                *c = c.saturating_sub(1);
                if *c == 0 {
                    counts.per_addr.remove(&self.ip);
                }
            }
        }
    }
}

struct WaitingGuard {
    state: Arc<SharedState>,
    id: String,
    active: bool,
}

impl WaitingGuard {
    fn disarm(&mut self) {
        self.active = false;
    }
}

impl Drop for WaitingGuard {
    fn drop(&mut self) {
        if self.active {
            if let Ok(mut map) = self.state.waiting.lock() {
                map.remove(&self.id);
            }
        }
    }
}

/// Blind `SPR1` TCP relay server.
pub struct Relay {
    listener: TcpListener,
    state: Arc<SharedState>,
}

impl Relay {
    /// Bind a dual-stack listener on `[::]:port` (falling back to `0.0.0.0:port`)
    /// using default operational limits.
    pub async fn bind(port: u16, key: Key) -> io::Result<Self> {
        Self::bind_port_with_limits(port, key, Limits::default())
    }

    /// Bind a dual-stack listener on `[::]:port` (falling back to `0.0.0.0:port`)
    /// with custom operational limits.
    pub fn bind_port_with_limits(port: u16, key: Key, limits: Limits) -> io::Result<Self> {
        let v6_addr = SocketAddr::from((Ipv6Addr::UNSPECIFIED, port));
        let listener = match bind_listener(v6_addr) {
            Ok(l) => l,
            Err(_) => {
                let v4_addr = SocketAddr::from((Ipv4Addr::UNSPECIFIED, port));
                bind_listener(v4_addr)?
            }
        };
        Ok(Self::from_listener(listener, key, limits))
    }

    /// Bind to an explicit socket address with custom limits.
    pub async fn bind_with_limits(addr: SocketAddr, key: Key, limits: Limits) -> io::Result<Self> {
        let listener = bind_listener(addr)?;
        Ok(Self::from_listener(listener, key, limits))
    }

    fn from_listener(listener: TcpListener, key: Key, limits: Limits) -> Self {
        let open_slots = Arc::new(Semaphore::new(limits.open));
        let state = Arc::new(SharedState {
            host_key: key,
            phone_key: wire::phone_key(&key),
            limits,
            next_host_id: AtomicU64::new(0),
            host: Mutex::new(None),
            waiting: Mutex::new(HashMap::new()),
            strangers: Mutex::new(StrangerCounts::default()),
            open_slots,
        });
        Self { listener, state }
    }

    /// Return the local bound socket address.
    pub fn local_addr(&self) -> io::Result<SocketAddr> {
        self.listener.local_addr()
    }

    /// Accept and handle connections indefinitely until a fatal listener error occurs.
    pub async fn serve(self) -> io::Result<()> {
        loop {
            let (stream, peer) = match self.listener.accept().await {
                Ok(pair) => pair,
                Err(_) => {
                    tokio::time::sleep(Duration::from_millis(50)).await;
                    continue;
                }
            };
            let _ = stream.set_nodelay(true);
            let Some(guard) = self.state.try_admit_stranger(peer.ip()) else {
                drop(stream);
                continue;
            };
            let state = Arc::clone(&self.state);
            tokio::spawn(async move {
                handle_connection(stream, peer, state, guard).await;
            });
        }
    }
}

fn bind_listener(addr: SocketAddr) -> io::Result<TcpListener> {
    let socket = match addr {
        SocketAddr::V4(_) => TcpSocket::new_v4()?,
        SocketAddr::V6(_) => TcpSocket::new_v6()?,
    };
    let _ = socket.set_reuseaddr(true);
    let _ = socket.set_recv_buffer_size(SOCKET_BUFFER);
    let _ = socket.set_send_buffer_size(SOCKET_BUFFER);
    socket.bind(addr)?;
    socket.listen(128)
}

async fn write_line_timeout(
    stream: &mut TcpStream,
    line: &str,
    timeout: Duration,
) -> io::Result<()> {
    match tokio::time::timeout(timeout, stream.write_all(line.as_bytes())).await {
        Ok(res) => res,
        Err(_) => Err(io::Error::new(io::ErrorKind::TimedOut, "write timed out")),
    }
}

async fn handle_connection(
    mut stream: TcpStream,
    peer: SocketAddr,
    state: Arc<SharedState>,
    stranger_guard: StrangerGuard,
) {
    let auth_timeout = state.limits.auth;
    let nonce = wire::random_token();
    let greeting = format!("{GREETING} {nonce}\n");
    if write_line_timeout(&mut stream, &greeting, auth_timeout)
        .await
        .is_err()
    {
        return;
    }

    let line = match tokio::time::timeout(auth_timeout, wire::read_line(&mut stream)).await {
        Ok(Ok(l)) => l,
        _ => return,
    };

    let parts: Vec<&str> = line.split_ascii_whitespace().collect();
    match parts.as_slice() {
        ["host", proof] => {
            if !wire::proves(&state.host_key, &["host", &nonce], proof) {
                return;
            }
            drop(stranger_guard);
            handle_host(stream, state).await;
        }
        ["data", id, proof] => {
            if !is_valid_id(id) || !wire::proves(&state.host_key, &["data", id, &nonce], proof) {
                return;
            }
            drop(stranger_guard);
            handle_data(stream, id, state).await;
        }
        ["phone", proof] => {
            if !wire::proves(&state.phone_key, &["phone", &nonce], proof) {
                return;
            }
            drop(stranger_guard);
            handle_phone(stream, peer.ip(), state).await;
        }
        _ => {}
    }
}

fn is_valid_id(id: &str) -> bool {
    id.len() == 32 && id.bytes().all(|b| b.is_ascii_hexdigit())
}

async fn handle_host(mut stream: TcpStream, state: Arc<SharedState>) {
    let auth_timeout = state.limits.auth;
    if write_line_timeout(&mut stream, "ok\n", auth_timeout)
        .await
        .is_err()
    {
        return;
    }

    let (cmd_tx, mut cmd_rx) = mpsc::channel::<String>(state.limits.waiting.max(16));
    let host_id = state.install_host(cmd_tx);
    let mut ping_interval = tokio::time::interval(state.limits.ping);
    ping_interval.tick().await; // consume immediate first tick
    let mut last_seen = Instant::now();
    let silent_limit = state.limits.silent;

    loop {
        tokio::select! {
            cmd = cmd_rx.recv() => {
                match cmd {
                    Some(msg) => {
                        if write_line_timeout(&mut stream, &msg, auth_timeout).await.is_err() {
                            break;
                        }
                    }
                    None => break,
                }
            }
            _ = ping_interval.tick() => {
                if last_seen.elapsed() > silent_limit {
                    break;
                }
                if write_line_timeout(&mut stream, "ping\n", auth_timeout).await.is_err() {
                    break;
                }
            }
            line = wire::read_line(&mut stream) => {
                match line {
                    Ok(text) if text.trim() == "pong" => {
                        last_seen = Instant::now();
                    }
                    _ => break,
                }
            }
        }
    }

    state.clear_host(host_id);
}

async fn handle_data(mut stream: TcpStream, id: &str, state: Arc<SharedState>) {
    let waiter = state.waiting.lock().ok().and_then(|mut map| map.remove(id));
    let Some(tx) = waiter else {
        return;
    };
    if write_line_timeout(&mut stream, "ok\n", state.limits.auth)
        .await
        .is_err()
    {
        return;
    }
    let _ = tx.send(stream);
}

async fn handle_phone(mut stream: TcpStream, peer_ip: IpAddr, state: Arc<SharedState>) {
    let auth_timeout = state.limits.auth;
    let Ok(permit) = Arc::clone(&state.open_slots).try_acquire_owned() else {
        let _ = write_line_timeout(&mut stream, "away\n", auth_timeout).await;
        return;
    };

    let Some(host_tx) = state.current_host() else {
        let _ = write_line_timeout(&mut stream, "away\n", auth_timeout).await;
        return;
    };

    let id = wire::random_token();
    let (tx, rx) = oneshot::channel::<TcpStream>();
    let inserted = {
        match state.waiting.lock() {
            Ok(mut map) if map.len() < state.limits.waiting => {
                map.insert(id.clone(), tx);
                true
            }
            _ => false,
        }
    };
    if !inserted {
        let _ = write_line_timeout(&mut stream, "away\n", auth_timeout).await;
        return;
    }
    let mut waiting_guard = WaitingGuard {
        state: Arc::clone(&state),
        id: id.clone(),
        active: true,
    };

    let open_line = format!("open {id} {peer_ip}\n");
    if host_tx.send(open_line).await.is_err() {
        drop(waiting_guard);
        let _ = write_line_timeout(&mut stream, "away\n", auth_timeout).await;
        return;
    }

    let data_stream = match tokio::time::timeout(state.limits.data, rx).await {
        Ok(Ok(s)) => {
            waiting_guard.disarm();
            s
        }
        _ => {
            drop(waiting_guard);
            let _ = write_line_timeout(&mut stream, "away\n", auth_timeout).await;
            return;
        }
    };

    if write_line_timeout(&mut stream, "ok\n", auth_timeout)
        .await
        .is_err()
    {
        return;
    }

    pipe(stream, data_stream, state.limits.idle).await;
    drop(permit);
}

async fn pipe(a: TcpStream, b: TcpStream, idle: Duration) {
    let (mut a_r, mut a_w) = a.into_split();
    let (mut b_r, mut b_w) = b.into_split();
    let start = Instant::now();
    let last_active_ms = Arc::new(AtomicU64::new(0));
    let idle_ms = idle.as_millis().min(u64::MAX as u128) as u64;

    let a_to_b = copy_half(
        &mut a_r,
        &mut b_w,
        start,
        Arc::clone(&last_active_ms),
        idle,
        idle_ms,
    );
    let b_to_a = copy_half(
        &mut b_r,
        &mut a_w,
        start,
        Arc::clone(&last_active_ms),
        idle,
        idle_ms,
    );
    let _ = tokio::join!(a_to_b, b_to_a);
}

async fn copy_half(
    reader: &mut tokio::net::tcp::OwnedReadHalf,
    writer: &mut tokio::net::tcp::OwnedWriteHalf,
    start: Instant,
    last_active_ms: Arc<AtomicU64>,
    idle: Duration,
    idle_ms: u64,
) {
    let mut buf = vec![0u8; COPY_BUFFER];
    loop {
        match tokio::time::timeout(idle, reader.read(&mut buf)).await {
            Ok(Ok(0)) => {
                let _ = writer.shutdown().await;
                return;
            }
            Ok(Ok(n)) => {
                let now_ms = start.elapsed().as_millis().min(u64::MAX as u128) as u64;
                last_active_ms.store(now_ms, Ordering::Relaxed);
                if tokio::time::timeout(idle, writer.write_all(&buf[..n]))
                    .await
                    .is_err()
                {
                    let _ = writer.shutdown().await;
                    return;
                }
            }
            Ok(Err(_)) => {
                let _ = writer.shutdown().await;
                return;
            }
            Err(_) => {
                let now_ms = start.elapsed().as_millis().min(u64::MAX as u128) as u64;
                let last = last_active_ms.load(Ordering::Relaxed);
                if now_ms.saturating_sub(last) >= idle_ms {
                    let _ = writer.shutdown().await;
                    return;
                }
            }
        }
    }
}
