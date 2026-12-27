use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::{SystemTime, UNIX_EPOCH};

use tokio::io::AsyncWriteExt;
use tokio::process::Command;

const INSTALL_SCRIPT: &str = include_str!("install.sh");
const REMOVE_SCRIPT: &str = include_str!("remove.sh");
const MAX_HOST_LEN: usize = 253;
const MAX_USER_LEN: usize = 64;

#[derive(Debug, Clone)]
pub struct SshRelayInstallRequest {
    pub host: String,
    pub port: u16,
    pub user: String,
    pub password: Option<String>,
    pub relay_bin_path: Option<PathBuf>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InstalledRelay {
    pub host: String,
    pub port: u16,
    pub key: String,
}

struct TempFileGuard {
    path: PathBuf,
}

impl TempFileGuard {
    fn create(prefix: &str, contents: &[u8], mode: u32) -> Result<Self, String> {
        let mut nonce = [0u8; 8];
        fill_random_bytes(&mut nonce)?;
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let path =
            std::env::temp_dir().join(format!("spool-{prefix}-{nanos}-{}", hex_encode(&nonce)));

        let mut file = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&path)
            .map_err(|e| format!("failed to create temp file: {e}"))?;
        fs::set_permissions(&path, fs::Permissions::from_mode(mode))
            .map_err(|e| format!("failed to set temp file permissions: {e}"))?;
        file.write_all(contents)
            .map_err(|e| format!("failed to write temp file: {e}"))?;
        file.sync_all()
            .map_err(|e| format!("failed to flush temp file: {e}"))?;

        Ok(Self { path })
    }

    fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempFileGuard {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.path);
    }
}

struct AskpassGuard {
    script: TempFileGuard,
    password: String,
}

impl AskpassGuard {
    fn new(password: String) -> Result<Self, String> {
        let body = b"#!/bin/sh\nprintf '%s\\n' \"$SPOOL_SSH_PASS\"\n";
        let script = TempFileGuard::create("askpass", body, 0o700)?;
        Ok(Self { script, password })
    }

    fn apply(&self, cmd: &mut Command) {
        cmd.env("SSH_ASKPASS", self.script.path())
            .env("SSH_ASKPASS_REQUIRE", "force")
            .env("DISPLAY", "spool:0")
            .env("SPOOL_SSH_PASS", &self.password);
    }
}

impl Drop for AskpassGuard {
    fn drop(&mut self) {
        // Best-effort overwrite before freeing password memory.
        unsafe {
            let bytes = self.password.as_bytes_mut();
            for b in bytes.iter_mut() {
                std::ptr::write_volatile(b, 0);
            }
        }
    }
}

pub fn validate_host(host: &str) -> Result<String, String> {
    let trimmed = host.trim();
    if trimmed.is_empty() {
        return Err("host cannot be empty".to_string());
    }
    if trimmed.len() > MAX_HOST_LEN {
        return Err("host exceeds 253 characters".to_string());
    }
    if trimmed.starts_with('-') {
        return Err("host cannot start with '-'".to_string());
    }
    if !trimmed
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | ':' | '_'))
    {
        return Err("host contains invalid characters".to_string());
    }
    Ok(trimmed.to_string())
}

pub fn validate_user(user: &str) -> Result<String, String> {
    let trimmed = user.trim();
    if trimmed.is_empty() {
        return Err("username cannot be empty".to_string());
    }
    if trimmed.len() > MAX_USER_LEN {
        return Err("username is too long".to_string());
    }
    let mut chars = trimmed.chars();
    let first = chars.next().unwrap();
    if !(first.is_ascii_alphabetic() || first == '_') {
        return Err("username must start with a letter or underscore".to_string());
    }
    if !chars.all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.')) {
        return Err("username contains invalid characters".to_string());
    }
    Ok(trimmed.to_string())
}

fn fill_random_bytes(buf: &mut [u8]) -> Result<(), String> {
    let mut f =
        File::open("/dev/urandom").map_err(|e| format!("failed to open /dev/urandom: {e}"))?;
    f.read_exact(buf)
        .map_err(|e| format!("failed to read random bytes: {e}"))
}

fn hex_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        s.push(HEX[(b >> 4) as usize] as char);
        s.push(HEX[(b & 0x0f) as usize] as char);
    }
    s
}

