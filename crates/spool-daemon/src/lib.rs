pub mod archive_api;
pub mod https_api;
pub mod ipc_api;
pub mod relay_client;
pub mod state;

use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use spool_auth::AuthStore;
use spool_core::{RelayStatus, SpoolError, SpoolResult};
use spool_index::{start_watcher, LibraryDb, ThumbGenerator};
use spool_media::StreamTracker;
use spool_net::{local_lan_ipv4s, primary_lan_ip, validate_listen_ip, MdnsAdvertiser};
use tokio::net::TcpListener;
use tokio::sync::{watch, Mutex as AsyncMutex, Notify};
use tokio::task::JoinHandle;
use tokio_rustls::TlsAcceptor;
use tracing::{info, warn};

pub use state::{
    autostart_disabled_marker_path, ensure_autostart_service_healthy, install_systemd_service,
    is_autostart_enabled, select_pairing_host, systemd_user_service_path,
    uninstall_systemd_service, DaemonConfig, DaemonState, LogBuffer, LogBufferLayer, StreamTicket,
    StreamTicketStore, STREAM_TICKET_TTL_SECS,
};

const DRIVE_PRESENCE_INTERVAL: Duration = Duration::from_secs(5);
const WATCHER_DEBOUNCE: Duration = Duration::from_millis(500);

/// Running daemon handle returned by [`start_daemon`].
pub struct DaemonHandle {
    pub state: DaemonState,
    pub https_port: u16,
    pub bound_addrs: Vec<SocketAddr>,
    pub ipc_path: PathBuf,
    shutdown_tx: watch::Sender<bool>,
    mdns: Option<MdnsAdvertiser>,
    tasks: Vec<JoinHandle<()>>,
}

impl DaemonHandle {
    /// Gracefully stop all listeners, background workers, mDNS advertising, and remove the IPC socket.
    pub async fn shutdown(mut self) {
        let _ = self.shutdown_tx.send(true);

        if let Some(mut mdns) = self.mdns.take() {
            mdns.shutdown();
            self.state.mdns_active.store(false, Ordering::Relaxed);
        }

        if self.state.direct_wifi_active.swap(false, Ordering::Relaxed) {
            let _ = spool_net::disable_direct_wifi();
        }

        // Stop the filesystem watcher before joining tasks.
        {
            let mut guard = self
                .state
                .watcher
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(watcher) = guard.take() {
                watcher.stop();
            }
        }

        for task in self.tasks.drain(..) {
            let _ = task.await;
        }

        #[cfg(unix)]
        if self.ipc_path.exists() {
            let _ = std::fs::remove_file(&self.ipc_path);
        }

        #[cfg(windows)]
        if self.ipc_path.exists() {
            let _ = std::fs::remove_file(&self.ipc_path);
        }

        info!("spoold shutdown complete");
    }
}

/// Resolve default bind IPs: loopback (`127.0.0.1`) plus enumerated private LAN IPv4 addresses.
pub fn default_bind_ips() -> Vec<IpAddr> {
    let mut ips = vec![IpAddr::V4(Ipv4Addr::LOCALHOST)];
    for v4 in local_lan_ipv4s() {
        let ip = IpAddr::V4(v4);
        if validate_listen_ip(ip).is_ok() && !ips.contains(&ip) {
            ips.push(ip);
        }
    }
    ips
}

