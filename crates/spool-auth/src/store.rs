use std::collections::HashSet;
use std::io::{Cursor, Write};
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use chrono::Utc;
use ed25519_dalek::{SigningKey, VerifyingKey};
use qrcode::render::svg;
use qrcode::QrCode;
use rand::rngs::OsRng;
use rand::Rng;
use rcgen::generate_simple_self_signed;
use rustls::ServerConfig;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use spool_core::{
    PairClaimRequest, PairClaimResponse, PairedDevice, PairingSessionInfo, SpoolError, SpoolResult,
    PROTOCOL_VERSION,
};
use tracing::{debug, info, warn};
use uuid::Uuid;

/// Lifetime of a one-time pairing session in seconds (2 minutes).
pub const PAIRING_TTL_SECS: i64 = 120;

/// Maximum consecutive failed claim attempts allowed on a single pairing session.
pub const MAX_PAIRING_ATTEMPTS: u32 = 5;

#[derive(Debug, Clone, Serialize, Deserialize)]
struct StoredDevice {
    #[serde(flatten)]
    info: PairedDevice,
    /// Hex-encoded SHA-256 hash of the opaque bearer token.
    /// Cleared immediately when the device is revoked.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    token_sha256_hex: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PersistedIdentity {
    version: u32,
    host_id: String,
    host_name: String,
    ed25519_secret_b64: String,
    tls_cert_pem: String,
    tls_key_pem: String,
    cert_fingerprint_sha256: String,
    #[serde(default)]
    devices: Vec<StoredDevice>,
}

#[derive(Debug, Clone)]
struct ActivePairing {
    info: PairingSessionInfo,
    failed_attempts: u32,
}

struct StoreInner {
    persisted: PersistedIdentity,
    active_pairing: Option<ActivePairing>,
}

/// Persistent host identity, TLS server configuration, one-time pairing manager,
/// and paired device registry.
///
/// Safe to share across async handlers via `Arc<AuthStore>`.
pub struct AuthStore {
    identity_path: PathBuf,
    host_id: String,
    host_name: String,
    public_key_b64: String,
    cert_fingerprint_sha256: String,
    tls_cert_pem: String,
    tls_key_pem: String,
    inner: Mutex<StoreInner>,
}

impl AuthStore {
    /// Load an existing `identity.json` from `identity_path` or generate and persist
    /// a brand new host identity and self-signed TLS certificate covering `localhost`,
    /// the local hostname, `<hostname>.local`, and `san_ips`.
    pub fn load_or_create(
        identity_path: impl AsRef<Path>,
        san_ips: &[IpAddr],
    ) -> SpoolResult<Self> {
        let identity_path = identity_path.as_ref().to_path_buf();
        let persisted = if identity_path.exists() {
            let raw = std::fs::read_to_string(&identity_path)?;
            let parsed: PersistedIdentity = serde_json::from_str(&raw)?;
            // Validate stored Ed25519 key material on load.
            let _ = decode_signing_key(&parsed.ed25519_secret_b64)?;
            enforce_owner_only_permissions(&identity_path)?;
            info!(
                host_id = %parsed.host_id,
                host_name = %parsed.host_name,
                devices = parsed.devices.len(),
                path = %identity_path.display(),
                "loaded host identity"
            );
            parsed
        } else {
            let created = generate_identity(san_ips)?;
            save_persisted(&identity_path, &created)?;
            info!(
                host_id = %created.host_id,
                host_name = %created.host_name,
                fp = %created.cert_fingerprint_sha256,
                path = %identity_path.display(),
                "created new host identity"
            );
            created
        };

        let signing_key = decode_signing_key(&persisted.ed25519_secret_b64)?;
        let verifying_key: VerifyingKey = signing_key.verifying_key();
        let public_key_b64 = URL_SAFE_NO_PAD.encode(verifying_key.to_bytes());

        Ok(Self {
            identity_path,
            host_id: persisted.host_id.clone(),
            host_name: persisted.host_name.clone(),
            public_key_b64,
            cert_fingerprint_sha256: persisted.cert_fingerprint_sha256.clone(),
            tls_cert_pem: persisted.tls_cert_pem.clone(),
            tls_key_pem: persisted.tls_key_pem.clone(),
            inner: Mutex::new(StoreInner {
                persisted,
                active_pairing: None,
            }),
        })
    }

