use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use chrono::Utc;
use rusqlite::{params, Connection, OptionalExtension, Row};
use spool_core::{
    ArchiveCheckResult, ArchiveFileFingerprint, FolderSummary, LibraryQuery, MediaRoot, SpoolError,
    SpoolResult, UpdateVideoStateRequest, VideoAvailability, VideoRecord,
};
use uuid::Uuid;

use crate::volume::detect_volume_id;

const SCHEMA_VERSION: i64 = 2;

const UPSERT_VIDEO_SQL: &str = "INSERT INTO videos (
    id, root_id, rel_path, folder, title, file_name,
    file_size, mtime_secs, duration_ms, width, height,
    container, video_codec, audio_codec, needs_remux,
    thumb_ready, favorite, resume_ms, last_played_at,
    availability, added_at, updated_at
 ) VALUES (
    ?1, ?2, ?3, ?4, ?5, ?6,
    ?7, ?8, ?9, ?10, ?11,
    ?12, ?13, ?14, ?15,
    ?16, ?17, ?18, ?19,
    ?20, ?21, ?22
 )
 ON CONFLICT(root_id, rel_path) DO UPDATE SET
    folder = excluded.folder,
    title = excluded.title,
    file_name = excluded.file_name,
    file_size = excluded.file_size,
    mtime_secs = excluded.mtime_secs,
    duration_ms = excluded.duration_ms,
    width = excluded.width,
    height = excluded.height,
    container = excluded.container,
    video_codec = excluded.video_codec,
    audio_codec = excluded.audio_codec,
    needs_remux = excluded.needs_remux,
    thumb_ready = excluded.thumb_ready,
    availability = excluded.availability,
    updated_at = excluded.updated_at";

/// Lightweight metadata snapshot loaded once per root during incremental scans.
#[derive(Debug, Clone)]
pub struct ExistingFileMeta {
    pub id: String,
    pub file_size: u64,
    pub mtime_secs: i64,
    pub availability: VideoAvailability,
    pub favorite: bool,
    pub resume_ms: u64,
    pub last_played_at: Option<i64>,
    pub added_at: i64,
}

/// Thread-safe SQLite WAL database storing media roots, indexed videos, and settings.
#[derive(Clone)]
pub struct LibraryDb {
    conn: Arc<Mutex<Connection>>,
}

impl LibraryDb {
    /// Open (or create) a SQLite database at `path` in WAL mode and apply migrations.
    pub fn open(path: &Path) -> SpoolResult<Self> {
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        let conn = Connection::open(path).map_err(db_err)?;
        Self::init_conn(conn)
    }

    /// Open an in-memory SQLite database (primarily for tests).
    pub fn open_in_memory() -> SpoolResult<Self> {
        let conn = Connection::open_in_memory().map_err(db_err)?;
        Self::init_conn(conn)
    }

    fn init_conn(conn: Connection) -> SpoolResult<Self> {
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA synchronous = NORMAL;
             PRAGMA foreign_keys = ON;
             PRAGMA busy_timeout = 5000;",
        )
        .map_err(db_err)?;

        migrate(&conn)?;

