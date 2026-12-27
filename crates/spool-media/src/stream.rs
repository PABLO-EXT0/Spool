use std::io::SeekFrom;
use std::path::Path;
use std::pin::Pin;
use std::process::Stdio;
use std::task::{Context, Poll};
use std::time::UNIX_EPOCH;

use axum::body::Body;
use axum::http::{header, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use sha2::{Digest, Sha256};
use spool_core::{SpoolError, SpoolResult};
use tokio::fs::File;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncSeekExt, ReadBuf, Take};
use tokio::process::{Child, Command};
use tokio_util::io::ReaderStream;

use crate::range::parse_range_header;
use crate::tracker::{StreamGuard, StreamTracker};

const STREAM_CHUNK_SIZE: usize = 64 * 1024;

/// Guesses the MIME type for a media file path, falling back to `application/octet-stream`.
pub fn guess_content_type(path: &Path) -> String {
    mime_guess::from_path(path)
        .first_or_octet_stream()
        .essence_str()
        .to_string()
}

/// Computes a deterministic ETag from file metadata without reading file contents.
pub fn compute_etag(path: &Path, meta: &std::fs::Metadata) -> String {
    let mut hasher = Sha256::new();
    if let Some(name) = path.file_name().and_then(|n| n.to_str()) {
        hasher.update(name.as_bytes());
    }
    hasher.update(b":");
    hasher.update(meta.len().to_le_bytes());
    if let Ok(mtime) = meta.modified() {
        if let Ok(dur) = mtime.duration_since(UNIX_EPOCH) {
            hasher.update(dur.as_secs().to_le_bytes());
            hasher.update(dur.subsec_nanos().to_le_bytes());
        }
    }
    let digest = hasher.finalize();
    format!("\"{}\"", hex::encode(&digest[..12]))
}

struct TrackedFileReader {
    inner: Take<File>,
    tracker: StreamTracker,
    stream_id: String,
    _guard: StreamGuard,
}

impl AsyncRead for TrackedFileReader {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<std::io::Result<()>> {
        let before = buf.filled().len();
        let poll = Pin::new(&mut self.inner).poll_read(cx, buf);
        if let Poll::Ready(Ok(())) = &poll {
            let after = buf.filled().len();
            if after > before {
                self.tracker
                    .add_bytes(&self.stream_id, (after - before) as u64);
            }
        }
        poll
    }
}

struct TrackedChildReader<R> {
    reader: R,
    _child: Child,
    tracker: StreamTracker,
    stream_id: String,
    _guard: StreamGuard,
}

impl<R: AsyncRead + Unpin> AsyncRead for TrackedChildReader<R> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<std::io::Result<()>> {
        let before = buf.filled().len();
        let poll = Pin::new(&mut self.reader).poll_read(cx, buf);
        if let Poll::Ready(Ok(())) = &poll {
            let after = buf.filled().len();
            if after > before {
                self.tracker
                    .add_bytes(&self.stream_id, (after - before) as u64);
            }
        }
        poll
    }
}

