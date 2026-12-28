use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::time::Duration;

use serde::de::DeserializeOwned;
use serde::Serialize;
use serde_json::Value;
use spool_core::paths::SpoolPaths;
use spool_core::types::{
    AddRootRequest, ApiErrorBody, DaemonStatus, DeleteDuplicatesRequest, DeleteDuplicatesResponse,
    DuplicatesScanResponse, LogsResponse, PairingSessionInfo, RemoveRootRequest, RescanRootRequest,
    RevokeDeviceRequest, SetAutostartRequest, SetDirectWifiRequest,
};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
#[cfg(unix)]
use tokio::net::UnixStream;
use tokio::time::timeout;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(2);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
const MAX_RESPONSE_BYTES: usize = 8 * 1024 * 1024;
const DAEMON_START_POLL_ATTEMPTS: usize = 25;
const DAEMON_START_POLL_INTERVAL: Duration = Duration::from_millis(100);
#[cfg(not(windows))]
const SPOOLD_BIN_NAME: &str = "spoold";
#[cfg(windows)]
const SPOOLD_BIN_NAME: &str = "spoold.exe";

/// Minimal HTTP/1.1 client communicating strictly with `spoold` over the local
/// IPC endpoint (Unix domain socket on Unix, loopback TCP port file on Windows).
/// The Tauri shell never opens SQLite, media files, or TLS certs.
#[derive(Debug, Clone)]
pub struct IpcClient {
    ipc_path: PathBuf,
}

impl IpcClient {
    pub fn from_env() -> Self {
        let paths = SpoolPaths::from_env();
        Self {
            ipc_path: paths.ipc_path,
        }
    }

    #[cfg(unix)]
    pub async fn is_reachable(&self) -> bool {
        matches!(
            timeout(CONNECT_TIMEOUT, UnixStream::connect(&self.ipc_path)).await,
            Ok(Ok(_))
        )
    }

    #[cfg(windows)]
    pub async fn is_reachable(&self) -> bool {
        let Some(port) = self.read_ipc_port().ok() else {
            return false;
        };
        matches!(
            timeout(
                CONNECT_TIMEOUT,
                tokio::net::TcpStream::connect(("127.0.0.1", port))
            )
            .await,
            Ok(Ok(_))
        )
    }

    #[cfg(windows)]
    fn read_ipc_port(&self) -> Result<u16, String> {
        let raw = std::fs::read_to_string(&self.ipc_path).map_err(|e| {
            format!(
                "cannot read spoold IPC port file {}: {e}",
                self.ipc_path.display()
            )
        })?;
        raw.trim().parse::<u16>().map_err(|e| {
            format!(
                "invalid spoold IPC port in {}: {e}",
                self.ipc_path.display()
            )
        })
    }

