use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::http::{header, Method, Request, StatusCode};
use bytes::Bytes;
use chrono::Utc;
use http_body_util::{BodyExt, Full};
use hyper::client::conn::http1;
use hyper_util::rt::TokioIo;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, SignatureScheme};
use sha2::{Digest, Sha256};
use spool_core::{
    DaemonStatus, LibrarySyncResponse, PairClaimRequest, PairClaimResponse, RelayEndpoint,
    SpoolPaths, VideoAvailability, VideoRecord,
};
use spool_daemon::relay_client::RelayConfig;
use spool_daemon::{start_daemon, DaemonConfig, LogBuffer};
use spool_relay::{wire, Limits, Relay};
use tokio::io::AsyncWriteExt;
use tokio::net::{TcpStream, UnixStream};
use tokio_rustls::TlsConnector;
use uuid::Uuid;

struct TempDir(PathBuf);

impl TempDir {
    fn new(label: &str) -> Self {
        let dir = std::env::temp_dir().join(format!("spool-relay-e2e-{label}-{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).expect("create temp dir");
        Self(dir)
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// TLS verifier that strictly pins the server certificate SHA-256 fingerprint.
#[derive(Debug)]
struct PinnedCertVerifier {
    expected_sha256_hex: String,
}

impl ServerCertVerifier for PinnedCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        let actual = hex::encode(Sha256::digest(end_entity.as_ref()));
        if actual == self.expected_sha256_hex {
            Ok(ServerCertVerified::assertion())
        } else {
            Err(rustls::Error::General(format!(
                "cert pin mismatch: expected {}, got {actual}",
                self.expected_sha256_hex
            )))
        }
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn verify_tls13_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![
            SignatureScheme::ECDSA_NISTP256_SHA256,
            SignatureScheme::ECDSA_NISTP384_SHA384,
            SignatureScheme::ED25519,
            SignatureScheme::RSA_PSS_SHA256,
            SignatureScheme::RSA_PSS_SHA384,
            SignatureScheme::RSA_PKCS1_SHA256,
        ]
    }
}

fn pinned_tls_connector(expected_sha256_hex: &str) -> TlsConnector {
    #[allow(deprecated)]
    let provider = rustls::crypto::ring::default_provider();
    let _ = provider.clone().install_default().ok();
    let config = ClientConfig::builder_with_provider(Arc::new(provider))
        .with_safe_default_protocol_versions()
        .expect("tls versions")
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(PinnedCertVerifier {
            expected_sha256_hex: expected_sha256_hex.to_ascii_lowercase(),
        }))
        .with_no_client_auth();
    TlsConnector::from(Arc::new(config))
}

async fn phone_open_relay(
    relay_addr: SocketAddr,
    phone_key: &wire::Key,
) -> Result<TcpStream, String> {
    let mut stream = TcpStream::connect(relay_addr).await.expect("connect relay");
    let _ = stream.set_nodelay(true);
    let greeting = wire::read_line(&mut stream).await.expect("read greeting");
    let nonce = greeting
        .strip_prefix("SPR1 ")
        .expect("SPR1 greeting prefix")
        .trim()
        .to_string();
    let proof = wire::hex(&wire::mac(phone_key, &["phone", &nonce]));
    stream
        .write_all(format!("phone {proof}\n").as_bytes())
        .await
        .expect("send phone auth");
    let reply = wire::read_line(&mut stream)
        .await
        .expect("read relay reply");
    if reply.trim() == "ok" {
        Ok(stream)
    } else {
        Err(reply.trim().to_string())
    }
}

async fn relay_https_request(
    relay_addr: SocketAddr,
    phone_key: &wire::Key,
    pinned_fp: &str,
    method: Method,
    path_and_query: &str,
    bearer: Option<&str>,
    range: Option<&str>,
) -> (StatusCode, hyper::HeaderMap, Bytes) {
    let relay_stream = phone_open_relay(relay_addr, phone_key)
        .await
        .expect("relay tunnel should open");
    let server_name = ServerName::try_from("localhost").expect("server name");
    let tls = pinned_tls_connector(pinned_fp)
        .connect(server_name, relay_stream)
        .await
        .expect("pinned TLS handshake over relay");
    let io = TokioIo::new(tls);
    let (mut sender, conn) = http1::handshake(io).await.expect("http1 handshake");
    tokio::spawn(async move {
        let _ = conn.await;
    });

    let mut builder = Request::builder()
        .method(method)
        .uri(path_and_query)
        .header(header::HOST, "localhost");
    if let Some(tok) = bearer {
        builder = builder.header(header::AUTHORIZATION, format!("Bearer {tok}"));
    }
    if let Some(r) = range {
        builder = builder.header(header::RANGE, r);
    }
    let req = builder
        .body(Full::new(Bytes::new()))
        .expect("build request");
    let resp = sender.send_request(req).await.expect("send request");
    let status = resp.status();
    let headers = resp.headers().clone();
    let body = resp
        .into_body()
        .collect()
        .await
        .expect("read body")
        .to_bytes();
    (status, headers, body)
}

async fn ipc_request(
    ipc_path: &Path,
    method: Method,
    uri: &str,
    json_body: Option<Bytes>,
) -> (StatusCode, Bytes) {
    let stream = UnixStream::connect(ipc_path).await.expect("connect ipc");
    let io = TokioIo::new(stream);
    let (mut sender, conn) = http1::handshake(io).await.expect("ipc handshake");
    tokio::spawn(async move {
        let _ = conn.await;
    });

    let mut builder = Request::builder()
        .method(method)
        .uri(uri)
        .header(header::HOST, "localhost");
    let body = match json_body {
        Some(b) => {
            builder = builder.header(header::CONTENT_TYPE, "application/json");
            b
        }
        None => Bytes::new(),
    };
    let req = builder.body(Full::new(body)).expect("build ipc req");
    let resp = sender.send_request(req).await.expect("send ipc req");
    let status = resp.status();
    let bytes = resp
        .into_body()
        .collect()
        .await
        .expect("read ipc body")
        .to_bytes();
    (status, bytes)
}

#[tokio::test]
async fn relay_e2e_streaming_auth_revocation_and_away() {
    let host_key: wire::Key = [0x5au8; 32];
    let host_key_hex = wire::hex(&host_key);
    let phone_key = wire::phone_key(&host_key);
    let phone_key_hex = wire::hex(&phone_key);

    // Start real spool-relay on 127.0.0.1:0.
    let relay = Relay::bind_with_limits(
        SocketAddr::from((Ipv4Addr::LOCALHOST, 0)),
        host_key,
        Limits::default(),
    )
    .await
    .expect("bind relay");
    let relay_addr = relay.local_addr().expect("relay addr");
    let relay_task = tokio::spawn(async move {
        let _ = relay.serve().await;
    });

    // (d) With no active PC connected, phone receives "away".
    let away_res = phone_open_relay(relay_addr, &phone_key).await;
    assert_eq!(away_res.unwrap_err(), "away");

    // Start real spoold with synthetic file in temp dir.
    let tmp = TempDir::new("stream");
    let media_dir = tmp.path().join("media");
    std::fs::create_dir_all(&media_dir).expect("create media dir");
    let payload = b"0123456789abcdefghijklmnopqrstuvwxyz";
    std::fs::write(media_dir.join("sample.mp4"), payload).expect("write sample file");

    let paths = SpoolPaths::from_dirs(
        tmp.path().join("data"),
        tmp.path().join("cache"),
        tmp.path().join("spoold.sock"),
    );
    let mut cfg = DaemonConfig::from_paths(paths.clone());
    cfg.https_port = 0;
    cfg.bind_ips = vec![IpAddr::V4(Ipv4Addr::LOCALHOST)];
    cfg.enable_mdns = false;

    let handle = start_daemon(cfg, LogBuffer::new())
        .await
        .expect("start daemon");
    let state = handle.state.clone();
    let pinned_fp = state.auth.cert_fingerprint_sha256().to_string();

    // Register root & synthetic video record.
    let root = state
        .db
        .add_root(&media_dir, Some("RelayTest"))
        .expect("add root");
    let now = Utc::now().timestamp();
    let video_id = "relay-vid-1".to_string();
    state
        .db
        .upsert_video(&VideoRecord {
            id: video_id.clone(),
            root_id: root.id,
            rel_path: "sample.mp4".to_string(),
            folder: String::new(),
            title: "sample.mp4".to_string(),
            file_name: "sample.mp4".to_string(),
            file_size: payload.len() as u64,
            mtime_secs: now,
            duration_ms: Some(1000),
            width: Some(1280),
            height: Some(720),
            container: "mp4".to_string(),
            video_codec: Some("h264".to_string()),
            audio_codec: Some("aac".to_string()),
            needs_remux: false,
            thumb_ready: false,
            favorite: false,
            resume_ms: 0,
            last_played_at: None,
            availability: VideoAvailability::Available,
            added_at: now,
            updated_at: now,
        })
        .expect("upsert video");

    // Configure relay via local IPC API.
    let relay_cfg_body = serde_json::to_vec(&RelayConfig {
        host: "127.0.0.1".to_string(),
        port: relay_addr.port(),
        key: host_key_hex.clone(),
    })
    .unwrap();
    let (ipc_status, _) = ipc_request(
        &handle.ipc_path,
        Method::POST,
        "/ipc/relay/config",
        Some(Bytes::from(relay_cfg_body)),
    )
    .await;
    assert_eq!(ipc_status, StatusCode::OK);

    // Wait for spoold to connect to spool-relay.
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let (_, body) = ipc_request(&handle.ipc_path, Method::GET, "/ipc/status", None).await;
        let status: DaemonStatus = serde_json::from_slice(&body).expect("parse status");
        if status.relay.connected {
            assert!(status.relay.configured);
            assert_eq!(status.relay.port, Some(relay_addr.port()));
            break;
        }
        assert!(
            Instant::now() < deadline,
            "daemon did not connect to relay in time"
        );
        tokio::time::sleep(Duration::from_millis(50)).await;
    }

