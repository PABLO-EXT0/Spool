use std::fmt;
use std::io;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::Duration;

use axum::Router;
use serde::{Deserialize, Serialize};
use spool_core::{RelayEndpoint, RelayStatus, SpoolError, SpoolResult};
use spool_relay::wire::{self, Key, GREETING};
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::net::TcpStream;
use tokio::sync::watch;
use tokio_rustls::TlsAcceptor;
use tracing::{debug, info, warn};

use crate::state::DaemonState;

pub const RELAY_CONFIG_FILE: &str = "relay.json";

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);
const INITIAL_BACKOFF: Duration = Duration::from_secs(1);
const MAX_BACKOFF: Duration = Duration::from_secs(30);

/// Persistent relay configuration stored at `<data_dir>/relay.json`.
#[derive(Clone, Serialize, Deserialize)]
pub struct RelayConfig {
    pub host: String,
    pub port: u16,
    pub key: String,
}

impl fmt::Debug for RelayConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RelayConfig")
            .field("host", &self.host)
            .field("port", &self.port)
            .field("key", &"<redacted>")
            .finish()
    }
}

impl RelayConfig {
    pub fn path(data_dir: &Path) -> PathBuf {
        data_dir.join(RELAY_CONFIG_FILE)
    }

    pub fn validate(&self) -> SpoolResult<Key> {
        let host = self.host.trim();
        if host.is_empty() {
            return Err(SpoolError::Config("relay host must not be empty".into()));
        }
        if self.port == 0 {
            return Err(SpoolError::Config("relay port must be non-zero".into()));
        }
        wire::parse_key(self.key.trim())
            .ok_or_else(|| SpoolError::Config("relay key must be a 64-character hex string".into()))
    }

    pub fn load(data_dir: &Path) -> Option<Self> {
        let path = Self::path(data_dir);
        let raw = std::fs::read_to_string(path).ok()?;
        let cfg: Self = serde_json::from_str(&raw).ok()?;
        if cfg.validate().is_err() {
            return None;
        }
        Some(cfg)
    }

    pub fn save(&self, data_dir: &Path) -> SpoolResult<()> {
        self.validate()?;
        std::fs::create_dir_all(data_dir)?;
        let normalized = Self {
            host: self.host.trim().to_string(),
            port: self.port,
            key: self.key.trim().to_ascii_lowercase(),
        };
        let json = serde_json::to_vec_pretty(&normalized)?;
        let path = Self::path(data_dir);
        let tmp = data_dir.join(format!(".{RELAY_CONFIG_FILE}.tmp"));
        std::fs::write(&tmp, json)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o600))?;
        }
        std::fs::rename(&tmp, &path)?;
        Ok(())
    }

    pub fn remove(data_dir: &Path) -> SpoolResult<()> {
        let path = Self::path(data_dir);
        match std::fs::remove_file(path) {
            Ok(()) => Ok(()),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(err) => Err(err.into()),
        }
    }

    /// Derive the public-facing endpoint advertised to paired phones.
    /// Contains only the one-way derived `phone_key`, never the host key.
    pub fn endpoint(&self) -> Option<RelayEndpoint> {
        let host_key = self.validate().ok()?;
        let derived = wire::phone_key(&host_key);
        Some(RelayEndpoint {
            host: self.host.trim().to_string(),
            port: self.port,
            phone_key: wire::hex(&derived),
        })
    }
}

/// Async stream wrapper that counts total bytes read and written.
struct CountingStream<S> {
    inner: S,
    counter: Arc<AtomicU64>,
}

impl<S> CountingStream<S> {
    fn new(inner: S, counter: Arc<AtomicU64>) -> Self {
        Self { inner, counter }
    }
}

impl<S: AsyncRead + Unpin> AsyncRead for CountingStream<S> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let before = buf.filled().len();
        let poll = Pin::new(&mut self.inner).poll_read(cx, buf);
        if let Poll::Ready(Ok(())) = &poll {
            let delta = (buf.filled().len() - before) as u64;
            if delta > 0 {
                self.counter.fetch_add(delta, Ordering::Relaxed);
            }
        }
        poll
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for CountingStream<S> {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        let poll = Pin::new(&mut self.inner).poll_write(cx, buf);
        if let Poll::Ready(Ok(n)) = &poll {
            if *n > 0 {
                self.counter.fetch_add(*n as u64, Ordering::Relaxed);
            }
        }
        poll
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}

fn update_status(state: &DaemonState, mut f: impl FnMut(&mut RelayStatus)) {
    let mut guard = state
        .relay_status
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    f(&mut guard);
    guard.relayed_bytes = state.relay_relayed_bytes.load(Ordering::Relaxed);
}