    /// Ensures `spoold` is listening on the local IPC socket. If not reachable,
    /// spawns `spoold` detached in its own session (dropping the `Child` handle
    /// so closing the Tauri window never terminates the background daemon).
    pub async fn ensure_daemon_running(&self) -> Result<(), String> {
        let bin = locate_spoold();
        #[cfg(target_os = "linux")]
        maybe_repair_autostart_service(&bin);

        if self.is_reachable().await {
            #[cfg(target_os = "linux")]
            if let Ok(status) = self.get_status().await {
                if status.version != env!("CARGO_PKG_VERSION") {
                    let systemd_managed = Command::new("systemctl")
                        .args(["--user", "is-active", "--quiet", "spool-daemon.service"])
                        .status()
                        .map(|s| s.success())
                        .unwrap_or(false)
                        || Command::new("systemctl")
                            .args(["--user", "is-enabled", "--quiet", "spool-daemon.service"])
                            .status()
                            .map(|s| s.success())
                            .unwrap_or(false);

                    let mut restarted = false;
                    if systemd_managed {
                        // Kill any stale detached spoold first so the systemd unit can bind cleanly.
                        let _ = Command::new("systemctl")
                            .args(["--user", "stop", "spool-daemon.service"])
                            .status();
                        let _ = Command::new("kill").arg(status.pid.to_string()).status();
                        tokio::time::sleep(std::time::Duration::from_millis(300)).await;
                        restarted = Command::new("systemctl")
                            .args(["--user", "restart", "spool-daemon.service"])
                            .status()
                            .map(|s| s.success())
                            .unwrap_or(false);
                    }
                    if !restarted {
                        let _ = Command::new("kill").arg(status.pid.to_string()).status();
                        tokio::time::sleep(std::time::Duration::from_millis(300)).await;
                        let _ = spawn_detached(&bin);
                    }
                    for _ in 0..DAEMON_START_POLL_ATTEMPTS {
                        tokio::time::sleep(DAEMON_START_POLL_INTERVAL).await;
                        if let Ok(new_status) = self.get_status().await {
                            if new_status.version == env!("CARGO_PKG_VERSION") {
                                return Ok(());
                            }
                        }
                    }
                }
            }
            return Ok(());
        }

        spawn_detached(&bin)?;

        for _ in 0..DAEMON_START_POLL_ATTEMPTS {
            tokio::time::sleep(DAEMON_START_POLL_INTERVAL).await;
            if self.is_reachable().await {
                return Ok(());
            }
        }

        Err(format!(
            "spawned spoold ({}), but IPC socket {} is not ready yet",
            bin.display(),
            self.ipc_path.display()
        ))
    }

    pub async fn get_status(&self) -> Result<DaemonStatus, String> {
        self.request_json("GET", "/ipc/status", Option::<&()>::None)
            .await
    }

    pub async fn add_root(&self, path: String, label: Option<String>) -> Result<Value, String> {
        let req = AddRootRequest { path, label };
        self.request_json("POST", "/ipc/roots", Some(&req)).await
    }

    pub async fn remove_root(&self, root_id: String) -> Result<Value, String> {
        let req = RemoveRootRequest { root_id };
        self.request_json("POST", "/ipc/roots/remove", Some(&req))
            .await
    }

    pub async fn rescan_root(&self, root_id: Option<String>) -> Result<Value, String> {
        let req = RescanRootRequest { root_id };
        self.request_json("POST", "/ipc/roots/rescan", Some(&req))
            .await
    }

    pub async fn start_pairing(&self) -> Result<PairingSessionInfo, String> {
        self.request_json("POST", "/ipc/pair/start", Option::<&()>::None)
            .await
    }

    pub async fn cancel_pairing(&self) -> Result<Value, String> {
        self.request_json("POST", "/ipc/pair/cancel", Option::<&()>::None)
            .await
    }

    pub async fn revoke_device(&self, device_id: String) -> Result<Value, String> {
        let req = RevokeDeviceRequest { device_id };
        self.request_json("POST", "/ipc/devices/revoke", Some(&req))
            .await
    }

    pub async fn set_autostart(&self, enabled: bool) -> Result<Value, String> {
        let req = SetAutostartRequest { enabled };
        self.request_json("POST", "/ipc/autostart", Some(&req))
            .await
    }

    pub async fn set_direct_wifi(
        &self,
        enabled: bool,
        user_consented_wifi_disruption: bool,
    ) -> Result<Value, String> {
        let req = SetDirectWifiRequest {
            enabled,
            user_consented_wifi_disruption,
        };
        self.request_json("POST", "/ipc/direct-wifi", Some(&req))
            .await
    }

    pub async fn get_logs(&self) -> Result<LogsResponse, String> {
        self.request_json("GET", "/ipc/logs", Option::<&()>::None)
            .await
    }

    pub async fn set_relay_config(
        &self,
        host: String,
        port: u16,
        key: String,
    ) -> Result<Value, String> {
        let req = serde_json::json!({
            "host": host,
            "port": port,
            "key": key,
        });
        self.request_json("POST", "/ipc/relay/config", Some(&req))
            .await
    }

    pub async fn remove_relay_config(&self) -> Result<Value, String> {
        self.request_json("POST", "/ipc/relay/remove", Option::<&()>::None)
            .await
    }

