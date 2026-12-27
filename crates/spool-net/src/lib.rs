pub mod direct_wifi;
pub mod ip;
pub mod mdns;

pub use direct_wifi::{
    build_nmcli_create_ap_args, check_direct_wifi_consent, disable_direct_wifi, enable_direct_wifi,
    generate_direct_wifi_credentials, probe_direct_wifi, DIRECT_WIFI_ADDRESS,
    DIRECT_WIFI_PROFILE_NAME,
};
pub use ip::{
    is_cgnat_ipv4, is_private_lan_ip, local_lan_ipv4s, primary_lan_ip, system_hostname,
    validate_listen_ip,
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
            "100.64.0.1",
            "100.119.5.27",
            "100.127.255.254",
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
            "100.63.255.255",
            "100.128.0.0",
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
                Ipv4Addr::new(192, 168, 1, 50),
                Ipv4Addr::new(127, 0, 0, 1),
                Ipv4Addr::new(10, 8, 0, 2),
            ]
        );
    }

    #[test]
    fn prioritizes_physical_lan_over_virtual_interfaces_regardless_of_order() {
        let sample_virtual_first = "\
3: virbr0    inet 192.168.122.1/24 brd 192.168.122.255 scope global virbr0\\       valid_lft forever preferred_lft forever
4: docker0    inet 172.17.0.1/16 brd 172.17.255.255 scope global docker0\\       valid_lft forever preferred_lft forever
2: enp8s0    inet 192.168.100.3/24 brd 192.168.100.255 scope global enp8s0\\       valid_lft 3600 preferred_lft 3600
";
        let parsed_a = ip::parse_ip_addr_show(sample_virtual_first);
        assert_eq!(parsed_a[0], Ipv4Addr::new(192, 168, 100, 3));
        assert_eq!(
            ip::select_primary_lan_ip(&parsed_a),
            Some(Ipv4Addr::new(192, 168, 100, 3))
        );

        let sample_physical_first = "\
2: enp8s0    inet 192.168.100.3/24 brd 192.168.100.255 scope global enp8s0\\       valid_lft 3600 preferred_lft 3600
3: virbr0    inet 192.168.122.1/24 brd 192.168.122.255 scope global virbr0\\       valid_lft forever preferred_lft forever
4: docker0    inet 172.17.0.1/16 brd 172.17.255.255 scope global docker0\\       valid_lft forever preferred_lft forever
";
        let parsed_b = ip::parse_ip_addr_show(sample_physical_first);
        assert_eq!(parsed_b[0], Ipv4Addr::new(192, 168, 100, 3));
        assert_eq!(
            ip::select_primary_lan_ip(&parsed_b),
            Some(Ipv4Addr::new(192, 168, 100, 3))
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

        let with_cgnat = vec![
            Ipv4Addr::new(100, 119, 5, 27),
            Ipv4Addr::new(192, 168, 100, 3),
        ];
        assert_eq!(
            ip::select_primary_lan_ip(&with_cgnat),
            Some(Ipv4Addr::new(192, 168, 100, 3))
        );
    }

    #[test]
    fn recognizes_cgnat_ipv4_range_only() {
        assert!(is_cgnat_ipv4(Ipv4Addr::new(100, 64, 0, 0)));
        assert!(is_cgnat_ipv4(Ipv4Addr::new(100, 119, 5, 27)));
        assert!(is_cgnat_ipv4(Ipv4Addr::new(100, 127, 255, 255)));
        assert!(!is_cgnat_ipv4(Ipv4Addr::new(100, 63, 255, 255)));
        assert!(!is_cgnat_ipv4(Ipv4Addr::new(100, 128, 0, 0)));
        assert!(!is_cgnat_ipv4(Ipv4Addr::new(192, 168, 1, 1)));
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
    fn parses_nmcli_active_spool_ap_profile() {
        let nmcli = "\
wlp2s0:wifi:connected:spool-direct-ap
enp3s0:ethernet:connected:Wired connection 1
";
        let parsed = direct_wifi::parse_nmcli_dev_status(nmcli);
        assert_eq!(parsed.wifi_interface.as_deref(), Some("wlp2s0"));
        assert!(!parsed.wifi_connected_to_ap);
        assert!(parsed.ap_active);
        assert!(parsed.ethernet_active);
    }

    #[test]
    fn check_direct_wifi_consent_enforces_safety_rules() {
        use spool_core::types::DirectWifiStatus;

        let base_active_wifi = DirectWifiStatus {
            supported: true,
            active: false,
            wifi_interface: Some("wlp2s0".to_string()),
            wifi_connected_to_ap: true,
            ethernet_active: false,
            ssid: Some("HomeWiFi".to_string()),
            address: None,
            reason: "ok".to_string(),
        };

        // Refuses when Wi-Fi is connected without explicit user consent.
        let err = check_direct_wifi_consent(&base_active_wifi, false).unwrap_err();
        assert!(
            matches!(err, SpoolError::Config(ref msg) if msg.contains("explicit user consent"))
        );

        // Allows when user explicitly consented.
        assert!(check_direct_wifi_consent(&base_active_wifi, true).is_ok());

        // Allows without consent when Wi-Fi is not connected to an AP.
        let idle_wifi = DirectWifiStatus {
            wifi_connected_to_ap: false,
            ..base_active_wifi.clone()
        };
        assert!(check_direct_wifi_consent(&idle_wifi, false).is_ok());

        // Refuses when adapter is unsupported.
        let unsupported = DirectWifiStatus {
            supported: false,
            ..base_active_wifi.clone()
        };
        assert!(matches!(
            check_direct_wifi_consent(&unsupported, true),
            Err(SpoolError::Config(_))
        ));

        // Refuses when no Wi-Fi interface exists.
        let no_iface = DirectWifiStatus {
            wifi_interface: None,
            ..base_active_wifi
        };
        assert!(matches!(
            check_direct_wifi_consent(&no_iface, true),
            Err(SpoolError::Config(_))
        ));
    }

    #[test]
    fn direct_wifi_credentials_have_expected_format() {
        let (ssid, psk) = direct_wifi::format_direct_wifi_credentials(&[
            0x0a, 0xfe, 0, 1, 2, 3, 26, 27, 52, 53, 61, 62, 100, 127, 200, 250, 254, 255,
        ]);
        assert_eq!(ssid, "Spool-Direct-0afe");
        assert_eq!(psk.len(), 16);
        assert!(psk.chars().all(|c| c.is_ascii_alphanumeric()));

        #[cfg(target_os = "linux")]
        {
            let (rand_ssid, rand_psk) = generate_direct_wifi_credentials().unwrap();
            let hex = rand_ssid
                .strip_prefix("Spool-Direct-")
                .expect("SSID must start with Spool-Direct-");
            assert_eq!(hex.len(), 4);
            assert!(hex.chars().all(|c| c.is_ascii_hexdigit()));
            assert_eq!(rand_psk.len(), 16);
            assert!(rand_psk.chars().all(|c| c.is_ascii_alphanumeric()));
        }
    }

    #[test]
    fn build_nmcli_create_ap_args_preserves_default_route_and_safety() {
        let cmds = build_nmcli_create_ap_args("wlp2s0", "Spool-Direct-1a2b", "AbCdEfGh12345678");
        assert_eq!(cmds.len(), 4);

        // 1. Delete stale profile.
        assert_eq!(
            cmds[0],
            vec!["connection", "delete", DIRECT_WIFI_PROFILE_NAME]
        );

        // 2. Add profile with autoconnect no.
        let add = &cmds[1];
        assert!(add.windows(2).any(|w| w == ["ifname", "wlp2s0"]));
        assert!(add
            .windows(2)
            .any(|w| w == ["con-name", DIRECT_WIFI_PROFILE_NAME]));
        assert!(add.windows(2).any(|w| w == ["autoconnect", "no"]));
        assert!(add.windows(2).any(|w| w == ["ssid", "Spool-Direct-1a2b"]));

        // 3. Modify profile: AP mode, shared IPv4, never-default yes, WPA-PSK.
        let modify = &cmds[2];
        assert!(modify
            .windows(2)
            .any(|w| w == ["802-11-wireless.mode", "ap"]));
        assert!(modify
            .windows(2)
            .any(|w| w == ["802-11-wireless.band", "bg"]));
        assert!(modify.windows(2).any(|w| w == ["ipv4.method", "shared"]));
        assert!(modify
            .windows(2)
            .any(|w| w == ["ipv4.addresses", "10.42.0.1/24"]));
        assert!(modify
            .windows(2)
            .any(|w| w == ["ipv4.never-default", "yes"]));
        assert!(modify.windows(2).any(|w| w == ["ipv6.method", "ignore"]));
        assert!(modify
            .windows(2)
            .any(|w| w == ["wifi-sec.key-mgmt", "wpa-psk"]));
        assert!(modify
            .windows(2)
            .any(|w| w == ["wifi-sec.psk", "AbCdEfGh12345678"]));

        // 4. Bring profile up.
        assert_eq!(cmds[3], vec!["connection", "up", DIRECT_WIFI_PROFILE_NAME]);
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
