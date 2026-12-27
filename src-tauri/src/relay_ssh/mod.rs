#[cfg(unix)]
mod unix;

#[cfg(unix)]
pub use unix::{install_remote_relay, remove_remote_relay, SshRelayInstallRequest};

#[cfg(not(unix))]
use std::path::PathBuf;

#[cfg(not(unix))]
#[derive(Debug, Clone)]
pub struct SshRelayInstallRequest {
    pub host: String,
    pub port: u16,
    pub user: String,
    pub password: Option<String>,
    pub relay_bin_path: Option<PathBuf>,
}

#[cfg(not(unix))]
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InstalledRelay {
    pub host: String,
    pub port: u16,
    pub key: String,
}

#[cfg(not(unix))]
pub async fn install_remote_relay(_req: SshRelayInstallRequest) -> Result<InstalledRelay, String> {
    Err("Automatic SSH relay installation is currently supported on Linux desktop".to_string())
}

#[cfg(not(unix))]
pub async fn remove_remote_relay(
    _host: String,
    _port: u16,
    _user: String,
    _password: Option<String>,
) -> Result<(), String> {
    Err("Automatic SSH relay removal is currently supported on Linux desktop".to_string())
}