    pub async fn enable_linger(&self) -> Result<Value, String> {
        self.request_json("POST", "/ipc/linger", Option::<&()>::None)
            .await
    }

    pub async fn scan_duplicates(&self) -> Result<DuplicatesScanResponse, String> {
        self.request_json_with_timeout(
            "POST",
            "/ipc/duplicates/scan",
            Option::<&()>::None,
            Duration::from_secs(120),
        )
        .await
    }

    pub async fn delete_duplicates(
        &self,
        video_ids: Vec<String>,
        move_to_trash: bool,
    ) -> Result<DeleteDuplicatesResponse, String> {
        let req = DeleteDuplicatesRequest {
            video_ids,
            move_to_trash,
        };
        self.request_json_with_timeout(
            "POST",
            "/ipc/duplicates/delete",
            Some(&req),
            Duration::from_secs(60),
        )
        .await
    }

    async fn request_json<B, R>(
        &self,
        method: &str,
        path: &str,
        body: Option<&B>,
    ) -> Result<R, String>
    where
        B: Serialize + ?Sized,
        R: DeserializeOwned,
    {
        self.request_json_with_timeout(method, path, body, REQUEST_TIMEOUT)
            .await
    }

    async fn request_json_with_timeout<B, R>(
        &self,
        method: &str,
        path: &str,
        body: Option<&B>,
        req_timeout: Duration,
    ) -> Result<R, String>
    where
        B: Serialize + ?Sized,
        R: DeserializeOwned,
    {
        let payload = match body {
            Some(value) => serde_json::to_vec(value)
                .map_err(|e| format!("failed to serialize IPC request: {e}"))?,
            None => Vec::new(),
        };

        let mut request = String::with_capacity(160 + payload.len());
        request.push_str(&format!(
            "{method} {path} HTTP/1.1\r\nHost: localhost\r\nAccept: application/json\r\nConnection: close\r\n"
        ));
        if !payload.is_empty() {
            request.push_str(&format!(
                "Content-Type: application/json\r\nContent-Length: {}\r\n",
                payload.len()
            ));
        }
        request.push_str("\r\n");

        #[cfg(unix)]
        let mut stream = timeout(CONNECT_TIMEOUT, UnixStream::connect(&self.ipc_path))
            .await
            .map_err(|_| {
                format!(
                    "timed out connecting to spoold at {}",
                    self.ipc_path.display()
                )
            })?
            .map_err(|e| {
                format!(
                    "cannot connect to spoold at {}: {e}",
                    self.ipc_path.display()
                )
            })?;

        #[cfg(windows)]
        let mut stream = {
            let port = self.read_ipc_port()?;
            timeout(
                CONNECT_TIMEOUT,
                tokio::net::TcpStream::connect(("127.0.0.1", port)),
            )
            .await
            .map_err(|_| {
                format!(
                    "timed out connecting to spoold at 127.0.0.1:{port} ({})",
                    self.ipc_path.display()
                )
            })?
            .map_err(|e| {
                format!(
                    "cannot connect to spoold at 127.0.0.1:{port} ({}): {e}",
                    self.ipc_path.display()
                )
            })?
        };

        let raw_response = timeout(req_timeout, async {
            stream
                .write_all(request.as_bytes())
                .await
                .map_err(|e| format!("failed to send IPC request headers: {e}"))?;
            if !payload.is_empty() {
                stream
                    .write_all(&payload)
                    .await
                    .map_err(|e| format!("failed to send IPC request body: {e}"))?;
            }
            stream
                .flush()
                .await
                .map_err(|e| format!("failed to flush IPC request: {e}"))?;

            let mut buf = Vec::new();
            let mut chunk = [0u8; 8192];
            loop {
                let n = stream
                    .read(&mut chunk)
                    .await
                    .map_err(|e| format!("failed to read IPC response: {e}"))?;
                if n == 0 {
                    break;
                }
                if buf.len() + n > MAX_RESPONSE_BYTES {
                    return Err("IPC response exceeded size limit".to_string());
                }
                buf.extend_from_slice(&chunk[..n]);
            }
            Ok::<Vec<u8>, String>(buf)
        })
        .await
        .map_err(|_| format!("IPC request {method} {path} timed out"))??;

        let (status, resp_body) = parse_http_response(&raw_response)?;

        if !(200..300).contains(&status) {
            if let Ok(api_err) = serde_json::from_slice::<ApiErrorBody>(&resp_body) {
                return Err(api_err.error);
            }
            let text = String::from_utf8_lossy(&resp_body);
            let detail = text.trim();
            if detail.is_empty() {
                return Err(format!("spoold returned HTTP {status}"));
            }
            return Err(format!("spoold returned HTTP {status}: {detail}"));
        }

        if resp_body.is_empty() {
            return serde_json::from_slice(b"null")
                .map_err(|e| format!("empty IPC response for {path}: {e}"));
        }

        serde_json::from_slice(&resp_body)
            .map_err(|e| format!("invalid JSON response from {path}: {e}"))
    }
}