    pub fn identity_path(&self) -> &Path {
        &self.identity_path
    }

    pub fn host_id(&self) -> &str {
        &self.host_id
    }

    pub fn host_name(&self) -> &str {
        &self.host_name
    }

    pub fn public_key_b64(&self) -> &str {
        &self.public_key_b64
    }

    pub fn cert_fingerprint_sha256(&self) -> &str {
        &self.cert_fingerprint_sha256
    }

    /// Build a `rustls::ServerConfig` using the persisted self-signed certificate
    /// and private key with the `ring` crypto provider.
    pub fn build_rustls_server_config(&self) -> SpoolResult<Arc<ServerConfig>> {
        // The workspace configures rustls with the `ring` feature (no aws-lc-rs).
        #[allow(deprecated)]
        let provider = rustls::crypto::ring::default_provider();
        let _ = provider.clone().install_default().ok();

        let certs = rustls_pemfile::certs(&mut Cursor::new(self.tls_cert_pem.as_bytes()))
            .collect::<Result<Vec<_>, _>>()
            .map_err(|e| SpoolError::Config(format!("failed to parse TLS certificate PEM: {e}")))?;
        if certs.is_empty() {
            return Err(SpoolError::Config(
                "TLS certificate PEM contains no certificates".to_string(),
            ));
        }

        let key = rustls_pemfile::private_key(&mut Cursor::new(self.tls_key_pem.as_bytes()))
            .map_err(|e| SpoolError::Config(format!("failed to parse TLS private key PEM: {e}")))?
            .ok_or_else(|| {
                SpoolError::Config("TLS private key PEM contains no private key".to_string())
            })?;

        let config = ServerConfig::builder_with_provider(Arc::new(provider))
            .with_safe_default_protocol_versions()
            .map_err(|e| SpoolError::Config(format!("failed to configure TLS versions: {e}")))?
            .with_no_client_auth()
            .with_single_cert(certs, key)
            .map_err(|e| SpoolError::Config(format!("failed to build rustls ServerConfig: {e}")))?;

        Ok(Arc::new(config))
    }

    /// Start a new one-time pairing session valid for `PAIRING_TTL_SECS` (2 minutes).
    /// Replaces any previously active session.
    pub fn start_pairing(&self, address: &str, port: u16) -> SpoolResult<PairingSessionInfo> {
        let address = address.trim();
        if address.is_empty() {
            return Err(SpoolError::Pairing(
                "pairing address must not be empty".to_string(),
            ));
        }

        let session_id = Uuid::new_v4().to_string();
        let one_time_token = generate_random_token_b64();
        let sas_code = generate_sas_code();
        let expires_at = Utc::now().timestamp() + PAIRING_TTL_SECS;

        let qr_uri = format!(
            "spool://pair?v={}&token={}&sas={}&host={}&port={}&fp={}&name={}",
            PROTOCOL_VERSION,
            percent_encode(&one_time_token),
            sas_code,
            percent_encode(address),
            port,
            self.cert_fingerprint_sha256,
            percent_encode(&self.host_name),
        );

        let qr = QrCode::new(qr_uri.as_bytes())
            .map_err(|e| SpoolError::Pairing(format!("failed to encode pairing QR code: {e}")))?;
        let qr_svg_raw = qr
            .render::<svg::Color>()
            .min_dimensions(240, 240)
            .dark_color(svg::Color("#111111"))
            .light_color(svg::Color("#ffffff"))
            .build();
        let qr_svg = strip_xml_decl(&qr_svg_raw);

        let info = PairingSessionInfo {
            session_id,
            one_time_token,
            sas_code,
            qr_uri,
            qr_svg,
            host_name: self.host_name.clone(),
            address: address.to_string(),
            port,
            cert_fingerprint_sha256: self.cert_fingerprint_sha256.clone(),
            expires_at,
        };

        let mut inner = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        inner.active_pairing = Some(ActivePairing {
            info: info.clone(),
            failed_attempts: 0,
        });

        debug!(session_id = %info.session_id, expires_at = info.expires_at, "started pairing session");
        Ok(info)
    }

