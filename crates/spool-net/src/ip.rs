use std::collections::HashSet;
use std::net::{IpAddr, Ipv4Addr, UdpSocket};
use std::process::Command;

use spool_core::error::{SpoolError, SpoolResult};

/// Returns true ONLY for:
/// - RFC1918 IPv4 (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`)
/// - CGNAT shared IPv4 (`100.64.0.0/10`, used by Tailscale/WireGuard VPN interfaces)
/// - IPv4 link-local (`169.254.0.0/16`)
/// - IPv4 loopback (`127.0.0.0/8`)
/// - IPv6 loopback (`::1`)
/// - IPv6 ULA (`fc00::/7`)
/// - IPv6 link-local (`fe80::/10`)
///
/// Strictly rejects all public WAN IPs, multicast, documentation ranges,
/// unspecified addresses (`0.0.0.0`, `::`), and IPv4-mapped IPv6 addresses.
pub fn is_private_lan_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            if v4.is_unspecified() {
                return false;
            }
            v4.is_private() || is_cgnat_ipv4(v4) || v4.is_link_local() || v4.is_loopback()
        }
        IpAddr::V6(v6) => {
            if v6.is_unspecified() {
                return false;
            }
            if v6.is_loopback() {
                return true;
            }
            let first = v6.segments()[0];
            let is_ula = (first & 0xfe00) == 0xfc00;
            let is_link_local = (first & 0xffc0) == 0xfe80;
            is_ula || is_link_local
        }
    }
}

/// Validates that a listen address is strictly a private LAN / CGNAT VPN / loopback / link-local IP.
pub fn validate_listen_ip(ip: IpAddr) -> SpoolResult<IpAddr> {
    if is_private_lan_ip(ip) {
        Ok(ip)
    } else {
        Err(SpoolError::PublicAddressRejected(ip.to_string()))
    }
}

/// Returns true if the IPv4 address belongs to RFC1918 private space.
pub fn is_rfc1918_ipv4(ip: Ipv4Addr) -> bool {
    ip.is_private()
}

/// Returns true if the IPv4 address belongs to CGNAT shared space (`100.64.0.0/10`),
/// commonly used by Tailscale and WireGuard VPN interfaces.
pub fn is_cgnat_ipv4(ip: Ipv4Addr) -> bool {
    let octets = ip.octets();
    octets[0] == 100 && (octets[1] & 0xc0) == 64
}

/// Discovers non-loopback RFC1918 and CGNAT VPN IPv4 addresses on the host without unsafe code.
///
/// Uses `ip -4 -o addr show` on Linux with a UDP routing-table fallback
/// (connects without sending any packets).
pub fn local_lan_ipv4s() -> Vec<Ipv4Addr> {
    let mut seen = HashSet::new();
    let mut addrs = Vec::new();

    if let Ok(output) = Command::new("ip")
        .args(["-4", "-o", "addr", "show"])
        .output()
    {
        if output.status.success() {
            let stdout = String::from_utf8_lossy(&output.stdout);
            for ip in parse_ip_addr_show(&stdout) {
                if (is_rfc1918_ipv4(ip) || is_cgnat_ipv4(ip)) && seen.insert(ip) {
                    addrs.push(ip);
                }
            }
        }
    }

    // Fallback (or supplement if `ip` is unavailable / returned nothing).
    if addrs.is_empty() {
        for target in [
            "192.0.2.1:80",
            "192.168.0.1:80",
            "10.0.0.1:80",
            "172.16.0.1:80",
        ] {
            if let Some(ip) = probe_udp_source_ipv4(target) {
                if (is_rfc1918_ipv4(ip) || is_cgnat_ipv4(ip)) && seen.insert(ip) {
                    addrs.push(ip);
                }
            }
        }
    }

    addrs
}

fn interface_priority(iface: &str) -> u8 {
    let name = iface.split('@').next().unwrap_or(iface);
    if name.starts_with("en") || name.starts_with("eth") || name.starts_with("wl") {
        0
    } else if [
        "docker",
        "virbr",
        "br-",
        "veth",
        "tailscale",
        "underpass",
        "tun",
        "tap",
        "wg",
        "cni",
        "flannel",
        "podman",
    ]
    .iter()
    .any(|prefix| name.starts_with(prefix))
    {
        2
    } else {
        1
    }
}

/// Parses `inet <ip>/<prefix>` tokens from `ip -4 -o addr show` output,
/// ordering physical LAN interfaces ahead of other and virtual/container/VPN interfaces.
pub(crate) fn parse_ip_addr_show(output: &str) -> Vec<Ipv4Addr> {
    let mut entries: Vec<(u8, Ipv4Addr)> = Vec::new();
    for line in output.lines() {
        let mut tokens = line.split_whitespace();
        let _idx = tokens.next();
        let iface = tokens.next().unwrap_or("");
        while let Some(tok) = tokens.next() {
            if tok == "inet" {
                if let Some(cidr) = tokens.next() {
                    let ip_str = cidr.split('/').next().unwrap_or(cidr);
                    if let Ok(ip) = ip_str.parse::<Ipv4Addr>() {
                        entries.push((interface_priority(iface), ip));
                    }
                }
                break;
            }
        }
    }
    entries.sort_by_key(|(prio, _)| *prio);
    entries.into_iter().map(|(_, ip)| ip).collect()
}

fn probe_udp_source_ipv4(target: &str) -> Option<Ipv4Addr> {
    let socket = UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect(target).ok()?;
    match socket.local_addr().ok()?.ip() {
        IpAddr::V4(v4) => Some(v4),
        IpAddr::V6(_) => None,
    }
}

/// Returns the preferred primary RFC1918 IPv4 address for LAN pairing/advertising.
///
/// Preference order:
/// 1. `192.168.x.x`
/// 2. `10.x.x.x`
/// 3. `172.16-31.x.x`
pub fn primary_lan_ip() -> Option<Ipv4Addr> {
    let candidates = local_lan_ipv4s();
    select_primary_lan_ip(&candidates)
}

pub(crate) fn select_primary_lan_ip(candidates: &[Ipv4Addr]) -> Option<Ipv4Addr> {
    let priority = |ip: &Ipv4Addr| -> u8 {
        let octets = ip.octets();
        if octets[0] == 192 && octets[1] == 168 {
            0
        } else if octets[0] == 10 {
            1
        } else if octets[0] == 172 && (16..=31).contains(&octets[1]) {
            2
        } else {
            3
        }
    };

    candidates
        .iter()
        .copied()
        .filter(|ip| is_rfc1918_ipv4(*ip))
        .min_by_key(priority)
}

/// Returns the host's human-readable name for mDNS and pairing display.
pub fn system_hostname() -> String {
    if let Ok(raw) = std::fs::read_to_string("/etc/hostname") {
        let trimmed = raw.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }

    for var in ["HOSTNAME", "COMPUTERNAME"] {
        if let Ok(val) = std::env::var(var) {
            let trimmed = val.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }

    if let Ok(output) = Command::new("hostname").output() {
        if output.status.success() {
            let raw = String::from_utf8_lossy(&output.stdout);
            let trimmed = raw.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }

    "spool-host".to_string()
}
