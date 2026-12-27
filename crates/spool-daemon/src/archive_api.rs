use std::path::{Component, Path, PathBuf};

use axum::body::Body;
use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use http_body_util::BodyExt;
use sha2::{Digest, Sha256};
use spool_core::{ArchiveCheckRequest, ArchiveCheckResponse, ArchiveUploadResponse};
use spool_index::{scan_root, video_id_for};
use tokio::io::AsyncWriteExt;
use uuid::Uuid;

use crate::https_api::{authenticate, error_response, spool_error_response};
use crate::state::DaemonState;

const HEADER_ROOT_ID: &str = "x-spool-root-id";
const HEADER_REL_PATH: &str = "x-spool-rel-path";
const HEADER_EXPECTED_BYTES: &str = "x-spool-expected-bytes";
const HEADER_EXPECTED_SHA256: &str = "x-spool-expected-sha256";
const STAGING_DIR_NAME: &str = ".spool-staging";

/// Guard that deletes a staged `.part` file if dropped before rename completes.
struct PartFileGuard {
    path: PathBuf,
    active: bool,
}

impl PartFileGuard {
    fn new(path: PathBuf) -> Self {
        Self { path, active: true }
    }

    fn disarm(&mut self) {
        self.active = false;
    }

    async fn cleanup(&mut self) {
        if self.active {
            self.active = false;
            let _ = tokio::fs::remove_file(&self.path).await;
        }
    }
}

impl Drop for PartFileGuard {
    fn drop(&mut self) {
        if self.active {
            let _ = std::fs::remove_file(&self.path);
        }
    }
}

pub async fn check_archive(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    Json(req): Json<ArchiveCheckRequest>,
) -> Response {
    if let Err(resp) = authenticate(&state, &headers) {
        return resp;
    }

    match state.db.get_root(&req.root_id) {
        Ok(Some(_)) => {}
        Ok(None) => {
            return error_response(
                StatusCode::NOT_FOUND,
                "not_found",
                format!("root {}", req.root_id),
            );
        }
        Err(err) => return spool_error_response(err),
    }

    match state.db.check_archive_receipts(&req.files) {
        Ok(results) => Json(ArchiveCheckResponse { results }).into_response(),
        Err(err) => spool_error_response(err),
    }
}