    /// Return the currently active pairing session, clearing and returning `None` if expired.
    pub fn active_pairing(&self) -> Option<PairingSessionInfo> {
        let mut inner = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let now = Utc::now().timestamp();
        let expired = inner
            .active_pairing
            .as_ref()
            .is_some_and(|s| now >= s.info.expires_at || s.failed_attempts >= MAX_PAIRING_ATTEMPTS);
        if expired {
            inner.active_pairing = None;
            return None;
        }
        inner.active_pairing.as_ref().map(|s| s.info.clone())
    }

    /// Cancel any active pairing session immediately.
    pub fn cancel_pairing(&self) {
        let mut inner = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        inner.active_pairing = None;
    }

    /// Validate and consume the active one-time pairing session, registering the device
    /// and issuing a new opaque bearer token (persisting only its SHA-256 hash).
    pub fn claim_pairing(&self, req: PairClaimRequest) -> SpoolResult<PairClaimResponse> {
        let mut inner = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());

        let now = Utc::now().timestamp();
        let session = inner
            .active_pairing
            .as_mut()
            .ok_or_else(|| SpoolError::Pairing("no active pairing session".to_string()))?;

        if now >= session.info.expires_at {
            inner.active_pairing = None;
            return Err(SpoolError::Pairing("pairing session expired".to_string()));
        }

        if session.failed_attempts >= MAX_PAIRING_ATTEMPTS {
            inner.active_pairing = None;
            return Err(SpoolError::Pairing(
                "pairing session locked out after too many failed attempts".to_string(),
            ));
        }

        // Check both token and SAS in constant time without short-circuiting.
        let token_ok = constant_time_eq(
            session.info.one_time_token.as_bytes(),
            req.one_time_token.trim().as_bytes(),
        );
        let sas_ok = constant_time_eq(
            session.info.sas_code.as_bytes(),
            req.sas_code.trim().as_bytes(),
        );

        if !(token_ok && sas_ok) {
            session.failed_attempts += 1;
            let attempts = session.failed_attempts;
            if attempts >= MAX_PAIRING_ATTEMPTS {
                inner.active_pairing = None;
                warn!(
                    attempts,
                    "pairing session locked out due to repeated failures"
                );
                return Err(SpoolError::Pairing(
                    "pairing session locked out after too many failed attempts".to_string(),
                ));
            }
            warn!(
                attempts,
                max = MAX_PAIRING_ATTEMPTS,
                "rejected invalid pairing claim"
            );
            return Err(SpoolError::Unauthorized(
                "invalid pairing token or verification code".to_string(),
            ));
        }

        // Consume immediately so the session can never be replayed.
        inner.active_pairing = None;

        let device_id = Uuid::new_v4().to_string();
        let device_name = {
            let trimmed = req.device_name.trim();
            if trimmed.is_empty() {
                "Unnamed Device".to_string()
            } else {
                trimmed.to_string()
            }
        };
        let bearer_token = generate_random_token_b64();
        let token_hash = sha256_hex(bearer_token.as_bytes());

        let stored = StoredDevice {
            info: PairedDevice {
                id: device_id.clone(),
                name: device_name.clone(),
                public_key_b64: req.device_public_key_b64,
                paired_at: now,
                last_seen_at: Some(now),
                revoked: false,
            },
            token_sha256_hex: Some(token_hash),
        };

        inner.persisted.devices.push(stored);
        save_persisted(&self.identity_path, &inner.persisted)?;

        info!(device_id = %device_id, device_name = %device_name, "paired new device");

