use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};

use sha2::{Digest, Sha256};
use spool_core::{
    DeleteDuplicatesFailure, DeleteDuplicatesRequest, DeleteDuplicatesResponse, DuplicateFileEntry,
    DuplicateGroup, DuplicatesScanResponse, SpoolResult,
};
use tracing::warn;

use crate::LibraryDb;

const PARTIAL_HASH_CHUNK: u64 = 64 * 1024;
const PARTIAL_HASH_FULL_THRESHOLD: u64 = PARTIAL_HASH_CHUNK * 2;
const FULL_HASH_BUFFER: usize = 256 * 1024;

/// Scan all available indexed videos across online roots and detect exact byte-for-byte
/// duplicates using a three-stage pipeline:
/// 1. Group by `file_size > 0` (discarding unique sizes).
/// 2. Partial SHA-256 over first 64 KiB + last 64 KiB (or full file if <= 128 KiB).
/// 3. Full streaming SHA-256 (256 KiB buffer) over remaining candidates.
pub fn find_exact_duplicates(db: &LibraryDb) -> SpoolResult<DuplicatesScanResponse> {
    let entries = db.list_available_videos_for_duplicates()?;
    let total_videos_checked = entries.len() as u64;

    // Stage 1: Group by file_size > 0; skip unique sizes.
    let mut by_size: HashMap<u64, Vec<DuplicateFileEntry>> = HashMap::new();
    for (video, root) in entries {
        if video.file_size == 0 {
            continue;
        }
        let full_path = Path::new(&root.path).join(&video.rel_path);
        let entry = DuplicateFileEntry {
            video_id: video.id,
            root_id: root.id,
            root_label: root.label,
            title: video.title,
            file_name: video.file_name,
            rel_path: video.rel_path,
            full_path: full_path.to_string_lossy().into_owned(),
            file_size: video.file_size,
            mtime_secs: video.mtime_secs,
            duration_ms: video.duration_ms,
            width: video.width,
            height: video.height,
            container: video.container,
        };
        by_size.entry(entry.file_size).or_default().push(entry);
    }

    // Stage 2: Partial pre-hash for size buckets with > 1 candidate.
    let mut by_partial: HashMap<(u64, [u8; 32]), Vec<DuplicateFileEntry>> = HashMap::new();
    for (file_size, bucket) in by_size {
        if bucket.len() < 2 {
            continue;
        }
        for entry in bucket {
            match partial_sha256(Path::new(&entry.full_path)) {
                Ok(digest) => {
                    by_partial
                        .entry((file_size, digest))
                        .or_default()
                        .push(entry);
                }
                Err(err) => {
                    warn!(
                        path = %entry.full_path,
                        error = %err,
                        "skipping unreadable file during partial duplicate hash"
                    );
                }
            }
        }
    }

    // Stage 3: Full streaming SHA-256 for partial-hash buckets with > 1 candidate.
    let mut by_full: HashMap<String, Vec<DuplicateFileEntry>> = HashMap::new();
    for (_key, bucket) in by_partial {
        if bucket.len() < 2 {
            continue;
        }
        for entry in bucket {
            match full_sha256_hex(Path::new(&entry.full_path)) {
                Ok(sha_hex) => {
                    by_full.entry(sha_hex).or_default().push(entry);
                }
                Err(err) => {
                    warn!(
                        path = %entry.full_path,
                        error = %err,
                        "skipping unreadable file during full duplicate hash"
                    );
                }
            }
        }
    }

    let mut groups: Vec<DuplicateGroup> = Vec::new();
    let mut extra_copies = 0u64;
    let mut reclaimable_bytes = 0u64;

    for (sha256_hex, mut items) in by_full {
        if items.len() < 2 {
            continue;
        }
        items.sort_by(|a, b| {
            a.mtime_secs
                .cmp(&b.mtime_secs)
                .then_with(|| a.full_path.cmp(&b.full_path))
        });

        let file_size = items[0].file_size;
        let duration_ms = items.iter().find_map(|i| i.duration_ms);
        let width = items.iter().find_map(|i| i.width);
        let height = items.iter().find_map(|i| i.height);
        let extras = (items.len() - 1) as u64;
        extra_copies = extra_copies.saturating_add(extras);
        reclaimable_bytes = reclaimable_bytes.saturating_add(extras.saturating_mul(file_size));

        groups.push(DuplicateGroup {
            sha256_hex,
            file_size,
            duration_ms,
            width,
            height,
            items,
        });
    }

    groups.sort_by(|a, b| {
        let ra = ((a.items.len() - 1) as u64).saturating_mul(a.file_size);
        let rb = ((b.items.len() - 1) as u64).saturating_mul(b.file_size);
        rb.cmp(&ra).then_with(|| a.sha256_hex.cmp(&b.sha256_hex))
    });

    Ok(DuplicatesScanResponse {
        total_videos_checked,
        groups,
        extra_copies,
        reclaimable_bytes,
    })
}