fn parse_greeting_nonce(line: &str) -> io::Result<String> {
    let mut parts = line.split_ascii_whitespace();
    match (parts.next(), parts.next(), parts.next()) {
        (Some(GREETING), Some(nonce), None) if !nonce.is_empty() => Ok(nonce.to_string()),
        _ => Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "unexpected relay greeting",
        )),
    }
}

async fn connect_and_read_nonce(host: &str, port: u16) -> io::Result<(TcpStream, String)> {
    let stream = tokio::time::timeout(CONNECT_TIMEOUT, TcpStream::connect((host, port)))
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "relay connect timed out"))??;
    let _ = stream.set_nodelay(true);
    let mut stream = stream;
    let greeting = tokio::time::timeout(HANDSHAKE_TIMEOUT, wire::read_line(&mut stream))
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "relay greeting timed out"))??;
    let nonce = parse_greeting_nonce(&greeting)?;
    Ok((stream, nonce))
}

#[allow(clippy::too_many_arguments)]
async fn handle_data_leg(
    host: String,
    port: u16,
    host_key: Key,
    id: String,
    peer_addr: SocketAddr,
    tls_acceptor: TlsAcceptor,
    app: Router,
    relayed_bytes: Arc<AtomicU64>,
) {
    let (mut stream, nonce) = match connect_and_read_nonce(&host, port).await {
        Ok(pair) => pair,
        Err(err) => {
            debug!(id = %id, error = %err, "relay data connect failed");
            return;
        }
    };

    let proof = wire::hex(&wire::mac(&host_key, &["data", &id, &nonce]));
    let cmd = format!("data {id} {proof}\n");
    if tokio::time::timeout(HANDSHAKE_TIMEOUT, stream.write_all(cmd.as_bytes()))
        .await
        .map(|r| r.is_err())
        .unwrap_or(true)
    {
        debug!(id = %id, "relay data auth write failed");
        return;
    }

    let ok_line = match tokio::time::timeout(HANDSHAKE_TIMEOUT, wire::read_line(&mut stream)).await
    {
        Ok(Ok(line)) => line,
        Ok(Err(err)) => {
            debug!(id = %id, error = %err, "relay data auth ack failed");
            return;
        }
        Err(_) => {
            debug!(id = %id, "relay data auth ack timed out");
            return;
        }
    };

    if ok_line.trim() != "ok" {
        debug!(id = %id, ack = %ok_line, "relay rejected data leg");
        return;
    }

    let counted = CountingStream::new(stream, relayed_bytes);
    crate::https_api::serve_tls_stream(counted, peer_addr, tls_acceptor, app).await;
}

