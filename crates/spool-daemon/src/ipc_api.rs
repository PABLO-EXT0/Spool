use std::path::Path;
use std::sync::Arc;

use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use hyper_util::rt::{TokioExecutor, TokioIo};
use hyper_util::server::conn::auto::Builder as AutoBuilder;
use hyper_util::service::TowerToHyperService;
use serde_json::json;
use spool_core::{
    AddRootRequest, ApiErrorBody, DeleteDuplicatesRequest, LogsResponse, RemoveRootRequest,
    RescanRootRequest, RevokeDeviceRequest, SetAutostartRequest, SetDirectWifiRequest, SpoolError,
};
use spool_net::{disable_direct_wifi, enable_direct_wifi};
use tokio::sync::watch;
use tracing::{debug, info, warn};

use crate::relay_client::RelayConfig;
use crate::state::{
    enable_user_linger, install_systemd_service, uninstall_systemd_service, DaemonState,
};

/// Build the Axum router for the local control IPC API.
pub fn router(state: DaemonState) -> Router {
    Router::new()
        .route("/ipc/status", get(get_status))
        .route("/ipc/roots", get(list_roots).post(add_root))
        .route("/ipc/roots/remove", post(remove_root))
        .route("/ipc/roots/rescan", post(rescan_root))
        .route("/ipc/pair/start", post(pair_start))
        .route("/ipc/pair/cancel", post(pair_cancel))
        .route("/ipc/devices/revoke", post(revoke_device))
        .route("/ipc/autostart", post(set_autostart))
        .route("/ipc/linger", post(enable_linger))
        .route("/ipc/relay/config", post(set_relay_config))
        .route("/ipc/relay/remove", post(remove_relay_config))
        .route("/ipc/direct-wifi", post(set_direct_wifi))
        .route("/ipc/duplicates/scan", post(scan_duplicates))
        .route("/ipc/duplicates/delete", post(delete_duplicates))
        .route("/ipc/logs", get(get_logs))
        .with_state(state)
}

/// Bind a Unix domain socket at `ipc_path` (removing any stale socket first and
/// restricting permissions to `0600`).
#[cfg(unix)]
pub fn bind_unix_socket(ipc_path: &Path) -> std::io::Result<tokio::net::UnixListener> {
    use std::os::unix::fs::PermissionsExt;

    if let Some(parent) = ipc_path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)?;
        }
    }

    if ipc_path.exists() {
        let _ = std::fs::remove_file(ipc_path);
    }

    let listener = tokio::net::UnixListener::bind(ipc_path)?;
    let perms = std::fs::Permissions::from_mode(0o600);
    std::fs::set_permissions(ipc_path, perms)?;
    Ok(listener)
}

/// Serve the local IPC router over a Unix domain socket until `shutdown_rx` changes,
/// removing the socket file on shutdown.
#[cfg(unix)]
pub async fn serve_unix_ipc(
    listener: tokio::net::UnixListener,
    ipc_path: std::path::PathBuf,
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
                let (stream, _) = match accepted {
                    Ok(pair) => pair,
                    Err(err) => {
                        warn!(error = %err, "IPC accept error");
                        continue;
                    }
                };

                let app = app.clone();
                let builder = Arc::clone(&builder);

                tokio::spawn(async move {
                    let io = TokioIo::new(stream);
                    let service = TowerToHyperService::new(app);
                    if let Err(err) = builder.serve_connection_with_upgrades(io, service).await {
                        debug!(error = %err, "IPC connection closed with error");
                    }
                });
            }
        }
    }

    if ipc_path.exists() {
        let _ = std::fs::remove_file(&ipc_path);
    }
}

/// Bind a loopback TCP listener on Windows and record the assigned ephemeral port
/// in `ipc_path` so local IPC clients can discover it.
#[cfg(windows)]
pub fn bind_windows_ipc(ipc_path: &Path) -> std::io::Result<tokio::net::TcpListener> {
    if let Some(parent) = ipc_path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)?;
        }
    }

    let std_listener = std::net::TcpListener::bind(("127.0.0.1", 0))?;
    std_listener.set_nonblocking(true)?;
    let port = std_listener.local_addr()?.port();
    std::fs::write(ipc_path, port.to_string())?;
    tokio::net::TcpListener::from_std(std_listener)
}