/// Delete the requested duplicate video files (moving to the OS trash when `move_to_trash` is
/// `true`), remove their DB rows, and delete cached thumbnails.
pub fn delete_duplicate_videos(
    db: &LibraryDb,
    thumbs_dir: &Path,
    req: &DeleteDuplicatesRequest,
) -> SpoolResult<DeleteDuplicatesResponse> {
    let mut seen = HashSet::new();
    let mut deleted_ids = Vec::new();
    let mut freed_bytes = 0u64;
    let mut failed = Vec::new();

    for raw_id in &req.video_ids {
        let video_id = raw_id.trim();
        if video_id.is_empty() || !seen.insert(video_id.to_string()) {
            continue;
        }

        let (video, root, canonical_file) = match db.resolve_video_path(video_id) {
            Ok(resolved) => resolved,
            Err(err) => {
                failed.push(DeleteDuplicatesFailure {
                    video_id: video_id.to_string(),
                    error: err.to_string(),
                });
                continue;
            }
        };

        let canonical_root = match fs::canonicalize(&root.path) {
            Ok(p) => p,
            Err(err) => {
                failed.push(DeleteDuplicatesFailure {
                    video_id: video_id.to_string(),
                    error: format!("cannot access media root: {err}"),
                });
                continue;
            }
        };

        if canonical_file == canonical_root || !canonical_file.starts_with(&canonical_root) {
            failed.push(DeleteDuplicatesFailure {
                video_id: video_id.to_string(),
                error: "refusing to delete path outside its media root".to_string(),
            });
            continue;
        }

        if !canonical_file.is_file() {
            failed.push(DeleteDuplicatesFailure {
                video_id: video_id.to_string(),
                error: "target path is not a regular file".to_string(),
            });
            continue;
        }

        let remove_result = if req.move_to_trash {
            move_to_trash(&canonical_file)
        } else {
            fs::remove_file(&canonical_file)
                .map_err(|e| format!("failed to permanently delete file: {e}"))
        };

        if let Err(err) = remove_result {
            failed.push(DeleteDuplicatesFailure {
                video_id: video_id.to_string(),
                error: err,
            });
            continue;
        }

        if let Err(err) = db.delete_video(video_id) {
            failed.push(DeleteDuplicatesFailure {
                video_id: video_id.to_string(),
                error: format!("file deleted, but failed to remove DB entry: {err}"),
            });
            continue;
        }

        let thumb_path = thumbs_dir.join(format!("{video_id}.webp"));
        if thumb_path.exists() {
            let _ = fs::remove_file(&thumb_path);
        }

        deleted_ids.push(video_id.to_string());
        freed_bytes = freed_bytes.saturating_add(video.file_size);
    }

    Ok(DeleteDuplicatesResponse {
        deleted_ids,
        freed_bytes,
        used_trash: req.move_to_trash,
        failed,
    })
}

fn partial_sha256(path: &Path) -> std::io::Result<[u8; 32]> {
    let mut file = File::open(path)?;
    let len = file.metadata()?.len();
    let mut hasher = Sha256::new();

    if len <= PARTIAL_HASH_FULL_THRESHOLD {
        let mut buf = Vec::with_capacity(len as usize);
        file.read_to_end(&mut buf)?;
        hasher.update(&buf);
    } else {
        let mut head = vec![0u8; PARTIAL_HASH_CHUNK as usize];
        file.read_exact(&mut head)?;
        hasher.update(&head);

        file.seek(SeekFrom::End(-(PARTIAL_HASH_CHUNK as i64)))?;
        let mut tail = vec![0u8; PARTIAL_HASH_CHUNK as usize];
        file.read_exact(&mut tail)?;
        hasher.update(&tail);
    }

    Ok(hasher.finalize().into())
}

fn full_sha256_hex(path: &Path) -> std::io::Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; FULL_HASH_BUFFER];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

