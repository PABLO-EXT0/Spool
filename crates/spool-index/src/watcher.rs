use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use notify::{Event, EventKind, RecommendedWatcher, RecursiveMode, Watcher};
use spool_core::{SpoolError, SpoolResult};
use tokio::sync::mpsc;
use tokio::task::JoinHandle;
use tracing::{debug, warn};

use crate::db::LibraryDb;
use crate::scanner::scan_root;

/// Handle to a debounced filesystem watcher that triggers incremental root scans
/// on `notify` events without continuous polling loops.
pub struct LibraryWatcher {
    watcher: Arc<Mutex<RecommendedWatcher>>,
    roots: Arc<Mutex<Vec<(String, PathBuf)>>>,
    task: JoinHandle<()>,
}

impl LibraryWatcher {
    /// Start watching an additional media root directory.
    pub fn watch_root(&self, root_id: String, path: &Path) -> SpoolResult<()> {
        let canonical = std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
        if canonical.is_dir() {
            let mut w = self
                .watcher
                .lock()
                .map_err(|_| SpoolError::Config("watcher mutex poisoned".into()))?;
            w.watch(&canonical, RecursiveMode::Recursive).map_err(|e| {
                SpoolError::Config(format!("watch failed for {}: {e}", canonical.display()))
            })?;
        }
        let mut roots = self
            .roots
            .lock()
            .map_err(|_| SpoolError::Config("watcher roots mutex poisoned".into()))?;
        roots.retain(|(id, _)| id != &root_id);
        roots.push((root_id, canonical));
        Ok(())
    }

    /// Stop watching a media root directory.
    pub fn unwatch_root(&self, root_id: &str) -> SpoolResult<()> {
        let mut roots = self
            .roots
            .lock()
            .map_err(|_| SpoolError::Config("watcher roots mutex poisoned".into()))?;
        let removed: Vec<PathBuf> = roots
            .iter()
            .filter(|(id, _)| id == root_id)
            .map(|(_, p)| p.clone())
            .collect();
        roots.retain(|(id, _)| id != root_id);
        drop(roots);

        let mut w = self
            .watcher
            .lock()
            .map_err(|_| SpoolError::Config("watcher mutex poisoned".into()))?;
        for path in removed {
            let _ = w.unwatch(&path);
        }
        Ok(())
    }

    /// Stop the background debounce task.
    pub fn stop(self) {
        self.task.abort();
    }
}

impl Drop for LibraryWatcher {
    fn drop(&mut self) {
        self.task.abort();
    }
}

/// Start a `notify`-based debounced filesystem watcher for all online media roots.
pub fn start_watcher(db: LibraryDb, debounce: Duration) -> SpoolResult<LibraryWatcher> {
    let (tx, mut rx) = mpsc::unbounded_channel::<Event>();

    let watcher = notify::recommended_watcher(move |res: notify::Result<Event>| match res {
        Ok(event) => {
            if is_relevant_event(&event.kind) {
                let _ = tx.send(event);
            }
        }
        Err(err) => {
            warn!(error = %err, "filesystem watcher error");
        }
    })
    .map_err(|e| SpoolError::Config(format!("failed to create filesystem watcher: {e}")))?;

    let watcher = Arc::new(Mutex::new(watcher));
    let roots = Arc::new(Mutex::new(Vec::<(String, PathBuf)>::new()));

    // Register all currently online roots.
    let existing_roots = db.list_roots()?;
    {
        let mut w = watcher
            .lock()
            .map_err(|_| SpoolError::Config("watcher mutex poisoned".into()))?;
        let mut r = roots
            .lock()
            .map_err(|_| SpoolError::Config("watcher roots mutex poisoned".into()))?;
        for root in existing_roots {
            let p = PathBuf::from(&root.path);
            let canonical = std::fs::canonicalize(&p).unwrap_or(p);
            if root.online && canonical.is_dir() {
                if let Err(err) = w.watch(&canonical, RecursiveMode::Recursive) {
                    warn!(root_id = %root.id, path = %canonical.display(), error = %err, "failed to watch root");
                }
            }
            r.push((root.id, canonical));
        }
    }

    let roots_clone = Arc::clone(&roots);
    let task = tokio::spawn(async move {
        while let Some(first_event) = rx.recv().await {
            let mut dirty_roots = HashSet::new();
            collect_matching_roots(&roots_clone, &first_event.paths, &mut dirty_roots);

            // Debounce burst of events using sleep + try_recv drain (no polling loop).
            let deadline = tokio::time::Instant::now() + debounce;
            loop {
                tokio::select! {
                    maybe_evt = rx.recv() => {
                        match maybe_evt {
                            Some(evt) => {
                                collect_matching_roots(&roots_clone, &evt.paths, &mut dirty_roots);
                            }
                            None => return,
                        }
                    }
                    _ = tokio::time::sleep_until(deadline) => break,
                }
            }

            for root_id in dirty_roots {
                debug!(root_id = %root_id, "filesystem event triggered incremental root scan");
                if let Err(err) = scan_root(&db, &root_id).await {
                    warn!(root_id = %root_id, error = %err, "watcher incremental scan failed");
                }
            }
        }
    });

    Ok(LibraryWatcher {
        watcher,
        roots,
        task,
    })
}

fn is_relevant_event(kind: &EventKind) -> bool {
    matches!(
        kind,
        EventKind::Create(_) | EventKind::Modify(_) | EventKind::Remove(_)
    )
}

fn collect_matching_roots(
    roots: &Arc<Mutex<Vec<(String, PathBuf)>>>,
    paths: &[PathBuf],
    out: &mut HashSet<String>,
) {
    let Ok(guard) = roots.lock() else {
        return;
    };
    for path in paths {
        for (root_id, root_path) in guard.iter() {
            if path.starts_with(root_path) {
                out.insert(root_id.clone());
            }
        }
    }
}