pub async fn upload_archive(
    State(state): State<DaemonState>,
    headers: HeaderMap,
    body: Body,
) -> Response {
    if let Err(resp) = authenticate(&state, &headers) {
        return resp;
    }

    let root_id = match required_header(&headers, HEADER_ROOT_ID) {
        Ok(v) => v,
        Err(resp) => return resp,
    };
    let raw_rel_path = match required_header(&headers, HEADER_REL_PATH) {
        Ok(v) => v,
        Err(resp) => return resp,
    };
    let clean_rel = match validate_rel_path(&raw_rel_path) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let expected_bytes = match required_header(&headers, HEADER_EXPECTED_BYTES) {
        Ok(raw) => match raw.parse::<u64>() {
            Ok(n) => n,
            Err(_) => {
                return error_response(
                    StatusCode::BAD_REQUEST,
                    "invalid_header",
                    format!("invalid {HEADER_EXPECTED_BYTES} header: expected unsigned integer"),
                );
            }
        },
        Err(resp) => return resp,
    };
    let expected_sha256 = match required_header(&headers, HEADER_EXPECTED_SHA256) {
        Ok(raw) => match normalize_sha256_hex(&raw) {
            Some(h) => h,
            None => {
                return error_response(
                    StatusCode::BAD_REQUEST,
                    "invalid_header",
                    format!("invalid {HEADER_EXPECTED_SHA256} header: expected 64 hex chars"),
                );
            }
        },
        Err(resp) => return resp,
    };

    let root = match state.db.get_root(&root_id) {
        Ok(Some(r)) => r,
        Ok(None) => {
            return error_response(
                StatusCode::NOT_FOUND,
                "not_found",
                format!("root {root_id}"),
            );
        }
        Err(err) => return spool_error_response(err),
    };

    if !root.online {
        return error_response(
            StatusCode::CONFLICT,
            "root_offline",
            "media root is offline",
        );
    }

    let canonical_root = match std::fs::canonicalize(Path::new(&root.path)) {
        Ok(p) => p,
        Err(_) => {
            return error_response(
                StatusCode::CONFLICT,
                "root_offline",
                "media root is offline or inaccessible",
            );
        }
    };

    let staging_dir = canonical_root.join(STAGING_DIR_NAME);
    if let Err(err) = tokio::fs::create_dir_all(&staging_dir).await {
        return error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "io_error",
            format!("failed to create staging dir: {err}"),
        );
    }

    let part_path = staging_dir.join(format!("{}.part", Uuid::new_v4()));
    let mut part_guard = PartFileGuard::new(part_path.clone());

    let mut file = match tokio::fs::File::create(&part_path).await {
        Ok(f) => f,
        Err(err) => {
            part_guard.cleanup().await;
            return error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                "io_error",
                format!("failed to create staging file: {err}"),
            );
        }
    };

    let mut hasher = Sha256::new();
    let mut bytes_written: u64 = 0;
    let mut body = body;

    while let Some(frame_res) = body.frame().await {
        let frame = match frame_res {
            Ok(f) => f,
            Err(err) => {
                drop(file);
                part_guard.cleanup().await;
                return error_response(
                    StatusCode::BAD_REQUEST,
                    "upload_stream_error",
                    format!("failed while reading upload body: {err}"),
                );
            }
        };

        if let Ok(chunk) = frame.into_data() {
            if let Err(err) = file.write_all(&chunk).await {
                drop(file);
                part_guard.cleanup().await;
                return error_response(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "io_error",
                    format!("failed to write staging file: {err}"),
                );
            }
            hasher.update(&chunk);
            bytes_written = bytes_written.saturating_add(chunk.len() as u64);
        }
    }

    if let Err(err) = file.flush().await {
        drop(file);
        part_guard.cleanup().await;
        return error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "io_error",
            format!("failed to flush staging file: {err}"),
        );
    }
    drop(file);

    let computed_sha256 = hex::encode(hasher.finalize());

    if bytes_written != expected_bytes {
        part_guard.cleanup().await;
        return error_response(
            StatusCode::CONFLICT,
            "size_mismatch",
            format!("expected {expected_bytes} bytes, received {bytes_written}"),
        );
    }

    if computed_sha256 != expected_sha256 {
        part_guard.cleanup().await;
        return error_response(
            StatusCode::CONFLICT,
            "hash_mismatch",
            format!("expected sha256 {expected_sha256}, computed {computed_sha256}"),
        );
    }

    let (target_path, dest_rel_path) = resolve_non_clobbering_target(&canonical_root, &clean_rel);

    let parent = match target_path.parent() {
        Some(p) => p,
        None => {
            part_guard.cleanup().await;
            return error_response(
                StatusCode::BAD_REQUEST,
                "invalid_path",
                "target path has no parent directory",
            );
        }
    };

    if let Err(err) = tokio::fs::create_dir_all(parent).await {
        part_guard.cleanup().await;
        return error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "io_error",
            format!("failed to create destination directory: {err}"),
        );
    }

    let canonical_parent = match std::fs::canonicalize(parent) {
        Ok(p) => p,
        Err(err) => {
            part_guard.cleanup().await;
            return error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                "io_error",
                format!("failed to resolve destination directory: {err}"),
            );
        }
    };

    if !canonical_parent.starts_with(&canonical_root) {
        part_guard.cleanup().await;
        return error_response(
            StatusCode::FORBIDDEN,
            "path_traversal",
            "destination directory escapes allowed media root",
        );
    }

    let final_target = match target_path.file_name() {
        Some(name) => canonical_parent.join(name),
        None => {
            part_guard.cleanup().await;
            return error_response(
                StatusCode::BAD_REQUEST,
                "invalid_path",
                "target path has no file name",
            );
        }
    };

    if let Err(err) = tokio::fs::rename(&part_path, &final_target).await {
        part_guard.cleanup().await;
        return error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "io_error",
            format!("failed to finalize archived file: {err}"),
        );
    }
    part_guard.disarm();

    let _ = scan_root(&state.db, &root_id).await;
    let video_id = match state.db.get_video_by_root_and_rel(&root_id, &dest_rel_path) {
        Ok(Some(v)) => v.id,
        _ => video_id_for(&root_id, &dest_rel_path),
    };

    if let Err(err) = state.db.insert_archive_receipt(
        &computed_sha256,
        &root_id,
        &dest_rel_path,
        bytes_written,
        &video_id,
    ) {
        return spool_error_response(err);
    }

    state.thumb_notify.notify_one();

    (
        StatusCode::OK,
        Json(ArchiveUploadResponse {
            verified: true,
            bytes_written,
            sha256_hex: computed_sha256,
            root_id,
            dest_rel_path,
            video_id,
        }),
    )
        .into_response()
}

