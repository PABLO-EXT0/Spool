use std::net::SocketAddr;
use std::path::Path;

use axum::extract::{Path as AxumPath, Query, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, patch, post};
use axum::{Json, Router};
use chrono::Utc;
use hyper_util::rt::{TokioExecutor, TokioIo};
use hyper_util::server::conn::auto::Builder as AutoBuilder;
use hyper_util::service::TowerToHyperService;
use serde::{Deserialize, Serialize};
use spool_core::{
    ApiErrorBody, LibraryQuery, LibrarySyncResponse, PairClaimRequest, PairedDevice,
    ServerInfoResponse, SpoolError, UpdateVideoStateRequest, PROTOCOL_VERSION,
};
use spool_index::existing_thumb_path;
use spool_media::{
    guess_content_type, resolve_video_path, stream_file_response, stream_remux_response,
};
use tokio::net::TcpListener;
use tokio::sync::watch;
use tokio_rustls::TlsAcceptor;
use tracing::{debug, warn};
use uuid::Uuid;

use crate::archive_api;
use crate::state::DaemonState;

#[derive(Debug, Deserialize)]
struct FoldersQuery {
    root_id: Option<String>,
}

#[derive(Debug, Deserialize)]
struct StreamQuery {
    ticket: Option<String>,
}

#[derive(Debug, Deserialize)]
struct RemuxQuery {
    start_ms: Option<u64>,
    ticket: Option<String>,
}

#[derive(Debug, Serialize, Deserialize)]
struct StreamTicketResponse {
    ticket: String,
    expires_at: i64,
}

/// Build the Axum router for the HTTPS v1 Client API.
pub fn router(state: DaemonState) -> Router {
    Router::new()
        .route("/v1/info", get(get_info))
        .route("/v1/pair/claim", post(claim_pairing))
        .route("/v1/sync", get(get_sync))
        .route("/v1/folders", get(get_folders))
        .route("/v1/videos/{id}", get(get_video))
        .route("/v1/videos/{id}/thumb", get(get_video_thumb))
        .route("/v1/videos/{id}/ticket", post(create_stream_ticket))
        .route("/v1/videos/{id}/stream", get(stream_video))
        .route("/v1/videos/{id}/remux", get(remux_video))
        .route(
            "/v1/videos/{id}/state",
            patch(update_video_state).post(update_video_state),
        )
        .route("/v1/archive/check", post(archive_api::check_archive))
        .route("/v1/archive/upload", post(archive_api::upload_archive))
        .with_state(state)
}

/// Perform the TLS handshake on `stream` and serve the Axum `router` over HTTP/1 or HTTP/2.
pub async fn serve_tls_stream<S>(
    stream: S,
    peer_addr: SocketAddr,
    acceptor: TlsAcceptor,
    app: Router,
) where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send + 'static,
{
    let tls_stream = match acceptor.accept(stream).await {
        Ok(s) => s,
        Err(err) => {
            debug!(peer = %peer_addr, error = %err, "TLS handshake failed");
            return;
        }
    };

    let builder = AutoBuilder::new(TokioExecutor::new());
    let io = TokioIo::new(tls_stream);
    let service = TowerToHyperService::new(app);
    if let Err(err) = builder.serve_connection_with_upgrades(io, service).await {
        debug!(peer = %peer_addr, error = %err, "HTTPS connection closed with error");
    }
}

/// Accept TLS connections on `listener` and serve the Axum `router` until `shutdown_rx` changes.
pub async fn serve_tls_listener(
    listener: TcpListener,
    acceptor: TlsAcceptor,
    app: Router,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    loop {
        tokio::select! {
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
            accepted = listener.accept() => {
                let (tcp_stream, peer_addr) = match accepted {
                    Ok(pair) => pair,
                    Err(err) => {
                        warn!(error = %err, "HTTPS accept error");
                        continue;
                    }
                };

                let acceptor = acceptor.clone();
                let app = app.clone();

                tokio::spawn(serve_tls_stream(tcp_stream, peer_addr, acceptor, app));
            }
        }
    }
}