        Ok(PairClaimResponse {
            device_id,
            host_id: self.host_id.clone(),
            host_name: self.host_name.clone(),
            bearer_token,
            cert_fingerprint_sha256: self.cert_fingerprint_sha256.clone(),
            protocol_version: PROTOCOL_VERSION,
            relay: None,
        })
    }

    /// Verify a bearer token against all non-revoked paired devices using constant-time
    /// comparison on the SHA-256 hash. Updates `last_seen_at` on success.
    pub fn verify_bearer_token(&self, token: &str) -> Option<PairedDevice> {
        let token = token.trim();
        if token.is_empty() {
            return None;
        }

        let candidate_hash = sha256_hex(token.as_bytes());
        let candidate_bytes = candidate_hash.as_bytes();

        let mut inner = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());

        let mut matched_idx: Option<usize> = None;
        for (idx, dev) in inner.persisted.devices.iter().enumerate() {
            if dev.info.revoked {
                continue;
            }
            if let Some(ref stored_hash) = dev.token_sha256_hex {
                if constant_time_eq(stored_hash.as_bytes(), candidate_bytes) {
                    matched_idx = Some(idx);
                }
            }
        }

        let idx = matched_idx?;
        let now = Utc::now().timestamp();
        inner.persisted.devices[idx].info.last_seen_at = Some(now);
        let device = inner.persisted.devices[idx].info.clone();

        if let Err(err) = save_persisted(&self.identity_path, &inner.persisted) {
            warn!(error = %err, "failed to persist updated last_seen_at timestamp");
        }

        Some(device)
    }

    /// Return all registered devices (including revoked ones).
    pub fn list_devices(&self) -> Vec<PairedDevice> {
        let inner = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        inner
            .persisted
            .devices
            .iter()
            .map(|d| d.info.clone())
            .collect()
    }

    /// Revoke a paired device immediately, clearing its token hash so authentication
    /// fails instantly on the next request.
    pub fn revoke_device(&self, device_id: &str) -> SpoolResult<()> {
        let mut inner = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());

        let device = inner
            .persisted
            .devices
            .iter_mut()
            .find(|d| d.info.id == device_id)
            .ok_or_else(|| SpoolError::NotFound(format!("paired device {device_id}")))?;

        device.info.revoked = true;
        device.token_sha256_hex = None;
        save_persisted(&self.identity_path, &inner.persisted)?;

        info!(device_id = %device_id, "revoked paired device");
        Ok(())
    }
}

fn generate_identity(san_ips: &[IpAddr]) -> SpoolResult<PersistedIdentity> {
    let host_id = Uuid::new_v4().to_string();
    let host_name = detect_host_name();

    let signing_key = SigningKey::generate(&mut OsRng);
    let ed25519_secret_b64 = URL_SAFE_NO_PAD.encode(signing_key.to_bytes());

    let subject_alt_names = build_san_list(&host_name, san_ips);
    let certified = generate_simple_self_signed(subject_alt_names)
        .map_err(|e| SpoolError::Config(format!("failed to generate TLS certificate: {e}")))?;

    let cert_der = certified.cert.der();
    let cert_fingerprint_sha256 = sha256_hex(cert_der.as_ref());
    let tls_cert_pem = certified.cert.pem();
    let tls_key_pem = certified.key_pair.serialize_pem();

    Ok(PersistedIdentity {
        version: 1,
        host_id,
        host_name,
        ed25519_secret_b64,
        tls_cert_pem,
        tls_key_pem,
        cert_fingerprint_sha256,
        devices: Vec::new(),
    })
}

fn build_san_list(host_name: &str, san_ips: &[IpAddr]) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    let mut push = |name: String| {
        if !name.is_empty() && seen.insert(name.clone()) {
            out.push(name);
        }
    };

    push("localhost".to_string());
    let trimmed = host_name.trim();
    if !trimmed.is_empty() {
        push(trimmed.to_string());
        if !trimmed.ends_with(".local") {
            push(format!("{trimmed}.local"));
        }
    }
    for ip in san_ips {
        push(ip.to_string());
    }
    out
}

fn detect_host_name() -> String {
    if let Some(name) = std::env::var_os("HOSTNAME")
        .or_else(|| std::env::var_os("COMPUTERNAME"))
        .and_then(|s| s.into_string().ok())
    {
        let trimmed = name.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }

    if let Ok(content) = std::fs::read_to_string("/etc/hostname") {
        let trimmed = content.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }

    "spool-host".to_string()
}