/// Long-running outbound relay client task.
///
/// Consumes zero CPU and opens no network connections when no `relay.json` is configured.
pub async fn run_relay_client(
    state: DaemonState,
    tls_acceptor: TlsAcceptor,
    app: Router,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let mut backoff = INITIAL_BACKOFF;

    loop {
        if *shutdown_rx.borrow() {
            break;
        }

        let Some(cfg) = RelayConfig::load(&state.paths.data_dir) else {
            update_status(&state, |s| {
                s.configured = false;
                s.connected = false;
                s.host = None;
                s.port = None;
                s.last_error = None;
            });
            backoff = INITIAL_BACKOFF;
            tokio::select! {
                changed = shutdown_rx.changed() => {
                    if changed.is_err() || *shutdown_rx.borrow() {
                        break;
                    }
                }
                _ = state.relay_reload_notify.notified() => {}
            }
            continue;
        };

        let host_key = match cfg.validate() {
            Ok(k) => k,
            Err(err) => {
                update_status(&state, |s| {
                    s.configured = false;
                    s.connected = false;
                    s.last_error = Some(err.to_string());
                });
                tokio::select! {
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    _ = state.relay_reload_notify.notified() => {}
                }
                continue;
            }
        };

        let host = cfg.host.trim().to_string();
        let port = cfg.port;
        update_status(&state, |s| {
            s.configured = true;
            s.connected = false;
            s.host = Some(host.clone());
            s.port = Some(port);
        });

        let connect_res = tokio::select! {
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    break;
                }
                continue;
            }
            _ = state.relay_reload_notify.notified() => {
                backoff = INITIAL_BACKOFF;
                continue;
            }
            res = connect_and_read_nonce(&host, port) => res,
        };

        let (mut stream, nonce) = match connect_res {
            Ok(pair) => pair,
            Err(err) => {
                update_status(&state, |s| {
                    s.connected = false;
                    s.last_error = Some(err.to_string());
                });
                debug!(host = %host, port, error = %err, backoff_s = backoff.as_secs(), "relay connect failed");
                if sleep_or_interrupt(backoff, &state, &mut shutdown_rx).await {
                    break;
                }
                backoff = (backoff * 2).min(MAX_BACKOFF);
                continue;
            }
        };

        let proof = wire::hex(&wire::mac(&host_key, &["host", &nonce]));
        let auth_cmd = format!("host {proof}\n");
        let auth_res = tokio::time::timeout(HANDSHAKE_TIMEOUT, async {
            stream.write_all(auth_cmd.as_bytes()).await?;
            wire::read_line(&mut stream).await
        })
        .await;

        match auth_res {
            Ok(Ok(line)) if line.trim() == "ok" => {}
            Ok(Ok(line)) => {
                let msg = format!("relay rejected host auth: {line}");
                update_status(&state, |s| {
                    s.connected = false;
                    s.last_error = Some(msg.clone());
                });
                warn!(host = %host, port, "{msg}");
                if sleep_or_interrupt(backoff, &state, &mut shutdown_rx).await {
                    break;
                }
                backoff = (backoff * 2).min(MAX_BACKOFF);
                continue;
            }
            Ok(Err(err)) => {
                update_status(&state, |s| {
                    s.connected = false;
                    s.last_error = Some(err.to_string());
                });
                if sleep_or_interrupt(backoff, &state, &mut shutdown_rx).await {
                    break;
                }
                backoff = (backoff * 2).min(MAX_BACKOFF);
                continue;
            }
            Err(_) => {
                update_status(&state, |s| {
                    s.connected = false;
                    s.last_error = Some("relay host auth timed out".to_string());
                });
                if sleep_or_interrupt(backoff, &state, &mut shutdown_rx).await {
                    break;
                }
                backoff = (backoff * 2).min(MAX_BACKOFF);
                continue;
            }
        }

        backoff = INITIAL_BACKOFF;
        update_status(&state, |s| {
            s.configured = true;
            s.connected = true;
            s.host = Some(host.clone());
            s.port = Some(port);
            s.last_error = None;
        });
        info!(host = %host, port, "connected to spool relay");

        let mut reload_requested = false;
        loop {
            tokio::select! {
                changed = shutdown_rx.changed() => {
                    if changed.is_err() || *shutdown_rx.borrow() {
                        update_status(&state, |s| s.connected = false);
                        return;
                    }
                }
                _ = state.relay_reload_notify.notified() => {
                    reload_requested = true;
                    break;
                }
                line = wire::read_line(&mut stream) => {
                    match line {
                        Ok(text) => {
                            let trimmed = text.trim();
                            if trimmed == "ping" {
                                if let Err(err) = tokio::time::timeout(
                                    HANDSHAKE_TIMEOUT,
                                    stream.write_all(b"pong\n"),
                                )
                                .await
                                .unwrap_or_else(|_| Err(io::Error::new(io::ErrorKind::TimedOut, "pong write timed out")))
                                {
                                    update_status(&state, |s| {
                                        s.connected = false;
                                        s.last_error = Some(err.to_string());
                                    });
                                    break;
                                }
                            } else if let Some(rest) = trimmed.strip_prefix("open ") {
                                let mut parts = rest.split_ascii_whitespace();
                                if let Some(id) = parts.next() {
                                    let peer_ip = parts
                                        .next()
                                        .and_then(|s| s.parse::<IpAddr>().ok())
                                        .unwrap_or(IpAddr::V4(Ipv4Addr::UNSPECIFIED));
                                    let peer_addr = SocketAddr::new(peer_ip, 0);
                                    tokio::spawn(handle_data_leg(
                                        host.clone(),
                                        port,
                                        host_key,
                                        id.to_string(),
                                        peer_addr,
                                        tls_acceptor.clone(),
                                        app.clone(),
                                        Arc::clone(&state.relay_relayed_bytes),
                                    ));
                                }
                            }
                        }
                        Err(err) => {
                            update_status(&state, |s| {
                                s.connected = false;
                                s.last_error = Some(err.to_string());
                            });
                            debug!(host = %host, port, error = %err, "relay control connection closed");
                            break;
                        }
                    }
                }
            }
        }

        update_status(&state, |s| s.connected = false);
        if reload_requested {
            backoff = INITIAL_BACKOFF;
            continue;
        }
        if sleep_or_interrupt(backoff, &state, &mut shutdown_rx).await {
            break;
        }
        backoff = (backoff * 2).min(MAX_BACKOFF);
    }
}

/// Returns `true` if shutdown was signaled while sleeping.
async fn sleep_or_interrupt(
    dur: Duration,
    state: &DaemonState,
    shutdown_rx: &mut watch::Receiver<bool>,
) -> bool {
    tokio::select! {
        changed = shutdown_rx.changed() => {
            changed.is_err() || *shutdown_rx.borrow()
        }
        _ = state.relay_reload_notify.notified() => false,
        _ = tokio::time::sleep(dur) => false,
    }
}