pub(crate) fn error_response(
    status: StatusCode,
    code: &str,
    message: impl Into<String>,
) -> Response {
    let body = ApiErrorBody {
        error: message.into(),
        code: code.to_string(),
    };
    (status, Json(body)).into_response()
}

pub(crate) fn spool_error_response(err: SpoolError) -> Response {
    match err {
        SpoolError::InvalidPath(msg) => {
            error_response(StatusCode::BAD_REQUEST, "invalid_path", msg)
        }
        SpoolError::PathTraversal => error_response(
            StatusCode::FORBIDDEN,
            "path_traversal",
            "path escapes allowed media root",
        ),
        SpoolError::NotFound(msg) => error_response(StatusCode::NOT_FOUND, "not_found", msg),
        SpoolError::RootOffline => error_response(
            StatusCode::CONFLICT,
            "root_offline",
            "media root is offline",
        ),
        SpoolError::Unauthorized(msg) => {
            error_response(StatusCode::UNAUTHORIZED, "unauthorized", msg)
        }
        SpoolError::Pairing(msg) => error_response(StatusCode::BAD_REQUEST, "pairing_error", msg),
        SpoolError::PublicAddressRejected(msg) => {
            error_response(StatusCode::FORBIDDEN, "public_address_rejected", msg)
        }
        SpoolError::RangeNotSatisfiable => error_response(
            StatusCode::RANGE_NOT_SATISFIABLE,
            "range_not_satisfiable",
            "range not satisfiable",
        ),
        SpoolError::Config(msg) => {
            error_response(StatusCode::INTERNAL_SERVER_ERROR, "config_error", msg)
        }
        SpoolError::Database(msg) => {
            error_response(StatusCode::INTERNAL_SERVER_ERROR, "database_error", msg)
        }
        SpoolError::MediaTool(msg) => {
            error_response(StatusCode::INTERNAL_SERVER_ERROR, "media_tool_error", msg)
        }
        SpoolError::Io(e) => {
            error_response(StatusCode::INTERNAL_SERVER_ERROR, "io_error", e.to_string())
        }
        SpoolError::Serde(e) => error_response(
            StatusCode::BAD_REQUEST,
            "serialization_error",
            e.to_string(),
        ),
    }
}

pub(crate) fn authenticate(
    state: &DaemonState,
    headers: &HeaderMap,
) -> Result<PairedDevice, Response> {
    let raw = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .ok_or_else(|| {
            error_response(
                StatusCode::UNAUTHORIZED,
                "unauthorized",
                "missing Authorization header",
            )
        })?;

    let token = raw
        .strip_prefix("Bearer ")
        .or_else(|| raw.strip_prefix("bearer "))
        .ok_or_else(|| {
            error_response(
                StatusCode::UNAUTHORIZED,
                "unauthorized",
                "invalid Authorization scheme",
            )
        })?;

    state.auth.verify_bearer_token(token).ok_or_else(|| {
        error_response(
            StatusCode::UNAUTHORIZED,
            "unauthorized",
            "invalid or revoked bearer token",
        )
    })
}

fn authenticate_stream_or_bearer(
    state: &DaemonState,
    headers: &HeaderMap,
    video_id: &str,
    ticket: Option<&str>,
) -> Result<PairedDevice, Response> {
    if headers.get(header::AUTHORIZATION).is_some() {
        return authenticate(state, headers);
    }

    let Some(raw_ticket) = ticket.filter(|s| !s.is_empty()) else {
        return Err(error_response(
            StatusCode::UNAUTHORIZED,
            "unauthorized",
            "missing Authorization header or stream ticket",
        ));
    };

    let device_id = state
        .tickets
        .validate_ticket(raw_ticket, video_id)
        .ok_or_else(|| {
            error_response(
                StatusCode::UNAUTHORIZED,
                "unauthorized",
                "invalid, expired, or mismatched stream ticket",
            )
        })?;

    state
        .auth
        .list_devices()
        .into_iter()
        .find(|d| d.id == device_id && !d.revoked)
        .ok_or_else(|| {
            error_response(
                StatusCode::UNAUTHORIZED,
                "unauthorized",
                "device revoked or unknown",
            )
        })
}