/// Streams a local file with HTTP Range (`206 Partial Content`) support.
///
/// Never loads the whole file into memory; reads in bounded chunks and updates
/// `bytes_sent` in `tracker` as bytes are sent. Drops the stream guard when the
/// response body completes or the client disconnects.
pub async fn stream_file_response(
    path: &Path,
    range_header: Option<&str>,
    content_type: &str,
    tracker: StreamTracker,
    stream_id: String,
) -> Response {
    let mut file = match File::open(path).await {
        Ok(f) => f,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            return (StatusCode::NOT_FOUND, "video file not found").into_response();
        }
        Err(e) => {
            tracing::warn!(error = %e, path = %path.display(), "failed to open video file");
            return (StatusCode::INTERNAL_SERVER_ERROR, "failed to open file").into_response();
        }
    };

    let meta = match file.metadata().await {
        Ok(m) => m,
        Err(e) => {
            tracing::warn!(error = %e, path = %path.display(), "failed to stat video file");
            return (StatusCode::INTERNAL_SERVER_ERROR, "failed to stat file").into_response();
        }
    };

    let total_len = meta.len();
    let etag = compute_etag(path, &meta);

    let parsed_range = match range_header {
        Some(raw) => match parse_range_header(raw, total_len) {
            Ok(r) => r,
            Err(SpoolError::RangeNotSatisfiable) => {
                let mut resp = Response::new(Body::empty());
                *resp.status_mut() = StatusCode::RANGE_NOT_SATISFIABLE;
                let headers = resp.headers_mut();
                headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
                if let Ok(v) = HeaderValue::from_str(&format!("bytes */{total_len}")) {
                    headers.insert(header::CONTENT_RANGE, v);
                }
                return resp;
            }
            Err(_) => return StatusCode::BAD_REQUEST.into_response(),
        },
        None => None,
    };

    let (status, start, len) = match parsed_range {
        Some((start, end)) => {
            if let Err(e) = file.seek(SeekFrom::Start(start)).await {
                tracing::warn!(error = %e, path = %path.display(), start, "failed to seek video file");
                return (StatusCode::INTERNAL_SERVER_ERROR, "failed to seek file").into_response();
            }
            (StatusCode::PARTIAL_CONTENT, start, end - start + 1)
        }
        None => (StatusCode::OK, 0, total_len),
    };

    let guard = tracker.attach_guard(stream_id.clone());
    let reader = TrackedFileReader {
        inner: file.take(len),
        tracker,
        stream_id,
        _guard: guard,
    };
    let stream = ReaderStream::with_capacity(reader, STREAM_CHUNK_SIZE);

    let mut resp = Response::new(Body::from_stream(stream));
    *resp.status_mut() = status;
    let headers = resp.headers_mut();
    headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
    if let Ok(v) = HeaderValue::from_str(content_type) {
        headers.insert(header::CONTENT_TYPE, v);
    }
    if let Ok(v) = HeaderValue::from_str(&len.to_string()) {
        headers.insert(header::CONTENT_LENGTH, v);
    }
    if let Ok(v) = HeaderValue::from_str(&etag) {
        headers.insert(header::ETAG, v);
    }
    if status == StatusCode::PARTIAL_CONTENT {
        let end = start + len - 1;
        if let Ok(v) = HeaderValue::from_str(&format!("bytes {start}-{end}/{total_len}")) {
            headers.insert(header::CONTENT_RANGE, v);
        }
    }

    resp
}

