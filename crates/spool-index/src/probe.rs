use std::path::Path;
use std::process::Stdio;

use serde::Deserialize;
use tokio::process::Command;
use tracing::{debug, warn};

/// Extracted media metadata for a video file.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProbeResult {
    pub duration_ms: Option<u64>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub container: String,
    pub video_codec: Option<String>,
    pub audio_codec: Option<String>,
    pub needs_remux: bool,
}

impl ProbeResult {
    /// Fallback metadata when `ffprobe` fails or cannot inspect a corrupt file.
    pub fn fallback_for_path(path: &Path) -> Self {
        let container = ext_container(path);
        let needs_remux = compute_needs_remux(&container, None, None);
        Self {
            duration_ms: None,
            width: None,
            height: None,
            container,
            video_codec: None,
            audio_codec: None,
            needs_remux,
        }
    }
}

/// Returns true if the file should be remuxed for broad client compatibility.
///
/// Direct-play safe when:
/// - container in `mp4 | m4v | mov | webm`
/// - video codec in `h264 | hevc | vp9 | av1`
/// - audio codec in `aac | opus | mp3 | vorbis` or absent (`None`)
pub fn compute_needs_remux(
    container: &str,
    video_codec: Option<&str>,
    audio_codec: Option<&str>,
) -> bool {
    let c = container.to_ascii_lowercase();
    let container_ok = matches!(c.as_str(), "mp4" | "m4v" | "mov" | "webm");

    let video_ok = match video_codec {
        Some(v) => matches!(
            v.to_ascii_lowercase().as_str(),
            "h264" | "hevc" | "vp9" | "av1"
        ),
        None => false,
    };

    let audio_ok = match audio_codec {
        Some(a) => matches!(
            a.to_ascii_lowercase().as_str(),
            "aac" | "opus" | "mp3" | "vorbis"
        ),
        None => true,
    };

    !(container_ok && video_ok && audio_ok)
}

#[derive(Debug, Deserialize)]
struct FfprobeOutput {
    #[serde(default)]
    format: Option<FfprobeFormat>,
    #[serde(default)]
    streams: Vec<FfprobeStream>,
}

#[derive(Debug, Deserialize)]
struct FfprobeFormat {
    #[serde(default)]
    format_name: Option<String>,
    #[serde(default)]
    duration: Option<String>,
}

#[derive(Debug, Deserialize)]
struct FfprobeStream {
    #[serde(default)]
    codec_type: Option<String>,
    #[serde(default)]
    codec_name: Option<String>,
    #[serde(default)]
    width: Option<u32>,
    #[serde(default)]
    height: Option<u32>,
    #[serde(default)]
    duration: Option<String>,
}

/// Probe a video file with `ffprobe`. Never crashes on missing/corrupt files;
/// falls back to extension-derived metadata and logs a warning.
pub async fn probe_file(path: &Path) -> ProbeResult {
    let output = Command::new("ffprobe")
        .args([
            "-v",
            "quiet",
            "-print_format",
            "json",
            "-show_format",
            "-show_streams",
        ])
        .arg(path)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .output()
        .await;

    let Ok(out) = output else {
        warn!(path = %path.display(), "failed to execute ffprobe; using fallback metadata");
        return ProbeResult::fallback_for_path(path);
    };

    if !out.status.success() {
        debug!(path = %path.display(), status = ?out.status.code(), "ffprobe returned non-zero status");
        return ProbeResult::fallback_for_path(path);
    }

    parse_ffprobe_json(&out.stdout, path).unwrap_or_else(|| {
        debug!(path = %path.display(), "failed to parse ffprobe JSON output");
        ProbeResult::fallback_for_path(path)
    })
}

fn parse_ffprobe_json(bytes: &[u8], path: &Path) -> Option<ProbeResult> {
    let parsed: FfprobeOutput = serde_json::from_slice(bytes).ok()?;

    let mut video_codec: Option<String> = None;
    let mut audio_codec: Option<String> = None;
    let mut width: Option<u32> = None;
    let mut height: Option<u32> = None;
    let mut stream_duration_ms: Option<u64> = None;

    for stream in &parsed.streams {
        match stream.codec_type.as_deref() {
            Some("video") if video_codec.is_none() => {
                video_codec = stream.codec_name.as_deref().map(normalize_codec);
                width = stream.width;
                height = stream.height;
                if stream_duration_ms.is_none() {
                    stream_duration_ms = stream.duration.as_deref().and_then(parse_duration_ms);
                }
            }
            Some("audio") if audio_codec.is_none() => {
                audio_codec = stream.codec_name.as_deref().map(normalize_codec);
            }
            _ => {}
        }
    }

    let format_duration_ms = parsed
        .format
        .as_ref()
        .and_then(|f| f.duration.as_deref())
        .and_then(parse_duration_ms);
    let duration_ms = format_duration_ms.or(stream_duration_ms);

    let ext = ext_container(path);
    let container = parsed
        .format
        .as_ref()
        .and_then(|f| f.format_name.as_deref())
        .map(|fmt| normalize_container(fmt, &ext))
        .unwrap_or(ext);

    let needs_remux =
        compute_needs_remux(&container, video_codec.as_deref(), audio_codec.as_deref());

    Some(ProbeResult {
        duration_ms,
        width,
        height,
        container,
        video_codec,
        audio_codec,
        needs_remux,
    })
}