pub fn generate_key_hex() -> Result<String, String> {
    let mut bytes = [0u8; 32];
    fill_random_bytes(&mut bytes)?;
    Ok(hex_encode(&bytes))
}

fn resolve_relay_binary(override_path: Option<&Path>) -> Result<PathBuf, String> {
    if let Some(p) = override_path {
        if p.is_file() {
            return Ok(p.to_path_buf());
        }
        return Err(format!("relay binary not found at {}", p.display()));
    }

    let mut candidates = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            candidates.push(dir.join("../lib/Spool/spool-relay"));
            candidates.push(dir.join("../lib/spool/spool-relay"));
            candidates.push(dir.join("../resources/spool-relay"));
            candidates.push(dir.join("spool-relay"));
        }
    }
    candidates.push(PathBuf::from("/usr/lib/Spool/spool-relay"));
    candidates.push(PathBuf::from("/usr/lib/spool/spool-relay"));
    candidates.push(PathBuf::from("/usr/local/bin/spool-relay"));

    for candidate in candidates {
        if candidate.is_file() {
            return Ok(candidate);
        }
    }

    Err("spool-relay binary not found; provide relay_bin_path".to_string())
}

fn prepare_askpass(password: Option<String>) -> Result<Option<AskpassGuard>, String> {
    match password {
        Some(pw) if !pw.is_empty() => Ok(Some(AskpassGuard::new(pw)?)),
        _ => Ok(None),
    }
}

fn configure_ssh_base(cmd: &mut Command, port: u16, askpass: Option<&AskpassGuard>) {
    cmd.arg("-o")
        .arg("StrictHostKeyChecking=accept-new")
        .arg("-o")
        .arg("ConnectTimeout=15")
        .arg("-o")
        .arg("ServerAliveInterval=10")
        .arg("-o")
        .arg("ServerAliveCountMax=3");

    if let Some(guard) = askpass {
        cmd.arg("-o")
            .arg("NumberOfPasswordPrompts=1")
            .arg("-o")
            .arg("PubkeyAuthentication=no");
        guard.apply(cmd);
    } else {
        cmd.arg("-o").arg("BatchMode=yes");
    }

    cmd.arg("-p").arg(port.to_string());
    cmd.stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
}

fn configure_scp_base(cmd: &mut Command, port: u16, askpass: Option<&AskpassGuard>) {
    cmd.arg("-o")
        .arg("StrictHostKeyChecking=accept-new")
        .arg("-o")
        .arg("ConnectTimeout=15");

    if let Some(guard) = askpass {
        cmd.arg("-o")
            .arg("NumberOfPasswordPrompts=1")
            .arg("-o")
            .arg("PubkeyAuthentication=no");
        guard.apply(cmd);
    } else {
        cmd.arg("-o").arg("BatchMode=yes");
    }

    cmd.arg("-P").arg(port.to_string());
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
}

async fn run_ssh_command(
    host: &str,
    port: u16,
    user: &str,
    remote_cmd: &str,
    askpass: Option<&AskpassGuard>,
    stdin_payload: Option<&[u8]>,
) -> Result<(String, String), String> {
    let mut cmd = Command::new("ssh");
    configure_ssh_base(&mut cmd, port, askpass);
    cmd.arg(format!("{user}@{host}")).arg(remote_cmd);

    let mut child = cmd
        .spawn()
        .map_err(|e| format!("failed to launch ssh: {e}"))?;

    if let Some(payload) = stdin_payload {
        if let Some(mut stdin) = child.stdin.take() {
            let _ = stdin.write_all(payload).await;
            let _ = stdin.shutdown().await;
        }
    } else {
        drop(child.stdin.take());
    }

    let output = child
        .wait_with_output()
        .await
        .map_err(|e| format!("ssh command failed: {e}"))?;
    let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
    let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();

    if !output.status.success() {
        let detail = match (stdout.is_empty(), stderr.is_empty()) {
            (false, false) => format!("{stdout}\n{stderr}"),
            (false, true) => stdout.clone(),
            (true, false) => stderr.clone(),
            (true, true) => format!("exit status {}", output.status),
        };
        return Err(detail);
    }

    Ok((stdout, stderr))
}