#[cfg(unix)]
fn persist_bundled_spoold(src: &std::path::Path) -> Option<PathBuf> {
    use std::os::unix::fs::PermissionsExt;

    let is_ephemeral = src.starts_with("/tmp/.mount_")
        || std::env::var_os("APPIMAGE").is_some_and(|v| !v.is_empty());
    if !is_ephemeral {
        return None;
    }

    let data_home = std::env::var_os("XDG_DATA_HOME")
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var_os("HOME")
                .filter(|s| !s.is_empty())
                .map(|home| PathBuf::from(home).join(".local").join("share"))
        })?;

    let bin_dir = data_home.join("spool").join("bin");
    let dest = bin_dir.join(SPOOLD_BIN_NAME);
    if src == dest {
        return Some(dest);
    }

    let needs_copy = match (std::fs::metadata(src), std::fs::metadata(&dest)) {
        (Ok(src_meta), Ok(dest_meta)) => {
            src_meta.len() != dest_meta.len()
                || src_meta.modified().ok() != dest_meta.modified().ok()
        }
        (Ok(_), Err(_)) => true,
        (Err(_), _) => return None,
    };

    if needs_copy {
        std::fs::create_dir_all(&bin_dir).ok()?;
        let tmp = bin_dir.join(".spoold.tmp");
        std::fs::copy(src, &tmp).ok()?;
        std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o755)).ok()?;
        std::fs::rename(&tmp, &dest).ok()?;
    }

    Some(dest)
}

fn locate_spoold() -> PathBuf {
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let sibling = dir.join(SPOOLD_BIN_NAME);
            if sibling.is_file() {
                #[cfg(unix)]
                if let Some(persisted) = persist_bundled_spoold(&sibling) {
                    return persisted;
                }
                return sibling;
            }
        }
    }

    #[cfg(target_os = "linux")]
    if let Some(appdir) = std::env::var_os("APPDIR") {
        let bundled = PathBuf::from(appdir).join("usr/bin").join(SPOOLD_BIN_NAME);
        if bundled.is_file() {
            if let Some(persisted) = persist_bundled_spoold(&bundled) {
                return persisted;
            }
            return bundled;
        }
    }

    PathBuf::from(SPOOLD_BIN_NAME)
}

#[cfg(target_os = "linux")]
fn maybe_repair_autostart_service(bin: &PathBuf) {
    let data_dir = std::env::var("XDG_DATA_HOME")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var("HOME")
                .ok()
                .filter(|v| !v.trim().is_empty())
                .map(|h| PathBuf::from(h).join(".local/share"))
        })
        .map(|d| d.join("spool"));

    if let Some(ref d) = data_dir {
        if d.join(".autostart-disabled").exists() {
            return;
        }
    }

    let unit_path = std::env::var("XDG_CONFIG_HOME")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var("HOME")
                .ok()
                .filter(|v| !v.trim().is_empty())
                .map(|h| PathBuf::from(h).join(".config"))
        })
        .map(|c| c.join("systemd/user/spool-daemon.service"));

    let needs_install = match unit_path.as_deref() {
        Some(p) => match std::fs::read_to_string(p) {
            Err(_) => true,
            Ok(contents) => contents.contains("/tmp/.mount_"),
        },
        None => false,
    };

    if needs_install && bin.is_file() {
        let _ = Command::new(bin)
            .arg("--install-service")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    }
}