fn parse_duration_ms(s: &str) -> Option<u64> {
    let secs: f64 = s.trim().parse().ok()?;
    if secs.is_finite() && secs >= 0.0 {
        Some((secs * 1000.0).round() as u64)
    } else {
        None
    }
}

fn normalize_codec(codec: &str) -> String {
    match codec.to_ascii_lowercase().as_str() {
        "h265" | "hev1" | "hvc1" => "hevc".to_string(),
        "avc1" | "avc" => "h264".to_string(),
        "av01" => "av1".to_string(),
        other => other.to_string(),
    }
}

fn normalize_container(format_name: &str, ext: &str) -> String {
    let tokens: Vec<String> = format_name
        .split(',')
        .map(|t| t.trim().to_ascii_lowercase())
        .collect();

    if !ext.is_empty() && ext != "unknown" {
        if tokens.iter().any(|t| t == ext) {
            return ext.to_string();
        }
        // ffprobe reports "mov,mp4,m4a,3gp,3g2,mj2" for mp4/m4v/mov.
        if matches!(ext, "mp4" | "m4v" | "mov") && tokens.iter().any(|t| t == "mp4" || t == "mov") {
            return ext.to_string();
        }
        // ffprobe reports "matroska,webm" for both mkv and webm.
        if matches!(ext, "mkv" | "webm") && tokens.iter().any(|t| t == "matroska" || t == "webm") {
            return ext.to_string();
        }
    }

    tokens.first().cloned().unwrap_or_else(|| ext.to_string())
}

fn ext_container(path: &Path) -> String {
    path.extension()
        .and_then(|e| e.to_str())
        .map(|e| e.to_ascii_lowercase())
        .unwrap_or_else(|| "unknown".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn remux_matrix() {
        assert!(!compute_needs_remux("mp4", Some("h264"), Some("aac")));
        assert!(!compute_needs_remux("webm", Some("vp9"), Some("opus")));
        assert!(!compute_needs_remux("mov", Some("hevc"), None));
        assert!(!compute_needs_remux("m4v", Some("av1"), Some("mp3")));
        assert!(!compute_needs_remux("webm", Some("vp9"), Some("vorbis")));

        assert!(compute_needs_remux("mkv", Some("h264"), Some("aac")));
        assert!(compute_needs_remux("avi", Some("mpeg4"), Some("mp3")));
        assert!(compute_needs_remux("mp4", Some("h264"), Some("ac3")));
        assert!(compute_needs_remux("mp4", Some("mpeg2video"), Some("aac")));
        assert!(compute_needs_remux("mp4", None, Some("aac")));
    }

    #[test]
    fn parses_sample_ffprobe_json() {
        let json = br#"{
            "format": {"format_name": "mov,mp4,m4a,3gp,3g2,mj2", "duration": "12.345"},
            "streams": [
                {"codec_type": "video", "codec_name": "h264", "width": 1280, "height": 720},
                {"codec_type": "audio", "codec_name": "aac"}
            ]
        }"#;
        let res = parse_ffprobe_json(json, Path::new("/media/clip.mp4")).unwrap();
        assert_eq!(res.duration_ms, Some(12345));
        assert_eq!(res.width, Some(1280));
        assert_eq!(res.height, Some(720));
        assert_eq!(res.container, "mp4");
        assert_eq!(res.video_codec.as_deref(), Some("h264"));
        assert_eq!(res.audio_codec.as_deref(), Some("aac"));
        assert!(!res.needs_remux);
    }

    #[test]
    fn parses_mkv_needs_remux() {
        let json = br#"{
            "format": {"format_name": "matroska,webm", "duration": "60.0"},
            "streams": [
                {"codec_type": "video", "codec_name": "h264", "width": 1920, "height": 1080},
                {"codec_type": "audio", "codec_name": "aac"}
            ]
        }"#;
        let res = parse_ffprobe_json(json, Path::new("/media/movie.mkv")).unwrap();
        assert_eq!(res.container, "mkv");
        assert!(res.needs_remux);
    }
}
