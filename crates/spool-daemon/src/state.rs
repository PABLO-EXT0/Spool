use std::collections::{HashMap, HashSet, VecDeque};
use std::net::{IpAddr, Ipv4Addr};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use chrono::Utc;
use spool_auth::AuthStore;
use spool_core::{
    ConnectionMode, DaemonStatus, LogEntry, RelayEndpoint, RelayStatus, SpoolError, SpoolPaths,
    SpoolResult, DEFAULT_HTTPS_PORT, PROTOCOL_VERSION,
};
use spool_index::{scan_all, scan_root, thumbs_stats, LibraryDb, LibraryWatcher, ThumbGenerator};
use spool_media::StreamTracker;
use spool_net::{probe_direct_wifi, validate_listen_ip};
use tokio::sync::{Mutex as AsyncMutex, Notify};
use tracing::{debug, info, warn};
use uuid::Uuid;

const MAX_LOG_ENTRIES: usize = 500;
pub const SYSTEMD_SERVICE_NAME: &str = "spool-daemon.service";
pub const STREAM_TICKET_TTL_SECS: i64 = 1800;

/// Short-lived per-video streaming authorization ticket bound to a paired device.
#[derive(Debug, Clone)]
pub struct StreamTicket {
    pub video_id: String,
    pub device_id: String,
    pub expires_at_unix: i64,
}

/// Thread-safe store for short-lived per-video streaming tickets.
#[derive(Clone, Default)]
pub struct StreamTicketStore {
    inner: Arc<Mutex<HashMap<String, StreamTicket>>>,
}

impl StreamTicketStore {
    pub fn new() -> Self {
        Self::default()
    }

    /// Issue a new URL-safe random ticket valid for [`STREAM_TICKET_TTL_SECS`] (30 minutes).
    pub fn issue_ticket(&self, video_id: &str, device_id: &str) -> (String, i64) {
        self.issue_ticket_with_ttl(video_id, device_id, STREAM_TICKET_TTL_SECS)
    }

    pub(crate) fn issue_ticket_with_ttl(
        &self,
        video_id: &str,
        device_id: &str,
        ttl_secs: i64,
    ) -> (String, i64) {
        let now = Utc::now().timestamp();
        let expires_at = now + ttl_secs;
        let token = format!("{}{}", Uuid::new_v4().simple(), Uuid::new_v4().simple());
        let mut guard = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.retain(|_, t| t.expires_at_unix > now);
        guard.insert(
            token.clone(),
            StreamTicket {
                video_id: video_id.to_string(),
                device_id: device_id.to_string(),
                expires_at_unix: expires_at,
            },
        );
        (token, expires_at)
    }

    /// Validate a stream ticket for the exact `video_id`.
    ///
    /// Lazily prunes expired tickets and returns `Some(device_id)` only if the
    /// token exists, has not expired, and matches `video_id`.
    pub fn validate_ticket(&self, ticket: &str, video_id: &str) -> Option<String> {
        let now = Utc::now().timestamp();
        let mut guard = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.retain(|_, t| t.expires_at_unix > now);
        let entry = guard.get(ticket)?;
        if entry.video_id == video_id && entry.expires_at_unix > now {
            Some(entry.device_id.clone())
        } else {
            None
        }
    }
}

/// Runtime configuration for `spoold`.
#[derive(Debug, Clone)]
pub struct DaemonConfig {
    pub paths: SpoolPaths,
    pub https_port: u16,
    pub bind_ips: Vec<IpAddr>,
    pub enable_mdns: bool,
}

impl DaemonConfig {
    pub fn from_paths(paths: SpoolPaths) -> Self {
        Self {
            paths,
            https_port: DEFAULT_HTTPS_PORT,
            bind_ips: vec![IpAddr::V4(Ipv4Addr::LOCALHOST)],
            enable_mdns: true,
        }
    }

    pub fn validate(&self) -> SpoolResult<()> {
        if self.bind_ips.is_empty() {
            return Err(SpoolError::Config(
                "at least one bind IP address is required".to_string(),
            ));
        }
        for ip in &self.bind_ips {
            validate_listen_ip(*ip)?;
        }
        Ok(())
    }
}

/// Thread-safe ring buffer of recent daemon log entries.
#[derive(Clone, Default)]
pub struct LogBuffer {
    entries: Arc<Mutex<VecDeque<LogEntry>>>,
}

impl LogBuffer {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn push(
        &self,
        level: impl Into<String>,
        target: impl Into<String>,
        message: impl Into<String>,
    ) {
        let entry = LogEntry {
            timestamp: Utc::now().timestamp(),
            level: level.into(),
            target: target.into(),
            message: message.into(),
        };
        let mut guard = self
            .entries
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if guard.len() >= MAX_LOG_ENTRIES {
            guard.pop_front();
        }
        guard.push_back(entry);
    }