        Ok(Self {
            conn: Arc::new(Mutex::new(conn)),
        })
    }

    fn lock(&self) -> SpoolResult<std::sync::MutexGuard<'_, Connection>> {
        self.conn
            .lock()
            .map_err(|_| SpoolError::Database("database mutex poisoned".into()))
    }

    /// Register a media root directory. If the same path already exists, returns
    /// the existing record (updating its label if explicitly supplied).
    pub fn add_root(&self, path: &Path, label: Option<&str>) -> SpoolResult<MediaRoot> {
        let canonical = std::fs::canonicalize(path).map_err(|e| {
            SpoolError::InvalidPath(format!("cannot access '{}': {e}", path.display()))
        })?;
        if !canonical.is_dir() {
            return Err(SpoolError::InvalidPath(format!(
                "'{}' is not a directory",
                canonical.display()
            )));
        }

        let path_str = canonical.to_string_lossy().into_owned();
        let default_label = canonical
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| path_str.clone());
        let volume_id = detect_volume_id(&canonical);
        let now = now_secs();

        let conn = self.lock()?;

        let existing_id: Option<String> = conn
            .query_selector(
                "SELECT id FROM media_roots WHERE path = ?1",
                params![path_str],
            )
            .map_err(db_err)?;

        if let Some(id) = existing_id {
            if let Some(l) = label.filter(|s| !s.trim().is_empty()) {
                conn.execute(
                    "UPDATE media_roots SET label = ?1, volume_id = COALESCE(?2, volume_id), online = 1 WHERE id = ?3",
                    params![l.trim(), volume_id, id],
                )
                .map_err(db_err)?;
            } else {
                conn.execute(
                    "UPDATE media_roots SET volume_id = COALESCE(?1, volume_id), online = 1 WHERE id = ?2",
                    params![volume_id, id],
                )
                .map_err(db_err)?;
            }
            return query_root_by_id(&conn, &id)?
                .ok_or_else(|| SpoolError::NotFound(format!("root {id}")));
        }

        let id = Uuid::new_v4().to_string();
        let final_label = label
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned)
            .unwrap_or(default_label);

        conn.execute(
            "INSERT INTO media_roots (id, path, label, volume_id, online, last_scan_at, created_at)
             VALUES (?1, ?2, ?3, ?4, 1, NULL, ?5)",
            params![id, path_str, final_label, volume_id, now],
        )
        .map_err(db_err)?;

        query_root_by_id(&conn, &id)?.ok_or_else(|| SpoolError::NotFound(format!("root {id}")))
    }

    /// Explicitly remove a media root and its video rows (never called automatically on disconnect).
    pub fn remove_root(&self, root_id: &str) -> SpoolResult<bool> {
        let conn = self.lock()?;
        let changed = conn
            .execute("DELETE FROM media_roots WHERE id = ?1", params![root_id])
            .map_err(db_err)?;
        Ok(changed > 0)
    }

    pub fn get_root(&self, root_id: &str) -> SpoolResult<Option<MediaRoot>> {
        let conn = self.lock()?;
        query_root_by_id(&conn, root_id)
    }

    pub fn list_roots(&self) -> SpoolResult<Vec<MediaRoot>> {
        let conn = self.lock()?;
        query_all_roots(&conn)
    }

    /// Verify every registered media root's online status.
    ///
    /// Flips unplugged/missing (or volume-ID-mismatched) roots to `online = false`
    /// and sets their videos' `availability` to `RootOffline` **without ever deleting
    /// video rows, favorites, `resume_ms`, or thumbnails**. When a root returns, flips
    /// `online = true` and restores `RootOffline` rows back to `Available`.
    pub fn check_roots_online(&self) -> SpoolResult<Vec<MediaRoot>> {
        let conn = self.lock()?;
        let roots = query_all_roots(&conn)?;
        let now = now_secs();

        for root in roots {
            let is_online = is_root_currently_online(&root);
            if is_online != root.online {
                if is_online {
                    conn.execute(
                        "UPDATE media_roots SET online = 1 WHERE id = ?1",
                        params![root.id],
                    )
                    .map_err(db_err)?;
                    conn.execute(
                        "UPDATE videos SET availability = 'available', updated_at = ?1
                         WHERE root_id = ?2 AND availability = 'root_offline'",
                        params![now, root.id],
                    )
                    .map_err(db_err)?;
                } else {
                    conn.execute(
                        "UPDATE media_roots SET online = 0 WHERE id = ?1",
                        params![root.id],
                    )
                    .map_err(db_err)?;
                    conn.execute(
                        "UPDATE videos SET availability = 'root_offline', updated_at = ?1
                         WHERE root_id = ?2 AND availability != 'root_offline'",
                        params![now, root.id],
                    )
                    .map_err(db_err)?;
                }
            }
        }

        query_all_roots(&conn)
    }

    pub fn set_root_last_scan(&self, root_id: &str, timestamp: i64) -> SpoolResult<()> {
        let conn = self.lock()?;
        conn.execute(
            "UPDATE media_roots SET last_scan_at = ?1 WHERE id = ?2",
            params![timestamp, root_id],
        )
        .map_err(db_err)?;
        Ok(())
    }

    pub fn get_video(&self, video_id: &str) -> SpoolResult<Option<VideoRecord>> {
        let conn = self.lock()?;
        conn.query_row(
            &format!("{VIDEO_SELECT} WHERE id = ?1"),
            params![video_id],
            row_to_video,
        )
        .optional()
        .map_err(db_err)
    }

    pub fn get_video_by_root_and_rel(
        &self,
        root_id: &str,
        rel_path: &str,
    ) -> SpoolResult<Option<VideoRecord>> {
        let conn = self.lock()?;
        conn.query_row(
            &format!("{VIDEO_SELECT} WHERE root_id = ?1 AND rel_path = ?2"),
            params![root_id, rel_path],
            row_to_video,
        )
        .optional()
        .map_err(db_err)
    }

    /// Resolve a video's absolute path on disk, rejecting offline roots and traversal.
    pub fn resolve_video_path(
        &self,
        video_id: &str,
    ) -> SpoolResult<(VideoRecord, MediaRoot, PathBuf)> {
        let conn = self.lock()?;
        let video = conn
            .query_row(
                &format!("{VIDEO_SELECT} WHERE id = ?1"),
                params![video_id],
                row_to_video,
            )
            .optional()
            .map_err(db_err)?
            .ok_or_else(|| SpoolError::NotFound(format!("video {video_id}")))?;

        let root = query_root_by_id(&conn, &video.root_id)?
            .ok_or_else(|| SpoolError::NotFound(format!("root {}", video.root_id)))?;

        if !root.online || video.availability == VideoAvailability::RootOffline {
            return Err(SpoolError::RootOffline);
        }

        let root_path = Path::new(&root.path);
        let candidate = root_path.join(&video.rel_path);
        let canonical_root =
            std::fs::canonicalize(root_path).map_err(|_| SpoolError::RootOffline)?;
        let canonical_file = std::fs::canonicalize(&candidate)
            .map_err(|_| SpoolError::NotFound(video.rel_path.clone()))?;

        if !canonical_file.starts_with(&canonical_root) {
            return Err(SpoolError::PathTraversal);
        }

        Ok((video, root, canonical_file))
    }

    /// Load lightweight metadata for every video currently indexed under `root_id`
    /// in a single SQL query, keyed by `rel_path`.
    pub fn list_root_file_meta(
        &self,
        root_id: &str,
    ) -> SpoolResult<HashMap<String, ExistingFileMeta>> {
        let conn = self.lock()?;
        let mut stmt = conn
            .prepare(
                "SELECT rel_path, id, file_size, mtime_secs, availability,
                        favorite, resume_ms, last_played_at, added_at
                 FROM videos
                 WHERE root_id = ?1",
            )
            .map_err(db_err)?;

        let rows = stmt
            .query_map(params![root_id], |row| {
                let rel_path: String = row.get(0)?;
                let file_size: i64 = row.get(2)?;
                let availability_str: String = row.get(4)?;
                let favorite: i64 = row.get(5)?;
                let resume_ms: i64 = row.get(6)?;
                Ok((
                    rel_path,
                    ExistingFileMeta {
                        id: row.get(1)?,
                        file_size: file_size.max(0) as u64,
                        mtime_secs: row.get(3)?,
                        availability: str_to_availability(&availability_str),
                        favorite: favorite != 0,
                        resume_ms: resume_ms.max(0) as u64,
                        last_played_at: row.get(7)?,
                        added_at: row.get(8)?,
                    },
                ))
            })
            .map_err(db_err)?;

        let mut map = HashMap::new();
        for row in rows {
            let (rel_path, meta) = row.map_err(db_err)?;
            map.insert(rel_path, meta);
        }
        Ok(map)
    }

    /// Insert or update a video record while preserving user state
    /// (`favorite`, `resume_ms`, `last_played_at`, `added_at`).
    pub fn upsert_video(&self, v: &VideoRecord) -> SpoolResult<()> {
        let conn = self.lock()?;
        conn.execute(
            UPSERT_VIDEO_SQL,
            params![
                v.id,
                v.root_id,
                v.rel_path,
                v.folder,
                v.title,
                v.file_name,
                v.file_size as i64,
                v.mtime_secs,
                v.duration_ms.map(|d| d as i64),
                v.width.map(|w| w as i64),
                v.height.map(|h| h as i64),
                v.container,
                v.video_codec,
                v.audio_codec,
                v.needs_remux as i64,
                v.thumb_ready as i64,
                v.favorite as i64,
                v.resume_ms as i64,
                v.last_played_at,
                availability_to_str(&v.availability),
                v.added_at,
                v.updated_at,
            ],
        )
        .map_err(db_err)?;
        Ok(())
    }

    /// Insert or update a batch of video records inside a single `BEGIN IMMEDIATE` transaction,
    /// rolling back if any statement fails.
    pub fn upsert_videos_batch(&self, records: &[VideoRecord]) -> SpoolResult<()> {
        if records.is_empty() {
            return Ok(());
        }
        let conn = self.lock()?;
        conn.execute_batch("BEGIN IMMEDIATE").map_err(db_err)?;

        let result = (|| -> SpoolResult<()> {
            let mut stmt = conn.prepare(UPSERT_VIDEO_SQL).map_err(db_err)?;
            for v in records {
                stmt.execute(params![
                    v.id,
                    v.root_id,
                    v.rel_path,
                    v.folder,
                    v.title,
                    v.file_name,
                    v.file_size as i64,
                    v.mtime_secs,
                    v.duration_ms.map(|d| d as i64),
                    v.width.map(|w| w as i64),
                    v.height.map(|h| h as i64),
                    v.container,
                    v.video_codec,
                    v.audio_codec,
                    v.needs_remux as i64,
                    v.thumb_ready as i64,
                    v.favorite as i64,
                    v.resume_ms as i64,
                    v.last_played_at,
                    availability_to_str(&v.availability),
                    v.added_at,
                    v.updated_at,
                ])
                .map_err(db_err)?;
            }
            Ok(())
        })();

        match result {
            Ok(()) => {
                if let Err(err) = conn.execute_batch("COMMIT") {
                    let _ = conn.execute_batch("ROLLBACK");
                    return Err(db_err(err));
                }
                Ok(())
            }
            Err(err) => {
                let _ = conn.execute_batch("ROLLBACK");
                Err(err)
            }
        }
    }

    /// Flip a video's availability back to `available` (e.g. when an unchanged file is seen again).
    pub fn set_video_availability(
        &self,
        video_id: &str,
        availability: VideoAvailability,
    ) -> SpoolResult<()> {
        let conn = self.lock()?;
        conn.execute(
            "UPDATE videos SET availability = ?1, updated_at = ?2 WHERE id = ?3",
            params![availability_to_str(&availability), now_secs(), video_id],
        )
        .map_err(db_err)?;
        Ok(())
    }

    /// Flip multiple videos' availability back to `available` inside a single SQLite transaction.
    pub fn set_videos_available_batch(&self, ids: &[String]) -> SpoolResult<()> {
        if ids.is_empty() {
            return Ok(());
        }
        let conn = self.lock()?;
        let now = now_secs();
        conn.execute_batch("BEGIN IMMEDIATE").map_err(db_err)?;

        let result = (|| -> SpoolResult<()> {
            let mut stmt = conn
                .prepare(
                    "UPDATE videos SET availability = 'available', updated_at = ?1 WHERE id = ?2",
                )
                .map_err(db_err)?;
            for id in ids {
                stmt.execute(params![now, id]).map_err(db_err)?;
            }
            Ok(())
        })();

        match result {
            Ok(()) => {
                if let Err(err) = conn.execute_batch("COMMIT") {
                    let _ = conn.execute_batch("ROLLBACK");
                    return Err(db_err(err));
                }
                Ok(())
            }
            Err(err) => {
                let _ = conn.execute_batch("ROLLBACK");
                Err(err)
            }
        }
    }

    /// Mark videos under `root_id` that were NOT observed during a scan as `Missing`.
    /// ONLY runs when `media_roots.online == 1`. Never deletes rows.
    pub fn mark_missing_except(
        &self,
        root_id: &str,
        seen_rel_paths: &HashSet<String>,
        now: i64,
    ) -> SpoolResult<u64> {
        let conn = self.lock()?;
        let online: Option<i64> = conn
            .query_row(
                "SELECT online FROM media_roots WHERE id = ?1",
                params![root_id],
                |r| r.get(0),
            )
            .optional()
            .map_err(db_err)?;

        if online != Some(1) {
            return Ok(0);
        }

        let mut stmt = conn
            .prepare(
                "SELECT id, rel_path FROM videos
                 WHERE root_id = ?1 AND availability = 'available'",
            )
            .map_err(db_err)?;

        let to_mark: Vec<String> = stmt
            .query_map(params![root_id], |row| {
                let id: String = row.get(0)?;
                let rel: String = row.get(1)?;
                Ok((id, rel))
            })
            .map_err(db_err)?
            .filter_map(|r| r.ok())
            .filter(|(_, rel)| !seen_rel_paths.contains(rel))
            .map(|(id, _)| id)
            .collect();
        drop(stmt);

        let mut count = 0u64;
        for id in to_mark {
            count += conn
                .execute(
                    "UPDATE videos SET availability = 'missing', updated_at = ?1 WHERE id = ?2",
                    params![now, id],
                )
                .map_err(db_err)? as u64;
        }

        Ok(count)
    }

    pub fn mark_thumb_ready(&self, video_id: &str, ready: bool) -> SpoolResult<()> {
        let conn = self.lock()?;
        conn.execute(
            "UPDATE videos SET thumb_ready = ?1, updated_at = ?2 WHERE id = ?3",
            params![ready as i64, now_secs(), video_id],
        )
        .map_err(db_err)?;
        Ok(())
    }

    pub fn update_video_state(
        &self,
        video_id: &str,
        req: &UpdateVideoStateRequest,
    ) -> SpoolResult<VideoRecord> {
        let conn = self.lock()?;
        let now = now_secs();

        let existing = conn
            .query_row(
                &format!("{VIDEO_SELECT} WHERE id = ?1"),
                params![video_id],
                row_to_video,
            )
            .optional()
            .map_err(db_err)?
            .ok_or_else(|| SpoolError::NotFound(format!("video {video_id}")))?;

        let favorite = req.favorite.unwrap_or(existing.favorite);
        let resume_ms = req.resume_ms.unwrap_or(existing.resume_ms);
        let last_played_at = req.last_played_at.or(existing.last_played_at);

        conn.execute(
            "UPDATE videos SET favorite = ?1, resume_ms = ?2, last_played_at = ?3, updated_at = ?4
             WHERE id = ?5",
            params![
                favorite as i64,
                resume_ms as i64,
                last_played_at,
                now,
                video_id
            ],
        )
        .map_err(db_err)?;

        conn.query_row(
            &format!("{VIDEO_SELECT} WHERE id = ?1"),
            params![video_id],
            row_to_video,
        )
        .map_err(db_err)
    }

    /// Query videos with optional filters, search, sorting, and pagination.
    /// Returns `(matching_page, total_matching_count)`.
    pub fn query_videos(&self, query: &LibraryQuery) -> SpoolResult<(Vec<VideoRecord>, u64)> {
        let conn = self.lock()?;

        let mut clauses: Vec<String> = Vec::new();
        let mut bind: Vec<rusqlite::types::Value> = Vec::new();

        if let Some(since) = query.since {
            clauses.push("updated_at >= ?".into());
            bind.push(rusqlite::types::Value::Integer(since));
        }
        if let Some(ref root_id) = query.root_id {
            clauses.push("root_id = ?".into());
            bind.push(rusqlite::types::Value::Text(root_id.clone()));
        }
        if let Some(ref folder) = query.folder {
            clauses.push("folder = ?".into());
            bind.push(rusqlite::types::Value::Text(folder.clone()));
        }
        if let Some(fav) = query.favorite {
            clauses.push("favorite = ?".into());
            bind.push(rusqlite::types::Value::Integer(fav as i64));
        }
        if let Some(ref q) = query.q {
            let trimmed = q.trim();
            if !trimmed.is_empty() {
                let pattern = format!("%{}%", trimmed.to_lowercase());
                clauses.push(
                    "(LOWER(title) LIKE ? OR LOWER(file_name) LIKE ? OR LOWER(folder) LIKE ?)"
                        .into(),
                );
                bind.push(rusqlite::types::Value::Text(pattern.clone()));
                bind.push(rusqlite::types::Value::Text(pattern.clone()));
                bind.push(rusqlite::types::Value::Text(pattern));
            }
        }

        let where_sql = if clauses.is_empty() {
            String::new()
        } else {
            format!(" WHERE {}", clauses.join(" AND "))
        };

        let count_sql = format!("SELECT COUNT(*) FROM videos{where_sql}");
        let total: i64 = conn
            .query_row(
                &count_sql,
                rusqlite::params_from_iter(bind.iter().cloned()),
                |r| r.get(0),
            )
            .map_err(db_err)?;

        let order_sql = match query.sort.as_deref() {
            Some("title") | Some("title_asc") => "LOWER(title) ASC, file_name ASC",
            Some("title_desc") => "LOWER(title) DESC, file_name DESC",
            Some("added") | Some("added_desc") | Some("recent") => "added_at DESC, id ASC",
            Some("added_asc") => "added_at ASC, id ASC",
            Some("mtime") | Some("mtime_desc") => "mtime_secs DESC, id ASC",
            Some("mtime_asc") => "mtime_secs ASC, id ASC",
            Some("size") | Some("size_desc") => "file_size DESC, id ASC",
            Some("size_asc") => "file_size ASC, id ASC",
            Some("duration") | Some("duration_desc") => "COALESCE(duration_ms, 0) DESC, id ASC",
            Some("duration_asc") => "COALESCE(duration_ms, 0) ASC, id ASC",
            Some("last_played") => "COALESCE(last_played_at, 0) DESC, updated_at DESC",
            _ => "LOWER(title) ASC, file_name ASC",
        };

        let mut sql = format!("{VIDEO_SELECT}{where_sql} ORDER BY {order_sql}");
        let mut page_bind = bind;

        if let Some(limit) = query.limit {
            sql.push_str(" LIMIT ?");
            page_bind.push(rusqlite::types::Value::Integer(limit as i64));
            if let Some(offset) = query.offset {
                sql.push_str(" OFFSET ?");
                page_bind.push(rusqlite::types::Value::Integer(offset as i64));
            }
        } else if let Some(offset) = query.offset {
            sql.push_str(" LIMIT -1 OFFSET ?");
            page_bind.push(rusqlite::types::Value::Integer(offset as i64));
        }

        let mut stmt = conn.prepare(&sql).map_err(db_err)?;
        let rows = stmt
            .query_map(rusqlite::params_from_iter(page_bind), row_to_video)
            .map_err(db_err)?;

        let mut videos = Vec::new();
        for r in rows {
            videos.push(r.map_err(db_err)?);
        }

        Ok((videos, total.max(0) as u64))
    }

    pub fn list_folders(&self, root_id: Option<&str>) -> SpoolResult<Vec<FolderSummary>> {
        let conn = self.lock()?;
        let sql = if root_id.is_some() {
            "SELECT v.root_id, v.folder, COUNT(*), COALESCE(SUM(v.file_size), 0), r.online
             FROM videos v
             JOIN media_roots r ON r.id = v.root_id
             WHERE v.root_id = ?1
             GROUP BY v.root_id, v.folder, r.online
             ORDER BY LOWER(v.folder) ASC"
        } else {
            "SELECT v.root_id, v.folder, COUNT(*), COALESCE(SUM(v.file_size), 0), r.online
             FROM videos v
             JOIN media_roots r ON r.id = v.root_id
             GROUP BY v.root_id, v.folder, r.online
             ORDER BY r.label ASC, LOWER(v.folder) ASC"
        };

        let mut stmt = conn.prepare(sql).map_err(db_err)?;
        let map_row = |row: &Row<'_>| {
            let count: i64 = row.get(2)?;
            let bytes: i64 = row.get(3)?;
            let online: i64 = row.get(4)?;
            Ok(FolderSummary {
                root_id: row.get(0)?,
                folder: row.get(1)?,
                video_count: count.max(0) as u64,
                total_bytes: bytes.max(0) as u64,
                online: online != 0,
            })
        };

        let rows = if let Some(rid) = root_id {
            stmt.query_map(params![rid], map_row).map_err(db_err)?
        } else {
            stmt.query_map([], map_row).map_err(db_err)?
        };

        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(db_err)?);
        }
        Ok(out)
    }

    pub fn list_videos_needing_thumbs(
        &self,
        limit: usize,
    ) -> SpoolResult<Vec<(VideoRecord, PathBuf)>> {
        let conn = self.lock()?;
        let mut stmt = conn
            .prepare(
                "SELECT v.id, v.root_id, v.rel_path, v.folder, v.title, v.file_name,
                        v.file_size, v.mtime_secs, v.duration_ms, v.width, v.height,
                        v.container, v.video_codec, v.audio_codec, v.needs_remux,
                        v.thumb_ready, v.favorite, v.resume_ms, v.last_played_at,
                        v.availability, v.added_at, v.updated_at, r.path
                 FROM videos v
                 JOIN media_roots r ON r.id = v.root_id
                 WHERE r.online = 1 AND v.availability = 'available' AND v.thumb_ready = 0
                 ORDER BY v.added_at DESC
                 LIMIT ?1",
            )
            .map_err(db_err)?;

        let rows = stmt
            .query_map(params![limit as i64], |row| {
                let video = row_to_video(row)?;
                let root_path: String = row.get(22)?;
                Ok((video, PathBuf::from(root_path)))
            })
            .map_err(db_err)?;

        let mut out = Vec::new();
        for r in rows {
            let (video, root_path) = r.map_err(db_err)?;
            let full = root_path.join(&video.rel_path);
            out.push((video, full));
        }
        Ok(out)
    }

    /// Return all available videos joined with their online media root for duplicate scanning.
    pub fn list_available_videos_for_duplicates(
        &self,
    ) -> SpoolResult<Vec<(VideoRecord, MediaRoot)>> {
        let conn = self.lock()?;
        let mut stmt = conn
            .prepare(
                "SELECT v.id, v.root_id, v.rel_path, v.folder, v.title, v.file_name,
                        v.file_size, v.mtime_secs, v.duration_ms, v.width, v.height,
                        v.container, v.video_codec, v.audio_codec, v.needs_remux,
                        v.thumb_ready, v.favorite, v.resume_ms, v.last_played_at,
                        v.availability, v.added_at, v.updated_at,
                        r.id, r.path, r.label, r.volume_id, r.online, r.last_scan_at, r.created_at
                 FROM videos v
                 JOIN media_roots r ON r.id = v.root_id
                 WHERE r.online = 1 AND v.availability = 'available'
                 ORDER BY v.file_size DESC, v.id ASC",
            )
            .map_err(db_err)?;

        let rows = stmt
            .query_map([], |row| {
                let video = row_to_video(row)?;
                let online: i64 = row.get(26)?;
                let root = MediaRoot {
                    id: row.get(22)?,
                    path: row.get(23)?,
                    label: row.get(24)?,
                    volume_id: row.get(25)?,
                    online: online != 0,
                    video_count: 0,
                    total_bytes: 0,
                    last_scan_at: row.get(27)?,
                    created_at: row.get(28)?,
                };
                Ok((video, root))
            })
            .map_err(db_err)?;

        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(db_err)?);
        }
        Ok(out)
    }

    /// Permanently delete a single video row from the index (returns `true` if a row was removed).
    pub fn delete_video(&self, video_id: &str) -> SpoolResult<bool> {
        let conn = self.lock()?;
        let changed = conn
            .execute("DELETE FROM videos WHERE id = ?1", params![video_id])
            .map_err(db_err)?;
        Ok(changed > 0)
    }

    /// Return `(total_videos, total_bytes)` across all non-missing indexed entries.
    pub fn totals(&self) -> SpoolResult<(u64, u64)> {
        let conn = self.lock()?;
        let (count, bytes): (i64, i64) = conn
            .query_row(
                "SELECT COUNT(*), COALESCE(SUM(file_size), 0) FROM videos WHERE availability != 'missing'",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .map_err(db_err)?;
        Ok((count.max(0) as u64, bytes.max(0) as u64))
    }

    pub fn get_setting(&self, key: &str) -> SpoolResult<Option<String>> {
        let conn = self.lock()?;
        conn.query_row(
            "SELECT value FROM settings WHERE key = ?1",
            params![key],
            |r| r.get(0),
        )
        .optional()
        .map_err(db_err)
    }

    pub fn set_setting(&self, key: &str, value: &str) -> SpoolResult<()> {
        let conn = self.lock()?;
        conn.execute(
            "INSERT INTO settings (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )
        .map_err(db_err)?;
        Ok(())
    }

    /// Check whether each file fingerprint's SHA-256 already has a verified archive receipt
    /// (case-insensitive hex lookup).
    pub fn check_archive_receipts(
        &self,
        files: &[ArchiveFileFingerprint],
    ) -> SpoolResult<Vec<ArchiveCheckResult>> {
        let conn = self.lock()?;
        let mut results = Vec::with_capacity(files.len());

        for file in files {
            let sha_lower = file.sha256_hex.to_ascii_lowercase();
            let existing_video_id: Option<String> = conn
                .query_row(
                    "SELECT video_id FROM archive_receipts WHERE LOWER(sha256_hex) = ?1",
                    params![sha_lower],
                    |r| r.get(0),
                )
                .optional()
                .map_err(db_err)?;

            results.push(ArchiveCheckResult {
                file_name: file.file_name.clone(),
                sha256_hex: sha_lower,
                already_archived: existing_video_id.is_some(),
                existing_video_id,
            });
        }

        Ok(results)
    }

    /// Record a SHA-256 verified Phone-to-PC archive receipt.
    pub fn insert_archive_receipt(
        &self,
        sha256_hex: &str,
        root_id: &str,
        rel_path: &str,
        file_size: u64,
        video_id: &str,
    ) -> SpoolResult<()> {
        let conn = self.lock()?;
        let sha_lower = sha256_hex.to_ascii_lowercase();
        let archived_at = now_secs();
        conn.execute(
            "INSERT INTO archive_receipts (
                sha256_hex, root_id, rel_path, file_size, video_id, archived_at
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(sha256_hex) DO UPDATE SET
                root_id = excluded.root_id,
                rel_path = excluded.rel_path,
                file_size = excluded.file_size,
                video_id = excluded.video_id,
                archived_at = excluded.archived_at",
            params![
                sha_lower,
                root_id,
                rel_path,
                file_size as i64,
                video_id,
                archived_at
            ],
        )
        .map_err(db_err)?;
        Ok(())
    }
}

trait QuerySelectorExt {
    fn query_selector(
        &self,
        sql: &str,
        params: impl rusqlite::Params,
    ) -> rusqlite::Result<Option<String>>;
}

impl QuerySelectorExt for Connection {
    fn query_selector(
        &self,
        sql: &str,
        params: impl rusqlite::Params,
    ) -> rusqlite::Result<Option<String>> {
        self.query_row(sql, params, |r| r.get(0)).optional()
    }
}

fn migrate(conn: &Connection) -> SpoolResult<()> {
    let version: i64 = conn
        .query_row("PRAGMA user_version", [], |r| r.get(0))
        .map_err(db_err)?;

    if version < 1 {
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS media_roots (
                id TEXT PRIMARY KEY,
                path TEXT NOT NULL UNIQUE,
                label TEXT NOT NULL,
                volume_id TEXT,
                online INTEGER NOT NULL DEFAULT 1,
                last_scan_at INTEGER,
                created_at INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS videos (
                id TEXT PRIMARY KEY,
                root_id TEXT NOT NULL REFERENCES media_roots(id) ON DELETE CASCADE,
                rel_path TEXT NOT NULL,
                folder TEXT NOT NULL,
                title TEXT NOT NULL,
                file_name TEXT NOT NULL,
                file_size INTEGER NOT NULL,
                mtime_secs INTEGER NOT NULL,
                duration_ms INTEGER,
                width INTEGER,
                height INTEGER,
                container TEXT NOT NULL,
                video_codec TEXT,
                audio_codec TEXT,
                needs_remux INTEGER NOT NULL DEFAULT 0,
                thumb_ready INTEGER NOT NULL DEFAULT 0,
                favorite INTEGER NOT NULL DEFAULT 0,
                resume_ms INTEGER NOT NULL DEFAULT 0,
                last_played_at INTEGER,
                availability TEXT NOT NULL DEFAULT 'available',
                added_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                UNIQUE(root_id, rel_path)
            );

            CREATE INDEX IF NOT EXISTS idx_videos_root_id ON videos(root_id);
            CREATE INDEX IF NOT EXISTS idx_videos_folder ON videos(folder);
            CREATE INDEX IF NOT EXISTS idx_videos_updated_at ON videos(updated_at);
            CREATE INDEX IF NOT EXISTS idx_videos_favorite ON videos(favorite);
            CREATE INDEX IF NOT EXISTS idx_videos_availability ON videos(availability);

            CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );",
        )
        .map_err(db_err)?;

        conn.pragma_update(None, "user_version", 1)
            .map_err(db_err)?;
    }

    if version < 2 {
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS archive_receipts (
                sha256_hex TEXT PRIMARY KEY,
                root_id TEXT NOT NULL,
                rel_path TEXT NOT NULL,
                file_size INTEGER NOT NULL,
                video_id TEXT NOT NULL,
                archived_at INTEGER NOT NULL
            );",
        )
        .map_err(db_err)?;

        conn.pragma_update(None, "user_version", SCHEMA_VERSION)
            .map_err(db_err)?;
    }

    Ok(())
}

