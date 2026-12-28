#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod ipc_client;
mod relay_ssh;
mod underpass;
mod update;

use ipc_client::IpcClient;
use serde_json::Value;
use spool_core::types::{
    DaemonStatus, DeleteDuplicatesResponse, DuplicatesScanResponse, LogsResponse,
    PairingSessionInfo,
};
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
fn list_underpass_servers() -> Vec<underpass::UnderpassServer> {
    underpass::discover_underpass_servers()
}

#[tauri::command]
async fn install_remote_relay(
    ipc: State<'_, IpcClient>,
    host: String,
    port: u16,
    user: String,
    password: Option<String>,
) -> Result<Value, String> {
    let installed = relay_ssh::install_remote_relay(relay_ssh::SshRelayInstallRequest {
        host,
        port,
        user,
        password,
        relay_bin_path: None,
    })
    .await?;
    ipc.set_relay_config(installed.host, installed.port, installed.key)
        .await
}

#[tauri::command]
async fn remove_remote_relay(
    ipc: State<'_, IpcClient>,
    host: Option<String>,
    port: Option<u16>,
    user: Option<String>,
    password: Option<String>,
) -> Result<Value, String> {
    let remote_err = match host.as_deref().map(str::trim).filter(|h| !h.is_empty()) {
        Some(trimmed_host) => {
            let ssh_port = port.unwrap_or(22);
            let ssh_user = user
                .as_deref()
                .map(str::trim)
                .filter(|u| !u.is_empty())
                .unwrap_or("root")
                .to_string();
            relay_ssh::remove_remote_relay(trimmed_host.to_string(), ssh_port, ssh_user, password)
                .await
                .err()
        }
        None => None,
    };
    let local_res = ipc.remove_relay_config().await?;
    if let Some(err) = remote_err {
        return Err(format!(
            "Removed local relay config, but remote uninstall failed: {err}"
        ));
    }
    Ok(local_res)
}

#[tauri::command]
async fn enable_boot_linger(ipc: State<'_, IpcClient>) -> Result<Value, String> {
    ipc.enable_linger().await
}

#[tauri::command]
async fn scan_duplicates(ipc: State<'_, IpcClient>) -> Result<DuplicatesScanResponse, String> {
    ipc.scan_duplicates().await
}

#[tauri::command]
async fn delete_duplicates(
    ipc: State<'_, IpcClient>,
    video_ids: Vec<String>,
    move_to_trash: bool,
) -> Result<DeleteDuplicatesResponse, String> {
    ipc.delete_duplicates(video_ids, move_to_trash).await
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
            list_underpass_servers,
            install_remote_relay,
            remove_remote_relay,
            enable_boot_linger,
            scan_duplicates,
            delete_duplicates,
            pick_folder,
            update::check_update,
            update::install_update,
        ])
        .run(tauri::generate_context!())
        .expect("error while running Spool desktop shell");
}
