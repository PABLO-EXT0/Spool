//! User-initiated in-app update checks and signed self-updates.

use serde::Serialize;
use tauri::AppHandle;
#[cfg(target_os = "linux")]
use tauri::Manager;
use tauri_plugin_updater::{Update, UpdaterExt};

const RELEASES_URL: &str = "https://github.com/PABLO-EXT0/Spool/releases/latest";

#[derive(Debug, Clone, Serialize)]
pub struct UpdateCheckResult {
    pub current_version: String,
    pub available_version: Option<String>,
    pub notes: Option<String>,
    pub can_self_install: bool,
}

fn can_self_install(_app: &AppHandle) -> bool {
    #[cfg(target_os = "linux")]
    {
        _app.env().appimage.is_some()
    }
    #[cfg(target_os = "windows")]
    {
        true
    }
    #[cfg(not(any(target_os = "linux", target_os = "windows")))]
    {
        false
    }
}

async fn fetch_update(app: &AppHandle) -> Result<Option<Update>, String> {
    let fail = |e: tauri_plugin_updater::Error| format!("Could not check for updates ({e}).");
    app.updater().map_err(fail)?.check().await.map_err(fail)
}

/// Checks the signed update feed when requested by the user. Installs nothing.
#[tauri::command]
pub async fn check_update(app: AppHandle) -> Result<UpdateCheckResult, String> {
    let current_version = app.package_info().version.to_string();
    let self_install = can_self_install(&app);
    let update = fetch_update(&app).await?;

    let (available_version, notes) = match update {
        Some(u) => {
            let trimmed_notes = u
                .body
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            (Some(u.version), trimmed_notes)
        }
        None => (None, None),
    };

    Ok(UpdateCheckResult {
        current_version,
        available_version,
        notes,
        can_self_install: self_install,
    })
}

/// Downloads, verifies the Ed25519 signature against `tauri.conf.json`, installs,
/// and restarts the desktop app.
#[tauri::command]
pub async fn install_update(app: AppHandle) -> Result<(), String> {
    #[cfg(target_os = "linux")]
    if app.env().appimage.is_none() {
        return Err(format!(
            "Self-update is only available for the AppImage build. Download the latest .deb or AppImage from {RELEASES_URL}"
        ));
    }

    let Some(update) = fetch_update(&app).await? else {
        return Err("Spool is already up to date.".into());
    };

    update
        .download_and_install(|_, _| {}, || {})
        .await
        .map_err(|e| format!("The update did not install ({e})."))?;

    app.restart()
}
