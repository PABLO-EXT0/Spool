use std::collections::HashSet;
use std::path::Path;
use std::time::UNIX_EPOCH;

use spool_core::{SpoolError, SpoolResult, VideoAvailability, VideoRecord};
use tracing::{debug, warn};
use uuid::Uuid;
use walkdir::WalkDir;

use crate::db::{now_secs, LibraryDb};
use crate::probe::probe_file;

/// Supported video file extensions (lowercase, without leading dot).
pub const VIDEO_EXTENSIONS: &[&str] = &[
    "mp4", "m4v", "mov", "mkv", "webm", "avi", "wmv", "ts", "mts", "m2ts",
];

/// Fixed UUID v5 namespace so `(root_id, rel_path)` deterministically maps to a video ID.
const VIDEO_ID_NAMESPACE: Uuid = Uuid::from_bytes([
    0x7c, 0x1a, 0x5f, 0x92, 0x3b, 0x4d, 0x48, 0xa1, 0x90, 0x2e, 0x6f, 0xd4, 0x51, 0x8b, 0xc7, 0x03,
]);

/// Summary of an incremental root scan.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ScanReport {
    pub root_id: String,
    pub scanned: u64,
    pub added: u64,
    pub updated: u64,
    pub skipped: u64,
    pub marked_missing: u64,
    pub root_offline: bool,
    pub errors: u64,
}

/// Returns true if `path` has a recognized video file extension.
pub fn is_video_file(path: &Path) -> bool {
    path.extension()
        .and_then(|e| e.to_str())
        .map(|ext| {
            let lower = ext.to_ascii_lowercase();
            VIDEO_EXTENSIONS.contains(&lower.as_str())
        })
        .unwrap_or(false)
}

/// Deterministic UUID v5 for a `(root_id, rel_path)` pair.
pub fn video_id_for(root_id: &str, rel_path: &str) -> String {
    let key = format!("{root_id}:{rel_path}");
    Uuid::new_v5(&VIDEO_ID_NAMESPACE, key.as_bytes()).to_string()
}

/// Derive a readable title from a video filename.
pub fn title_from_filename(file_name: &str) -> String {
    let stem = Path::new(file_name)
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or(file_name);
    let cleaned = stem
        .replace(['_', '.'], " ")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if cleaned.is_empty() {
        file_name.to_string()
    } else {
        cleaned
    }
}