#[cfg(target_os = "linux")]
fn move_to_trash(path: &Path) -> Result<(), String> {
    use std::process::Command;

    if let Ok(status) = Command::new("gio").args(["trash", "--"]).arg(path).status() {
        if status.success() {
            return Ok(());
        }
    }

    move_to_freedesktop_trash(path)
}

#[cfg(target_os = "linux")]
fn move_to_freedesktop_trash(path: &Path) -> Result<(), String> {
    let trash_dir = freedesktop_trash_dir()?;
    let files_dir = trash_dir.join("files");
    let info_dir = trash_dir.join("info");
    fs::create_dir_all(&files_dir).map_err(|e| {
        format!(
            "failed to create trash files dir {}: {e}",
            files_dir.display()
        )
    })?;
    fs::create_dir_all(&info_dir).map_err(|e| {
        format!(
            "failed to create trash info dir {}: {e}",
            info_dir.display()
        )
    })?;

    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("file");
    let unique_name = unique_trash_name(&files_dir, &info_dir, file_name);
    let dest_file = files_dir.join(&unique_name);
    let info_file = info_dir.join(format!("{unique_name}.trashinfo"));

    let abs_path = path.to_string_lossy();
    let encoded_path = percent_encode_trash_path(&abs_path);
    let deletion_date = chrono::Local::now().format("%Y-%m-%dT%H:%M:%S").to_string();
    let trashinfo = format!("[Trash Info]\nPath={encoded_path}\nDeletionDate={deletion_date}\n");

    fs::write(&info_file, trashinfo.as_bytes())
        .map_err(|e| format!("failed to write trash info {}: {e}", info_file.display()))?;

    if let Err(rename_err) = fs::rename(path, &dest_file) {
        if rename_err.raw_os_error() == Some(18) {
            // Cross-device link (EXDEV): copy then remove original.
            if let Err(copy_err) = fs::copy(path, &dest_file) {
                let _ = fs::remove_file(&dest_file);
                let _ = fs::remove_file(&info_file);
                return Err(format!("failed to copy file to trash: {copy_err}"));
            }
            if let Err(rm_err) = fs::remove_file(path) {
                let _ = fs::remove_file(&dest_file);
                let _ = fs::remove_file(&info_file);
                return Err(format!(
                    "copied to trash but failed to remove original file: {rm_err}"
                ));
            }
        } else {
            let _ = fs::remove_file(&info_file);
            return Err(format!("failed to move file to trash: {rename_err}"));
        }
    }

    Ok(())
}

#[cfg(target_os = "linux")]
fn freedesktop_trash_dir() -> Result<PathBuf, String> {
    if let Some(xdg) = std::env::var_os("XDG_DATA_HOME").filter(|v| !v.is_empty()) {
        return Ok(PathBuf::from(xdg).join("Trash"));
    }
    let home = std::env::var_os("HOME")
        .filter(|v| !v.is_empty())
        .ok_or_else(|| {
            "cannot locate Trash directory (HOME and XDG_DATA_HOME unset)".to_string()
        })?;
    Ok(PathBuf::from(home)
        .join(".local")
        .join("share")
        .join("Trash"))
}

#[cfg(any(target_os = "linux", target_os = "macos"))]
fn unique_trash_name(files_dir: &Path, info_dir: &Path, original: &str) -> String {
    let candidate = files_dir.join(original);
    let info_candidate = info_dir.join(format!("{original}.trashinfo"));
    if !candidate.exists() && !info_candidate.exists() {
        return original.to_string();
    }

    let path = Path::new(original);
    let stem = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or(original);
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| format!(".{e}"))
        .unwrap_or_default();

    for idx in 1..10_000u32 {
        let name = format!("{stem}_{idx}{ext}");
        let f = files_dir.join(&name);
        let i = info_dir.join(format!("{name}.trashinfo"));
        if !f.exists() && !i.exists() {
            return name;
        }
    }

    format!("{stem}_{}{ext}", uuid::Uuid::new_v4().simple())
}

#[cfg(target_os = "linux")]
fn percent_encode_trash_path(path: &str) -> String {
    let mut out = String::with_capacity(path.len());
    for byte in path.bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'.' | b'_' | b'~' | b'/') {
            out.push(byte as char);
        } else {
            out.push_str(&format!("%{byte:02X}"));
        }
    }
    out
}