async fn get_info(State(state): State<DaemonState>) -> Response {
    let roots = match state.db.list_roots() {
        Ok(r) => r,
        Err(err) => return spool_error_response(err),
    };
    let (total_videos, _) = match state.db.totals() {
        Ok(t) => t,
        Err(err) => return spool_error_response(err),
    };

    let roots_total = roots.len() as u64;
    let roots_online = roots.iter().filter(|r| r.online).count() as u64;

    Json(ServerInfoResponse {
        host_id: state.auth.host_id().to_string(),
        host_name: state.auth.host_name().to_string(),
        version: state.version.clone(),
        protocol_version: PROTOCOL_VERSION,
        cert_fingerprint_sha256: state.auth.cert_fingerprint_sha256().to_string(),
        total_videos,
        roots_online,
        roots_total,
    })
    .into_response()
}

async fn claim_pairing(
    State(state): State<DaemonState>,
    Json(req): Json<PairClaimRequest>,
) -> Response {
    match state.auth.claim_pairing(req) {
        Ok(mut resp) => {
            resp.relay = state.relay_endpoint();
            (StatusCode::OK, Json(resp)).into_response()
        }
        Err(err) => spool_error_response(err),
    }
}

async fn get_sync(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    Query(query): Query<LibraryQuery>,
) -> Response {
    if let Err(resp) = authenticate(&state, &headers) {
        return resp;
    }

    let roots = match state.db.list_roots() {
        Ok(r) => r,
        Err(err) => return spool_error_response(err),
    };
    let (videos, total_matching) = match state.db.query_videos(&query) {
        Ok(res) => res,
        Err(err) => return spool_error_response(err),
    };

    Json(LibrarySyncResponse {
        server_time: Utc::now().timestamp(),
        roots,
        videos,
        total_matching,
        relay: state.relay_endpoint(),
    })
    .into_response()
}

async fn get_folders(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    Query(query): Query<FoldersQuery>,
) -> Response {
    if let Err(resp) = authenticate(&state, &headers) {
        return resp;
    }

    match state.db.list_folders(query.root_id.as_deref()) {
        Ok(folders) => Json(folders).into_response(),
        Err(err) => spool_error_response(err),
    }
}

async fn get_video(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    AxumPath(id): AxumPath<String>,
) -> Response {
    if let Err(resp) = authenticate(&state, &headers) {
        return resp;
    }

    match state.db.get_video(&id) {
        Ok(Some(video)) => Json(video).into_response(),
        Ok(None) => error_response(StatusCode::NOT_FOUND, "not_found", format!("video {id}")),
        Err(err) => spool_error_response(err),
    }
}

async fn get_video_thumb(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    AxumPath(id): AxumPath<String>,
) -> Response {
    if let Err(resp) = authenticate(&state, &headers) {
        return resp;
    }

    let Some(thumb_path) = existing_thumb_path(&state.paths.thumbs_dir, &id) else {
        return error_response(
            StatusCode::NOT_FOUND,
            "thumb_not_ready",
            "thumbnail not yet generated",
        );
    };

    let bytes = match tokio::fs::read(&thumb_path).await {
        Ok(b) => b,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            return error_response(
                StatusCode::NOT_FOUND,
                "thumb_not_ready",
                "thumbnail not yet generated",
            );
        }
        Err(err) => {
            return error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                "io_error",
                err.to_string(),
            );
        }
    };

    let content_type = match thumb_path.extension().and_then(|e| e.to_str()) {
        Some("webp") => "image/webp",
        Some("jpg") | Some("jpeg") => "image/jpeg",
        Some("png") => "image/png",
        _ => "application/octet-stream",
    };

    let mut resp = (StatusCode::OK, bytes).into_response();
    resp.headers_mut()
        .insert(header::CONTENT_TYPE, HeaderValue::from_static(content_type));
    resp
}