    // Pair a device and confirm claim_pairing returns the derived phone_key (not host_key).
    let pairing = state
        .auth
        .start_pairing("127.0.0.1", handle.https_port)
        .expect("start pairing");
    let claim_body = serde_json::to_vec(&PairClaimRequest {
        one_time_token: pairing.one_time_token,
        sas_code: pairing.sas_code,
        device_name: "Relay Phone".to_string(),
        device_public_key_b64: "dGVzdC1wdWJrZXk=".to_string(),
    })
    .unwrap();
    let (claim_status, _, claim_bytes) = {
        let relay_stream = phone_open_relay(relay_addr, &phone_key)
            .await
            .expect("open relay for claim");
        let tls = pinned_tls_connector(&pinned_fp)
            .connect(ServerName::try_from("localhost").unwrap(), relay_stream)
            .await
            .expect("tls for claim");
        let (mut sender, conn) = http1::handshake(TokioIo::new(tls)).await.unwrap();
        tokio::spawn(async move {
            let _ = conn.await;
        });
        let req = Request::builder()
            .method(Method::POST)
            .uri("/v1/pair/claim")
            .header(header::HOST, "localhost")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Full::new(Bytes::from(claim_body)))
            .unwrap();
        let resp = sender.send_request(req).await.unwrap();
        let s = resp.status();
        let h = resp.headers().clone();
        let b = resp.into_body().collect().await.unwrap().to_bytes();
        (s, h, b)
    };
    assert_eq!(claim_status, StatusCode::OK);
    let claim: PairClaimResponse = serde_json::from_slice(&claim_bytes).unwrap();
    let expected_endpoint = RelayEndpoint {
        host: "127.0.0.1".to_string(),
        port: relay_addr.port(),
        phone_key: phone_key_hex.clone(),
    };
    assert_eq!(claim.relay, Some(expected_endpoint.clone()));
    assert_ne!(claim.relay.as_ref().unwrap().phone_key, host_key_hex);

    // (a) GET /v1/sync over relay with valid Bearer & pinned TLS.
    let (sync_status, _, sync_body) = relay_https_request(
        relay_addr,
        &phone_key,
        &pinned_fp,
        Method::GET,
        "/v1/sync",
        Some(&claim.bearer_token),
        None,
    )
    .await;
    assert_eq!(sync_status, StatusCode::OK);
    let sync: LibrarySyncResponse = serde_json::from_slice(&sync_body).unwrap();
    assert_eq!(sync.relay, Some(expected_endpoint));
    assert_eq!(sync.videos.len(), 1);

    // (a) GET /v1/videos/{id}/stream with Range: bytes=0-9 -> 206 Partial Content with exact 10 bytes.
    let (stream_status, stream_headers, stream_body) = relay_https_request(
        relay_addr,
        &phone_key,
        &pinned_fp,
        Method::GET,
        &format!("/v1/videos/{video_id}/stream"),
        Some(&claim.bearer_token),
        Some("bytes=0-9"),
    )
    .await;
    assert_eq!(stream_status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(&stream_body[..], &payload[0..10]);
    let content_range = stream_headers
        .get(header::CONTENT_RANGE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    assert!(content_range.starts_with("bytes 0-9/"));

    // Verify relayed_bytes counter incremented.
    let (_, status_body) = ipc_request(&handle.ipc_path, Method::GET, "/ipc/status", None).await;
    let status: DaemonStatus = serde_json::from_slice(&status_body).unwrap();
    assert!(status.relay.relayed_bytes > 0);

    // (b) Unauthorized requests (no token and bad token) -> 401.
    let (no_auth_status, _, _) = relay_https_request(
        relay_addr,
        &phone_key,
        &pinned_fp,
        Method::GET,
        "/v1/sync",
        None,
        None,
    )
    .await;
    assert_eq!(no_auth_status, StatusCode::UNAUTHORIZED);

    let (bad_auth_status, _, _) = relay_https_request(
        relay_addr,
        &phone_key,
        &pinned_fp,
        Method::GET,
        "/v1/sync",
        Some("invalid-bearer-token"),
        None,
    )
    .await;
    assert_eq!(bad_auth_status, StatusCode::UNAUTHORIZED);

    // (c) Revoked device token through relay -> 401.
    state
        .auth
        .revoke_device(&claim.device_id)
        .expect("revoke device");
    let (revoked_status, _, _) = relay_https_request(
        relay_addr,
        &phone_key,
        &pinned_fp,
        Method::GET,
        "/v1/sync",
        Some(&claim.bearer_token),
        None,
    )
    .await;
    assert_eq!(revoked_status, StatusCode::UNAUTHORIZED);

    // Clean up relay config via IPC and verify disconnected.
    let (rm_status, _) =
        ipc_request(&handle.ipc_path, Method::POST, "/ipc/relay/remove", None).await;
    assert_eq!(rm_status, StatusCode::OK);

    handle.shutdown().await;
    relay_task.abort();
}
