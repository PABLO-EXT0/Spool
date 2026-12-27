use std::process::Command;

use spool_core::error::{SpoolError, SpoolResult};
use spool_core::types::DirectWifiStatus;

pub const DIRECT_WIFI_PROFILE_NAME: &str = "spool-direct-ap";
pub const DIRECT_WIFI_ADDRESS: &str = "10.42.0.1";
const DIRECT_WIFI_CIDR: &str = "10.42.0.1/24";

/// Performs a read-only capability and safety probe for Direct Wi-Fi (AP / P2P-GO).
///
/// Never modifies network state or activates an access point.
pub fn probe_direct_wifi() -> DirectWifiStatus {
    #[cfg(target_os = "linux")]
    {
        probe_linux()
    }
    #[cfg(not(target_os = "linux"))]
    {
        DirectWifiStatus {
            supported: false,
            active: false,
            wifi_interface: None,
            wifi_connected_to_ap: false,
            ethernet_active: false,
            ssid: None,
            address: None,
            reason: "Direct Wi-Fi probing is only implemented on Linux.".to_string(),
        }
    }
}

/// Validates whether Direct Wi-Fi AP activation is permitted given the current probe status
/// and whether the user explicitly consented to disrupting an active Wi-Fi uplink.
pub fn check_direct_wifi_consent(
    status: &DirectWifiStatus,
    user_consented_wifi_disruption: bool,
) -> SpoolResult<()> {
    if !status.supported {
        return Err(SpoolError::Config(format!(
            "Direct Wi-Fi is not supported on this host: {}",
            status.reason
        )));
    }
    if status.wifi_interface.is_none() {
        return Err(SpoolError::Config(
            "No Wi-Fi interface detected for Direct Wi-Fi AP".to_string(),
        ));
    }
    if status.wifi_connected_to_ap && !user_consented_wifi_disruption {
        return Err(SpoolError::Config(
            "Enabling Direct Wi-Fi on an active Wi-Fi interface would disrupt your internet connection; explicit user consent is required".to_string(),
        ));
    }
    Ok(())
}

/// Generates a Direct Wi-Fi SSID of the form `Spool-Direct-<4 hex chars>` and a
/// random 16-character alphanumeric WPA2 passphrase.
pub fn generate_direct_wifi_credentials() -> SpoolResult<(String, String)> {
    let mut entropy = [0u8; 2 + 16];
    read_urandom(&mut entropy)?;
    Ok(format_direct_wifi_credentials(&entropy))
}

pub(crate) fn format_direct_wifi_credentials(entropy: &[u8; 18]) -> (String, String) {
    const ALNUM: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    let ssid = format!("Spool-Direct-{:02x}{:02x}", entropy[0], entropy[1]);
    let passphrase: String = entropy[2..]
        .iter()
        .map(|b| ALNUM[(*b as usize) % ALNUM.len()] as char)
        .collect();
    (ssid, passphrase)
}

#[cfg(target_os = "linux")]
fn read_urandom(buf: &mut [u8]) -> SpoolResult<()> {
    use std::io::Read;
    let mut file = std::fs::File::open("/dev/urandom")
        .map_err(|e| SpoolError::Config(format!("failed to open /dev/urandom: {e}")))?;
    file.read_exact(buf)
        .map_err(|e| SpoolError::Config(format!("failed to read /dev/urandom: {e}")))?;
    Ok(())
}

#[cfg(not(target_os = "linux"))]
fn read_urandom(_buf: &mut [u8]) -> SpoolResult<()> {
    Err(SpoolError::Config(
        "Direct Wi-Fi AP credential generation is only implemented on Linux.".to_string(),
    ))
}

/// Builds the ordered `nmcli` argument lists used to recreate and bring up the
/// local-only `spool-direct-ap` hotspot profile.
pub fn build_nmcli_create_ap_args(iface: &str, ssid: &str, psk: &str) -> Vec<Vec<String>> {
    let delete_args = vec![
        "connection".to_string(),
        "delete".to_string(),
        DIRECT_WIFI_PROFILE_NAME.to_string(),
    ];
    let add_args = vec![
        "connection".to_string(),
        "add".to_string(),
        "type".to_string(),
        "wifi".to_string(),
        "ifname".to_string(),
        iface.to_string(),
        "con-name".to_string(),
        DIRECT_WIFI_PROFILE_NAME.to_string(),
        "autoconnect".to_string(),
        "no".to_string(),
        "ssid".to_string(),
        ssid.to_string(),
    ];
    let modify_args = vec![
        "connection".to_string(),
        "modify".to_string(),
        DIRECT_WIFI_PROFILE_NAME.to_string(),
        "802-11-wireless.mode".to_string(),
        "ap".to_string(),
        "802-11-wireless.band".to_string(),
        "bg".to_string(),
        "ipv4.method".to_string(),
        "shared".to_string(),
        "ipv4.addresses".to_string(),
        DIRECT_WIFI_CIDR.to_string(),
        "ipv4.never-default".to_string(),
        "yes".to_string(),
        "ipv6.method".to_string(),
        "ignore".to_string(),
        "wifi-sec.key-mgmt".to_string(),
        "wpa-psk".to_string(),
        "wifi-sec.psk".to_string(),
        psk.to_string(),
    ];
    let up_args = vec![
        "connection".to_string(),
        "up".to_string(),
        DIRECT_WIFI_PROFILE_NAME.to_string(),
    ];
    vec![delete_args, add_args, modify_args, up_args]
}