async fn create_stream_ticket(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    AxumPath(id): AxumPath<String>,
) -> Response {
    let device = match authenticate(&state, &headers) {
        Ok(d) => d,
        Err(resp) => return resp,
    };

    match state.db.get_video(&id) {
        Ok(Some(_)) => {}
        Ok(None) => {
            return error_response(StatusCode::NOT_FOUND, "not_found", format!("video {id}"))
        }
        Err(err) => return spool_error_response(err),
    }

    let (ticket, expires_at) = state.tickets.issue_ticket(&id, &device.id);
    (
        StatusCode::OK,
        Json(StreamTicketResponse { ticket, expires_at }),
    )
        .into_response()
}

async fn stream_video(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    AxumPath(id): AxumPath<String>,
    Query(query): Query<StreamQuery>,
) -> Response {
    let device = match authenticate_stream_or_bearer(&state, &headers, &id, query.ticket.as_deref())
    {
        Ok(d) => d,
        Err(resp) => return resp,
    };

    let video = match state.db.get_video(&id) {
        Ok(Some(v)) => v,
        Ok(None) => {
            return error_response(StatusCode::NOT_FOUND, "not_found", format!("video {id}"))
        }
        Err(err) => return spool_error_response(err),
    };

    let root = match state.db.get_root(&video.root_id) {
        Ok(Some(r)) => r,
        Ok(None) => {
            return error_response(
                StatusCode::NOT_FOUND,
                "not_found",
                format!("root {}", video.root_id),
            );
        }
        Err(err) => return spool_error_response(err),
    };

    let resolved_path =
        match resolve_video_path(Path::new(&root.path), root.online, &video.rel_path) {
            Ok(p) => p,
            Err(err) => return spool_error_response(err),
        };

    let range_header = headers.get(header::RANGE).and_then(|v| v.to_str().ok());
    let content_type = guess_content_type(&resolved_path);
    let stream_id = Uuid::new_v4().to_string();
    let _guard = state.tracker.begin_stream(
        &stream_id,
        &device.id,
        &device.name,
        &video.id,
        &video.title,
        "direct",
    );

    stream_file_response(
        &resolved_path,
        range_header,
        &content_type,
        state.tracker.clone(),
        stream_id,
    )
    .await
}

async fn remux_video(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    AxumPath(id): AxumPath<String>,
    Query(query): Query<RemuxQuery>,
) -> Response {
    let device = match authenticate_stream_or_bearer(&state, &headers, &id, query.ticket.as_deref())
    {
        Ok(d) => d,
        Err(resp) => return resp,
    };

    let video = match state.db.get_video(&id) {
        Ok(Some(v)) => v,
        Ok(None) => {
            return error_response(StatusCode::NOT_FOUND, "not_found", format!("video {id}"))
        }
        Err(err) => return spool_error_response(err),
    };

    let root = match state.db.get_root(&video.root_id) {
        Ok(Some(r)) => r,
        Ok(None) => {
            return error_response(
                StatusCode::NOT_FOUND,
                "not_found",
                format!("root {}", video.root_id),
            );
        }
        Err(err) => return spool_error_response(err),
    };

    let resolved_path =
        match resolve_video_path(Path::new(&root.path), root.online, &video.rel_path) {
            Ok(p) => p,
            Err(err) => return spool_error_response(err),
        };

    let stream_id = Uuid::new_v4().to_string();
    let _guard = state.tracker.begin_stream(
        &stream_id,
        &device.id,
        &device.name,
        &video.id,
        &video.title,
        "remux",
    );

    match stream_remux_response(
        &resolved_path,
        query.start_ms,
        video.audio_codec.as_deref(),
        state.tracker.clone(),
        stream_id,
    )
    .await
    {
        Ok(resp) => resp,
        Err(err) => spool_error_response(err),
    }
}

