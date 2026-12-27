use std::path::{Path, PathBuf};
use std::process::Command;

use spool_core::{LibraryQuery, UpdateVideoStateRequest, VideoAvailability};
use spool_index::{probe_file, scan_all, scan_root, thumbs_stats, LibraryDb, ThumbGenerator};
use uuid::Uuid;

struct TempDir(PathBuf);

impl TempDir {
    fn new(prefix: &str) -> Self {
        let dir = std::env::temp_dir().join(format!("spool-{prefix}-{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).expect("create tempdir");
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

fn generate_test_clip(out_path: &Path, duration_secs: u32) {
    if let Some(parent) = out_path.parent() {
        std::fs::create_dir_all(parent).unwrap();
    }
    let status = Command::new("ffmpeg")
        .args([
            "-y",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            &format!("testsrc=duration={duration_secs}:size=320x240:rate=15"),
            "-c:v",
            "libx264",
            "-pix_fmt",
            "yuv420p",
            "-movflags",
            "+faststart",
        ])
        .arg(out_path)
        .status()
        .expect("run ffmpeg to generate synthetic clip");
    assert!(
        status.success(),
        "ffmpeg failed generating {}",
        out_path.display()
    );
}

#[tokio::test]
async fn incremental_indexing_and_unchanged_skip() {
    let tmp = TempDir::new("inc");
    let db_path = tmp.path().join("library.db");
    let root_dir = tmp.path().join("media");
    std::fs::create_dir_all(root_dir.join("Movies")).unwrap();
    std::fs::create_dir_all(root_dir.join("Clips")).unwrap();

    // Dummy video files (ffprobe gracefully falls back for invalid bytes).
    std::fs::write(root_dir.join("Movies/alpha.mp4"), b"fake-mp4-data-1").unwrap();
    std::fs::write(root_dir.join("Clips/beta.mkv"), b"fake-mkv-data-22").unwrap();
    // Non-video file must be ignored.
    std::fs::write(root_dir.join("Movies/readme.txt"), b"ignore me").unwrap();

    let db = LibraryDb::open(&db_path).unwrap();
    let root = db.add_root(&root_dir, Some("Main Drive")).unwrap();
    assert!(root.online);

    // First scan: 2 added, 0 skipped.
    let r1 = scan_root(&db, &root.id).await.unwrap();
    assert_eq!(r1.added, 2);
    assert_eq!(r1.skipped, 0);
    assert_eq!(r1.marked_missing, 0);
    assert!(!r1.root_offline);

    // Second scan with no changes: 0 added, 2 skipped.
    let r2 = scan_root(&db, &root.id).await.unwrap();
    assert_eq!(r2.added, 0);
    assert_eq!(r2.updated, 0);
    assert_eq!(r2.skipped, 2);
    assert_eq!(r2.marked_missing, 0);

    // Add a third video and rescan: 1 added, 2 skipped.
    std::fs::write(root_dir.join("gamma.webm"), b"fake-webm-333").unwrap();
    let r3 = scan_all(&db).await.unwrap();
    assert_eq!(r3.len(), 1);
    assert_eq!(r3[0].added, 1);
    assert_eq!(r3[0].skipped, 2);

    let (count, bytes) = db.totals().unwrap();
    assert_eq!(count, 3);
    assert!(bytes > 0);
}

#[tokio::test]
async fn search_folders_sort_and_state_persistence() {
    let tmp = TempDir::new("query");
    let db = LibraryDb::open_in_memory().unwrap();
    let root_dir = tmp.path().join("media");
    std::fs::create_dir_all(root_dir.join("Vacation")).unwrap();
    std::fs::create_dir_all(root_dir.join("Work")).unwrap();

    std::fs::write(root_dir.join("Vacation/beach_sunset.mp4"), vec![1u8; 100]).unwrap();
    std::fs::write(root_dir.join("Vacation/mountain_hike.mp4"), vec![2u8; 300]).unwrap();
    std::fs::write(root_dir.join("Work/alpha_demo.mp4"), vec![3u8; 200]).unwrap();

    let root = db.add_root(&root_dir, Some("Library")).unwrap();
    scan_root(&db, &root.id).await.unwrap();

    // Folders summary.
    let folders = db.list_folders(Some(&root.id)).unwrap();
    assert_eq!(folders.len(), 2);
    assert_eq!(folders[0].folder, "Vacation");
    assert_eq!(folders[0].video_count, 2);
    assert_eq!(folders[0].total_bytes, 400);
    assert_eq!(folders[1].folder, "Work");
    assert_eq!(folders[1].video_count, 1);

    // Search query.
    let (hits, total) = db
        .query_videos(&LibraryQuery {
            since: None,
            root_id: None,
            folder: None,
            q: Some("sunset".into()),
            favorite: None,
            sort: None,
            limit: None,
            offset: None,
        })
        .unwrap();
    assert_eq!(total, 1);
    assert_eq!(hits[0].title, "beach sunset");

    // Sort by size desc.
    let (sorted, total_all) = db
        .query_videos(&LibraryQuery {
            since: None,
            root_id: Some(root.id.clone()),
            folder: None,
            q: None,
            favorite: None,
            sort: Some("size_desc".into()),
            limit: None,
            offset: None,
        })
        .unwrap();
    assert_eq!(total_all, 3);
    assert_eq!(sorted[0].file_name, "mountain_hike.mp4");
    assert_eq!(sorted[1].file_name, "alpha_demo.mp4");
    assert_eq!(sorted[2].file_name, "beach_sunset.mp4");

    // Update favorite & resume_ms and ensure persistence across rescan.
    let vid_id = hits[0].id.clone();
    let updated = db
        .update_video_state(
            &vid_id,
            &UpdateVideoStateRequest {
                favorite: Some(true),
                resume_ms: Some(42_500),
                last_played_at: Some(1_700_000_000),
            },
        )
        .unwrap();
    assert!(updated.favorite);
    assert_eq!(updated.resume_ms, 42_500);
    assert_eq!(updated.last_played_at, Some(1_700_000_000));

    // Modify file slightly so rescan triggers update path.
    std::fs::write(root_dir.join("Vacation/beach_sunset.mp4"), vec![9u8; 150]).unwrap();
    scan_root(&db, &root.id).await.unwrap();

    let after = db.get_video(&vid_id).unwrap().unwrap();
    assert!(after.favorite, "favorite must survive rescan");
    assert_eq!(after.resume_ms, 42_500, "resume_ms must survive rescan");
    assert_eq!(after.last_played_at, Some(1_700_000_000));

    // Filter favorites only.
    let (favs, fav_count) = db
        .query_videos(&LibraryQuery {
            since: None,
            root_id: None,
            folder: None,
            q: None,
            favorite: Some(true),
            sort: None,
            limit: None,
            offset: None,
        })
        .unwrap();
    assert_eq!(fav_count, 1);
    assert_eq!(favs[0].id, vid_id);
}

#[tokio::test]
async fn synthetic_ffmpeg_probe_and_thumbnail_generation() {
    let tmp = TempDir::new("ffmpeg");
    let clip_path = tmp.path().join("media/test_clip.mp4");
    let thumbs_dir = tmp.path().join("thumbs");
    generate_test_clip(&clip_path, 2);

    // Probe real clip.
    let probe = probe_file(&clip_path).await;
    assert_eq!(probe.container, "mp4");
    assert_eq!(probe.video_codec.as_deref(), Some("h264"));
    assert_eq!(probe.width, Some(320));
    assert_eq!(probe.height, Some(240));
    assert!(probe.duration_ms.unwrap_or(0) >= 1500);
    assert!(!probe.needs_remux);

    // Generate thumbnail.
    let generator = ThumbGenerator::with_default_concurrency(thumbs_dir.clone());
    let thumb_path = generator
        .ensure_thumb("vid-test-1", &clip_path, probe.duration_ms)
        .await
        .expect("thumbnail generation should succeed");
    assert!(thumb_path.exists());
    let meta1 = std::fs::metadata(&thumb_path).unwrap();
    assert!(meta1.len() > 0);

    // Calling again should skip regeneration and return existing file.
    let thumb_path_2 = generator
        .ensure_thumb("vid-test-1", &clip_path, probe.duration_ms)
        .await
        .unwrap();
    assert_eq!(thumb_path, thumb_path_2);

    let (t_count, t_bytes) = thumbs_stats(&thumbs_dir);
    assert_eq!(t_count, 1);
    assert_eq!(t_bytes, meta1.len());

    // Corrupt file should probe gracefully without panicking.
    let corrupt_path = tmp.path().join("media/corrupt.mp4");
    std::fs::write(&corrupt_path, b"not a real video").unwrap();
    let corrupt_probe = probe_file(&corrupt_path).await;
    assert_eq!(corrupt_probe.container, "mp4");
    assert!(corrupt_probe.needs_remux);
}

#[tokio::test]
async fn drive_disconnect_and_reconnect_preserves_all_state() {
    let tmp = TempDir::new("disconnect");
    let root_dir = tmp.path().join("removable");
    let moved_dir = tmp.path().join("removable_unplugged");
    std::fs::create_dir_all(&root_dir).unwrap();
    let clip = root_dir.join("favorite_movie.mp4");
    generate_test_clip(&clip, 2);

    let thumbs_dir = tmp.path().join("thumbs");
    let db = LibraryDb::open(&tmp.path().join("library.db")).unwrap();
    let root = db.add_root(&root_dir, Some("USB Drive")).unwrap();

    scan_root(&db, &root.id).await.unwrap();
    let (videos, total) = db
        .query_videos(&LibraryQuery {
            since: None,
            root_id: Some(root.id.clone()),
            folder: None,
            q: None,
            favorite: None,
            sort: None,
            limit: None,
            offset: None,
        })
        .unwrap();
    assert_eq!(total, 1);
    let vid_id = videos[0].id.clone();

    // Generate thumb and save favorite + resume_ms.
    let gen = ThumbGenerator::with_default_concurrency(thumbs_dir.clone());
    let thumb_path = gen
        .ensure_thumb(&vid_id, &clip, videos[0].duration_ms)
        .await
        .unwrap();
    db.mark_thumb_ready(&vid_id, true).unwrap();
    db.update_video_state(
        &vid_id,
        &UpdateVideoStateRequest {
            favorite: Some(true),
            resume_ms: Some(1_234),
            last_played_at: Some(1_700_000_123),
        },
    )
    .unwrap();

    // Simulate unplugging the drive by moving the root directory away.
    std::fs::rename(&root_dir, &moved_dir).unwrap();

    let checked = db.check_roots_online().unwrap();
    assert!(!checked[0].online, "root should be marked offline");

    // Scanning while offline must NOT delete rows or mark them Missing.
    let offline_scan = scan_root(&db, &root.id).await.unwrap();
    assert!(offline_scan.root_offline);
    assert_eq!(offline_scan.marked_missing, 0);

    let v_offline = db
        .get_video(&vid_id)
        .unwrap()
        .expect("row must NOT be deleted");
    assert_eq!(v_offline.availability, VideoAvailability::RootOffline);
    assert!(v_offline.favorite);
    assert_eq!(v_offline.resume_ms, 1_234);
    assert!(v_offline.thumb_ready);
    assert!(
        thumb_path.exists(),
        "thumbnail must NOT be deleted on disconnect"
    );

    // Simulate plugging the drive back in.
    std::fs::rename(&moved_dir, &root_dir).unwrap();

    let reconnected = db.check_roots_online().unwrap();
    assert!(reconnected[0].online, "root should be marked online again");

    let rescan = scan_root(&db, &root.id).await.unwrap();
    assert!(!rescan.root_offline);
    assert_eq!(
        rescan.skipped, 1,
        "unchanged file should be skipped on reconnect"
    );

    let v_online = db.get_video(&vid_id).unwrap().unwrap();
    assert_eq!(v_online.availability, VideoAvailability::Available);
    assert!(v_online.favorite);
    assert_eq!(v_online.resume_ms, 1_234);
    assert!(v_online.thumb_ready);
}

#[tokio::test]
async fn missing_marked_only_when_root_is_online() {
    let tmp = TempDir::new("missing");
    let root_dir = tmp.path().join("media");
    std::fs::create_dir_all(&root_dir).unwrap();
    std::fs::write(root_dir.join("keep.mp4"), b"keep-data").unwrap();
    std::fs::write(root_dir.join("gone.mp4"), b"gone-data").unwrap();

    let db = LibraryDb::open_in_memory().unwrap();
    let root = db.add_root(&root_dir, Some("Disk")).unwrap();
    scan_root(&db, &root.id).await.unwrap();

    // Remove one file while root remains online.
    std::fs::remove_file(root_dir.join("gone.mp4")).unwrap();

    let report = scan_root(&db, &root.id).await.unwrap();
    assert!(!report.root_offline);
    assert_eq!(report.marked_missing, 1);

    let gone = db
        .get_video_by_root_and_rel(&root.id, "gone.mp4")
        .unwrap()
        .expect("missing row must still exist");
    assert_eq!(gone.availability, VideoAvailability::Missing);

    let keep = db
        .get_video_by_root_and_rel(&root.id, "keep.mp4")
        .unwrap()
        .unwrap();
    assert_eq!(keep.availability, VideoAvailability::Available);
}