fn decode_signing_key(secret_b64: &str) -> SpoolResult<SigningKey> {
    let bytes = URL_SAFE_NO_PAD
        .decode(secret_b64.trim())
        .map_err(|e| SpoolError::Config(format!("invalid ed25519 secret key encoding: {e}")))?;
    let array: [u8; 32] = bytes
        .try_into()
        .map_err(|_| SpoolError::Config("ed25519 secret key must be 32 bytes".to_string()))?;
    Ok(SigningKey::from_bytes(&array))
}

fn generate_random_token_b64() -> String {
    let mut bytes = [0u8; 32];
    OsRng.fill(&mut bytes);
    URL_SAFE_NO_PAD.encode(bytes)
}

fn generate_sas_code() -> String {
    let code: u32 = OsRng.gen_range(0..1_000_000);
    format!("{code:06}")
}

fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    hex::encode(digest)
}

/// Constant-time byte slice equality check.
fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    let max_len = a.len().max(b.len());
    let mut diff: u8 = (a.len() ^ b.len()) as u8;
    for i in 0..max_len {
        let x = a.get(i).copied().unwrap_or(0);
        let y = b.get(i).copied().unwrap_or(0);
        diff |= x ^ y;
    }
    diff == 0 && a.len() == b.len()
}

/// Trim leading whitespace and strip a leading `<?xml ...?>` declaration
/// (case-insensitive) plus any whitespace immediately following it.
fn strip_xml_decl(svg: &str) -> String {
    let trimmed = svg.trim_start();
    if trimmed
        .get(..5)
        .is_some_and(|prefix| prefix.eq_ignore_ascii_case("<?xml"))
    {
        if let Some(end) = trimmed.find("?>") {
            return trimmed[end + 2..].trim_start().to_string();
        }
    }
    trimmed.to_string()
}

/// RFC 3986 unreserved-character percent encoder for QR URI query parameters.
fn percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for byte in input.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(byte as char);
            }
            _ => {
                out.push('%');
                let hi = byte >> 4;
                let lo = byte & 0x0f;
                out.push(hex_upper(hi));
                out.push(hex_upper(lo));
            }
        }
    }
    out
}

fn hex_upper(nibble: u8) -> char {
    match nibble {
        0..=9 => (b'0' + nibble) as char,
        10..=15 => (b'A' + (nibble - 10)) as char,
        _ => unreachable!(),
    }
}

fn save_persisted(path: &Path, persisted: &PersistedIdentity) -> SpoolResult<()> {
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)?;
        }
    }

    let json = serde_json::to_vec_pretty(persisted)?;
    let tmp_name = format!(
        ".{}.{}.tmp",
        path.file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("identity.json"),
        Uuid::new_v4()
    );
    let tmp_path = path.with_file_name(tmp_name);

    let mut file = open_owner_only(&tmp_path)?;
    file.write_all(&json)?;
    file.sync_all()?;
    drop(file);

    enforce_owner_only_permissions(&tmp_path)?;
    std::fs::rename(&tmp_path, path)?;
    enforce_owner_only_permissions(path)?;
    Ok(())
}

fn open_owner_only(path: &Path) -> std::io::Result<std::fs::File> {
    let mut opts = std::fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    opts.open(path)
}