fn is_root_currently_online(root: &MediaRoot) -> bool {
    let p = Path::new(&root.path);
    if !p.exists() || !p.is_dir() {
        return false;
    }
    if let Some(ref recorded_vol) = root.volume_id {
        if let Some(current_vol) = detect_volume_id(p) {
            if &current_vol != recorded_vol {
                return false;
            }
        }
    }
    true
}

const ROOT_SELECT: &str = "
    SELECT r.id, r.path, r.label, r.volume_id, r.online,
           COUNT(v.id), COALESCE(SUM(v.file_size), 0),
           r.last_scan_at, r.created_at
    FROM media_roots r
    LEFT JOIN videos v ON v.root_id = r.id
";

fn query_root_by_id(conn: &Connection, id: &str) -> SpoolResult<Option<MediaRoot>> {
    conn.query_row(
        &format!("{ROOT_SELECT} WHERE r.id = ?1 GROUP BY r.id"),
        params![id],
        row_to_root,
    )
    .optional()
    .map_err(db_err)
}

fn query_all_roots(conn: &Connection) -> SpoolResult<Vec<MediaRoot>> {
    let mut stmt = conn
        .prepare(&format!(
            "{ROOT_SELECT} GROUP BY r.id ORDER BY r.created_at ASC, r.label ASC"
        ))
        .map_err(db_err)?;

    let rows = stmt.query_map([], row_to_root).map_err(db_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(db_err)?);
    }
    Ok(out)
}