#[cfg(unix)]
fn spawn_detached(bin: &PathBuf) -> Result<(), String> {
    // Prefer `setsid` on Unix so spoold runs in its own session and survives
    // closing the desktop shell window or its controlling process group.
    if let Ok(child) = Command::new("setsid")
        .arg(bin)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
    {
        drop(child);
        return Ok(());
    }

    let child = Command::new(bin)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|e| format!("failed to launch spoold ({}): {e}", bin.display()))?;
    drop(child);
    Ok(())
}

#[cfg(windows)]
fn spawn_detached(bin: &PathBuf) -> Result<(), String> {
    use std::os::windows::process::CommandExt;

    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let child = Command::new(bin)
        .creation_flags(CREATE_NO_WINDOW)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|e| format!("failed to launch spoold ({}): {e}", bin.display()))?;
    drop(child);
    Ok(())
}

fn parse_http_response(raw: &[u8]) -> Result<(u16, Vec<u8>), String> {
    let header_end = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or_else(|| {
            "malformed HTTP response from spoold (missing header terminator)".to_string()
        })?;

    let header_str = std::str::from_utf8(&raw[..header_end])
        .map_err(|_| "malformed HTTP response headers (non-UTF-8)".to_string())?;
    let body_raw = &raw[header_end + 4..];

    let mut lines = header_str.split("\r\n");
    let status_line = lines
        .next()
        .ok_or_else(|| "malformed HTTP response (missing status line)".to_string())?;
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .ok_or_else(|| format!("malformed HTTP status line: {status_line}"))?;

    let mut is_chunked = false;
    let mut content_length: Option<usize> = None;

    for line in lines {
        if let Some((name, value)) = line.split_once(':') {
            let key = name.trim().to_ascii_lowercase();
            let val = value.trim();
            if key == "transfer-encoding" && val.to_ascii_lowercase().contains("chunked") {
                is_chunked = true;
            } else if key == "content-length" {
                content_length = val.parse().ok();
            }
        }
    }

    let body = if is_chunked {
        decode_chunked(body_raw)?
    } else if let Some(len) = content_length {
        if body_raw.len() < len {
            return Err(format!(
                "truncated HTTP response body (expected {len} bytes, got {})",
                body_raw.len()
            ));
        }
        body_raw[..len].to_vec()
    } else {
        body_raw.to_vec()
    };

    Ok((status, body))
}

fn decode_chunked(mut input: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    loop {
        let line_end = input.windows(2).position(|w| w == b"\r\n").ok_or_else(|| {
            "malformed chunked IPC response (missing chunk size CRLF)".to_string()
        })?;
        let size_str = std::str::from_utf8(&input[..line_end])
            .map_err(|_| "malformed chunked IPC response (invalid UTF-8 size)".to_string())?
            .split(';')
            .next()
            .unwrap_or("")
            .trim();
        let size = usize::from_str_radix(size_str, 16)
            .map_err(|_| format!("malformed chunked IPC response (bad size: {size_str})"))?;
        input = &input[line_end + 2..];

        if size == 0 {
            break;
        }
        if input.len() < size + 2 {
            return Err("truncated chunked IPC response".to_string());
        }
        out.extend_from_slice(&input[..size]);
        input = &input[size + 2..];
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_content_length_response() {
        let raw = b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\n\r\n{\"ok\":true}";
        let (status, body) = parse_http_response(raw).unwrap();
        assert_eq!(status, 200);
        assert_eq!(body, b"{\"ok\":true}");
    }

    #[test]
    fn parses_chunked_response() {
        let raw = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\n{\"ok\"\r\n6\r\n:true}\r\n0\r\n\r\n";
        let (status, body) = parse_http_response(raw).unwrap();
        assert_eq!(status, 200);
        assert_eq!(body, b"{\"ok\":true}");
    }
}
