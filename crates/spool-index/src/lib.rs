pub mod db;
pub mod duplicates;
pub mod probe;
pub mod scanner;
pub mod thumbs;
pub mod volume;
pub mod watcher;

pub use db::LibraryDb;
pub use duplicates::{delete_duplicate_videos, find_exact_duplicates};
pub use probe::{compute_needs_remux, probe_file, ProbeResult};
pub use scanner::{
    is_video_file, scan_all, scan_root, title_from_filename, video_id_for, ScanReport,
    VIDEO_EXTENSIONS,
};
pub use thumbs::{existing_thumb_path, thumbs_stats, ThumbGenerator, DEFAULT_THUMB_CONCURRENCY};
pub use volume::{detect_volume_id, detect_volume_info, VolumeInfo};
pub use watcher::{start_watcher, LibraryWatcher};