async fn update_video_state(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    AxumPath(id): AxumPath<String>,
    Json(req): Json<UpdateVideoStateRequest>,
) -> Response {
    if let Err(resp) = authenticate(&state, &headers) {
        return resp;
    }

    match state.db.update_video_state(&id, &req) {
        Ok(updated) => Json(updated).into_response(),
        Err(err) => spool_error_response(err),
    }
}

#[cfg(test)]
mod tests {
    use std::net::{IpAddr, Ipv4Addr};
    use std::path::PathBuf;
    use std::sync::atomic::AtomicBool;
    use std::sync::{Arc, Mutex};

    use axum::body::Body;
    use axum::http::{Method, Request};
    use http_body_util::BodyExt;
    use spool_auth::AuthStore;
    use spool_core::{SpoolPaths, VideoAvailability, VideoRecord};
    use spool_index::{LibraryDb, ThumbGenerator};
    use spool_media::StreamTracker;
    use tokio::sync::{Mutex as AsyncMutex, Notify};
    use tower::ServiceExt;

    use super::*;
    use crate::state::{LogBuffer, StreamTicketStore};

    struct TestEnv {
        dir: PathBuf,
        state: DaemonState,
        device_id: String,
        bearer: String,
        video_id: String,
        other_video_id: String,
    }

