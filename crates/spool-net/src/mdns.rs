use std::net::{IpAddr, Ipv4Addr};

use mdns_sd::{ServiceDaemon, ServiceInfo};
use spool_core::error::{SpoolError, SpoolResult};
use spool_core::types::{MDNS_SERVICE_TYPE, PROTOCOL_VERSION};
use tracing::{info, warn};

use crate::ip::validate_listen_ip;

/// Advertises Spool over mDNS/DNS-SD as `_spool._tcp.local.`.
pub struct MdnsAdvertiser {
    daemon: Option<ServiceDaemon>,
    service_fullname: Option<String>,
}

impl MdnsAdvertiser {
    /// Starts advertising the Spool HTTPS service on the local network.
    ///
    /// TXT records published:
    /// - `ver=1` (from `PROTOCOL_VERSION`)
    /// - `fp=<short_fp>`
    /// - `host=<host_name>`
    ///
    /// Rejects non-LAN IP addresses via `validate_listen_ip`. If mDNS cannot be
    /// initialized (for example in restricted CI/sandbox environments), logs a
    /// warning and returns an `Err`.
    pub fn start(
        instance_name: &str,
        host_name: &str,
        port: u16,
        ip: Option<Ipv4Addr>,
        short_fp: &str,
    ) -> SpoolResult<Self> {
        if let Some(v4) = ip {
            validate_listen_ip(IpAddr::V4(v4))?;
        }

        let daemon = ServiceDaemon::new().map_err(|e| {
            warn!("mDNS daemon unavailable: {e}");
            SpoolError::Config(format!("failed to start mDNS daemon: {e}"))
        })?;

        let host_label = sanitize_host_label(host_name);
        let fqdn = format!("{host_label}.local.");
        let ip_str = ip.map(|addr| addr.to_string()).unwrap_or_default();

        let ver_str = PROTOCOL_VERSION.to_string();
        let properties = [
            ("ver", ver_str.as_str()),
            ("fp", short_fp),
            ("host", host_name),
        ];

        let mut service_info = ServiceInfo::new(
            MDNS_SERVICE_TYPE,
            instance_name,
            &fqdn,
            ip_str.as_str(),
            port,
            &properties[..],
        )
        .map_err(|e| {
            warn!("failed to construct mDNS ServiceInfo: {e}");
            SpoolError::Config(format!("invalid mDNS service info: {e}"))
        })?;

        if ip.is_none() {
            service_info = service_info.enable_addr_auto();
        }

        let fullname = service_info.get_fullname().to_string();

        if let Err(e) = daemon.register(service_info) {
            warn!("failed to register mDNS service {fullname}: {e}");
            let _ = daemon.shutdown();
            return Err(SpoolError::Config(format!(
                "failed to register mDNS service: {e}"
            )));
        }

        info!(
            service = %fullname,
            port,
            ip = ?ip,
            "mDNS advertisement started"
        );

        Ok(Self {
            daemon: Some(daemon),
            service_fullname: Some(fullname),
        })
    }

    /// Returns true if the advertiser is currently registered and active.
    pub fn is_active(&self) -> bool {
        self.daemon.is_some() && self.service_fullname.is_some()
    }

    /// Returns the registered DNS-SD service fullname if active.
    pub fn fullname(&self) -> Option<&str> {
        self.service_fullname.as_deref()
    }

    /// Unregisters the service and shuts down the mDNS daemon cleanly.
    /// Safe to call multiple times.
    pub fn shutdown(&mut self) {
        if let (Some(daemon), Some(fullname)) = (self.daemon.as_ref(), self.service_fullname.take())
        {
            if let Err(e) = daemon.unregister(&fullname) {
                warn!("failed to unregister mDNS service {fullname}: {e}");
            }
        }
        if let Some(daemon) = self.daemon.take() {
            if let Err(e) = daemon.shutdown() {
                warn!("mDNS daemon shutdown error: {e}");
            }
        }
    }
}

impl Drop for MdnsAdvertiser {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn sanitize_host_label(host_name: &str) -> String {
    let base = host_name
        .strip_suffix(".local.")
        .or_else(|| host_name.strip_suffix(".local"))
        .unwrap_or(host_name);
    let mut out = String::with_capacity(base.len());
    for ch in base.chars() {
        if ch.is_ascii_alphanumeric() || ch == '-' {
            out.push(ch.to_ascii_lowercase());
        } else if (ch == '_' || ch == ' ' || ch == '.') && !out.ends_with('-') && !out.is_empty() {
            out.push('-');
        }
    }
    let trimmed = out.trim_matches('-');
    if trimmed.is_empty() {
        "spool-host".to_string()
    } else {
        trimmed.to_string()
    }
}
