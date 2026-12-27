use std::collections::HashMap;
use std::sync::{Arc, RwLock};

use chrono::Utc;
use spool_core::ActiveStream;

/// Tracks active video streams across direct and remux responses.
#[derive(Debug, Clone, Default)]
pub struct StreamTracker {
    inner: Arc<RwLock<HashMap<String, ActiveStream>>>,
}

impl StreamTracker {
    pub fn new() -> Self {
        Self::default()
    }

    /// Registers a new active stream and returns an RAII guard that removes it
    /// automatically when dropped (EOF or client disconnect).
    pub fn begin_stream(
        &self,
        stream_id: impl Into<String>,
        device_id: impl Into<String>,
        device_name: impl Into<String>,
        video_id: impl Into<String>,
        video_title: impl Into<String>,
        mode: impl Into<String>,
    ) -> StreamGuard {
        let stream_id = stream_id.into();
        let stream = ActiveStream {
            stream_id: stream_id.clone(),
            device_id: device_id.into(),
            device_name: device_name.into(),
            video_id: video_id.into(),
            video_title: video_title.into(),
            mode: mode.into(),
            started_at: Utc::now().timestamp(),
            bytes_sent: 0,
        };

        let mut map = self.inner.write().unwrap_or_else(|e| e.into_inner());
        map.insert(stream_id.clone(), stream);

        StreamGuard {
            tracker: self.clone(),
            stream_id,
        }
    }

    /// Returns a guard bound to an existing `stream_id` without overwriting its
    /// metadata. Dropping the guard removes the entry from the tracker.
    pub fn attach_guard(&self, stream_id: impl Into<String>) -> StreamGuard {
        StreamGuard {
            tracker: self.clone(),
            stream_id: stream_id.into(),
        }
    }

    /// Increments the byte counter for an active stream.
    pub fn add_bytes(&self, id: &str, n: u64) {
        if n == 0 {
            return;
        }
        let mut map = self.inner.write().unwrap_or_else(|e| e.into_inner());
        if let Some(entry) = map.get_mut(id) {
            entry.bytes_sent = entry.bytes_sent.saturating_add(n);
        }
    }

    /// Returns a snapshot of all currently active streams.
    pub fn list_active(&self) -> Vec<ActiveStream> {
        let map = self.inner.read().unwrap_or_else(|e| e.into_inner());
        map.values().cloned().collect()
    }

    /// Returns a single active stream by ID, if still tracked.
    pub fn get(&self, id: &str) -> Option<ActiveStream> {
        let map = self.inner.read().unwrap_or_else(|e| e.into_inner());
        map.get(id).cloned()
    }

    fn remove(&self, id: &str) {
        let mut map = self.inner.write().unwrap_or_else(|e| e.into_inner());
        map.remove(id);
    }
}

/// RAII handle that removes a stream from [`StreamTracker`] when dropped.
#[derive(Debug)]
pub struct StreamGuard {
    tracker: StreamTracker,
    stream_id: String,
}

impl StreamGuard {
    pub fn stream_id(&self) -> &str {
        &self.stream_id
    }
}

impl Drop for StreamGuard {
    fn drop(&mut self) {
        self.tracker.remove(&self.stream_id);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn guard_tracks_bytes_and_removes_on_drop() {
        let tracker = StreamTracker::new();
        {
            let guard = tracker.begin_stream("s1", "dev-1", "Phone", "vid-1", "Sample", "direct");
            assert_eq!(guard.stream_id(), "s1");
            assert_eq!(tracker.list_active().len(), 1);

            tracker.add_bytes("s1", 1024);
            tracker.add_bytes("s1", 512);
            let s = tracker.get("s1").unwrap();
            assert_eq!(s.bytes_sent, 1536);
            assert_eq!(s.mode, "direct");
        }

        assert!(tracker.list_active().is_empty());
        assert!(tracker.get("s1").is_none());
    }
}
