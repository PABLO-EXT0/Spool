use std::process::Command;

use spool_core::types::DirectWifiStatus;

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

#[cfg(target_os = "linux")]
fn probe_linux() -> DirectWifiStatus {
    let nmcli_info = run_command_stdout(
        "nmcli",
        &["-t", "-f", "DEVICE,TYPE,STATE,CONNECTION", "dev", "status"],
    )
    .map(|out| parse_nmcli_dev_status(&out));

    let (wifi_interface, wifi_connected_to_ap, ethernet_active, ssid) = match nmcli_info {
        Some(info) => (
            info.wifi_interface,
            info.wifi_connected_to_ap,
            info.ethernet_active,
            info.ssid,
        ),
        None => {
            let (iface, connected) = fallback_sysfs_wifi_probe();
            (iface, connected, false, None)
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
                if state == "connected" || state.starts_with("connecting") {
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