    pub fn snapshot(&self) -> Vec<LogEntry> {
        let guard = self
            .entries
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.iter().cloned().collect()
    }
}

/// Minimal `tracing_subscriber::Layer` that records formatted log events into [`LogBuffer`].
pub struct LogBufferLayer {
    buffer: LogBuffer,
}

impl LogBufferLayer {
    pub fn new(buffer: LogBuffer) -> Self {
        Self { buffer }
    }
}

#[derive(Default)]
struct MessageVisitor {
    message: String,
    fields: Vec<String>,
}

impl tracing::field::Visit for MessageVisitor {
    fn record_debug(&mut self, field: &tracing::field::Field, value: &dyn std::fmt::Debug) {
        if field.name() == "message" {
            self.message = format!("{value:?}");
        } else {
            self.fields.push(format!("{}={value:?}", field.name()));
        }
    }

    fn record_str(&mut self, field: &tracing::field::Field, value: &str) {
        if field.name() == "message" {
            self.message = value.to_string();
        } else {
            self.fields.push(format!("{}={value}", field.name()));
        }
    }
}

impl<S: tracing::Subscriber> tracing_subscriber::Layer<S> for LogBufferLayer {
    fn on_event(
        &self,
        event: &tracing::Event<'_>,
        _ctx: tracing_subscriber::layer::Context<'_, S>,
    ) {
        let mut visitor = MessageVisitor::default();
        event.record(&mut visitor);

        let full_msg = if visitor.fields.is_empty() {
            visitor.message
        } else if visitor.message.is_empty() {
            visitor.fields.join(" ")
        } else {
            format!("{} ({})", visitor.message, visitor.fields.join(" "))
        };

        let meta = event.metadata();
        self.buffer
            .push(meta.level().as_str(), meta.target(), full_msg);
    }
}

/// Shared state across HTTPS API handlers, local IPC handlers, and background workers.
#[derive(Clone)]
pub struct DaemonState {
    pub paths: SpoolPaths,
    pub db: LibraryDb,
    pub auth: Arc<AuthStore>,
    pub tickets: Arc<StreamTicketStore>,
    pub tracker: StreamTracker,
    pub thumbs: ThumbGenerator,
    pub watcher: Arc<Mutex<Option<LibraryWatcher>>>,
    pub mdns_active: Arc<AtomicBool>,
    pub direct_wifi_active: Arc<AtomicBool>,
    pub scanning: Arc<AtomicBool>,
    pub scan_lock: Arc<AsyncMutex<()>>,
    pub thumb_notify: Arc<Notify>,
    pub relay_status: Arc<Mutex<RelayStatus>>,
    pub relay_relayed_bytes: Arc<AtomicU64>,
    pub relay_reload_notify: Arc<Notify>,
    pub listen_addresses: Vec<String>,
    pub https_port: u16,
    pub pairing_host: String,
    pub logs: LogBuffer,
    pub version: String,
}

impl DaemonState {
    pub fn relay_endpoint(&self) -> Option<RelayEndpoint> {
        crate::relay_client::RelayConfig::load(&self.paths.data_dir).and_then(|cfg| cfg.endpoint())
    }

    pub fn relay_status_snapshot(&self) -> RelayStatus {
        let mut status = self
            .relay_status
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone();
        status.relayed_bytes = self.relay_relayed_bytes.load(Ordering::Relaxed);
        status
    }

    pub fn build_status(&self) -> SpoolResult<DaemonStatus> {
        let roots = self.db.list_roots()?;
        let (total_videos, total_bytes) = self.db.totals()?;
        let (thumbs_count, thumbs_bytes) = thumbs_stats(&self.paths.thumbs_dir);
        let direct_wifi = probe_direct_wifi();
        let connection_mode = if direct_wifi.active {
            ConnectionMode::DirectWifi
        } else if !self.listen_addresses.is_empty() {
            ConnectionMode::HomeLan
        } else {
            ConnectionMode::Offline
        };

        Ok(DaemonStatus {
            version: self.version.clone(),
            protocol_version: PROTOCOL_VERSION,
            pid: std::process::id(),
            host_id: self.auth.host_id().to_string(),
            host_name: self.auth.host_name().to_string(),
            cert_fingerprint_sha256: self.auth.cert_fingerprint_sha256().to_string(),
            listen_addresses: self.listen_addresses.clone(),
            https_port: self.https_port,
            connection_mode,
            mdns_active: self.mdns_active.load(Ordering::Relaxed),
            autostart_enabled: is_autostart_enabled(),
            linger_enabled: is_linger_enabled(),
            scanning: self.scanning.load(Ordering::Relaxed),
            total_videos,
            total_bytes,
            thumbs_count,
            thumbs_bytes,
            roots,
            paired_devices: self.auth.list_devices(),
            active_streams: self.tracker.list_active(),
            direct_wifi,
            active_pairing: self.auth.active_pairing(),
            relay: self.relay_status_snapshot(),
        })
    }

