use serde::{Deserialize, Serialize};

pub const PROTOCOL_VERSION: u32 = 1;
pub const DEFAULT_HTTPS_PORT: u16 = 7433;
pub const MDNS_SERVICE_TYPE: &str = "_spool._tcp.local.";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ConnectionMode {
    HomeLan,
    DirectWifi,
    Offline,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum VideoAvailability {
    Available,
    RootOffline,
    Missing,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MediaRoot {
    pub id: String,
    pub path: String,
    pub label: String,
    pub volume_id: Option<String>,
    pub online: bool,
    pub video_count: u64,
    pub total_bytes: u64,
    pub last_scan_at: Option<i64>,
    pub created_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VideoRecord {
    pub id: String,
    pub root_id: String,
    pub rel_path: String,
    pub folder: String,
    pub title: String,
    pub file_name: String,
    pub file_size: u64,
    pub mtime_secs: i64,
    pub duration_ms: Option<u64>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub container: String,
    pub video_codec: Option<String>,
    pub audio_codec: Option<String>,
    pub needs_remux: bool,
    pub thumb_ready: bool,
    pub favorite: bool,
    pub resume_ms: u64,
    pub last_played_at: Option<i64>,
    pub availability: VideoAvailability,
    pub added_at: i64,
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairedDevice {
    pub id: String,
    pub name: String,
    pub public_key_b64: String,
    pub paired_at: i64,
    pub last_seen_at: Option<i64>,
    pub revoked: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingSessionInfo {
    pub session_id: String,
    pub one_time_token: String,
    pub sas_code: String,
    pub qr_uri: String,
    pub qr_svg: String,
    pub host_name: String,
    pub address: String,
    pub port: u16,
    pub cert_fingerprint_sha256: String,
    pub expires_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ActiveStream {
    pub stream_id: String,
    pub device_id: String,
    pub device_name: String,
    pub video_id: String,
    pub video_title: String,
    pub mode: String, // "direct" | "remux"
    pub started_at: i64,
    pub bytes_sent: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DirectWifiStatus {
    pub supported: bool,
    pub active: bool,
    pub wifi_interface: Option<String>,
    pub wifi_connected_to_ap: bool,
    pub ethernet_active: bool,
    pub ssid: Option<String>,
    pub address: Option<String>,
    pub reason: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RelayEndpoint {
    pub host: String,
    pub port: u16,
    pub phone_key: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct RelayStatus {
    pub configured: bool,
    pub connected: bool,
    pub host: Option<String>,
    pub port: Option<u16>,
    pub relayed_bytes: u64,
    pub last_error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DaemonStatus {
    pub version: String,
    pub protocol_version: u32,
    pub pid: u32,
    pub host_id: String,
    pub host_name: String,
    pub cert_fingerprint_sha256: String,
    pub listen_addresses: Vec<String>,
    pub https_port: u16,
    pub connection_mode: ConnectionMode,
    pub mdns_active: bool,
    pub autostart_enabled: bool,
    #[serde(default)]
    pub linger_enabled: bool,
    pub scanning: bool,
    pub total_videos: u64,
    pub total_bytes: u64,
    pub thumbs_count: u64,
    pub thumbs_bytes: u64,
    pub roots: Vec<MediaRoot>,
    pub paired_devices: Vec<PairedDevice>,
    pub active_streams: Vec<ActiveStream>,
    pub direct_wifi: DirectWifiStatus,
    pub active_pairing: Option<PairingSessionInfo>,
    #[serde(default)]
    pub relay: RelayStatus,
}

// --- HTTPS Client API DTOs ---

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairClaimRequest {
    pub one_time_token: String,
    pub sas_code: String,
    pub device_name: String,
    pub device_public_key_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairClaimResponse {
    pub device_id: String,
    pub host_id: String,
    pub host_name: String,
    pub bearer_token: String,
    pub cert_fingerprint_sha256: String,
    pub protocol_version: u32,
    #[serde(default)]
    pub relay: Option<RelayEndpoint>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServerInfoResponse {
    pub host_id: String,
    pub host_name: String,
    pub version: String,
    pub protocol_version: u32,
    pub cert_fingerprint_sha256: String,
    pub total_videos: u64,
    pub roots_online: u64,
    pub roots_total: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LibraryQuery {
    pub since: Option<i64>,
    pub root_id: Option<String>,
    pub folder: Option<String>,
    pub q: Option<String>,
    pub favorite: Option<bool>,
    pub sort: Option<String>,
    pub limit: Option<u32>,
    pub offset: Option<u32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LibrarySyncResponse {
    pub server_time: i64,
    pub roots: Vec<MediaRoot>,
    pub videos: Vec<VideoRecord>,
    pub total_matching: u64,
    #[serde(default)]
    pub relay: Option<RelayEndpoint>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FolderSummary {
    pub root_id: String,
    pub folder: String,
    pub video_count: u64,
    pub total_bytes: u64,
    pub online: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UpdateVideoStateRequest {
    pub favorite: Option<bool>,
    pub resume_ms: Option<u64>,
    pub last_played_at: Option<i64>,
}

// --- Local Control IPC DTOs ---

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AddRootRequest {
    pub path: String,
    pub label: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RemoveRootRequest {
    pub root_id: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RescanRootRequest {
    pub root_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RevokeDeviceRequest {
    pub device_id: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SetAutostartRequest {
    pub enabled: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SetDirectWifiRequest {
    pub enabled: bool,
    pub user_consented_wifi_disruption: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LogEntry {
    pub timestamp: i64,
    pub level: String,
    pub target: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LogsResponse {
    pub entries: Vec<LogEntry>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ApiErrorBody {
    pub error: String,
    pub code: String,
}

// --- Phone-to-PC Verified Archive DTOs ---

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ArchiveFileFingerprint {
    pub file_name: String,
    pub file_size: u64,
    pub sha256_hex: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ArchiveCheckRequest {
    pub root_id: String,
    pub files: Vec<ArchiveFileFingerprint>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ArchiveCheckResult {
    pub file_name: String,
    pub sha256_hex: String,
    pub already_archived: bool,
    pub existing_video_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ArchiveCheckResponse {
    pub results: Vec<ArchiveCheckResult>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ArchiveUploadResponse {
    pub verified: bool,
    pub bytes_written: u64,
    pub sha256_hex: String,
    pub root_id: String,
    pub dest_rel_path: String,
    pub video_id: String,
}

// --- Duplicate Finder DTOs ---

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DuplicateFileEntry {
    pub video_id: String,
    pub root_id: String,
    pub root_label: String,
    pub title: String,
    pub file_name: String,
    pub rel_path: String,
    pub full_path: String,
    pub file_size: u64,
    pub mtime_secs: i64,
    pub duration_ms: Option<u64>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub container: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DuplicateGroup {
    pub sha256_hex: String,
    pub file_size: u64,
    pub duration_ms: Option<u64>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub items: Vec<DuplicateFileEntry>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DuplicatesScanResponse {
    pub total_videos_checked: u64,
    pub groups: Vec<DuplicateGroup>,
    pub extra_copies: u64,
    pub reclaimable_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeleteDuplicatesRequest {
    pub video_ids: Vec<String>,
    pub move_to_trash: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeleteDuplicatesFailure {
    pub video_id: String,
    pub error: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeleteDuplicatesResponse {
    pub deleted_ids: Vec<String>,
    pub freed_bytes: u64,
    pub used_trash: bool,
    pub failed: Vec<DeleteDuplicatesFailure>,
}
