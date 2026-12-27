use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;

use spool_core::{SpoolError, SpoolResult};
use tokio::process::Command;
use tokio::sync::Semaphore;
use tracing::debug;

pub const DEFAULT_THUMB_CONCURRENCY: usize = 2;

/// Bounded-concurrency thumbnail generator producing WebP thumbnails (with
/// fallback to JPEG/PNG when `libwebp` is unavailable or fails).
#[derive(Clone)]
pub struct ThumbGenerator {
    thumbs_dir: PathBuf,
    semaphore: Arc<Semaphore>,
}

impl ThumbGenerator {
    pub fn new(thumbs_dir: PathBuf, max_concurrency: usize) -> Self {
        let permits = max_concurrency.max(1);
        Self {
            thumbs_dir,
            semaphore: Arc::new(Semaphore::new(permits)),
        }
    }

    pub fn with_default_concurrency(thumbs_dir: PathBuf) -> Self {
        let concurrency = std::thread::available_parallelism()
            .map(|n| (n.get() / 4).clamp(2, 4))
            .unwrap_or(4);
        Self::new(thumbs_dir, concurrency)
    }

    pub fn thumbs_dir(&self) -> &Path {
        &self.thumbs_dir
    }

    /// Generate a thumbnail for `video_id` if one does not already exist on disk.
    /// Returns the path to the thumbnail file (`.webp`, `.jpg`, or `.png`).
    pub async fn ensure_thumb(
        &self,
        video_id: &str,
        video_path: &Path,
        duration_ms: Option<u64>,
    ) -> SpoolResult<PathBuf> {
        if let Some(existing) = existing_thumb_path(&self.thumbs_dir, video_id) {
            return Ok(existing);
        }

        let _permit = self
            .semaphore
            .acquire()
            .await
            .map_err(|_| SpoolError::MediaTool("thumbnail semaphore closed".into()))?;

        // Re-check after acquiring the semaphore in case another task generated it.
        if let Some(existing) = existing_thumb_path(&self.thumbs_dir, video_id) {
            return Ok(existing);
        }

        std::fs::create_dir_all(&self.thumbs_dir)?;

        let seek_secs = compute_seek_secs(duration_ms);
        let seek_str = format!("{seek_secs:.2}");

        // 1. Primary: WebP
        let webp_out = self.thumbs_dir.join(format!("{video_id}.webp"));
        if run_ffmpeg_thumb(
            video_path,
            &seek_str,
            &["-c:v", "libwebp", "-quality", "75"],
            &webp_out,
        )
        .await
        {
            return Ok(webp_out);
        }

        // 2. Fallback: JPEG
        let jpg_out = self.thumbs_dir.join(format!("{video_id}.jpg"));
        if run_ffmpeg_thumb(video_path, &seek_str, &["-q:v", "4"], &jpg_out).await {
            return Ok(jpg_out);
        }

        // 3. Fallback: PNG
        let png_out = self.thumbs_dir.join(format!("{video_id}.png"));
        if run_ffmpeg_thumb(video_path, &seek_str, &[], &png_out).await {
            return Ok(png_out);
        }

        // Retry at t=0 in case the seek landed past the end of a very short clip.
        if seek_secs > 0.0
            && run_ffmpeg_thumb(
                video_path,
                "0",
                &["-c:v", "libwebp", "-quality", "75"],
                &webp_out,
            )
            .await
        {
            return Ok(webp_out);
        }

        Err(SpoolError::MediaTool(format!(
            "failed to generate thumbnail for {}",
            video_path.display()
        )))
    }
}

/// Returns the path to an already-generated thumbnail if present and non-empty.
pub fn existing_thumb_path(thumbs_dir: &Path, video_id: &str) -> Option<PathBuf> {
    for ext in ["webp", "jpg", "png"] {
        let p = thumbs_dir.join(format!("{video_id}.{ext}"));
        if let Ok(meta) = std::fs::metadata(&p) {
            if meta.is_file() && meta.len() > 0 {
                return Some(p);
            }
        }
    }
    None
}

/// Returns `(file_count, total_bytes)` for all files inside `thumbs_dir`.
pub fn thumbs_stats(thumbs_dir: &Path) -> (u64, u64) {
    let Ok(entries) = std::fs::read_dir(thumbs_dir) else {
        return (0, 0);
    };
    let mut count = 0u64;
    let mut total_bytes = 0u64;
    for entry in entries.flatten() {
        if let Ok(meta) = entry.metadata() {
            if meta.is_file() {
                count += 1;
                total_bytes += meta.len();
            }
        }
    }
    (count, total_bytes)
}

fn compute_seek_secs(duration_ms: Option<u64>) -> f64 {
    match duration_ms {
        Some(ms) if ms > 0 => {
            let secs = ms as f64 / 1000.0;
            (secs * 0.1).clamp(0.1, 60.0).min((secs - 0.1).max(0.0))
        }
        _ => 1.0,
    }
}

async fn run_ffmpeg_thumb(input: &Path, seek: &str, codec_args: &[&str], output: &Path) -> bool {
    let mut cmd = Command::new("ffmpeg");
    cmd.args(["-y", "-v", "error", "-ss", seek, "-i"])
        .arg(input)
        .args(["-frames:v", "1", "-vf", "scale=320:-2"])
        .args(codec_args)
        .arg(output)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped());

    match cmd.output().await {
        Ok(out) if out.status.success() => {
            if std::fs::metadata(output)
                .map(|m| m.len() > 0)
                .unwrap_or(false)
            {
                true
            } else {
                let _ = std::fs::remove_file(output);
                false
            }
        }
        Ok(out) => {
            let stderr = String::from_utf8_lossy(&out.stderr);
            debug!(
                input = %input.display(),
                output = %output.display(),
                stderr = %stderr.trim(),
                "ffmpeg thumbnail attempt failed"
            );
            let _ = std::fs::remove_file(output);
            false
        }
        Err(err) => {
            debug!(error = %err, "failed to spawn ffmpeg for thumbnail");
            false
        }
    }
}