#[cfg(target_os = "windows")]
fn move_to_trash(path: &Path) -> Result<(), String> {
    use std::process::Command;

    let script = "Add-Type -AssemblyName Microsoft.VisualBasic; [Microsoft.VisualBasic.FileIO.FileSystem]::DeleteFile($env:SPOOL_DEL_PATH, 'OnlyErrorDialogs', 'SendToRecycleBin')";
    let status = Command::new("powershell")
        .args(["-NoProfile", "-NonInteractive", "-Command", script])
        .env("SPOOL_DEL_PATH", path)
        .status()
        .map_err(|e| format!("failed to invoke PowerShell to move file to Recycle Bin: {e}"))?;

    if status.success() {
        Ok(())
    } else {
        Err(format!(
            "PowerShell Recycle Bin deletion exited with status {status}"
        ))
    }
}

#[cfg(target_os = "macos")]
fn move_to_trash(path: &Path) -> Result<(), String> {
    let home = std::env::var_os("HOME")
        .filter(|v| !v.is_empty())
        .ok_or_else(|| "cannot locate macOS Trash directory (HOME unset)".to_string())?;
    let trash_dir = PathBuf::from(home).join(".Trash");
    fs::create_dir_all(&trash_dir)
        .map_err(|e| format!("failed to access {}: {e}", trash_dir.display()))?;

    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("file");
    let unique_name = unique_trash_name(&trash_dir, &trash_dir, file_name);
    let dest = trash_dir.join(unique_name);

    if let Err(rename_err) = fs::rename(path, &dest) {
        fs::copy(path, &dest).map_err(|copy_err| {
            format!("failed to move file to Trash ({rename_err}; copy fallback: {copy_err})")
        })?;
        fs::remove_file(path).map_err(|rm_err| {
            let _ = fs::remove_file(&dest);
            format!("copied to Trash but failed to remove original file: {rm_err}")
        })?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Utc;
    use spool_core::{VideoAvailability, VideoRecord};
    use std::io::Write;
    use uuid::Uuid;

    fn make_temp_dir(prefix: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("{prefix}_{}", Uuid::new_v4().simple()));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn insert_video(
        db: &LibraryDb,
        root_id: &str,
        rel_path: &str,
        size: u64,
        mtime_secs: i64,
    ) -> String {
        let now = Utc::now().timestamp();
        let id = Uuid::new_v4().to_string();
        let file_name = Path::new(rel_path)
            .file_name()
            .unwrap()
            .to_string_lossy()
            .into_owned();
        let rec = VideoRecord {
            id: id.clone(),
            root_id: root_id.to_string(),
            rel_path: rel_path.to_string(),
            folder: String::new(),
            title: file_name.clone(),
            file_name,
            file_size: size,
            mtime_secs,
            duration_ms: Some(12_000),
            width: Some(1920),
            height: Some(1080),
            container: "mp4".to_string(),
            video_codec: Some("h264".to_string()),
            audio_codec: Some("aac".to_string()),
            needs_remux: false,
            thumb_ready: true,
            favorite: false,
            resume_ms: 0,
            last_played_at: None,
            availability: VideoAvailability::Available,
            added_at: now,
            updated_at: now,
        };
        db.upsert_video(&rec).unwrap();
        id
    }

    #[test]
    fn finds_exact_duplicates_and_ignores_same_size_different_bytes_and_uniques() {
        let root_dir = make_temp_dir("spool_dup_scan");
        let db = LibraryDb::open_in_memory().unwrap();
        let root = db.add_root(&root_dir, Some("TestRoot")).unwrap();

        let dup_content = b"exact-duplicate-video-payload-123456";
        let same_size_diff = b"EXACT-duplicate-video-payload-123456";
        let unique_content = b"completely-unique-content";

        fs::write(root_dir.join("dup_old.mp4"), dup_content).unwrap();
        fs::write(root_dir.join("dup_new.mp4"), dup_content).unwrap();
        fs::write(root_dir.join("same_size.mp4"), same_size_diff).unwrap();
        fs::write(root_dir.join("unique.mp4"), unique_content).unwrap();

        let id_old = insert_video(&db, &root.id, "dup_old.mp4", dup_content.len() as u64, 100);
        let id_new = insert_video(&db, &root.id, "dup_new.mp4", dup_content.len() as u64, 200);
        insert_video(
            &db,
            &root.id,
            "same_size.mp4",
            same_size_diff.len() as u64,
            150,
        );
        insert_video(
            &db,
            &root.id,
            "unique.mp4",
            unique_content.len() as u64,
            120,
        );

        let res = find_exact_duplicates(&db).unwrap();
        assert_eq!(res.total_videos_checked, 4);
        assert_eq!(res.groups.len(), 1);
        assert_eq!(res.extra_copies, 1);
        assert_eq!(res.reclaimable_bytes, dup_content.len() as u64);

        let group = &res.groups[0];
        assert_eq!(group.items.len(), 2);
        assert_eq!(group.items[0].video_id, id_old);
        assert_eq!(group.items[1].video_id, id_new);

        let _ = fs::remove_dir_all(&root_dir);
    }

    #[test]
    fn finds_large_file_duplicates_via_partial_and_full_hash() {
        let root_dir = make_temp_dir("spool_dup_large");
        let db = LibraryDb::open_in_memory().unwrap();
        let root = db.add_root(&root_dir, Some("LargeRoot")).unwrap();

        let size = 200 * 1024;
        let a = vec![0xAAu8; size];
        let b = vec![0xAAu8; size];
        let mut c = vec![0xAAu8; size];
        // c shares first 64 KiB and last 64 KiB with a/b, differs only in middle.
        c[100 * 1024] = 0xBB;
        File::create(root_dir.join("a.mp4"))
            .unwrap()
            .write_all(&a)
            .unwrap();
        File::create(root_dir.join("b.mp4"))
            .unwrap()
            .write_all(&b)
            .unwrap();
        File::create(root_dir.join("c.mp4"))
            .unwrap()
            .write_all(&c)
            .unwrap();

        let id_a = insert_video(&db, &root.id, "a.mp4", size as u64, 10);
        let id_b = insert_video(&db, &root.id, "b.mp4", size as u64, 20);
        insert_video(&db, &root.id, "c.mp4", size as u64, 15);

        let res = find_exact_duplicates(&db).unwrap();
        assert_eq!(res.groups.len(), 1);
        assert_eq!(res.groups[0].items.len(), 2);
        let ids: Vec<&str> = res.groups[0]
            .items
            .iter()
            .map(|i| i.video_id.as_str())
            .collect();
        assert_eq!(ids, vec![id_a.as_str(), id_b.as_str()]);

        let _ = fs::remove_dir_all(&root_dir);
    }

    #[test]
    fn delete_removes_selected_file_db_row_and_thumb_while_keeping_copy() {
        let root_dir = make_temp_dir("spool_dup_del");
        let thumbs_dir = make_temp_dir("spool_dup_thumbs");
        let db = LibraryDb::open_in_memory().unwrap();
        let root = db.add_root(&root_dir, Some("DelRoot")).unwrap();

        let payload = b"duplicate-content-to-delete";
        let keep_path = root_dir.join("keep.mp4");
        let del_path = root_dir.join("delete_me.mp4");
        fs::write(&keep_path, payload).unwrap();
        fs::write(&del_path, payload).unwrap();

        let keep_id = insert_video(&db, &root.id, "keep.mp4", payload.len() as u64, 100);
        let del_id = insert_video(&db, &root.id, "delete_me.mp4", payload.len() as u64, 200);

        let keep_thumb = thumbs_dir.join(format!("{keep_id}.webp"));
        let del_thumb = thumbs_dir.join(format!("{del_id}.webp"));
        fs::write(&keep_thumb, b"keep-thumb").unwrap();
        fs::write(&del_thumb, b"del-thumb").unwrap();

        let resp = delete_duplicate_videos(
            &db,
            &thumbs_dir,
            &DeleteDuplicatesRequest {
                video_ids: vec![del_id.clone(), del_id.clone()],
                move_to_trash: false,
            },
        )
        .unwrap();

        assert_eq!(resp.deleted_ids, vec![del_id.clone()]);
        assert_eq!(resp.freed_bytes, payload.len() as u64);
        assert!(!resp.used_trash);
        assert!(resp.failed.is_empty());

        assert!(!del_path.exists());
        assert!(db.get_video(&del_id).unwrap().is_none());
        assert!(!del_thumb.exists());

        assert!(keep_path.exists());
        assert!(db.get_video(&keep_id).unwrap().is_some());
        assert!(keep_thumb.exists());

        let _ = fs::remove_dir_all(&root_dir);
        let _ = fs::remove_dir_all(&thumbs_dir);
    }
}