/// Enables the local-only Direct Wi-Fi AP via NetworkManager (`nmcli`).
///
/// Refuses to activate if the adapter is unsupported or if Wi-Fi is currently connected
/// to an AP without explicit `user_consented_wifi_disruption = true`.
pub fn enable_direct_wifi(user_consented_wifi_disruption: bool) -> SpoolResult<DirectWifiStatus> {
    #[cfg(target_os = "linux")]
    {
        let status = probe_direct_wifi();
        check_direct_wifi_consent(&status, user_consented_wifi_disruption)?;
        let iface = status
            .wifi_interface
            .clone()
            .ok_or_else(|| SpoolError::Config("No Wi-Fi interface detected".to_string()))?;

        let (ssid, psk) = generate_direct_wifi_credentials()?;
        let commands = build_nmcli_create_ap_args(&iface, &ssid, &psk);

        // First command deletes any stale profile; ignore errors if it does not exist.
        if let Some(delete_cmd) = commands.first() {
            let _ = Command::new("nmcli").args(delete_cmd).output();
        }

        for cmd_args in commands.iter().skip(1) {
            run_nmcli_checked(cmd_args, &psk)?;
        }

        Ok(DirectWifiStatus {
            supported: true,
            active: true,
            wifi_interface: Some(iface.clone()),
            wifi_connected_to_ap: false,
            ethernet_active: status.ethernet_active,
            ssid: Some(ssid),
            address: Some(DIRECT_WIFI_ADDRESS.to_string()),
            reason: format!(
                "Direct Wi-Fi AP ({DIRECT_WIFI_PROFILE_NAME}) is active on {iface} at {DIRECT_WIFI_ADDRESS}."
            ),
        })
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = user_consented_wifi_disruption;
        Err(SpoolError::Config(
            "Direct Wi-Fi AP control is only implemented on Linux.".to_string(),
        ))
    }
}

/// Idempotently brings down and deletes the `spool-direct-ap` NetworkManager profile,
/// returning a fresh `probe_direct_wifi()` status.
pub fn disable_direct_wifi() -> SpoolResult<DirectWifiStatus> {
    #[cfg(target_os = "linux")]
    {
        let _ = Command::new("nmcli")
            .args(["connection", "down", DIRECT_WIFI_PROFILE_NAME])
            .output();
        let _ = Command::new("nmcli")
            .args(["connection", "delete", DIRECT_WIFI_PROFILE_NAME])
            .output();
        Ok(probe_direct_wifi())
    }
    #[cfg(not(target_os = "linux"))]
    {
        Ok(probe_direct_wifi())
    }
}