    pub fn watch_root(&self, root_id: String, path: &Path) {
        let guard = self
            .watcher
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(ref watcher) = *guard {
            if let Err(err) = watcher.watch_root(root_id.clone(), path) {
                warn!(root_id = %root_id, path = %path.display(), error = %err, "failed to watch added root");
            }
        }
    }

    pub fn unwatch_root(&self, root_id: &str) {
        let guard = self
            .watcher
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(ref watcher) = *guard {
            if let Err(err) = watcher.unwatch_root(root_id) {
                warn!(root_id = %root_id, error = %err, "failed to unwatch removed root");
            }
        }
    }

    /// Trigger an asynchronous incremental scan of one root (or all roots) followed
    /// by waking the bounded thumbnail generator worker.
    pub fn spawn_scan_and_thumbs(&self, root_id: Option<String>) {
        let state = self.clone();
        tokio::spawn(async move {
            let _guard = state.scan_lock.lock().await;
            state.scanning.store(true, Ordering::Relaxed);
            let res = match root_id {
                Some(ref rid) => scan_root(&state.db, rid).await.map(|r| vec![r]),
                None => scan_all(&state.db).await,
            };
            state.scanning.store(false, Ordering::Relaxed);

            match res {
                Ok(reports) => {
                    for report in reports {
                        info!(
                            root_id = %report.root_id,
                            scanned = report.scanned,
                            added = report.added,
                            updated = report.updated,
                            skipped = report.skipped,
                            missing = report.marked_missing,
                            offline = report.root_offline,
                            "scan completed"
                        );
                    }
                    state.thumb_notify.notify_one();
                }
                Err(err) => {
                    warn!(root_id = ?root_id, error = %err, "root scan failed");
                }
            }
        });
    }

    /// Process pending thumbnails using the bounded [`ThumbGenerator`].
    pub async fn process_pending_thumbs(&self) {
        let mut failed_ids = HashSet::new();
        loop {
            let pending = match self.db.list_videos_needing_thumbs(32) {
                Ok(list) => list,
                Err(err) => {
                    warn!(error = %err, "failed to list videos needing thumbnails");
                    return;
                }
            };

            let batch: Vec<_> = pending
                .into_iter()
                .filter(|(v, _)| !failed_ids.contains(&v.id))
                .collect();

            if batch.is_empty() {
                return;
            }

            let mut progressed = false;
            for (video, video_path) in batch {
                match self
                    .thumbs
                    .ensure_thumb(&video.id, &video_path, video.duration_ms)
                    .await
                {
                    Ok(path) => {
                        if let Err(err) = self.db.mark_thumb_ready(&video.id, true) {
                            warn!(video_id = %video.id, error = %err, "failed to mark thumb ready");
                        } else {
                            debug!(video_id = %video.id, thumb = %path.display(), "thumbnail ready");
                            progressed = true;
                        }
                    }
                    Err(err) => {
                        debug!(video_id = %video.id, path = %video_path.display(), error = %err, "thumbnail generation failed");
                        failed_ids.insert(video.id);
                    }
                }
            }

            if !progressed {
                return;
            }
        }
    }
}

/// Choose the best address to embed in pairing QR codes from the bound IP list.
pub fn select_pairing_host(bind_ips: &[IpAddr]) -> String {
    if let Some(ip) = bind_ips.iter().find(|ip| match ip {
        IpAddr::V4(v4) => !v4.is_loopback(),
        IpAddr::V6(v6) => !v6.is_loopback(),
    }) {
        return ip.to_string();
    }
    bind_ips
        .first()
        .map(|ip| ip.to_string())
        .unwrap_or_else(|| "127.0.0.1".to_string())
}

/// Return the path to the user systemd unit file (`~/.config/systemd/user/spool-daemon.service`).
pub fn systemd_user_service_path() -> Option<PathBuf> {
    if let Some(xdg) = std::env::var_os("XDG_CONFIG_HOME").filter(|s| !s.is_empty()) {
        return Some(
            PathBuf::from(xdg)
                .join("systemd")
                .join("user")
                .join(SYSTEMD_SERVICE_NAME),
        );
    }
    std::env::var_os("HOME")
        .filter(|s| !s.is_empty())
        .map(|home| {
            PathBuf::from(home)
                .join(".config")
                .join("systemd")
                .join("user")
                .join(SYSTEMD_SERVICE_NAME)
        })
}