fn required_header(headers: &HeaderMap, name: &str) -> Result<String, Response> {
    let raw = headers
        .get(name)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            error_response(
                StatusCode::BAD_REQUEST,
                "missing_header",
                format!("missing required header {name}"),
            )
        })?;
    Ok(raw.to_string())
}

fn normalize_sha256_hex(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.len() != 64 || !trimmed.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    Some(trimmed.to_ascii_lowercase())
}

fn validate_rel_path(raw: &str) -> Result<PathBuf, Response> {
    if raw.is_empty() {
        return Err(error_response(
            StatusCode::BAD_REQUEST,
            "invalid_path",
            "relative path must not be empty",
        ));
    }
    if raw.contains('\0') {
        return Err(error_response(
            StatusCode::BAD_REQUEST,
            "invalid_path",
            "relative path must not contain NUL bytes",
        ));
    }
    if raw.contains('\\') {
        return Err(error_response(
            StatusCode::BAD_REQUEST,
            "invalid_path",
            "relative path must use forward slashes",
        ));
    }

    let path = Path::new(raw);
    if path.is_absolute() {
        return Err(error_response(
            StatusCode::FORBIDDEN,
            "path_traversal",
            "relative path must not be absolute",
        ));
    }

    let mut clean = PathBuf::new();
    for component in path.components() {
        match component {
            Component::Normal(part) => clean.push(part),
            Component::ParentDir => {
                return Err(error_response(
                    StatusCode::FORBIDDEN,
                    "path_traversal",
                    "relative path must not contain '..' components",
                ));
            }
            Component::RootDir | Component::Prefix(_) => {
                return Err(error_response(
                    StatusCode::FORBIDDEN,
                    "path_traversal",
                    "relative path must not be absolute",
                ));
            }
            Component::CurDir => {}
        }
    }

    if clean.as_os_str().is_empty() {
        return Err(error_response(
            StatusCode::BAD_REQUEST,
            "invalid_path",
            "relative path must refer to a file",
        ));
    }

    Ok(clean)
}

fn resolve_non_clobbering_target(canonical_root: &Path, clean_rel: &Path) -> (PathBuf, String) {
    let initial = canonical_root.join(clean_rel);
    if std::fs::symlink_metadata(&initial).is_err() {
        return (initial, normalize_rel_string(clean_rel));
    }

    let parent = clean_rel.parent().unwrap_or_else(|| Path::new(""));
    let stem = clean_rel
        .file_stem()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|| "file".to_string());
    let ext = clean_rel
        .extension()
        .map(|e| e.to_string_lossy().into_owned());

    let mut counter: u64 = 1;
    loop {
        let candidate_name = match ext {
            Some(ref e) if !e.is_empty() => format!("{stem}_{counter}.{e}"),
            _ => format!("{stem}_{counter}"),
        };
        let rel_candidate = if parent.as_os_str().is_empty() {
            PathBuf::from(&candidate_name)
        } else {
            parent.join(&candidate_name)
        };
        let abs_candidate = canonical_root.join(&rel_candidate);
        if std::fs::symlink_metadata(&abs_candidate).is_err() {
            return (abs_candidate, normalize_rel_string(&rel_candidate));
        }
        counter += 1;
    }
}

fn normalize_rel_string(rel: &Path) -> String {
    rel.components()
        .map(|c| c.as_os_str().to_string_lossy())
        .collect::<Vec<_>>()
        .join("/")
}