/// Incrementally scan a single media root.
///
/// - Skips files whose `(mtime_secs, file_size)` match the existing DB row.
/// - Marks missing files `VideoAvailability::Missing` **only** when `root.online == true`.
/// - Never deletes video rows on drive disconnect.
pub async fn scan_root(db: &LibraryDb, root_id: &str) -> SpoolResult<ScanReport> {
    let roots = db.check_roots_online()?;
    let root = roots
        .into_iter()
        .find(|r| r.id == root_id)
        .ok_or_else(|| SpoolError::NotFound(format!("root {root_id}")))?;

    let mut report = ScanReport {
        root_id: root.id.clone(),
        ..Default::default()
    };

    if !root.online {
        debug!(root_id = %root.id, path = %root.path, "skipping scan: root is offline");
        report.root_offline = true;
        return Ok(report);
    }

    let root_path = Path::new(&root.path);
    let mut seen_rel_paths = HashSet::new();
    let now = now_secs();

    let walker = WalkDir::new(root_path)
        .follow_links(false)
        .into_iter()
        .filter_entry(|entry| {
            if entry.depth() == 0 {
                return true;
            }
            !entry
                .file_name()
                .to_str()
                .map(|s| s.starts_with('.'))
                .unwrap_or(false)
        });

    for entry in walker {
        let entry = match entry {
            Ok(e) => e,
            Err(err) => {
                warn!(root_id = %root.id, error = %err, "walkdir error during scan");
                report.errors += 1;
                continue;
            }
        };

        if !entry.file_type().is_file() {
            continue;
        }

        let abs_path = entry.path();
        if !is_video_file(abs_path) {
            continue;
        }

        let Ok(rel) = abs_path.strip_prefix(root_path) else {
            continue;
        };

        let rel_path = normalize_rel_path(rel);
        seen_rel_paths.insert(rel_path.clone());
        report.scanned += 1;

        let meta = match entry.metadata() {
            Ok(m) => m,
            Err(err) => {
                warn!(path = %abs_path.display(), error = %err, "failed to stat video file");
                report.errors += 1;
                continue;
            }
        };

        let file_size = meta.len();
        let mtime_secs = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0);

        if let Some(existing) = db.get_video_by_root_and_rel(&root.id, &rel_path)? {
            if existing.file_size == file_size && existing.mtime_secs == mtime_secs {
                if existing.availability != VideoAvailability::Available {
                    db.set_video_availability(&existing.id, VideoAvailability::Available)?;
                    report.updated += 1;
                } else {
                    report.skipped += 1;
                }
                continue;
            }

            // File changed on disk: re-probe and update while preserving user state.
            let probe = probe_file(abs_path).await;
            let file_name = entry.file_name().to_string_lossy().into_owned();
            let folder = parent_folder(&rel_path);
            let record = VideoRecord {
                id: existing.id,
                root_id: root.id.clone(),
                rel_path,
                folder,
                title: title_from_filename(&file_name),
                file_name,
                file_size,
                mtime_secs,
                duration_ms: probe.duration_ms,
                width: probe.width,
                height: probe.height,
                container: probe.container,
                video_codec: probe.video_codec,
                audio_codec: probe.audio_codec,
                needs_remux: probe.needs_remux,
                thumb_ready: false,
                favorite: existing.favorite,
                resume_ms: existing.resume_ms,
                last_played_at: existing.last_played_at,
                availability: VideoAvailability::Available,
                added_at: existing.added_at,
                updated_at: now,
            };
            db.upsert_video(&record)?;
            report.updated += 1;
        } else {
            // New video file.
            let probe = probe_file(abs_path).await;
            let file_name = entry.file_name().to_string_lossy().into_owned();
            let folder = parent_folder(&rel_path);
            let record = VideoRecord {
                id: video_id_for(&root.id, &rel_path),
                root_id: root.id.clone(),
                rel_path,
                folder,
                title: title_from_filename(&file_name),
                file_name,
                file_size,
                mtime_secs,
                duration_ms: probe.duration_ms,
                width: probe.width,
                height: probe.height,
                container: probe.container,
                video_codec: probe.video_codec,
                audio_codec: probe.audio_codec,
                needs_remux: probe.needs_remux,
                thumb_ready: false,
                favorite: false,
                resume_ms: 0,
                last_played_at: None,
                availability: VideoAvailability::Available,
                added_at: now,
                updated_at: now,
            };
            db.upsert_video(&record)?;
            report.added += 1;
        }
    }

    // Re-check online state before marking missing files (in case drive vanished mid-scan).
    let refreshed = db.check_roots_online()?;
    let still_online = refreshed
        .iter()
        .find(|r| r.id == root.id)
        .map(|r| r.online)
        .unwrap_or(false);

    if still_online {
        report.marked_missing = db.mark_missing_except(&root.id, &seen_rel_paths, now)?;
        db.set_root_last_scan(&root.id, now)?;
    } else {
        report.root_offline = true;
    }

    Ok(report)
}

/// Incrementally scan all registered media roots.
pub async fn scan_all(db: &LibraryDb) -> SpoolResult<Vec<ScanReport>> {
    let roots = db.check_roots_online()?;
    let mut reports = Vec::with_capacity(roots.len());
    for root in roots {
        let report = scan_root(db, &root.id).await?;
        reports.push(report);
    }
    Ok(reports)
}

fn normalize_rel_path(rel: &Path) -> String {
    rel.components()
        .map(|c| c.as_os_str().to_string_lossy())
        .collect::<Vec<_>>()
        .join("/")
}

fn parent_folder(rel_path: &str) -> String {
    match rel_path.rsplit_once('/') {
        Some((parent, _)) => parent.to_string(),
        None => String::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_expected_video_extensions() {
        for ext in VIDEO_EXTENSIONS {
            let p = format!("/tmp/sample.{ext}");
            assert!(is_video_file(Path::new(&p)), "expected .{ext} to match");
            let upper = format!("/tmp/SAMPLE.{}", ext.to_ascii_uppercase());
            assert!(
                is_video_file(Path::new(&upper)),
                "expected uppercase .{ext} to match"
            );
        }
        assert!(!is_video_file(Path::new("/tmp/notes.txt")));
        assert!(!is_video_file(Path::new("/tmp/image.webp")));
        assert!(!is_video_file(Path::new("/tmp/noext")));
    }

    #[test]
    fn title_cleans_separators() {
        assert_eq!(title_from_filename("My_Cool.Video.mp4"), "My Cool Video");
        assert_eq!(title_from_filename("solo.mkv"), "solo");
    }

    #[test]
    fn video_id_is_deterministic() {
        assert_eq!(
            video_id_for("root-1", "movies/a.mp4"),
            video_id_for("root-1", "movies/a.mp4")
        );
        assert_ne!(
            video_id_for("root-1", "movies/a.mp4"),
            video_id_for("root-1", "movies/b.mp4")
        );
    }
}
