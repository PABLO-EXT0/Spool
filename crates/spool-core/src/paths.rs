use std::path::PathBuf;

use directories::ProjectDirs;

/// Resolved filesystem paths for Spool daemon state, caches, and IPC.
/// Respects explicit environment overrides (`SPOOL_DATA_DIR`, `SPOOL_CACHE_DIR`,
/// `SPOOL_IPC_PATH`) for isolated testing and portable deployments.
#[derive(Debug, Clone)]
pub struct SpoolPaths {
    pub data_dir: PathBuf,
    pub cache_dir: PathBuf,
    pub thumbs_dir: PathBuf,
    pub db_path: PathBuf,
    pub identity_path: PathBuf,
    pub ipc_path: PathBuf,
}

impl SpoolPaths {
    pub fn from_env() -> Self {
        let project = ProjectDirs::from("dev", "pablo-ext0", "spool");

        let data_dir = std::env::var_os("SPOOL_DATA_DIR")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| {
                project
                    .as_ref()
                    .map(|p| p.data_local_dir().to_path_buf())
                    .unwrap_or_else(|| PathBuf::from(".spool-data"))
            });

        let cache_dir = std::env::var_os("SPOOL_CACHE_DIR")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| {
                project
                    .as_ref()
                    .map(|p| p.cache_dir().to_path_buf())
                    .unwrap_or_else(|| PathBuf::from(".spool-cache"))
            });

        let ipc_path = std::env::var_os("SPOOL_IPC_PATH")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| default_ipc_path(&data_dir));

        let thumbs_dir = cache_dir.join("thumbs");
        let db_path = data_dir.join("library.db");
        let identity_path = data_dir.join("identity.json");

        Self {
            data_dir,
            cache_dir,
            thumbs_dir,
            db_path,
            identity_path,
            ipc_path,
        }
    }

    pub fn from_dirs(data_dir: PathBuf, cache_dir: PathBuf, ipc_path: PathBuf) -> Self {
        let thumbs_dir = cache_dir.join("thumbs");
        let db_path = data_dir.join("library.db");
        let identity_path = data_dir.join("identity.json");
        Self {
            data_dir,
            cache_dir,
            thumbs_dir,
            db_path,
            identity_path,
            ipc_path,
        }
    }

    pub fn ensure_dirs(&self) -> std::io::Result<()> {
        std::fs::create_dir_all(&self.data_dir)?;
        std::fs::create_dir_all(&self.cache_dir)?;
        std::fs::create_dir_all(&self.thumbs_dir)?;
        if let Some(parent) = self.ipc_path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        Ok(())
    }

    pub fn thumb_path(&self, video_id: &str) -> PathBuf {
        self.thumbs_dir.join(format!("{video_id}.webp"))
    }
}

fn default_ipc_path(data_dir: &std::path::Path) -> PathBuf {
    #[cfg(unix)]
    {
        if let Some(runtime_dir) = std::env::var_os("XDG_RUNTIME_DIR") {
            if !runtime_dir.is_empty() {
                return PathBuf::from(runtime_dir).join("spool").join("spoold.sock");
            }
        }
        data_dir.join("spoold.sock")
    }
    #[cfg(windows)]
    {
        data_dir.join("spoold-ipc.port")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_expected_subpaths() {
        let p = SpoolPaths::from_dirs(
            PathBuf::from("/tmp/s-data"),
            PathBuf::from("/tmp/s-cache"),
            PathBuf::from("/tmp/s-run/spoold.sock"),
        );
        assert_eq!(p.db_path, PathBuf::from("/tmp/s-data/library.db"));
        assert_eq!(p.identity_path, PathBuf::from("/tmp/s-data/identity.json"));
        assert_eq!(p.thumbs_dir, PathBuf::from("/tmp/s-cache/thumbs"));
        assert_eq!(
            p.thumb_path("abc123"),
            PathBuf::from("/tmp/s-cache/thumbs/abc123.webp")
        );
    }
}
