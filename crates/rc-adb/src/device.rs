use serde::{Deserialize, Serialize};

/// An Android device reported by `adb devices -l`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AdbDevice {
    pub serial: String,
    pub state: String,
    pub model: Option<String>,
    pub product: Option<String>,
    pub device_name: Option<String>,
    pub transport_id: Option<String>,
    pub is_wireless: bool,
}

impl AdbDevice {
    /// Returns `true` when the device is authorized and ready for ADB commands.
    pub fn is_online(&self) -> bool {
        self.state == "device"
    }
}

/// Determine whether an ADB serial represents a wireless TCP/mDNS connection.
pub fn is_wireless_serial(serial: &str) -> bool {
    if serial.starts_with("emulator-") {
        return false;
    }
    serial.contains(':') || serial.contains("._adb")
}

/// Parse the stdout of `adb devices -l` into structured [`AdbDevice`] records.
pub fn parse_adb_devices_output(stdout: &str) -> Vec<AdbDevice> {
    let mut devices = Vec::new();
    for raw_line in stdout.lines() {
        let line = raw_line.trim();
        if line.is_empty()
            || line.starts_with("List of devices attached")
            || line.starts_with("* daemon")
        {
            continue;
        }

        let mut parts = line.split_whitespace();
        let Some(serial) = parts.next() else {
            continue;
        };
        let Some(state) = parts.next() else {
            continue;
        };

        let mut model = None;
        let mut product = None;
        let mut device_name = None;
        let mut transport_id = None;

        for token in parts {
            if let Some((key, value)) = token.split_once(':') {
                match key {
                    "model" => model = Some(value.to_string()),
                    "product" => product = Some(value.to_string()),
                    "device" => device_name = Some(value.to_string()),
                    "transport_id" => transport_id = Some(value.to_string()),
                    _ => {}
                }
            }
        }

        devices.push(AdbDevice {
            serial: serial.to_string(),
            state: state.to_string(),
            model,
            product,
            device_name,
            transport_id,
            is_wireless: is_wireless_serial(serial),
        });
    }
    devices
}
