use thiserror::Error;

#[derive(Debug, Error)]
pub enum SpoolError {
    #[error("invalid path: {0}")]
    InvalidPath(String),

    #[error("path escapes allowed media root")]
    PathTraversal,

    #[error("not found: {0}")]
    NotFound(String),

    #[error("media root is offline (drive disconnected)")]
    RootOffline,

    #[error("unauthorized: {0}")]
    Unauthorized(String),

    #[error("pairing error: {0}")]
    Pairing(String),

    #[error("public WAN address rejected: {0}")]
    PublicAddressRejected(String),

    #[error("range not satisfiable")]
    RangeNotSatisfiable,

    #[error("configuration error: {0}")]
    Config(String),

    #[error("database error: {0}")]
    Database(String),

    #[error("media tool error: {0}")]
    MediaTool(String),

    #[error("io error: {0}")]
    Io(#[from] std::io::Error),

    #[error("serialization error: {0}")]
    Serde(#[from] serde_json::Error),
}

pub type SpoolResult<T> = Result<T, SpoolError>;