    impl Drop for TestEnv {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.dir);
        }
    }

    fn setup_env() -> TestEnv {
        let dir = std::env::temp_dir().join(format!("spool-ticket-test-{}", Uuid::new_v4()));
        let media_dir = dir.join("media");
        std::fs::create_dir_all(&media_dir).expect("create media dir");
        std::fs::write(media_dir.join("clip.mp4"), b"hello-stream-bytes").expect("write clip");
        std::fs::write(media_dir.join("other.mp4"), b"other-stream-bytes").expect("write other");

        let paths =
            SpoolPaths::from_dirs(dir.join("data"), dir.join("cache"), dir.join("spoold.sock"));
        paths.ensure_dirs().expect("ensure dirs");

        let db = LibraryDb::open(&paths.db_path).expect("open db");
        let root = db.add_root(&media_dir, Some("Test")).expect("add root");
        let now = Utc::now().timestamp();

        let video_id = "vid-1".to_string();
        let other_video_id = "vid-2".to_string();
        for (id, file_name, size) in [
            (&video_id, "clip.mp4", 18u64),
            (&other_video_id, "other.mp4", 18u64),
        ] {
            db.upsert_video(&VideoRecord {
                id: id.clone(),
                root_id: root.id.clone(),
                rel_path: file_name.to_string(),
                folder: String::new(),
                title: file_name.to_string(),
                file_name: file_name.to_string(),
                file_size: size,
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
        }

        let auth = Arc::new(
            AuthStore::load_or_create(&paths.identity_path, &[IpAddr::V4(Ipv4Addr::LOCALHOST)])
                .expect("auth store"),
        );
        let pairing = auth
            .start_pairing("127.0.0.1", 7433)
            .expect("start pairing");
        let claim = auth
            .claim_pairing(PairClaimRequest {
                one_time_token: pairing.one_time_token,
                sas_code: pairing.sas_code,
                device_name: "Test Phone".to_string(),
                device_public_key_b64: "dGVzdC1wdWJrZXk=".to_string(),
            })
            .expect("claim pairing");

        let state = DaemonState {
            paths: paths.clone(),
            db,
            auth,
            tickets: Arc::new(StreamTicketStore::new()),
            tracker: StreamTracker::new(),
            thumbs: ThumbGenerator::with_default_concurrency(paths.thumbs_dir),
            watcher: Arc::new(Mutex::new(None)),
            mdns_active: Arc::new(AtomicBool::new(false)),
            direct_wifi_active: Arc::new(AtomicBool::new(false)),
            scanning: Arc::new(AtomicBool::new(false)),
            scan_lock: Arc::new(AsyncMutex::new(())),
            thumb_notify: Arc::new(Notify::new()),
            relay_status: Arc::new(Mutex::new(spool_core::RelayStatus::default())),
            relay_relayed_bytes: Arc::new(std::sync::atomic::AtomicU64::new(0)),
            relay_reload_notify: Arc::new(Notify::new()),
            listen_addresses: vec!["127.0.0.1".to_string()],
            https_port: 7433,
            pairing_host: "127.0.0.1".to_string(),
            logs: LogBuffer::new(),
            version: env!("CARGO_PKG_VERSION").to_string(),
        };

        TestEnv {
            dir,
            state,
            device_id: claim.device_id,
            bearer: claim.bearer_token,
            video_id,
            other_video_id,
        }
    }

    #[tokio::test]
    async fn create_and_use_stream_ticket() {
        let env = setup_env();
        let app = router(env.state.clone());

        // Creating a ticket without Bearer fails with 401.
        let unauth_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri(format!("/v1/videos/{}/ticket", env.video_id))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(unauth_resp.status(), StatusCode::UNAUTHORIZED);

        // Creating a ticket for a nonexistent video returns 404.
        let missing_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/v1/videos/does-not-exist/ticket")
                    .header(header::AUTHORIZATION, format!("Bearer {}", env.bearer))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(missing_resp.status(), StatusCode::NOT_FOUND);

        // Creating a ticket with valid Bearer succeeds with 200.
        let create_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri(format!("/v1/videos/{}/ticket", env.video_id))
                    .header(header::AUTHORIZATION, format!("Bearer {}", env.bearer))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(create_resp.status(), StatusCode::OK);
        let body = create_resp.into_body().collect().await.unwrap().to_bytes();
        let ticket_resp: StreamTicketResponse = serde_json::from_slice(&body).unwrap();
        assert!(!ticket_resp.ticket.is_empty());
        assert!(ticket_resp.expires_at > Utc::now().timestamp());

        // Streaming with the valid ticket returns 200 and the video bytes.
        let stream_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::GET)
                    .uri(format!(
                        "/v1/videos/{}/stream?ticket={}",
                        env.video_id, ticket_resp.ticket
                    ))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(stream_resp.status(), StatusCode::OK);
        let stream_bytes = stream_resp.into_body().collect().await.unwrap().to_bytes();
        assert_eq!(&stream_bytes[..], b"hello-stream-bytes");

        // Reusing the ticket for a different video ID returns 401.
        let wrong_vid_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::GET)
                    .uri(format!(
                        "/v1/videos/{}/stream?ticket={}",
                        env.other_video_id, ticket_resp.ticket
                    ))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(wrong_vid_resp.status(), StatusCode::UNAUTHORIZED);

        // Invalid ticket returns 401.
        let invalid_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::GET)
                    .uri(format!("/v1/videos/{}/stream?ticket=bogus", env.video_id))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(invalid_resp.status(), StatusCode::UNAUTHORIZED);

        // Expired ticket returns 401.
        let (expired_ticket, _) =
            env.state
                .tickets
                .issue_ticket_with_ttl(&env.video_id, &env.device_id, -1);
        let expired_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::GET)
                    .uri(format!(
                        "/v1/videos/{}/stream?ticket={}",
                        env.video_id, expired_ticket
                    ))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(expired_resp.status(), StatusCode::UNAUTHORIZED);

        // Ticket for a revoked device returns 401.
        env.state.auth.revoke_device(&env.device_id).unwrap();
        let revoked_resp = app
            .oneshot(
                Request::builder()
                    .method(Method::GET)
                    .uri(format!(
                        "/v1/videos/{}/stream?ticket={}",
                        env.video_id, ticket_resp.ticket
                    ))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(revoked_resp.status(), StatusCode::UNAUTHORIZED);
    }
}