#[cfg(target_os = "linux")]
fn run_nmcli_checked(args: &[String], secret_to_redact: &str) -> SpoolResult<()> {
    let output = Command::new("nmcli")
        .args(args)
        .output()
        .map_err(|e| SpoolError::Config(format!("failed to execute nmcli: {e}")))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        let stdout = String::from_utf8_lossy(&output.stdout);
        let detail = if !stderr.trim().is_empty() {
            stderr.trim()
        } else {
            stdout.trim()
        };
        let sanitized = detail.replace(secret_to_redact, "<redacted>");
        return Err(SpoolError::Config(format!(
            "nmcli failed ({}): {sanitized}",
            output.status
        )));
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn probe_linux() -> DirectWifiStatus {
    let nmcli_info = run_command_stdout(
        "nmcli",
        &["-t", "-f", "DEVICE,TYPE,STATE,CONNECTION", "dev", "status"],
    )
    .map(|out| parse_nmcli_dev_status(&out));

    let (wifi_interface, wifi_connected_to_ap, ethernet_active, ssid, ap_active) = match nmcli_info
    {
        Some(info) => (
            info.wifi_interface,
            info.wifi_connected_to_ap,
            info.ethernet_active,
            info.ssid,
            info.ap_active,
        ),
        None => {
            let (iface, connected) = fallback_sysfs_wifi_probe();
            (iface, connected, false, None, false)
        }
    };

    if wifi_interface.is_none() {
        return DirectWifiStatus {
            supported: false,
            active: false,
            wifi_interface: None,
            wifi_connected_to_ap: false,
            ethernet_active,
            ssid: None,
            address: None,
            reason: "No Wi-Fi interface detected on this host.".to_string(),
        };
    }

    if ap_active {
        let iface = wifi_interface.clone().unwrap_or_default();
        return DirectWifiStatus {
            supported: true,
            active: true,
            wifi_interface,
            wifi_connected_to_ap: false,
            ethernet_active,
            ssid,
            address: Some(DIRECT_WIFI_ADDRESS.to_string()),
            reason: format!(
                "Direct Wi-Fi AP ({DIRECT_WIFI_PROFILE_NAME}) is active on {iface} at {DIRECT_WIFI_ADDRESS}."
            ),
        };
    }

    let iw_supported =
        run_command_stdout("iw", &["list"]).map(|out| parse_iw_supports_ap_or_p2p(&out));

    let (supported, reason) = match iw_supported {
        Some(true) => {
            if ethernet_active {
                (
                    true,
                    "Direct Wi-Fi (AP/P2P-GO) is supported and Ethernet is active, so it can run without disrupting internet.".to_string(),
                )
            } else if !wifi_connected_to_ap {
                (
                    true,
                    "Direct Wi-Fi (AP/P2P-GO) is supported and Wi-Fi is not connected to an AP, so it can run without disrupting an active Wi-Fi uplink.".to_string(),
                )
            } else {
                (
                    true,
                    "Direct Wi-Fi (AP/P2P-GO) is supported, but Wi-Fi is connected to an AP with no active Ethernet uplink; enabling it may disrupt internet unless user consents.".to_string(),
                )
            }
        }
        Some(false) => (
            false,
            "Wi-Fi adapter does not advertise AP or P2P-GO mode support in `iw list`.".to_string(),
        ),
        None => (
            false,
            "`iw` tool is unavailable; cannot verify AP/P2P-GO capability on this host."
                .to_string(),
        ),
    };

    DirectWifiStatus {
        supported,
        active: false,
        wifi_interface,
        wifi_connected_to_ap,
        ethernet_active,
        ssid,
        address: None,
        reason,
    }
}

#[cfg(target_os = "linux")]
fn run_command_stdout(program: &str, args: &[&str]) -> Option<String> {
    let output = Command::new(program).args(args).output().ok()?;
    if !output.status.success() {
        return None;
    }
    Some(String::from_utf8_lossy(&output.stdout).into_owned())
}

#[cfg(target_os = "linux")]
fn fallback_sysfs_wifi_probe() -> (Option<String>, bool) {
    let Ok(entries) = std::fs::read_dir("/sys/class/net") else {
        return (None, false);
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.join("wireless").is_dir() {
            let iface = entry.file_name().to_string_lossy().into_owned();
            let connected = std::fs::read_to_string(path.join("operstate"))
                .map(|s| s.trim() == "up")
                .unwrap_or(false);
            return (Some(iface), connected);
        }
    }
    (None, false)
}

#[derive(Debug, Default, PartialEq, Eq)]
pub(crate) struct NmcliProbe {
    pub wifi_interface: Option<String>,
    pub wifi_connected_to_ap: bool,
    pub ethernet_active: bool,
    pub ssid: Option<String>,
    pub ap_active: bool,
}

/// Parses terse `nmcli -t -f DEVICE,TYPE,STATE,CONNECTION dev status` output.
pub(crate) fn parse_nmcli_dev_status(output: &str) -> NmcliProbe {
    let mut probe = NmcliProbe::default();

    for line in output.lines() {
        let fields = split_nmcli_terse_line(line);
        if fields.len() < 3 {
            continue;
        }
        let device = fields[0].as_str();
        let dev_type = fields[1].as_str();
        let state = fields[2].as_str();
        let connection = fields.get(3).map(|s| s.as_str()).unwrap_or("");

        match dev_type {
            "wifi" => {
                if probe.wifi_interface.is_none() {
                    probe.wifi_interface = Some(device.to_string());
                }
                if state == "connected" && connection == DIRECT_WIFI_PROFILE_NAME {
                    probe.ap_active = true;
                    probe.ssid = Some(connection.to_string());
                } else if state == "connected" || state.starts_with("connecting") {
                    probe.wifi_connected_to_ap = true;
                    if !connection.is_empty() && connection != "--" {
                        probe.ssid = Some(connection.to_string());
                    }
                }
            }
            "ethernet" if state == "connected" => {
                probe.ethernet_active = true;
            }
            _ => {}
        }
    }

    probe
}

fn split_nmcli_terse_line(line: &str) -> Vec<String> {
    let mut fields = Vec::new();
    let mut current = String::new();
    let mut chars = line.chars().peekable();
    while let Some(ch) = chars.next() {
        if ch == '\\' {
            if let Some(next) = chars.next() {
                current.push(next);
            }
        } else if ch == ':' {
            fields.push(std::mem::take(&mut current));
        } else {
            current.push(ch);
        }
    }
    fields.push(current);
    fields
}

/// Checks whether `iw list` advertises `AP` or `P2P-GO` under `Supported interface modes:`.
pub(crate) fn parse_iw_supports_ap_or_p2p(output: &str) -> bool {
    let mut in_modes = false;
    for line in output.lines() {
        let trimmed = line.trim();
        if trimmed == "Supported interface modes:" {
            in_modes = true;
            continue;
        }
        if in_modes {
            if let Some(mode) = trimmed.strip_prefix('*') {
                let mode = mode.trim();
                if mode == "AP" || mode == "P2P-GO" {
                    return true;
                }
            } else if !trimmed.is_empty() {
                in_modes = false;
            }
        }
    }
    false
}