fn row_to_root(row: &Row<'_>) -> rusqlite::Result<MediaRoot> {
    let online: i64 = row.get(4)?;
    let count: i64 = row.get(5)?;
    let bytes: i64 = row.get(6)?;
    Ok(MediaRoot {
        id: row.get(0)?,
        path: row.get(1)?,
        label: row.get(2)?,
        volume_id: row.get(3)?,
        online: online != 0,
        video_count: count.max(0) as u64,
        total_bytes: bytes.max(0) as u64,
        last_scan_at: row.get(7)?,
        created_at: row.get(8)?,
    })
}

const VIDEO_SELECT: &str = "
    SELECT id, root_id, rel_path, folder, title, file_name,
           file_size, mtime_secs, duration_ms, width, height,
           container, video_codec, audio_codec, needs_remux,
           thumb_ready, favorite, resume_ms, last_played_at,
           availability, added_at, updated_at
    FROM videos
";

fn row_to_video(row: &Row<'_>) -> rusqlite::Result<VideoRecord> {
    let file_size: i64 = row.get(6)?;
    let duration_ms: Option<i64> = row.get(8)?;
    let width: Option<i64> = row.get(9)?;
    let height: Option<i64> = row.get(10)?;
    let needs_remux: i64 = row.get(14)?;
    let thumb_ready: i64 = row.get(15)?;
    let favorite: i64 = row.get(16)?;
    let resume_ms: i64 = row.get(17)?;
    let availability_str: String = row.get(19)?;

    Ok(VideoRecord {
        id: row.get(0)?,
        root_id: row.get(1)?,
        rel_path: row.get(2)?,
        folder: row.get(3)?,
        title: row.get(4)?,
        file_name: row.get(5)?,
        file_size: file_size.max(0) as u64,
        mtime_secs: row.get(7)?,
        duration_ms: duration_ms.map(|d| d.max(0) as u64),
        width: width.map(|w| w.max(0) as u32),
        height: height.map(|h| h.max(0) as u32),
        container: row.get(11)?,
        video_codec: row.get(12)?,
        audio_codec: row.get(13)?,
        needs_remux: needs_remux != 0,
        thumb_ready: thumb_ready != 0,
        favorite: favorite != 0,
        resume_ms: resume_ms.max(0) as u64,
        last_played_at: row.get(18)?,
        availability: str_to_availability(&availability_str),
        added_at: row.get(20)?,
        updated_at: row.get(21)?,
    })
}

fn availability_to_str(a: &VideoAvailability) -> &'static str {
    match a {
        VideoAvailability::Available => "available",
        VideoAvailability::RootOffline => "root_offline",
        VideoAvailability::Missing => "missing",
    }
}

fn str_to_availability(s: &str) -> VideoAvailability {
    match s {
        "root_offline" => VideoAvailability::RootOffline,
        "missing" => VideoAvailability::Missing,
        _ => VideoAvailability::Available,
    }
}

fn db_err(e: rusqlite::Error) -> SpoolError {
    SpoolError::Database(e.to_string())
}

pub(crate) fn now_secs() -> i64 {
    Utc::now().timestamp()
}