/// Best-effort check whether the `systemd --user` unit is enabled.
pub fn is_autostart_enabled() -> bool {
    let Some(unit_path) = systemd_user_service_path() else {
        return false;
    };
    if !unit_path.exists() {
        return false;
    }
    match Command::new("systemctl")
        .args(["--user", "is-enabled", "--quiet", SYSTEMD_SERVICE_NAME])
        .status()
    {
        Ok(status) => status.success(),
        Err(_) => false,
    }
}

/// Best-effort check whether systemd user lingering is enabled for `$USER`.
pub fn is_linger_enabled() -> bool {
    #[cfg(target_os = "linux")]
    {
        let Ok(user) = std::env::var("USER").or_else(|_| std::env::var("LOGNAME")) else {
            return false;
        };
        let user = user.trim();
        if user.is_empty() {
            return false;
        }
        match Command::new("loginctl")
            .args(["show-user", user, "-p", "Linger"])
            .output()
        {
            Ok(out) if out.status.success() => {
                String::from_utf8_lossy(&out.stdout).trim() == "Linger=yes"
            }
            _ => false,
        }
    }
    #[cfg(not(target_os = "linux"))]
    {
        false
    }
}

/// Enable systemd user lingering for `$USER` so `spool-daemon.service` stays running after logout.
pub fn enable_user_linger() -> SpoolResult<()> {
    #[cfg(target_os = "linux")]
    {
        let user = std::env::var("USER")
            .or_else(|_| std::env::var("LOGNAME"))
            .map_err(|_| {
                SpoolError::Config("could not determine current user for linger".into())
            })?;
        let user = user.trim();
        if user.is_empty() {
            return Err(SpoolError::Config(
                "could not determine current user for linger".into(),
            ));
        }
        let status = Command::new("loginctl")
            .args(["enable-linger", user])
            .status()
            .map_err(|e| {
                SpoolError::Config(format!("failed to run loginctl enable-linger: {e}"))
            })?;
        if !status.success() {
            return Err(SpoolError::Config(
                "loginctl enable-linger failed".to_string(),
            ));
        }
        Ok(())
    }
    #[cfg(not(target_os = "linux"))]
    {
        Err(SpoolError::Config(
            "systemd lingering is only supported on Linux".to_string(),
        ))
    }
}

/// If running from an ephemeral AppImage mount (`/tmp/.mount_*`) or with
/// `APPIMAGE` set, atomically copy `exe` to `$XDG_DATA_HOME/spool/bin/spoold`
/// (falling back to `$HOME/.local/share/spool/bin/spoold`) so autostart survives
/// closing the AppImage or rebooting.
#[cfg(unix)]
pub fn persistent_spoold_path(exe: &Path) -> SpoolResult<PathBuf> {
    use std::os::unix::fs::PermissionsExt;

    let is_ephemeral = exe.starts_with("/tmp/.mount_")
        || std::env::var_os("APPIMAGE").is_some_and(|v| !v.is_empty());
    if !is_ephemeral {
        return Ok(exe.to_path_buf());
    }

    let data_home = std::env::var_os("XDG_DATA_HOME")
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var_os("HOME")
                .filter(|s| !s.is_empty())
                .map(|home| PathBuf::from(home).join(".local").join("share"))
        })
        .ok_or_else(|| {
            SpoolError::Config(
                "could not resolve XDG_DATA_HOME or HOME for persistent spoold".into(),
            )
        })?;

    let bin_dir = data_home.join("spool").join("bin");
    std::fs::create_dir_all(&bin_dir)?;

    let dest = bin_dir.join("spoold");
    if exe == dest {
        return Ok(dest);
    }

    let tmp = bin_dir.join(".spoold.tmp");
    std::fs::copy(exe, &tmp)?;
    std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o755))?;
    std::fs::rename(&tmp, &dest)?;

    Ok(dest)
}

/// Return the marker file path recording an explicit user opt-out of autostart.
pub fn autostart_disabled_marker_path() -> Option<PathBuf> {
    if let Ok(xdg) = std::env::var("XDG_DATA_HOME") {
        if !xdg.trim().is_empty() {
            return Some(PathBuf::from(xdg).join("spool").join(".autostart-disabled"));
        }
    }
    std::env::var("HOME")
        .ok()
        .filter(|h| !h.trim().is_empty())
        .map(|home| {
            PathBuf::from(home)
                .join(".local/share/spool")
                .join(".autostart-disabled")
        })
}