async fn run_scp_upload(
    host: &str,
    port: u16,
    user: &str,
    local_files: &[&Path],
    remote_dir: &str,
    askpass: Option<&AskpassGuard>,
) -> Result<(), String> {
    let mut cmd = Command::new("scp");
    configure_scp_base(&mut cmd, port, askpass);
    for path in local_files {
        cmd.arg(path);
    }
    cmd.arg(format!("{user}@{host}:{remote_dir}/"));

    let output = cmd
        .output()
        .await
        .map_err(|e| format!("failed to launch scp: {e}"))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(if stderr.is_empty() {
            format!("scp exited with {}", output.status)
        } else {
            stderr
        });
    }
    Ok(())
}

pub fn parse_install_port(stdout: &str) -> Result<u16, String> {
    for line in stdout.lines().rev() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("port ") {
            return rest
                .trim()
                .parse::<u16>()
                .map_err(|_| format!("invalid port in installer output: {trimmed}"));
        }
        if let Some(reason) = trimmed.strip_prefix("fail ") {
            return Err(format!("remote installer failed: {}", reason.trim()));
        }
    }
    Err(format!("unexpected installer output: {}", stdout.trim()))
}

pub async fn install_remote_relay(req: SshRelayInstallRequest) -> Result<InstalledRelay, String> {
    let host = validate_host(&req.host)?;
    let user = validate_user(&req.user)?;
    if req.port == 0 {
        return Err("SSH port must be between 1 and 65535".to_string());
    }

    let relay_bin = resolve_relay_binary(req.relay_bin_path.as_deref())?;
    let key = generate_key_hex()?;
    let askpass = prepare_askpass(req.password)?;

    let key_file = TempFileGuard::create("relay-key", format!("{key}\n").as_bytes(), 0o600)?;
    let install_file = TempFileGuard::create("relay-install", INSTALL_SCRIPT.as_bytes(), 0o700)?;

    let (remote_dir, _) = run_ssh_command(
        &host,
        req.port,
        &user,
        "mktemp -d /tmp/spool-relay-XXXXXX",
        askpass.as_ref(),
        None,
    )
    .await?;

    if !remote_dir.starts_with("/tmp/spool-relay-") || remote_dir.contains('\'') {
        return Err("remote returned unexpected temp directory".to_string());
    }

    let bin_name = relay_bin
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or_else(|| "invalid relay binary filename".to_string())?;
    let key_name = key_file
        .path()
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or_else(|| "invalid key temp filename".to_string())?;
    let script_name = install_file
        .path()
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or_else(|| "invalid installer temp filename".to_string())?;

    let upload_res = run_scp_upload(
        &host,
        req.port,
        &user,
        &[relay_bin.as_path(), key_file.path(), install_file.path()],
        &remote_dir,
        askpass.as_ref(),
    )
    .await;

    let run_res = match upload_res {
        Ok(()) => {
            let remote_bin = format!("{remote_dir}/{bin_name}");
            let remote_key = format!("{remote_dir}/{key_name}");
            let remote_script = format!("{remote_dir}/{script_name}");

            let (exec_cmd, stdin_bytes): (String, Option<Vec<u8>>) = if user == "root" {
                (
                    format!("bash '{remote_script}' '{remote_bin}' '{remote_key}'"),
                    None,
                )
            } else if let Some(guard) = askpass.as_ref() {
                (
                    format!("sudo -S -p '' bash '{remote_script}' '{remote_bin}' '{remote_key}'"),
                    Some(format!("{}\n", guard.password).into_bytes()),
                )
            } else {
                (
                    format!("sudo -n bash '{remote_script}' '{remote_bin}' '{remote_key}'"),
                    None,
                )
            };

            run_ssh_command(
                &host,
                req.port,
                &user,
                &exec_cmd,
                askpass.as_ref(),
                stdin_bytes.as_deref(),
            )
            .await
        }
        Err(err) => Err(err),
    };

    // Always clean up remote staging directory.
    let cleanup_cmd = format!("rm -rf '{remote_dir}'");
    let _ = run_ssh_command(&host, req.port, &user, &cleanup_cmd, askpass.as_ref(), None).await;

    let (stdout, _) = run_res?;
    let installed_port = parse_install_port(&stdout)?;

    Ok(InstalledRelay {
        host,
        port: installed_port,
        key,
    })
}