fn enforce_owner_only_permissions(path: &Path) -> std::io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let perms = std::fs::Permissions::from_mode(0o600);
        std::fs::set_permissions(path, perms)?;
    }
    #[cfg(not(unix))]
    {
        let _ = path;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(label: &str) -> Self {
            let dir =
                std::env::temp_dir().join(format!("spool-auth-test-{label}-{}", Uuid::new_v4()));
            std::fs::create_dir_all(&dir).expect("create temp dir");
            Self(dir)
        }

        fn identity_path(&self) -> PathBuf {
            self.0.join("identity.json")
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    fn test_store(label: &str) -> (TempDir, AuthStore) {
        let dir = TempDir::new(label);
        let ips = [IpAddr::V4(Ipv4Addr::new(192, 168, 1, 42))];
        let store = AuthStore::load_or_create(dir.identity_path(), &ips).expect("create store");
        (dir, store)
    }

    fn valid_claim(session: &PairingSessionInfo) -> PairClaimRequest {
        PairClaimRequest {
            one_time_token: session.one_time_token.clone(),
            sas_code: session.sas_code.clone(),
            device_name: "Test Phone".to_string(),
            device_public_key_b64: "device-pubkey-b64".to_string(),
        }
    }

    #[test]
    fn happy_path_pairing_and_bearer_auth() {
        let (dir, store) = test_store("happy");
        let session = store
            .start_pairing("192.168.1.42", 7433)
            .expect("start pairing");

        assert_eq!(session.sas_code.len(), 6);
        assert!(session.sas_code.chars().all(|c| c.is_ascii_digit()));
        assert!(session.qr_uri.starts_with("spool://pair?v=1&token="));
        assert!(session
            .qr_uri
            .contains(&format!("&fp={}", store.cert_fingerprint_sha256())));
        assert!(session.qr_svg.starts_with("<svg"));
        assert!(!session.qr_svg.contains("<?xml"));
        assert!(store.active_pairing().is_some());

        let resp = store
            .claim_pairing(valid_claim(&session))
            .expect("claim pairing");
        assert_eq!(resp.host_id, store.host_id());
        assert_eq!(resp.host_name, store.host_name());
        assert_eq!(
            resp.cert_fingerprint_sha256,
            store.cert_fingerprint_sha256()
        );
        assert_eq!(resp.protocol_version, PROTOCOL_VERSION);
        assert!(!resp.bearer_token.is_empty());

        // Session is cleared immediately after successful claim.
        assert!(store.active_pairing().is_none());

        // Plaintext bearer token must never be persisted on disk; only its SHA-256 hash.
        let on_disk = std::fs::read_to_string(dir.identity_path()).expect("read identity.json");
        assert!(!on_disk.contains(&resp.bearer_token));
        assert!(on_disk.contains(&sha256_hex(resp.bearer_token.as_bytes())));

        // Bearer verification succeeds for valid token, fails for wrong token.
        let verified = store
            .verify_bearer_token(&resp.bearer_token)
            .expect("verify token");
        assert_eq!(verified.id, resp.device_id);
        assert_eq!(verified.name, "Test Phone");
        assert!(!verified.revoked);
        assert!(verified.last_seen_at.is_some());
        assert!(store.verify_bearer_token("wrong-token").is_none());
        assert!(store.verify_bearer_token("").is_none());
    }

    #[test]
    fn expired_pairing_token_is_rejected() {
        let (_dir, store) = test_store("expired");
        let session = store
            .start_pairing("192.168.1.42", 7433)
            .expect("start pairing");

        {
            let mut inner = store.inner.lock().unwrap();
            inner.active_pairing.as_mut().unwrap().info.expires_at = Utc::now().timestamp() - 1;
        }

        assert!(store.active_pairing().is_none());

        // Start another session and expire it directly before claim_pairing.
        let session2 = store
            .start_pairing("192.168.1.42", 7433)
            .expect("start pairing 2");
        {
            let mut inner = store.inner.lock().unwrap();
            inner.active_pairing.as_mut().unwrap().info.expires_at = Utc::now().timestamp() - 1;
        }
        let err = store.claim_pairing(valid_claim(&session2)).unwrap_err();
        assert!(matches!(err, SpoolError::Pairing(_)));
        assert_ne!(session.session_id, session2.session_id);
    }

    #[test]
    fn double_claim_replay_is_rejected() {
        let (_dir, store) = test_store("replay");
        let session = store
            .start_pairing("192.168.1.42", 7433)
            .expect("start pairing");
        let req = valid_claim(&session);

        assert!(store.claim_pairing(req.clone()).is_ok());
        let replay_err = store.claim_pairing(req).unwrap_err();
        assert!(matches!(replay_err, SpoolError::Pairing(_)));
    }

    #[test]
    fn wrong_sas_rejected_and_locks_out_after_five_attempts() {
        let (_dir, store) = test_store("lockout");
        let session = store
            .start_pairing("192.168.1.42", 7433)
            .expect("start pairing");

        let wrong_sas = if session.sas_code == "000000" {
            "000001".to_string()
        } else {
            "000000".to_string()
        };

        for attempt in 1..MAX_PAIRING_ATTEMPTS {
            let mut bad = valid_claim(&session);
            bad.sas_code = wrong_sas.clone();
            let err = store.claim_pairing(bad).unwrap_err();
            assert!(
                matches!(err, SpoolError::Unauthorized(_)),
                "attempt {attempt} should fail unauthorized, got {err:?}"
            );
            assert!(store.active_pairing().is_some());
        }

        // 5th failed attempt locks out and clears the session.
        let mut bad = valid_claim(&session);
        bad.sas_code = wrong_sas;
        let lockout_err = store.claim_pairing(bad).unwrap_err();
        assert!(matches!(lockout_err, SpoolError::Pairing(_)));
        assert!(store.active_pairing().is_none());

        // Even with the right credentials, the locked-out session cannot be claimed.
        let after_err = store.claim_pairing(valid_claim(&session)).unwrap_err();
        assert!(matches!(after_err, SpoolError::Pairing(_)));
    }

    #[test]
    fn revocation_immediately_fails_auth() {
        let (_dir, store) = test_store("revoke");
        let session = store
            .start_pairing("192.168.1.42", 7433)
            .expect("start pairing");
        let resp = store
            .claim_pairing(valid_claim(&session))
            .expect("claim pairing");

        assert!(store.verify_bearer_token(&resp.bearer_token).is_some());
        store.revoke_device(&resp.device_id).expect("revoke device");
        assert!(store.verify_bearer_token(&resp.bearer_token).is_none());

        let devices = store.list_devices();
        assert_eq!(devices.len(), 1);
        assert!(devices[0].revoked);

        // Revoking a nonexistent device returns NotFound.
        let err = store.revoke_device("does-not-exist").unwrap_err();
        assert!(matches!(err, SpoolError::NotFound(_)));
    }

    #[cfg(unix)]
    #[test]
    fn identity_file_has_strict_0600_permissions() {
        use std::os::unix::fs::PermissionsExt;

        let (dir, store) = test_store("perms");
        let mode = std::fs::metadata(dir.identity_path())
            .expect("metadata")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(mode, 0o600, "expected 0600 permissions, got {mode:o}");

        // Permissions remain 0600 after mutating/saving the file.
        let session = store
            .start_pairing("192.168.1.42", 7433)
            .expect("start pairing");
        store.claim_pairing(valid_claim(&session)).expect("claim");
        let mode_after = std::fs::metadata(dir.identity_path())
            .expect("metadata after")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(mode_after, 0o600);
    }

    #[test]
    fn builds_rustls_server_config_and_persists_across_reload() {
        let (dir, store) = test_store("tls-reload");
        let cfg = store
            .build_rustls_server_config()
            .expect("build rustls ServerConfig");
        assert!(Arc::strong_count(&cfg) == 1);

        let fp = store.cert_fingerprint_sha256();
        assert_eq!(fp.len(), 64);
        assert!(fp
            .chars()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));

        let session = store
            .start_pairing("192.168.1.42", 7433)
            .expect("start pairing");
        let resp = store
            .claim_pairing(valid_claim(&session))
            .expect("claim pairing");

        // Reloading preserves identity, fingerprint, and paired devices.
        let reloaded = AuthStore::load_or_create(dir.identity_path(), &[]).expect("reload");
        assert_eq!(reloaded.host_id(), store.host_id());
        assert_eq!(
            reloaded.cert_fingerprint_sha256(),
            store.cert_fingerprint_sha256()
        );
        assert_eq!(reloaded.public_key_b64(), store.public_key_b64());
        assert!(reloaded.verify_bearer_token(&resp.bearer_token).is_some());
    }

    #[test]
    fn constant_time_eq_behaves_correctly() {
        assert!(constant_time_eq(b"", b""));
        assert!(constant_time_eq(b"abc123", b"abc123"));
        assert!(!constant_time_eq(b"abc123", b"abc124"));
        assert!(!constant_time_eq(b"abc", b"abcd"));
        assert!(!constant_time_eq(b"abcd", b"abc"));
    }
}
