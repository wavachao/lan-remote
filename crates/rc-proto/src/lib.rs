#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

pub mod codec;
pub mod error;
pub mod golden;
pub mod keycode;
pub mod types;

pub use codec::{decode_frame, decode_header, decode_payload, encode_frame, encode_payload};
pub use error::ProtoError;
pub use types::*;

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    #[test]
    fn roundtrip_all_26_golden_frames() {
        let fixtures = golden::golden_frames();
        assert_eq!(fixtures.len(), 26);
        for (name, frame) in fixtures {
            let wire = encode_frame(&frame).unwrap_or_else(|e| panic!("encode {name} failed: {e}"));
            let decoded =
                decode_frame(&wire).unwrap_or_else(|e| panic!("decode {name} failed: {e}"));
            assert_eq!(decoded, frame, "roundtrip mismatch for {name}");
        }
    }

    #[test]
    fn reject_invalid_magic_and_version_and_nan() {
        let mut hdr = [0u8; FRAME_HEADER_LEN];
        hdr[0] = b'X';
        hdr[1] = b'Y';
        assert!(matches!(
            decode_header(&hdr),
            Err(ProtoError::InvalidMagic(b'X', b'Y'))
        ));

        hdr[0] = b'R';
        hdr[1] = b'C';
        hdr[2] = 99;
        assert!(matches!(
            decode_header(&hdr),
            Err(ProtoError::UnsupportedVersion(99))
        ));

        let bad_touch = Frame::new(
            1,
            Message::TouchEvent(TouchEventMsg {
                action: TouchAction::Down,
                pointer_id: 0,
                x_norm: f32::NAN,
                y_norm: 0.5,
                pressure: 1.0,
                screen_w: 100,
                screen_h: 100,
            }),
        );
        assert!(matches!(
            encode_frame(&bad_touch),
            Err(ProtoError::InvalidCoordinate(_))
        ));
    }

    #[test]
    fn discovery_beacon_roundtrip() {
        let beacon = DiscoveryBeacon {
            device_id: "win-01".to_string(),
            device_name: "MyPC".to_string(),
            platform: "windows".to_string(),
            role_flags: role_flags::HOST | role_flags::CONTROLLER,
            tcp_port: DEFAULT_TCP_PORT,
            capabilities: capabilities::ALL_WINDOWS_HOST,
            cert_fingerprint: "AA:BB:CC".to_string(),
        };
        let encoded = beacon.encode().unwrap();
        let decoded = DiscoveryBeacon::decode(&encoded).unwrap();
        assert_eq!(decoded, beacon);
    }

    #[test]
    fn keycode_mapping_sanity() {
        assert_eq!(keycode::web_code_to_hid("KeyA"), Some(keycode::hid::KEY_A));
        assert_eq!(keycode::hid_to_win_vk(keycode::hid::KEY_A), Some(0x41));
        assert_eq!(
            keycode::hid_to_android_keycode(keycode::hid::KEY_A),
            Some(29)
        );
        assert_eq!(keycode::hid_to_win_vk(keycode::hid::ENTER), Some(0x0D));
        assert_eq!(
            keycode::hid_to_android_keycode(keycode::hid::ENTER),
            Some(66)
        );
    }

    #[test]
    fn generate_and_verify_golden_files_in_repo() {
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../protocol/golden");
        let count = golden::write_golden_vectors(&dir).unwrap();
        assert_eq!(count, 26);
        for (name, frame) in golden::golden_frames() {
            let bytes = std::fs::read(dir.join(format!("{name}.bin"))).unwrap();
            let decoded = decode_frame(&bytes).unwrap();
            assert_eq!(decoded, frame);
        }
    }
}