/// Best-effort self-heal for `~/.config/systemd/user/spool-daemon.service`.
/// If the user has not explicitly disabled autostart, installs or repairs the
/// unit when it is missing, points to a vanished AppImage `/tmp/.mount_` path,
/// or points to a non-existent `ExecStart` binary.
pub fn ensure_autostart_service_healthy() -> SpoolResult<bool> {
    if let Some(marker) = autostart_disabled_marker_path() {
        if marker.exists() {
            return Ok(false);
        }
    }

    let Some(unit_path) = systemd_user_service_path() else {
        return Ok(false);
    };

    let needs_repair = match std::fs::read_to_string(&unit_path) {
        Err(_) => true,
        Ok(contents) => {
            if contents.contains("/tmp/.mount_") {
                true
            } else if let Some(exec_line) =
                contents.lines().find_map(|l| l.strip_prefix("ExecStart="))
            {
                let bin = exec_line.trim();
                bin.is_empty() || (!bin.starts_with("%h") && !Path::new(bin).is_file())
            } else {
                true
            }
        }
    };

    if needs_repair {
        install_systemd_service(None)?;
        Ok(true)
    } else {
        Ok(false)
    }
}

/// Install and enable `~/.config/systemd/user/spool-daemon.service`.
pub fn install_systemd_service(exec_override: Option<&Path>) -> SpoolResult<PathBuf> {
    if let Some(marker) = autostart_disabled_marker_path() {
        let _ = std::fs::remove_file(marker);
    }

    let unit_path = systemd_user_service_path()
        .ok_or_else(|| SpoolError::Config("could not resolve HOME or XDG_CONFIG_HOME".into()))?;

    if let Some(parent) = unit_path.parent() {
        std::fs::create_dir_all(parent)?;
    }

    let raw_exec = if let Some(path) = exec_override {
        Some(path.to_path_buf())
    } else {
        std::env::current_exe().ok()
    };

    let exec_start = if let Some(ref exe) = raw_exec {
        #[cfg(unix)]
        {
            persistent_spoold_path(exe)?.to_string_lossy().into_owned()
        }
        #[cfg(not(unix))]
        {
            exe.to_string_lossy().into_owned()
        }
    } else {
        "%h/.local/bin/spoold".to_string()
    };

    let unit_contents = format!(
        "[Unit]\n\
         Description=Spool local media streaming daemon\n\
         After=network-online.target\n\
         Wants=network-online.target\n\
         \n\
         [Service]\n\
         Type=simple\n\
         ExecStart={exec_start}\n\
         Restart=on-failure\n\
         RestartSec=3\n\
         TimeoutStopSec=5\n\
         Environment=RUST_LOG=info\n\
         \n\
         [Install]\n\
         WantedBy=default.target\n"
    );

    std::fs::write(&unit_path, unit_contents)?;

    let reload = Command::new("systemctl")
        .args(["--user", "daemon-reload"])
        .status()
        .map_err(|e| SpoolError::Config(format!("failed to run systemctl daemon-reload: {e}")))?;
    if !reload.success() {
        return Err(SpoolError::Config(
            "systemctl --user daemon-reload failed".to_string(),
        ));
    }

    let enable = Command::new("systemctl")
        .args(["--user", "enable", "--now", SYSTEMD_SERVICE_NAME])
        .status()
        .map_err(|e| SpoolError::Config(format!("failed to run systemctl enable: {e}")))?;
    if !enable.success() {
        return Err(SpoolError::Config(
            "systemctl --user enable --now spool-daemon.service failed".to_string(),
        ));
    }

    Ok(unit_path)
}

/// Disable and remove `~/.config/systemd/user/spool-daemon.service`.
pub fn uninstall_systemd_service() -> SpoolResult<()> {
    let unit_path = systemd_user_service_path()
        .ok_or_else(|| SpoolError::Config("could not resolve HOME or XDG_CONFIG_HOME".into()))?;

    let _ = Command::new("systemctl")
        .args(["--user", "disable", "--now", SYSTEMD_SERVICE_NAME])
        .status();

    if unit_path.exists() {
        std::fs::remove_file(&unit_path)?;
    }

    let _ = Command::new("systemctl")
        .args(["--user", "daemon-reload"])
        .status();

    if let Some(marker) = autostart_disabled_marker_path() {
        if let Some(parent) = marker.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let _ = std::fs::write(marker, b"disabled\n");
    }

    Ok(())
}
