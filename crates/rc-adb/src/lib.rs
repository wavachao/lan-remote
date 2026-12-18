#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

pub mod client;
pub mod device;
pub mod error;

pub use client::{
    ANDROID_APP_ACCESSIBILITY_SERVICE, ANDROID_APP_PACKAGE, AdbAgentHandle, AdbClient,
    AppProvisionResult, DEFAULT_AGENT_REMOTE_PORT, PERSISTENT_AGENT_PORT,
    PersistentAgentDeployResult, REMOTE_AGENT_DEX_PATH, find_adb, find_free_local_port,
};
pub use device::{AdbDevice, is_wireless_serial, parse_adb_devices_output};
pub use error::AdbError;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_adb_devices_usb_emulator_wireless_offline_unauthorized() {
        let sample = "\
* daemon not running; starting now at tcp:5037
* daemon started successfully
List of devices attached
R3CT10ABCDE            device product:b0qxxx model:SM_S908E device:b0q transport_id:1
emulator-5554          device product:sdk_gphone64_x86_64 model:sdk_gphone64_x86_64 device:emu64xa transport_id:2
192.168.1.42:5555      device product:panther model:Pixel_7 device:panther transport_id:3
adb-2A1B3C._adb-tls-connect._tcp device product:husky model:Pixel_8_Pro device:husky transport_id:4
FA79K1A00123           offline transport_id:5
ZY22445566             unauthorized usb:1-2 transport_id:6
";

        let devices = parse_adb_devices_output(sample);
        assert_eq!(devices.len(), 6);

        // 1. USB device
        assert_eq!(devices[0].serial, "R3CT10ABCDE");
        assert_eq!(devices[0].state, "device");
        assert!(devices[0].is_online());
        assert_eq!(devices[0].model.as_deref(), Some("SM_S908E"));
        assert_eq!(devices[0].product.as_deref(), Some("b0qxxx"));
        assert_eq!(devices[0].device_name.as_deref(), Some("b0q"));
        assert_eq!(devices[0].transport_id.as_deref(), Some("1"));
        assert!(!devices[0].is_wireless);

        // 2. Emulator (not wireless)
        assert_eq!(devices[1].serial, "emulator-5554");
        assert!(devices[1].is_online());
        assert_eq!(devices[1].model.as_deref(), Some("sdk_gphone64_x86_64"));
        assert_eq!(devices[1].transport_id.as_deref(), Some("2"));
        assert!(!devices[1].is_wireless);

        // 3. Wireless TCP IP:port
        assert_eq!(devices[2].serial, "192.168.1.42:5555");
        assert!(devices[2].is_online());
        assert_eq!(devices[2].model.as_deref(), Some("Pixel_7"));
        assert_eq!(devices[2].transport_id.as_deref(), Some("3"));
        assert!(devices[2].is_wireless);

        // 4. Wireless mDNS TLS connect
        assert_eq!(devices[3].serial, "adb-2A1B3C._adb-tls-connect._tcp");
        assert!(devices[3].is_online());
        assert!(devices[3].is_wireless);
        assert_eq!(devices[3].model.as_deref(), Some("Pixel_8_Pro"));

        // 5. Offline
        assert_eq!(devices[4].serial, "FA79K1A00123");
        assert_eq!(devices[4].state, "offline");
        assert!(!devices[4].is_online());
        assert_eq!(devices[4].model, None);
        assert_eq!(devices[4].transport_id.as_deref(), Some("5"));
        assert!(!devices[4].is_wireless);

        // 6. Unauthorized
        assert_eq!(devices[5].serial, "ZY22445566");
        assert_eq!(devices[5].state, "unauthorized");
        assert!(!devices[5].is_online());
        assert_eq!(devices[5].transport_id.as_deref(), Some("6"));
        assert!(!devices[5].is_wireless);
    }

    #[test]
    fn parse_empty_adb_devices_output() {
        let sample = "List of devices attached\n\n";
        assert!(parse_adb_devices_output(sample).is_empty());
    }

    #[test]
    fn find_adb_returns_existing_executable_if_present() {
        if let Some(path) = find_adb() {
            assert!(
                path.is_file(),
                "find_adb returned non-existent path: {}",
                path.display()
            );
        }
    }

    #[test]
    fn token_validation_blocks_shell_injection() {
        assert!(client::validate_token("abc123_DEF-456").is_ok());
        assert!(client::validate_token("").is_err());
        assert!(client::validate_token("tok; rm -rf /").is_err());
        assert!(client::validate_token("tok$(id)").is_err());
        assert!(client::validate_token("tok with space").is_err());
    }

    #[test]
    fn parse_ipv4_from_route_and_addr_outputs() {
        let route = "1.1.1.1 via 192.168.1.1 dev wlan0 src 192.168.1.50 uid 2000\n";
        assert_eq!(
            client::parse_ipv4_from_ip_output(route).as_deref(),
            Some("192.168.1.50")
        );

        let addr = "27: wlan0: <BROADCAST,MULTICAST,UP>\n    inet 192.168.1.88/24 brd 192.168.1.255 scope global wlan0\n";
        assert_eq!(
            client::parse_ipv4_from_ip_output(addr).as_deref(),
            Some("192.168.1.88")
        );

        assert_eq!(
            client::parse_ipv4_from_serial("192.168.1.50:38749").as_deref(),
            Some("192.168.1.50")
        );
        assert_eq!(client::parse_ipv4_from_serial("emulator-5554"), None);
    }

    #[test]
    fn merge_accessibility_services_preserves_existing_and_deduplicates() {
        assert_eq!(
            client::merge_accessibility_services("null\n", ANDROID_APP_ACCESSIBILITY_SERVICE),
            ANDROID_APP_ACCESSIBILITY_SERVICE
        );
        assert_eq!(
            client::merge_accessibility_services(
                "com.other/com.other.Svc",
                ANDROID_APP_ACCESSIBILITY_SERVICE
            ),
            format!("com.other/com.other.Svc:{ANDROID_APP_ACCESSIBILITY_SERVICE}")
        );
        assert_eq!(
            client::merge_accessibility_services(
                &format!("com.other/com.other.Svc:{ANDROID_APP_ACCESSIBILITY_SERVICE}"),
                ANDROID_APP_ACCESSIBILITY_SERVICE
            ),
            format!("com.other/com.other.Svc:{ANDROID_APP_ACCESSIBILITY_SERVICE}")
        );
    }

    #[test]
    fn parse_ready_device_id_extracts_id() {
        let log = "[lanremote-agent] Listening...\nLANREMOTE_AGENT_READY port=29878 deviceId=android-agent-a1b2c3d4e5f6\n";
        assert_eq!(
            client::parse_ready_device_id(log).as_deref(),
            Some("android-agent-a1b2c3d4e5f6")
        );
    }
}
