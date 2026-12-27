use std::path::{Path, PathBuf};

/// Best-effort volume identity for a media root path.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VolumeInfo {
    /// Stable identifier preferred in order: `uuid:<uuid>`, `dev:<dev_id>`.
    pub volume_id: String,
    pub dev: Option<u64>,
    pub mount_point: Option<PathBuf>,
    pub uuid: Option<String>,
}

/// Detect a Linux/Unix filesystem identifier for `path`.
///
/// Captures `MetadataExt::dev()` and performs a best-effort lookup of the
/// mount point from `/proc/self/mountinfo` and filesystem UUID from
/// `/dev/disk/by-uuid`. Returns `None` if `path` cannot be stat'd.
pub fn detect_volume_id(path: &Path) -> Option<String> {
    detect_volume_info(path).map(|info| info.volume_id)
}

pub fn detect_volume_info(path: &Path) -> Option<VolumeInfo> {
    let meta = std::fs::metadata(path).ok()?;

    #[cfg(unix)]
    let dev = {
        use std::os::unix::fs::MetadataExt;
        Some(meta.dev())
    };
    #[cfg(not(unix))]
    let dev = None;

    let canonical = std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
    let (mount_point, source_dev) = find_mount_for_path(&canonical);
    let uuid = source_dev.as_deref().and_then(find_uuid_for_device);

    let volume_id = if let Some(ref u) = uuid {
        format!("uuid:{u}")
    } else {
        let d = dev?;
        format!("dev:{d}")
    };

    Some(VolumeInfo {
        volume_id,
        dev,
        mount_point,
        uuid,
    })
}

/// Parse `/proc/self/mountinfo` to find the longest-prefix mount containing `path`.
fn find_mount_for_path(path: &Path) -> (Option<PathBuf>, Option<String>) {
    #[cfg(target_os = "linux")]
    {
        let Ok(content) = std::fs::read_to_string("/proc/self/mountinfo") else {
            return (None, None);
        };
        parse_mountinfo(&content, path)
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = path;
        (None, None)
    }
}

#[cfg(any(target_os = "linux", test))]
fn parse_mountinfo(content: &str, target: &Path) -> (Option<PathBuf>, Option<String>) {
    let mut best: Option<(usize, PathBuf, Option<String>)> = None;

    for line in content.lines() {
        let Some((left, right)) = line.split_once(" - ") else {
            continue;
        };
        let left_fields: Vec<&str> = left.split_whitespace().collect();
        if left_fields.len() < 5 {
            continue;
        }
        let mount_str = unescape_mountinfo(left_fields[4]);
        let mount_path = PathBuf::from(&mount_str);
        if target.starts_with(&mount_path) {
            let depth = mount_str.len();
            let is_better = best.as_ref().map(|(d, _, _)| depth > *d).unwrap_or(true);
            if is_better {
                let right_fields: Vec<&str> = right.split_whitespace().collect();
                let source = right_fields.get(1).map(|s| unescape_mountinfo(s));
                best = Some((depth, mount_path, source));
            }
        }
    }

    match best {
        Some((_, mp, src)) => (Some(mp), src),
        None => (None, None),
    }
}

#[cfg(any(target_os = "linux", test))]
fn unescape_mountinfo(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let bytes = s.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'\\' && i + 3 < bytes.len() {
            if let Ok(oct) = std::str::from_utf8(&bytes[i + 1..i + 4]) {
                if let Ok(val) = u8::from_str_radix(oct, 8) {
                    out.push(val as char);
                    i += 4;
                    continue;
                }
            }
        }
        out.push(bytes[i] as char);
        i += 1;
    }
    out
}

fn find_uuid_for_device(source_dev: &str) -> Option<String> {
    #[cfg(target_os = "linux")]
    {
        if !source_dev.starts_with('/') {
            return None;
        }
        let target_canon = std::fs::canonicalize(source_dev).ok()?;
        let entries = std::fs::read_dir("/dev/disk/by-uuid").ok()?;
        for entry in entries.flatten() {
            let uuid_path = entry.path();
            if let Ok(resolved) = std::fs::canonicalize(&uuid_path) {
                if resolved == target_canon {
                    return entry.file_name().into_string().ok();
                }
            }
        }
        None
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = source_dev;
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_mountinfo_longest_prefix() {
        let sample = "\
22 1 0:21 / / rw,relatime shared:1 - ext4 /dev/nvme0n1p2 rw
35 22 8:17 / /mnt/Media\\040Drive rw,nosuid - ext4 /dev/sdb1 rw
";
        let (mp, src) = parse_mountinfo(sample, Path::new("/mnt/Media Drive/Movies/film.mp4"));
        assert_eq!(mp, Some(PathBuf::from("/mnt/Media Drive")));
        assert_eq!(src.as_deref(), Some("/dev/sdb1"));
    }

    #[test]
    fn detects_volume_id_for_temp_dir() {
        let id = detect_volume_id(Path::new("."));
        assert!(id.is_some(), "expected volume_id for current directory");
    }
}
