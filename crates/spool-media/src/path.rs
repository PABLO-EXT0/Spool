use std::path::{Component, Path, PathBuf};

use spool_core::{SpoolError, SpoolResult};

/// Strictly resolves a client-supplied relative video path within `root_path`.
///
/// Rejects offline roots, empty paths, NUL bytes, absolute/prefixed paths,
/// parent-directory (`..`) components, symlinks escaping `root_path`, and
/// non-file targets (directories, FIFOs, sockets, etc.).
pub fn resolve_video_path(
    root_path: &Path,
    root_online: bool,
    rel_path: &str,
) -> SpoolResult<PathBuf> {
    if !root_online {
        return Err(SpoolError::RootOffline);
    }

    if rel_path.is_empty() {
        return Err(SpoolError::InvalidPath("empty path".to_string()));
    }

    if rel_path.contains('\0') {
        return Err(SpoolError::InvalidPath(
            "path contains NUL byte".to_string(),
        ));
    }

    let rel = Path::new(rel_path);
    if rel.is_absolute() {
        return Err(SpoolError::InvalidPath(
            "absolute path is not allowed".to_string(),
        ));
    }

    for component in rel.components() {
        match component {
            Component::ParentDir => return Err(SpoolError::PathTraversal),
            Component::RootDir | Component::Prefix(_) => {
                return Err(SpoolError::InvalidPath(
                    "absolute or prefixed path is not allowed".to_string(),
                ));
            }
            Component::CurDir | Component::Normal(_) => {}
        }
    }

    let canonical_root = std::fs::canonicalize(root_path).map_err(|e| {
        if e.kind() == std::io::ErrorKind::NotFound {
            SpoolError::RootOffline
        } else {
            SpoolError::Io(e)
        }
    })?;

    let candidate = canonical_root.join(rel);
    let canonical_target = std::fs::canonicalize(&candidate).map_err(|e| {
        if e.kind() == std::io::ErrorKind::NotFound {
            SpoolError::NotFound(rel_path.to_string())
        } else {
            SpoolError::Io(e)
        }
    })?;

    if !canonical_target.starts_with(&canonical_root) {
        return Err(SpoolError::PathTraversal);
    }

    let meta = std::fs::metadata(&canonical_target)?;
    if !meta.is_file() {
        return Err(SpoolError::InvalidPath(
            "target path is not a regular file".to_string(),
        ));
    }

    Ok(canonical_target)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::os::unix::fs::symlink;
    use uuid::Uuid;

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(prefix: &str) -> Self {
            let dir = std::env::temp_dir().join(format!("spool-media-{prefix}-{}", Uuid::new_v4()));
            fs::create_dir_all(&dir).expect("create temp dir");
            Self(dir)
        }

        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn resolves_valid_nested_file() {
        let root = TempDir::new("valid");
        let sub = root.path().join("movies");
        fs::create_dir_all(&sub).unwrap();
        let file = sub.join("clip.mp4");
        fs::write(&file, b"video").unwrap();

        let resolved = resolve_video_path(root.path(), true, "movies/clip.mp4").unwrap();
        assert_eq!(resolved, fs::canonicalize(&file).unwrap());
    }

    #[test]
    fn rejects_offline_root() {
        let root = TempDir::new("offline");
        let err = resolve_video_path(root.path(), false, "clip.mp4").unwrap_err();
        assert!(matches!(err, SpoolError::RootOffline));
    }

    #[test]
    fn rejects_empty_path() {
        let root = TempDir::new("empty");
        let err = resolve_video_path(root.path(), true, "").unwrap_err();
        assert!(matches!(err, SpoolError::InvalidPath(_)));
    }

    #[test]
    fn rejects_nul_byte() {
        let root = TempDir::new("nul");
        let err = resolve_video_path(root.path(), true, "clip.mp4\0.txt").unwrap_err();
        assert!(matches!(err, SpoolError::InvalidPath(_)));
    }

    #[test]
    fn rejects_absolute_path() {
        let root = TempDir::new("abs");
        let err = resolve_video_path(root.path(), true, "/etc/passwd").unwrap_err();
        assert!(matches!(err, SpoolError::InvalidPath(_)));
    }

    #[test]
    fn rejects_parent_traversal() {
        let root = TempDir::new("traversal");
        let err = resolve_video_path(root.path(), true, "movies/../../etc/passwd").unwrap_err();
        assert!(matches!(err, SpoolError::PathTraversal));
    }

    #[test]
    fn rejects_symlink_escape() {
        let root = TempDir::new("root");
        let outside = TempDir::new("outside");
        let secret = outside.path().join("secret.mp4");
        fs::write(&secret, b"secret").unwrap();

        let link = root.path().join("escape.mp4");
        symlink(&secret, &link).unwrap();

        let err = resolve_video_path(root.path(), true, "escape.mp4").unwrap_err();
        assert!(matches!(err, SpoolError::PathTraversal));
    }

    #[test]
    fn rejects_directory_target() {
        let root = TempDir::new("dir");
        fs::create_dir_all(root.path().join("subdir")).unwrap();
        let err = resolve_video_path(root.path(), true, "subdir").unwrap_err();
        assert!(matches!(err, SpoolError::InvalidPath(_)));
    }

    #[test]
    fn allows_symlink_staying_inside_root() {
        let root = TempDir::new("inner-link");
        let real = root.path().join("real.mp4");
        fs::write(&real, b"data").unwrap();
        let link = root.path().join("alias.mp4");
        symlink(&real, &link).unwrap();

        let resolved = resolve_video_path(root.path(), true, "alias.mp4").unwrap();
        assert_eq!(resolved, fs::canonicalize(&real).unwrap());
    }
}