/// Serve the local IPC router over a loopback TCP listener on Windows until
/// `shutdown_rx` changes, removing the port file on shutdown.
#[cfg(windows)]
pub async fn serve_windows_ipc(
    listener: tokio::net::TcpListener,
    ipc_path: std::path::PathBuf,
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
                let (stream, _) = match accepted {
                    Ok(pair) => pair,
                    Err(err) => {
                        warn!(error = %err, "IPC accept error");
                        continue;
                    }
                };

                let app = app.clone();
                let builder = Arc::clone(&builder);

                tokio::spawn(async move {
                    let io = TokioIo::new(stream);
                    let service = TowerToHyperService::new(app);
                    if let Err(err) = builder.serve_connection_with_upgrades(io, service).await {
                        debug!(error = %err, "IPC connection closed with error");
                    }
                });
            }
        }
    }

    if ipc_path.exists() {
        let _ = std::fs::remove_file(&ipc_path);
    }
}

fn error_response(status: StatusCode, code: &str, message: impl Into<String>) -> Response {
    (
        status,
        Json(ApiErrorBody {
            error: message.into(),
            code: code.to_string(),
        }),
    )
        .into_response()
}

fn spool_error_response(err: SpoolError) -> Response {
    match err {
        SpoolError::InvalidPath(msg) => {
            error_response(StatusCode::BAD_REQUEST, "invalid_path", msg)
        }
        SpoolError::NotFound(msg) => error_response(StatusCode::NOT_FOUND, "not_found", msg),
        SpoolError::Pairing(msg) => error_response(StatusCode::BAD_REQUEST, "pairing_error", msg),
        SpoolError::Config(msg) => {
            error_response(StatusCode::INTERNAL_SERVER_ERROR, "config_error", msg)
        }
        SpoolError::Database(msg) => {
            error_response(StatusCode::INTERNAL_SERVER_ERROR, "database_error", msg)
        }
        other => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "internal_error",
            other.to_string(),
        ),
    }
}

async fn get_status(State(state): State<DaemonState>) -> Response {
    match state.build_status() {
        Ok(status) => Json(status).into_response(),
        Err(err) => spool_error_response(err),
    }
}

async fn list_roots(State(state): State<DaemonState>) -> Response {
    match state.db.list_roots() {
        Ok(roots) => Json(roots).into_response(),
        Err(err) => spool_error_response(err),
    }
}

async fn add_root(State(state): State<DaemonState>, Json(req): Json<AddRootRequest>) -> Response {
    let root = match state
        .db
        .add_root(Path::new(&req.path), req.label.as_deref())
    {
        Ok(r) => r,
        Err(err) => return spool_error_response(err),
    };

    state.watch_root(root.id.clone(), Path::new(&root.path));
    state.spawn_scan_and_thumbs(Some(root.id.clone()));
    info!(root_id = %root.id, path = %root.path, "registered media root");

    (StatusCode::OK, Json(root)).into_response()
}

async fn remove_root(
    State(state): State<DaemonState>,
    Json(req): Json<RemoveRootRequest>,
) -> Response {
    state.unwatch_root(&req.root_id);
    // Removes DB entry ONLY — never deletes user media files on disk.
    match state.db.remove_root(&req.root_id) {
        Ok(true) => {
            info!(root_id = %req.root_id, "removed media root from index");
            Json(json!({ "ok": true })).into_response()
        }
        Ok(false) => error_response(
            StatusCode::NOT_FOUND,
            "not_found",
            format!("root {}", req.root_id),
        ),
        Err(err) => spool_error_response(err),
    }
}

async fn rescan_root(
    State(state): State<DaemonState>,
    Json(req): Json<RescanRootRequest>,
) -> Response {
    if let Some(ref root_id) = req.root_id {
        match state.db.get_root(root_id) {
            Ok(Some(_)) => {}
            Ok(None) => {
                return error_response(
                    StatusCode::NOT_FOUND,
                    "not_found",
                    format!("root {root_id}"),
                );
            }
            Err(err) => return spool_error_response(err),
        }
    }

    state.spawn_scan_and_thumbs(req.root_id);
    Json(json!({ "ok": true })).into_response()
}

async fn pair_start(State(state): State<DaemonState>) -> Response {
    match state
        .auth
        .start_pairing(&state.pairing_host, state.https_port)
    {
        Ok(session) => Json(session).into_response(),
        Err(err) => spool_error_response(err),
    }
}

