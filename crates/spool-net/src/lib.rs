pub mod direct_wifi;
pub mod ip;
pub mod mdns;

pub use direct_wifi::probe_direct_wifi;
pub use ip::{
    is_private_lan_ip, local_lan_ipv4s, primary_lan_ip, system_hostname, validate_listen_ip,
};
pub use mdns::MdnsAdvertiser;

#[cfg(test)]
mod tests {
    use std::net::{IpAddr, Ipv4Addr};

    use super::*;
    use spool_core::error::SpoolError;

    #[test]
    fn accepts_rfc1918_link_local_and_loopback() {
        let valid = [
            "10.0.0.1",
            "10.255.255.254",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.0.1",
            "192.168.1.42",
            "169.254.1.10",
            "127.0.0.1",
            "127.0.1.1",
            "::1",
            "fc00::1",
            "fd12:3456:789a::1",
            "fe80::1",
            "febf::dead:beef",
        ];

        for raw in valid {
            let ip: IpAddr = raw.parse().unwrap();
            assert!(
                is_private_lan_ip(ip),
                "expected LAN IP to be accepted: {raw}"
            );
            assert_eq!(validate_listen_ip(ip).unwrap(), ip);
        }
    }

    #[test]
    fn rejects_public_wan_and_unspecified_ips() {
        let invalid = [
            "0.0.0.0",
            "::",
            "8.8.8.8",
            "1.1.1.1",
            "172.15.255.255",
            "172.32.0.0",
            "192.169.0.1",
            "100.64.0.1",
            "2001:4860:4860::8888",
            "2606:4700:4700::1111",
            "ff02::1",
            "::ffff:8.8.8.8",
            "::ffff:192.168.1.1",
        ];

        for raw in invalid {
            let ip: IpAddr = raw.parse().unwrap();
            assert!(!is_private_lan_ip(ip), "expected IP to be rejected: {raw}");
            assert!(matches!(
                validate_listen_ip(ip),
                Err(SpoolError::PublicAddressRejected(_))
            ));
        }
    }

    #[test]
    fn parses_ip_addr_show_output() {
        let sample = "\
1: lo    inet 127.0.0.1/8 scope host lo\\       valid_lft forever preferred_lft forever
2: eth0    inet 192.168.1.50/24 brd 192.168.1.255 scope global eth0\\       valid_lft 3600 preferred_lft 3600
3: tun0    inet 10.8.0.2/24 scope global tun0\\       valid_lft forever preferred_lft forever
";
        let ips = ip::parse_ip_addr_show(sample);
        assert_eq!(
            ips,
            vec![
                Ipv4Addr::new(127, 0, 0, 1),
                Ipv4Addr::new(192, 168, 1, 50),
                Ipv4Addr::new(10, 8, 0, 2),
            ]
        );
    }

    #[test]
    fn selects_primary_lan_ip_with_rfc1918_preference() {
        let ips = vec![
            Ipv4Addr::new(172, 16, 0, 5),
            Ipv4Addr::new(10, 0, 0, 2),
            Ipv4Addr::new(192, 168, 1, 10),
        ];
        assert_eq!(
            ip::select_primary_lan_ip(&ips),
            Some(Ipv4Addr::new(192, 168, 1, 10))
        );

        let no_192 = vec![Ipv4Addr::new(172, 20, 1, 5), Ipv4Addr::new(10, 0, 0, 2)];
        assert_eq!(
            ip::select_primary_lan_ip(&no_192),
            Some(Ipv4Addr::new(10, 0, 0, 2))
        );
    }

    #[test]
    fn system_hostname_is_non_empty() {
        assert!(!system_hostname().trim().is_empty());
    }

    #[test]
    fn parses_nmcli_and_iw_outputs() {
        let nmcli = "\
wlp2s0:wifi:connected:My\\:HomeWifi
enp3s0:ethernet:connected:Wired connection 1
lo:loopback:connected (externally):lo
";
        let parsed = direct_wifi::parse_nmcli_dev_status(nmcli);
        assert_eq!(parsed.wifi_interface.as_deref(), Some("wlp2s0"));
        assert!(parsed.wifi_connected_to_ap);
        assert!(parsed.ethernet_active);
        assert_eq!(parsed.ssid.as_deref(), Some("My:HomeWifi"));

        let iw_yes = "\
Wiphy phy0
\tSupported interface modes:
\t\t * managed
\t\t * AP
\t\t * monitor
\tBand 1:
";
        assert!(direct_wifi::parse_iw_supports_ap_or_p2p(iw_yes));

        let iw_no = "\
Wiphy phy0
\tSupported interface modes:
\t\t * managed
\t\t * monitor
\tBand 1:
";
        assert!(!direct_wifi::parse_iw_supports_ap_or_p2p(iw_no));
    }

    #[test]
    fn probe_direct_wifi_does_not_panic() {
        let status = probe_direct_wifi();
        assert!(!status.active);
        assert!(!status.reason.is_empty());
    }

    #[test]
    fn mdns_rejects_public_wan_ip() {
        let res = MdnsAdvertiser::start(
            "spool-test",
            "test-host",
            7433,
            Some(Ipv4Addr::new(8, 8, 8, 8)),
            "deadbeef",
        );
        assert!(matches!(res, Err(SpoolError::PublicAddressRejected(_))));
    }
}
