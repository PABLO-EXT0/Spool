use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::http::{header, Method, Request, StatusCode};
use bytes::Bytes;
use http_body_util::{BodyExt, Full};
use hyper::client::conn::http1;
use hyper_util::rt::TokioIo;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, SignatureScheme};
use sha2::{Digest, Sha256};
use spool_core::{
    AddRootRequest, ArchiveCheckRequest, ArchiveCheckResponse, ArchiveFileFingerprint,
    ArchiveUploadResponse, DaemonStatus, DirectWifiStatus, LibrarySyncResponse, LogsResponse,
    MediaRoot, PairClaimRequest, PairClaimResponse, PairingSessionInfo, RevokeDeviceRequest,
    ServerInfoResponse, SetDirectWifiRequest, SpoolPaths, UpdateVideoStateRequest,
    VideoAvailability, VideoRecord,
};
use spool_daemon::{start_daemon, DaemonConfig, LogBuffer};
use tokio::net::{TcpStream, UnixStream};
use tokio::process::Command;
use tokio_rustls::TlsConnector;
use uuid::Uuid;

struct TempDir(PathBuf);

impl TempDir {
    fn new(label: &str) -> Self {
        let dir = std::env::temp_dir().join(format!("spool-daemon-it-{label}-{}", Uuid::new_v4()));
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

/// Test TLS verifier accepting self-signed certs (simulating first-contact fingerprint pinning).
#[derive(Debug)]
struct AcceptAnyCertVerifier;

impl ServerCertVerifier for AcceptAnyCertVerifier {
    fn verify_server_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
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

fn tls_connector() -> TlsConnector {
    #[allow(deprecated)]
    let provider = rustls::crypto::ring::default_provider();
    let _ = provider.clone().install_default().ok();
    let config = ClientConfig::builder_with_provider(Arc::new(provider))
        .with_safe_default_protocol_versions()
        .expect("tls versions")
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(AcceptAnyCertVerifier))
        .with_no_client_auth();
    TlsConnector::from(Arc::new(config))
}

async fn https_request(
    addr: SocketAddr,
    method: Method,
    path_and_query: &str,
    bearer: Option<&str>,
    range: Option<&str>,
    json_body: Option<Bytes>,
) -> (StatusCode, hyper::HeaderMap, Bytes) {
    let tcp = TcpStream::connect(addr).await.expect("connect https");
    let server_name = ServerName::try_from("localhost").expect("server name");
    let tls = tls_connector()
        .connect(server_name, tcp)
        .await
        .expect("tls handshake");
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
    let body = if let Some(b) = json_body {
        builder = builder.header(header::CONTENT_TYPE, "application/json");
        Full::new(b)
    } else {
        Full::new(Bytes::new())
    };

    let req = builder.body(body).expect("build request");
    let resp = sender.send_request(req).await.expect("send https request");
    let status = resp.status();
    let headers = resp.headers().clone();
    let bytes = resp
        .into_body()
        .collect()
        .await
        .expect("read https body")
        .to_bytes();
    (status, headers, bytes)
}

async fn https_raw_request(
    addr: SocketAddr,
    method: Method,
    path_and_query: &str,
    bearer: Option<&str>,
    extra_headers: &[(&str, &str)],
    body_bytes: Bytes,
) -> (StatusCode, hyper::HeaderMap, Bytes) {
    let tcp = TcpStream::connect(addr).await.expect("connect https");
    let server_name = ServerName::try_from("localhost").expect("server name");
    let tls = tls_connector()
        .connect(server_name, tcp)
        .await
        .expect("tls handshake");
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
    for (k, v) in extra_headers {
        builder = builder.header(*k, *v);
    }

    let req = builder
        .body(Full::new(body_bytes))
        .expect("build raw request");
    let resp = sender.send_request(req).await.expect("send raw request");
    let status = resp.status();
    let headers = resp.headers().clone();
    let bytes = resp
        .into_body()
        .collect()
        .await
        .expect("read raw body")
        .to_bytes();
    (status, headers, bytes)
}

async fn ipc_request(
    ipc_path: &Path,
    method: Method,
    path_and_query: &str,
    json_body: Option<Bytes>,
) -> (StatusCode, Bytes) {
    let stream = UnixStream::connect(ipc_path).await.expect("connect ipc");
    let io = TokioIo::new(stream);
    let (mut sender, conn) = http1::handshake(io).await.expect("ipc http1 handshake");
    tokio::spawn(async move {
        let _ = conn.await;
    });

    let mut builder = Request::builder()
        .method(method)
        .uri(path_and_query)
        .header(header::HOST, "localhost");
    let body = if let Some(b) = json_body {
        builder = builder.header(header::CONTENT_TYPE, "application/json");
        Full::new(b)
    } else {
        Full::new(Bytes::new())
    };

    let req = builder.body(body).expect("build ipc request");
    let resp = sender.send_request(req).await.expect("send ipc request");
    let status = resp.status();
    let bytes = resp
        .into_body()
        .collect()
        .await
        .expect("read ipc body")
        .to_bytes();
    (status, bytes)
}

async fn create_fixture_video(path: &Path) {
    let status = Command::new("ffmpeg")
        .args([
            "-y",
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "testsrc=duration=1:size=64x64:rate=10",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=1",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p",
            "-c:a",
            "aac",
        ])
        .arg(path)
        .status()
        .await
        .expect("spawn ffmpeg");
    assert!(
        status.success(),
        "ffmpeg failed creating {}",
        path.display()
    );
}

#[tokio::test]
async fn daemon_end_to_end_lifecycle() {
    let tmp = TempDir::new("e2e");
    let data_dir = tmp.path().join("data");
    let cache_dir = tmp.path().join("cache");
    let ipc_path = tmp.path().join("run").join("spoold.sock");
    let media_dir = tmp.path().join("external_drive");
    let moved_dir = tmp.path().join("external_drive_unplugged");
    std::fs::create_dir_all(&media_dir).expect("create media dir");

    let mp4_path = media_dir.join("clip_one.mp4");
    let mkv_path = media_dir.join("clip_two.mkv");
    create_fixture_video(&mp4_path).await;
    create_fixture_video(&mkv_path).await;
    let mp4_bytes = std::fs::read(&mp4_path).expect("read mp4 fixture");

    let paths = SpoolPaths::from_dirs(data_dir, cache_dir, ipc_path.clone());
    let config = DaemonConfig {
        paths,
        https_port: 0,
        bind_ips: vec![IpAddr::V4(Ipv4Addr::LOCALHOST)],
        enable_mdns: false,
    };

    let logs = LogBuffer::new();
    logs.push("INFO", "integration_test", "daemon test initialized");
    let handle = start_daemon(config, logs).await.expect("start daemon");
    let https_addr = handle.bound_addrs[0];

    // Verify Unix socket permissions are strictly 0600.
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mode = std::fs::metadata(&ipc_path)
            .expect("ipc socket metadata")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(mode, 0o600, "IPC socket must have 0600 permissions");
    }

    // 1. GET /v1/info (unauthenticated)
    let (status, _, body) =
        https_request(https_addr, Method::GET, "/v1/info", None, None, None).await;
    assert_eq!(status, StatusCode::OK);
    let info: ServerInfoResponse = serde_json::from_slice(&body).expect("parse ServerInfoResponse");
    assert_eq!(info.protocol_version, 1);
    assert_eq!(
        info.cert_fingerprint_sha256,
        handle.state.auth.cert_fingerprint_sha256()
    );

    // 2. GET /v1/sync without bearer token -> 401
    let (status, _, _) = https_request(https_addr, Method::GET, "/v1/sync", None, None, None).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    // 3. POST /ipc/roots + wait for async scan & thumbnail generation
    let add_req = AddRootRequest {
        path: media_dir.to_string_lossy().into_owned(),
        label: Some("Test Drive".to_string()),
    };
    let (status, body) = ipc_request(
        &ipc_path,
        Method::POST,
        "/ipc/roots",
        Some(Bytes::from(serde_json::to_vec(&add_req).unwrap())),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let root: MediaRoot = serde_json::from_slice(&body).expect("parse MediaRoot");
    assert!(root.online);

    let deadline = Instant::now() + Duration::from_secs(20);
    loop {
        let (st, body) = ipc_request(&ipc_path, Method::GET, "/ipc/status", None).await;
        assert_eq!(st, StatusCode::OK);
        let daemon_status: DaemonStatus =
            serde_json::from_slice(&body).expect("parse DaemonStatus");
        if daemon_status.total_videos >= 2 && daemon_status.thumbs_count >= 2 {
            break;
        }
        assert!(
            Instant::now() < deadline,
            "timed out waiting for scan + thumbs: videos={}, thumbs={}",
            daemon_status.total_videos,
            daemon_status.thumbs_count
        );
        tokio::time::sleep(Duration::from_millis(150)).await;
    }

    // 4. POST /ipc/pair/start
    let (status, body) = ipc_request(&ipc_path, Method::POST, "/ipc/pair/start", None).await;
    assert_eq!(status, StatusCode::OK);
    let session: PairingSessionInfo =
        serde_json::from_slice(&body).expect("parse PairingSessionInfo");
    assert!(session.qr_uri.starts_with("spool://pair?"));

    // 5. POST /v1/pair/claim
    let claim_req = PairClaimRequest {
        one_time_token: session.one_time_token,
        sas_code: session.sas_code,
        device_name: "Integration Test Phone".to_string(),
        device_public_key_b64: "test-pubkey".to_string(),
    };
    let (status, _, body) = https_request(
        https_addr,
        Method::POST,
        "/v1/pair/claim",
        None,
        None,
        Some(Bytes::from(serde_json::to_vec(&claim_req).unwrap())),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let claim_resp: PairClaimResponse =
        serde_json::from_slice(&body).expect("parse PairClaimResponse");
    let token = claim_resp.bearer_token.as_str();

    // 6. Authenticated GET /v1/sync
    let (status, _, body) =
        https_request(https_addr, Method::GET, "/v1/sync", Some(token), None, None).await;
    assert_eq!(status, StatusCode::OK);
    let sync: LibrarySyncResponse =
        serde_json::from_slice(&body).expect("parse LibrarySyncResponse");
    assert_eq!(sync.total_matching, 2);
    let mp4_video = sync
        .videos
        .iter()
        .find(|v| v.file_name == "clip_one.mp4")
        .expect("mp4 video record");
    let mkv_video = sync
        .videos
        .iter()
        .find(|v| v.file_name == "clip_two.mkv")
        .expect("mkv video record");

    // 7. GET /v1/videos/{id}/thumb
    let (status, headers, thumb_body) = https_request(
        https_addr,
        Method::GET,
        &format!("/v1/videos/{}/thumb", mp4_video.id),
        Some(token),
        None,
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let ct = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    assert!(
        ct.starts_with("image/"),
        "expected image/* content type, got {ct}"
    );
    assert!(!thumb_body.is_empty(), "thumbnail body must not be empty");

    // 8. GET /v1/videos/{id}/stream Range 206 exact bytes
    let (status, headers, slice_body) = https_request(
        https_addr,
        Method::GET,
        &format!("/v1/videos/{}/stream", mp4_video.id),
        Some(token),
        Some("bytes=16-63"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(
        headers.get(header::CONTENT_RANGE).unwrap(),
        &format!("bytes 16-63/{}", mp4_bytes.len())
    );
    assert_eq!(&slice_body[..], &mp4_bytes[16..64]);

    // 9. GET /v1/videos/{id}/remux starts with MP4 ftyp box
    let (status, headers, remux_body) = https_request(
        https_addr,
        Method::GET,
        &format!("/v1/videos/{}/remux?start_ms=0", mkv_video.id),
        Some(token),
        None,
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(headers.get(header::CONTENT_TYPE).unwrap(), "video/mp4");
    assert!(
        remux_body.len() > 8,
        "remux body too short: {} bytes",
        remux_body.len()
    );
    assert_eq!(
        &remux_body[4..8],
        b"ftyp",
        "expected fragmented MP4 ftyp box"
    );

    // 10. PATCH /v1/videos/{id}/state favorite/resume
    let patch_req = UpdateVideoStateRequest {
        favorite: Some(true),
        resume_ms: Some(4200),
        last_played_at: Some(1_700_000_000),
    };
    let (status, _, body) = https_request(
        https_addr,
        Method::PATCH,
        &format!("/v1/videos/{}/state", mp4_video.id),
        Some(token),
        None,
        Some(Bytes::from(serde_json::to_vec(&patch_req).unwrap())),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let updated: VideoRecord = serde_json::from_slice(&body).expect("parse VideoRecord");
    assert!(updated.favorite);
    assert_eq!(updated.resume_ms, 4200);
    assert_eq!(updated.last_played_at, Some(1_700_000_000));

    // Also verify Direct Wi-Fi consent enforcement & logs IPC endpoint
    let no_consent = SetDirectWifiRequest {
        enabled: true,
        user_consented_wifi_disruption: false,
    };
    let (status, _) = ipc_request(
        &ipc_path,
        Method::POST,
        "/ipc/direct-wifi",
        Some(Bytes::from(serde_json::to_vec(&no_consent).unwrap())),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    let with_consent = SetDirectWifiRequest {
        enabled: true,
        user_consented_wifi_disruption: true,
    };
    let (status, body) = ipc_request(
        &ipc_path,
        Method::POST,
        "/ipc/direct-wifi",
        Some(Bytes::from(serde_json::to_vec(&with_consent).unwrap())),
    )
    .await;
    // In headless/test environments without AP hardware or privileges, enable_direct_wifi
    // returns either Ok(DirectWifiStatus) or a handled error response; verify it does not
    // return the old Phase 4 stub message.
    if status == StatusCode::OK {
        let wifi: DirectWifiStatus = serde_json::from_slice(&body).expect("parse DirectWifiStatus");
        assert!(!wifi.reason.is_empty());
        assert!(!wifi.reason.contains("Phase 4"));
    } else {
        assert!(!body.is_empty());
    }

    let (status, body) = ipc_request(&ipc_path, Method::GET, "/ipc/logs", None).await;
    assert_eq!(status, StatusCode::OK);
    let logs_resp: LogsResponse = serde_json::from_slice(&body).expect("parse LogsResponse");
    assert!(!logs_resp.entries.is_empty());

    // 11. Simulate external drive unplug (move folder) -> root offline, record + state preserved
    std::fs::rename(&media_dir, &moved_dir).expect("move media dir offline");
    let roots = handle
        .state
        .db
        .check_roots_online()
        .expect("check roots offline");
    assert!(!roots[0].online, "root should be marked offline");
    let offline_video = handle
        .state
        .db
        .get_video(&mp4_video.id)
        .expect("get offline video")
        .expect("video record must not be deleted on disconnect");
    assert_eq!(offline_video.availability, VideoAvailability::RootOffline);
    assert!(offline_video.favorite, "favorite must survive disconnect");
    assert_eq!(
        offline_video.resume_ms, 4200,
        "resume_ms must survive disconnect"
    );

    // 12. Restore folder -> root online again, video available again with state preserved
    std::fs::rename(&moved_dir, &media_dir).expect("restore media dir online");
    let roots = handle
        .state
        .db
        .check_roots_online()
        .expect("check roots online");
    assert!(roots[0].online, "root should be marked online again");
    let restored_video = handle
        .state
        .db
        .get_video(&mp4_video.id)
        .expect("get restored video")
        .expect("video record present");
    assert_eq!(restored_video.availability, VideoAvailability::Available);
    assert!(restored_video.favorite);
    assert_eq!(restored_video.resume_ms, 4200);

    // 13. POST /ipc/devices/revoke -> immediately 401
    let revoke_req = RevokeDeviceRequest {
        device_id: claim_resp.device_id,
    };
    let (status, _) = ipc_request(
        &ipc_path,
        Method::POST,
        "/ipc/devices/revoke",
        Some(Bytes::from(serde_json::to_vec(&revoke_req).unwrap())),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    let (status, _, _) =
        https_request(https_addr, Method::GET, "/v1/sync", Some(token), None, None).await;
    assert_eq!(
        status,
        StatusCode::UNAUTHORIZED,
        "revoked device token must immediately fail with 401"
    );

    // 14. Graceful shutdown removes IPC socket
    handle.shutdown().await;
    assert!(
        !ipc_path.exists(),
        "IPC socket should be removed on shutdown"
    );
}

#[tokio::test]
async fn archive_endpoints_verify_sha256_and_safety() {
    let tmp = TempDir::new("archive");
    let data_dir = tmp.path().join("data");
    let cache_dir = tmp.path().join("cache");
    let ipc_path = tmp.path().join("run").join("spoold.sock");
    let media_dir = tmp.path().join("archive_root");
    std::fs::create_dir_all(&media_dir).expect("create media dir");

    let fixture_path = tmp.path().join("phone_clip.mp4");
    create_fixture_video(&fixture_path).await;
    let clip_bytes = std::fs::read(&fixture_path).expect("read fixture video");
    let clip_sha256 = hex::encode(Sha256::digest(&clip_bytes));
    let clip_len_str = clip_bytes.len().to_string();

    let paths = SpoolPaths::from_dirs(data_dir, cache_dir, ipc_path.clone());
    let config = DaemonConfig {
        paths,
        https_port: 0,
        bind_ips: vec![IpAddr::V4(Ipv4Addr::LOCALHOST)],
        enable_mdns: false,
    };
    let handle = start_daemon(config, LogBuffer::new())
        .await
        .expect("start daemon");
    let https_addr = handle.bound_addrs[0];

    // Register root & pair device
    let add_req = AddRootRequest {
        path: media_dir.to_string_lossy().into_owned(),
        label: Some("Archive Root".to_string()),
    };
    let (status, body) = ipc_request(
        &ipc_path,
        Method::POST,
        "/ipc/roots",
        Some(Bytes::from(serde_json::to_vec(&add_req).unwrap())),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let root: MediaRoot = serde_json::from_slice(&body).expect("parse MediaRoot");

    let (status, body) = ipc_request(&ipc_path, Method::POST, "/ipc/pair/start", None).await;
    assert_eq!(status, StatusCode::OK);
    let session: PairingSessionInfo =
        serde_json::from_slice(&body).expect("parse PairingSessionInfo");
    let claim_req = PairClaimRequest {
        one_time_token: session.one_time_token,
        sas_code: session.sas_code,
        device_name: "Archive Phone".to_string(),
        device_public_key_b64: "archive-pubkey".to_string(),
    };
    let (status, _, body) = https_request(
        https_addr,
        Method::POST,
        "/v1/pair/claim",
        None,
        None,
        Some(Bytes::from(serde_json::to_vec(&claim_req).unwrap())),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let claim_resp: PairClaimResponse =
        serde_json::from_slice(&body).expect("parse PairClaimResponse");
    let token = claim_resp.bearer_token.as_str();

    // 1. Check before upload -> already_archived == false
    let check_req = ArchiveCheckRequest {
        root_id: root.id.clone(),
        files: vec![ArchiveFileFingerprint {
            file_name: "trip.mp4".to_string(),
            file_size: clip_bytes.len() as u64,
            sha256_hex: clip_sha256.to_ascii_uppercase(),
        }],
    };
    let (status, _, body) = https_request(
        https_addr,
        Method::POST,
        "/v1/archive/check",
        Some(token),
        None,
        Some(Bytes::from(serde_json::to_vec(&check_req).unwrap())),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let check_before: ArchiveCheckResponse =
        serde_json::from_slice(&body).expect("parse ArchiveCheckResponse");
    assert_eq!(check_before.results.len(), 1);
    assert!(!check_before.results[0].already_archived);

    // 2. Verified upload succeeds
    let (status, _, body) = https_raw_request(
        https_addr,
        Method::POST,
        "/v1/archive/upload",
        Some(token),
        &[
            ("X-Spool-Root-Id", &root.id),
            ("X-Spool-Rel-Path", "DCIM/trip.mp4"),
            ("X-Spool-Expected-Bytes", &clip_len_str),
            ("X-Spool-Expected-Sha256", &clip_sha256.to_ascii_uppercase()),
        ],
        Bytes::from(clip_bytes.clone()),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let upload_1: ArchiveUploadResponse =
        serde_json::from_slice(&body).expect("parse ArchiveUploadResponse");
    assert!(upload_1.verified);
    assert_eq!(upload_1.bytes_written, clip_bytes.len() as u64);
    assert_eq!(upload_1.sha256_hex, clip_sha256);
    assert_eq!(upload_1.dest_rel_path, "DCIM/trip.mp4");
    assert_eq!(
        std::fs::read(media_dir.join("DCIM/trip.mp4")).expect("read archived file"),
        clip_bytes
    );

    // /v1/archive/check now reports already_archived = true (case-insensitive)
    let (status, _, body) = https_request(
        https_addr,
        Method::POST,
        "/v1/archive/check",
        Some(token),
        None,
        Some(Bytes::from(serde_json::to_vec(&check_req).unwrap())),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let check_after: ArchiveCheckResponse =
        serde_json::from_slice(&body).expect("parse ArchiveCheckResponse");
    assert!(check_after.results[0].already_archived);
    assert_eq!(
        check_after.results[0].existing_video_id.as_deref(),
        Some(upload_1.video_id.as_str())
    );

    // 3. Uploading a second file to the same rel_path does NOT clobber the first
    let mut second_bytes = clip_bytes.clone();
    second_bytes.extend_from_slice(b"second-copy");
    let second_sha256 = hex::encode(Sha256::digest(&second_bytes));
    let second_len_str = second_bytes.len().to_string();
    let (status, _, body) = https_raw_request(
        https_addr,
        Method::POST,
        "/v1/archive/upload",
        Some(token),
        &[
            ("X-Spool-Root-Id", &root.id),
            ("X-Spool-Rel-Path", "DCIM/trip.mp4"),
            ("X-Spool-Expected-Bytes", &second_len_str),
            ("X-Spool-Expected-Sha256", &second_sha256),
        ],
        Bytes::from(second_bytes.clone()),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let upload_2: ArchiveUploadResponse =
        serde_json::from_slice(&body).expect("parse second ArchiveUploadResponse");
    assert_eq!(upload_2.dest_rel_path, "DCIM/trip_1.mp4");
    assert_eq!(
        std::fs::read(media_dir.join("DCIM/trip.mp4")).expect("original preserved"),
        clip_bytes
    );
    assert_eq!(
        std::fs::read(media_dir.join("DCIM/trip_1.mp4")).expect("second saved"),
        second_bytes
    );

    // 4. Mismatched SHA-256 fails (409) and leaves NO leftover .part or target file
    let bad_sha256 = "0".repeat(64);
    let (status, _, _) = https_raw_request(
        https_addr,
        Method::POST,
        "/v1/archive/upload",
        Some(token),
        &[
            ("X-Spool-Root-Id", &root.id),
            ("X-Spool-Rel-Path", "DCIM/corrupt.mp4"),
            ("X-Spool-Expected-Bytes", &clip_len_str),
            ("X-Spool-Expected-Sha256", &bad_sha256),
        ],
        Bytes::from(clip_bytes.clone()),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT);
    assert!(!media_dir.join("DCIM/corrupt.mp4").exists());
    let staging_dir = media_dir.join(".spool-staging");
    if staging_dir.exists() {
        let leftovers: Vec<_> = std::fs::read_dir(&staging_dir)
            .expect("read staging dir")
            .filter_map(|e| e.ok())
            .collect();
        assert!(
            leftovers.is_empty(),
            "staging dir must have no leftover .part files, found {leftovers:?}"
        );
    }

    // 5. Path traversal (../../evil.mp4) rejected (400/403)
    let (status, _, _) = https_raw_request(
        https_addr,
        Method::POST,
        "/v1/archive/upload",
        Some(token),
        &[
            ("X-Spool-Root-Id", &root.id),
            ("X-Spool-Rel-Path", "../../evil.mp4"),
            ("X-Spool-Expected-Bytes", &clip_len_str),
            ("X-Spool-Expected-Sha256", &clip_sha256),
        ],
        Bytes::from(clip_bytes),
    )
    .await;
    assert!(
        status == StatusCode::BAD_REQUEST || status == StatusCode::FORBIDDEN,
        "expected 400 or 403 for path traversal, got {status}"
    );

    handle.shutdown().await;
}
