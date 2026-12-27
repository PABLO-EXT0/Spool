#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod ipc_client;
mod update;

use ipc_client::IpcClient;
use serde_json::Value;
use spool_core::types::{DaemonStatus, LogsResponse, PairingSessionInfo};
use tauri::{AppHandle, State};
use tauri_plugin_dialog::DialogExt;

#[tauri::command]
async fn get_status(ipc: State<'_, IpcClient>) -> Result<DaemonStatus, String> {
    ipc.get_status().await
}

#[tauri::command]
async fn add_root(
    ipc: State<'_, IpcClient>,
    path: String,
    label: Option<String>,
) -> Result<Value, String> {
    ipc.add_root(path, label).await
}

#[tauri::command]
async fn remove_root(ipc: State<'_, IpcClient>, root_id: String) -> Result<Value, String> {
    ipc.remove_root(root_id).await
}

#[tauri::command]
async fn rescan_root(ipc: State<'_, IpcClient>, root_id: Option<String>) -> Result<Value, String> {
    ipc.rescan_root(root_id).await
}

#[tauri::command]
async fn start_pairing(ipc: State<'_, IpcClient>) -> Result<PairingSessionInfo, String> {
    ipc.start_pairing().await
}

#[tauri::command]
async fn cancel_pairing(ipc: State<'_, IpcClient>) -> Result<Value, String> {
    ipc.cancel_pairing().await
}

#[tauri::command]
async fn revoke_device(ipc: State<'_, IpcClient>, device_id: String) -> Result<Value, String> {
    ipc.revoke_device(device_id).await
}

#[tauri::command]
async fn set_autostart(ipc: State<'_, IpcClient>, enabled: bool) -> Result<Value, String> {
    ipc.set_autostart(enabled).await
}

#[tauri::command]
async fn set_direct_wifi(
    ipc: State<'_, IpcClient>,
    enabled: bool,
    user_consented_wifi_disruption: bool,
) -> Result<Value, String> {
    ipc.set_direct_wifi(enabled, user_consented_wifi_disruption)
        .await
}

#[tauri::command]
async fn get_logs(ipc: State<'_, IpcClient>) -> Result<LogsResponse, String> {
    ipc.get_logs().await
}

#[tauri::command]
async fn pick_folder(app: AppHandle) -> Result<Option<String>, String> {
    let (tx, rx) = tokio::sync::oneshot::channel();
    app.dialog().file().pick_folder(move |folder| {
        let _ = tx.send(folder.map(|p| p.to_string()));
    });
    rx.await
        .map_err(|_| "folder picker dialog closed unexpectedly".to_string())
}

fn main() {
    let ipc = IpcClient::from_env();
    let startup_ipc = ipc.clone();

    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .manage(ipc)
        .setup(move |_app| {
            tauri::async_runtime::spawn(async move {
                let _ = startup_ipc.ensure_daemon_running().await;
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_status,
            add_root,
            remove_root,
            rescan_root,
            start_pairing,
            cancel_pairing,
            revoke_device,
            set_autostart,
            set_direct_wifi,
            get_logs,
            pick_folder,
            update::check_update,
            update::install_update,
        ])
        .run(tauri::generate_context!())
        .expect("error while running Spool desktop shell");
}