pub async fn remove_remote_relay(
    host: String,
    port: u16,
    user: String,
    password: Option<String>,
) -> Result<(), String> {
    let host = validate_host(&host)?;
    let user = validate_user(&user)?;
    if port == 0 {
        return Err("SSH port must be between 1 and 65535".to_string());
    }

    let askpass = prepare_askpass(password)?;
    let remove_file = TempFileGuard::create("relay-remove", REMOVE_SCRIPT.as_bytes(), 0o700)?;

    let (remote_dir, _) = run_ssh_command(
        &host,
        port,
        &user,
        "mktemp -d /tmp/spool-relay-rm-XXXXXX",
        askpass.as_ref(),
        None,
    )
    .await?;

    if !remote_dir.starts_with("/tmp/spool-relay-rm-") || remote_dir.contains('\'') {
        return Err("remote returned unexpected temp directory".to_string());
    }

    let script_name = remove_file
        .path()
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or_else(|| "invalid remove script temp filename".to_string())?;

    let upload_res = run_scp_upload(
        &host,
        port,
        &user,
        &[remove_file.path()],
        &remote_dir,
        askpass.as_ref(),
    )
    .await;

    let run_res = match upload_res {
        Ok(()) => {
            let remote_script = format!("{remote_dir}/{script_name}");
            let (exec_cmd, stdin_bytes): (String, Option<Vec<u8>>) = if user == "root" {
                (format!("bash '{remote_script}'"), None)
            } else if let Some(guard) = askpass.as_ref() {
                (
                    format!("sudo -S -p '' bash '{remote_script}'"),
                    Some(format!("{}\n", guard.password).into_bytes()),
                )
            } else {
                (format!("sudo -n bash '{remote_script}'"), None)
            };
            run_ssh_command(
                &host,
                port,
                &user,
                &exec_cmd,
                askpass.as_ref(),
                stdin_bytes.as_deref(),
            )
            .await
        }
        Err(err) => Err(err),
    };

    let cleanup_cmd = format!("rm -rf '{remote_dir}'");
    let _ = run_ssh_command(&host, port, &user, &cleanup_cmd, askpass.as_ref(), None).await;

    run_res.map(|_| ())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_hosts_safely() {
        assert_eq!(validate_host("vps.example.com").unwrap(), "vps.example.com");
        assert_eq!(validate_host(" 192.0.2.10 ").unwrap(), "192.0.2.10");
        assert_eq!(validate_host("::1").unwrap(), "::1");

        assert!(validate_host("").is_err());
        assert!(validate_host("-oProxyCommand=bad").is_err());
        assert!(validate_host("host;id").is_err());
        assert!(validate_host("host name").is_err());
        assert!(validate_host(&"a".repeat(254)).is_err());
    }

    #[test]
    fn validates_users_safely() {
        assert_eq!(validate_user("root").unwrap(), "root");
        assert_eq!(validate_user("ubuntu_1").unwrap(), "ubuntu_1");
        assert!(validate_user("").is_err());
        assert!(validate_user("-root").is_err());
        assert!(validate_user("root;whoami").is_err());
        assert!(validate_user("root user").is_err());
    }

    #[test]
    fn generates_64_hex_char_key() {
        let k1 = generate_key_hex().unwrap();
        let k2 = generate_key_hex().unwrap();
        assert_eq!(k1.len(), 64);
        assert!(k1.chars().all(|c| c.is_ascii_hexdigit()));
        assert_ne!(k1, k2);
    }

    #[test]
    fn parses_install_output() {
        assert_eq!(parse_install_port("some log\nport 47821\n").unwrap(), 47821);
        assert!(parse_install_port("fail no_free_port\n").is_err());
        assert!(parse_install_port("garbage").is_err());
    }

    #[test]
    fn askpass_temp_file_is_deleted_on_drop() {
        let path = {
            let guard = AskpassGuard::new("secret".to_string()).unwrap();
            let p = guard.script.path().to_path_buf();
            assert!(p.exists());
            let mode = fs::metadata(&p).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o700);
            p
        };
        assert!(!path.exists());
    }
}
