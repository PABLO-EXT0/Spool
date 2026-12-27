use std::path::Path;
use std::sync::Arc;

use axum::extract::{Path as AxumPath, Query, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, patch, post};
use axum::{Json, Router};
use chrono::Utc;
use hyper_util::rt::{TokioExecutor, TokioIo};
use hyper_util::server::conn::auto::Builder as AutoBuilder;
use hyper_util::service::TowerToHyperService;
use serde::Deserialize;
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
struct RemuxQuery {
    start_ms: Option<u64>,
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

/// Accept TLS connections on `listener` and serve the Axum `router` until `shutdown_rx` changes.
pub async fn serve_tls_listener(
    listener: TcpListener,
    acceptor: TlsAcceptor,
    app: Router,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let builder = Arc::new(AutoBuilder::new(TokioExecutor::new()));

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
                let builder = Arc::clone(&builder);

                tokio::spawn(async move {
                    let tls_stream = match acceptor.accept(tcp_stream).await {
                        Ok(s) => s,
                        Err(err) => {
                            debug!(peer = %peer_addr, error = %err, "TLS handshake failed");
                            return;
                        }
                    };

                    let io = TokioIo::new(tls_stream);
                    let service = TowerToHyperService::new(app);
                    if let Err(err) = builder.serve_connection_with_upgrades(io, service).await {
                        debug!(peer = %peer_addr, error = %err, "HTTPS connection closed with error");
                    }
                });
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
        Ok(resp) => (StatusCode::OK, Json(resp)).into_response(),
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

async fn stream_video(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    AxumPath(id): AxumPath<String>,
) -> Response {
    let device = match authenticate(&state, &headers) {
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
    let device = match authenticate(&state, &headers) {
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