async fn pair_cancel(State(state): State<DaemonState>) -> Response {
    state.auth.cancel_pairing();
    Json(json!({ "ok": true })).into_response()
}

async fn revoke_device(
    State(state): State<DaemonState>,
    Json(req): Json<RevokeDeviceRequest>,
) -> Response {
    match state.auth.revoke_device(&req.device_id) {
        Ok(()) => Json(json!({ "ok": true })).into_response(),
        Err(err) => spool_error_response(err),
    }
}

async fn set_autostart(
    State(state): State<DaemonState>,
    Json(req): Json<SetAutostartRequest>,
) -> Response {
    let result = if req.enabled {
        install_systemd_service(None).map(|_| ())
    } else {
        uninstall_systemd_service()
    };

    if let Err(err) = result {
        return spool_error_response(err);
    }

    match state.build_status() {
        Ok(status) => Json(status).into_response(),
        Err(err) => spool_error_response(err),
    }
}

async fn set_direct_wifi(
    State(state): State<DaemonState>,
    Json(req): Json<SetDirectWifiRequest>,
) -> Response {
    if req.enabled && !req.user_consented_wifi_disruption {
        return error_response(
            StatusCode::BAD_REQUEST,
            "consent_required",
            "explicit user consent is required before toggling Direct Wi-Fi mode",
        );
    }

    let result = if req.enabled {
        enable_direct_wifi(req.user_consented_wifi_disruption)
    } else {
        disable_direct_wifi()
    };

    match result {
        Ok(status) => {
            state
                .direct_wifi_active
                .store(status.active, std::sync::atomic::Ordering::Relaxed);
            Json(status).into_response()
        }
        Err(err) => spool_error_response(err),
    }
}

async fn enable_linger() -> Response {
    match enable_user_linger() {
        Ok(()) => Json(json!({ "linger_enabled": true })).into_response(),
        Err(err) => spool_error_response(err),
    }
}

async fn set_relay_config(
    State(state): State<DaemonState>,
    Json(req): Json<RelayConfig>,
) -> Response {
    if let Err(err) = req.save(&state.paths.data_dir) {
        return spool_error_response(err);
    }

    {
        let mut guard = state
            .relay_status
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.configured = true;
        guard.connected = false;
        guard.host = Some(req.host.trim().to_string());
        guard.port = Some(req.port);
        guard.last_error = None;
    }

    state.relay_reload_notify.notify_one();
    Json(state.relay_status_snapshot()).into_response()
}

async fn remove_relay_config(State(state): State<DaemonState>) -> Response {
    if let Err(err) = RelayConfig::remove(&state.paths.data_dir) {
        return spool_error_response(err);
    }

    {
        let mut guard = state
            .relay_status
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.configured = false;
        guard.connected = false;
        guard.host = None;
        guard.port = None;
        guard.last_error = None;
    }

    state.relay_reload_notify.notify_one();
    Json(json!({ "ok": true })).into_response()
}

async fn scan_duplicates(State(state): State<DaemonState>) -> Response {
    let db = state.db.clone();
    match tokio::task::spawn_blocking(move || spool_index::find_exact_duplicates(&db)).await {
        Ok(Ok(resp)) => Json(resp).into_response(),
        Ok(Err(err)) => spool_error_response(err),
        Err(join_err) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "internal_error",
            format!("duplicate scan task failed: {join_err}"),
        ),
    }
}

async fn delete_duplicates(
    State(state): State<DaemonState>,
    Json(req): Json<DeleteDuplicatesRequest>,
) -> Response {
    let db = state.db.clone();
    let thumbs_dir = state.paths.thumbs_dir.clone();
    match tokio::task::spawn_blocking(move || {
        spool_index::delete_duplicate_videos(&db, &thumbs_dir, &req)
    })
    .await
    {
        Ok(Ok(resp)) => Json(resp).into_response(),
        Ok(Err(err)) => spool_error_response(err),
        Err(join_err) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "internal_error",
            format!("duplicate delete task failed: {join_err}"),
        ),
    }
}

async fn get_logs(State(state): State<DaemonState>) -> Response {
    Json(LogsResponse {
        entries: state.logs.snapshot(),
    })
    .into_response()
}