/// Spawns `ffmpeg` to remux a video stream into fragmented MP4 (`video/mp4`) on the fly.
///
/// Copies video directly (`-c:v copy`). Copies audio when `audio_codec` is `aac`,
/// `opus`, or absent; otherwise transcodes audio to AAC at 192 kbps.
/// The child process is configured with `kill_on_drop(true)` and held alongside
/// the `StreamGuard` inside the response body so disconnects cleanly terminate `ffmpeg`.
pub async fn stream_remux_response(
    path: &Path,
    start_ms: Option<u64>,
    audio_codec: Option<&str>,
    tracker: StreamTracker,
    stream_id: String,
) -> SpoolResult<Response> {
    let mut cmd = Command::new("ffmpeg");
    cmd.kill_on_drop(true)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .args(["-hide_banner", "-loglevel", "error"]);

    if let Some(ms) = start_ms.filter(|&v| v > 0) {
        cmd.arg("-ss").arg(format!("{:.3}", ms as f64 / 1000.0));
    }

    cmd.arg("-i")
        .arg(path)
        .args(["-map", "0:v:0", "-map", "0:a:0?", "-c:v", "copy"]);

    let copy_audio = match audio_codec {
        None => true,
        Some(codec) => {
            let lower = codec.trim().to_ascii_lowercase();
            lower.is_empty() || lower == "aac" || lower == "opus"
        }
    };

    if copy_audio {
        cmd.args(["-c:a", "copy"]);
    } else {
        cmd.args(["-c:a", "aac", "-b:a", "192k"]);
    }

    cmd.args([
        "-avoid_negative_ts",
        "make_zero",
        "-f",
        "mp4",
        "-movflags",
        "frag_keyframe+empty_moov+default_base_moof",
        "pipe:1",
    ]);

    let mut child = cmd
        .spawn()
        .map_err(|e| SpoolError::MediaTool(format!("failed to spawn ffmpeg: {e}")))?;

    let stdout = child
        .stdout
        .take()
        .ok_or_else(|| SpoolError::MediaTool("ffmpeg stdout pipe unavailable".to_string()))?;

    let guard = tracker.attach_guard(stream_id.clone());
    let reader = TrackedChildReader {
        reader: stdout,
        _child: child,
        tracker,
        stream_id,
        _guard: guard,
    };
    let stream = ReaderStream::with_capacity(reader, STREAM_CHUNK_SIZE);

    let mut resp = Response::new(Body::from_stream(stream));
    *resp.status_mut() = StatusCode::OK;
    let headers = resp.headers_mut();
    headers.insert(header::CONTENT_TYPE, HeaderValue::from_static("video/mp4"));
    headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("none"));
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));

    Ok(resp)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use uuid::Uuid;

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(prefix: &str) -> Self {
            let dir =
                std::env::temp_dir().join(format!("spool-stream-{prefix}-{}", Uuid::new_v4()));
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

    #[tokio::test]
    async fn stream_file_returns_206_exact_slice_and_tracks_bytes() {
        let dir = TempDir::new("range206");
        let file_path = dir.path().join("sample.mp4");
        let content: Vec<u8> = (0..1000u32).map(|i| (i % 251) as u8).collect();
        std::fs::write(&file_path, &content).unwrap();

        let tracker = StreamTracker::new();
        let _guard = tracker.begin_stream("s1", "d1", "Phone", "v1", "Sample", "direct");

        let resp = stream_file_response(
            &file_path,
            Some("bytes=100-199"),
            "video/mp4",
            tracker.clone(),
            "s1".to_string(),
        )
        .await;

        assert_eq!(resp.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(
            resp.headers().get(header::CONTENT_RANGE).unwrap(),
            "bytes 100-199/1000"
        );
        assert_eq!(resp.headers().get(header::CONTENT_LENGTH).unwrap(), "100");
        assert_eq!(resp.headers().get(header::ACCEPT_RANGES).unwrap(), "bytes");
        assert_eq!(
            resp.headers().get(header::CONTENT_TYPE).unwrap(),
            "video/mp4"
        );
        assert!(resp.headers().get(header::ETAG).is_some());

        let body = axum::body::to_bytes(resp.into_body(), usize::MAX)
            .await
            .unwrap();
        assert_eq!(&body[..], &content[100..200]);

        // After body is consumed and dropped, guard has removed the stream.
        assert!(tracker.list_active().is_empty());
    }

    #[tokio::test]
    async fn stream_file_returns_200_for_full_file() {
        let dir = TempDir::new("full200");
        let file_path = dir.path().join("sample.mp4");
        let content = b"hello world video bytes".to_vec();
        std::fs::write(&file_path, &content).unwrap();

        let tracker = StreamTracker::new();
        let _guard = tracker.begin_stream("s2", "d1", "Phone", "v1", "Sample", "direct");

        let resp = stream_file_response(
            &file_path,
            None,
            "video/mp4",
            tracker.clone(),
            "s2".to_string(),
        )
        .await;

        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(
            resp.headers().get(header::CONTENT_LENGTH).unwrap(),
            &content.len().to_string()
        );
        assert!(resp.headers().get(header::CONTENT_RANGE).is_none());

        let body = axum::body::to_bytes(resp.into_body(), usize::MAX)
            .await
            .unwrap();
        assert_eq!(&body[..], &content[..]);
        assert!(tracker.list_active().is_empty());
    }

    #[tokio::test]
    async fn stream_file_returns_416_for_bad_range() {
        let dir = TempDir::new("bad416");
        let file_path = dir.path().join("sample.mp4");
        std::fs::write(&file_path, b"0123456789").unwrap();

        let tracker = StreamTracker::new();
        let resp = stream_file_response(
            &file_path,
            Some("bytes=50-60"),
            "video/mp4",
            tracker,
            "s3".to_string(),
        )
        .await;

        assert_eq!(resp.status(), StatusCode::RANGE_NOT_SATISFIABLE);
        assert_eq!(
            resp.headers().get(header::CONTENT_RANGE).unwrap(),
            "bytes */10"
        );
    }

    #[tokio::test]
    async fn stream_remux_produces_fragmented_mp4_ftyp_box() {
        let dir = TempDir::new("remux");
        let mkv_path = dir.path().join("tiny.mkv");

        // Synthesize a tiny 1-second MKV clip with H.264 video + AAC audio.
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
            .arg(&mkv_path)
            .status()
            .await
            .expect("spawn ffmpeg to create test mkv");
        assert!(status.success(), "ffmpeg failed to synthesize test MKV");

        let tracker = StreamTracker::new();
        let _guard = tracker.begin_stream("r1", "d1", "Phone", "v1", "Tiny MKV", "remux");

        let resp = stream_remux_response(
            &mkv_path,
            None,
            Some("aac"),
            tracker.clone(),
            "r1".to_string(),
        )
        .await
        .expect("remux response");

        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(
            resp.headers().get(header::CONTENT_TYPE).unwrap(),
            "video/mp4"
        );

        let body = axum::body::to_bytes(resp.into_body(), 10 * 1024 * 1024)
            .await
            .expect("read remux body");

        assert!(
            body.len() > 8,
            "remux output too short: {} bytes",
            body.len()
        );
        assert_eq!(&body[4..8], b"ftyp", "expected MP4 ftyp box header");
        assert!(tracker.list_active().is_empty());
    }
}