/// Start `spoold` with the provided [`DaemonConfig`] and [`LogBuffer`].
pub async fn start_daemon(config: DaemonConfig, logs: LogBuffer) -> SpoolResult<DaemonHandle> {
    config.validate()?;
    config.paths.ensure_dirs()?;

    let db = LibraryDb::open(&config.paths.db_path)?;
    let auth = Arc::new(AuthStore::load_or_create(
        &config.paths.identity_path,
        &config.bind_ips,
    )?);
    let rustls_config = auth.build_rustls_server_config()?;
    let tls_acceptor = TlsAcceptor::from(rustls_config);

    // Bind HTTPS listeners on every validated local IP.
    let mut listeners = Vec::with_capacity(config.bind_ips.len());
    let mut bound_addrs = Vec::with_capacity(config.bind_ips.len());
    let mut resolved_port = config.https_port;

    for ip in &config.bind_ips {
        validate_listen_ip(*ip)?;
        let addr = SocketAddr::new(*ip, resolved_port);
        let listener = TcpListener::bind(addr).await.map_err(|e| {
            SpoolError::Config(format!("failed to bind HTTPS listener on {addr}: {e}"))
        })?;
        let local_addr = listener.local_addr()?;
        if resolved_port == 0 {
            resolved_port = local_addr.port();
        }
        bound_addrs.push(local_addr);
        listeners.push(listener);
    }

    let listen_addresses: Vec<String> = bound_addrs.iter().map(|a| a.ip().to_string()).collect();
    let pairing_host = select_pairing_host(&config.bind_ips);

    let watcher = match start_watcher(db.clone(), WATCHER_DEBOUNCE) {
        Ok(w) => Some(w),
        Err(err) => {
            warn!(error = %err, "filesystem watcher unavailable; continuing without live watch");
            None
        }
    };

    let mdns = if config.enable_mdns {
        let lan_ip = config
            .bind_ips
            .iter()
            .find_map(|ip| match ip {
                IpAddr::V4(v4) if !v4.is_loopback() => Some(*v4),
                _ => None,
            })
            .or_else(primary_lan_ip);

        let short_fp: String = auth.cert_fingerprint_sha256().chars().take(16).collect();
        let instance_name = format!("spool-{}", auth.host_name());
        match MdnsAdvertiser::start(
            &instance_name,
            auth.host_name(),
            resolved_port,
            lan_ip,
            &short_fp,
        ) {
            Ok(adv) => Some(adv),
            Err(err) => {
                warn!(error = %err, "mDNS advertisement disabled due to error");
                None
            }
        }
    } else {
        None
    };

    let mdns_active = Arc::new(AtomicBool::new(
        mdns.as_ref().map(|m| m.is_active()).unwrap_or(false),
    ));

    let state = DaemonState {
        paths: config.paths.clone(),
        db: db.clone(),
        auth: Arc::clone(&auth),
        tickets: Arc::new(StreamTicketStore::new()),
        tracker: StreamTracker::new(),
        thumbs: ThumbGenerator::with_default_concurrency(config.paths.thumbs_dir.clone()),
        watcher: Arc::new(Mutex::new(watcher)),
        mdns_active,
        direct_wifi_active: Arc::new(AtomicBool::new(false)),
        scanning: Arc::new(AtomicBool::new(false)),
        scan_lock: Arc::new(AsyncMutex::new(())),
        thumb_notify: Arc::new(Notify::new()),
        relay_status: Arc::new(Mutex::new(RelayStatus::default())),
        relay_relayed_bytes: Arc::new(AtomicU64::new(0)),
        relay_reload_notify: Arc::new(Notify::new()),
        listen_addresses,
        https_port: resolved_port,
        pairing_host,
        logs,
        version: env!("CARGO_PKG_VERSION").to_string(),
    };

    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let mut tasks = Vec::new();

    // 1. HTTPS v1 Client API listeners
    let https_router = https_api::router(state.clone());
    for listener in listeners {
        let acceptor = tls_acceptor.clone();
        let router = https_router.clone();
        let rx = shutdown_rx.clone();
        tasks.push(tokio::spawn(https_api::serve_tls_listener(
            listener, acceptor, router, rx,
        )));
    }

    // 2. Local control IPC server (Unix domain socket)
    #[cfg(unix)]
    {
        let ipc_listener = ipc_api::bind_unix_socket(&config.paths.ipc_path)?;
        let ipc_router = ipc_api::router(state.clone());
        let rx = shutdown_rx.clone();
        let ipc_path = config.paths.ipc_path.clone();
        tasks.push(tokio::spawn(ipc_api::serve_unix_ipc(
            ipc_listener,
            ipc_path,
            ipc_router,
            rx,
        )));
    }

    // 2. Local control IPC server (loopback TCP with ephemeral port file on Windows)
    #[cfg(windows)]
    {
        let ipc_listener = ipc_api::bind_windows_ipc(&config.paths.ipc_path)?;
        let ipc_router = ipc_api::router(state.clone());
        let rx = shutdown_rx.clone();
        let ipc_path = config.paths.ipc_path.clone();
        tasks.push(tokio::spawn(ipc_api::serve_windows_ipc(
            ipc_listener,
            ipc_path,
            ipc_router,
            rx,
        )));
    }

    // 3. Lightweight 5s drive-presence loop (no disk scanning!)
    {
        let db = state.db.clone();
        let mut rx = shutdown_rx.clone();
        tasks.push(tokio::spawn(async move {
            let mut interval = tokio::time::interval(DRIVE_PRESENCE_INTERVAL);
            interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                tokio::select! {
                    changed = rx.changed() => {
                        if changed.is_err() || *rx.borrow() {
                            break;
                        }
                    }
                    _ = interval.tick() => {
                        if let Err(err) = db.check_roots_online() {
                            warn!(error = %err, "drive presence check failed");
                        }
                    }
                }
            }
        }));
    }

    // 4. Async bounded thumbnail generator worker
    {
        let thumb_state = state.clone();
        let mut rx = shutdown_rx.clone();
        tasks.push(tokio::spawn(async move {
            loop {
                thumb_state.process_pending_thumbs().await;
                tokio::select! {
                    changed = rx.changed() => {
                        if changed.is_err() || *rx.borrow() {
                            break;
                        }
                    }
                    _ = thumb_state.thumb_notify.notified() => {}
                }
            }
        }));
    }

    // 5. Optional outbound relay client (idle when no relay.json is configured)
    tasks.push(tokio::spawn(relay_client::run_relay_client(
        state.clone(),
        tls_acceptor.clone(),
        https_router.clone(),
        shutdown_rx.clone(),
    )));

    // Trigger an initial background scan of existing roots on startup.
    if !db.list_roots().unwrap_or_default().is_empty() {
        state.spawn_scan_and_thumbs(None);
    }

    info!(
        addrs = ?bound_addrs,
        ipc = %config.paths.ipc_path.display(),
        mdns = state.mdns_active.load(Ordering::Relaxed),
        "spoold started"
    );

    Ok(DaemonHandle {
        state,
        https_port: resolved_port,
        bound_addrs,
        ipc_path: config.paths.ipc_path,
        shutdown_tx,
        mdns,
        tasks,
    })
}
