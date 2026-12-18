//! Low-latency H.264 Annex-B video encoder abstraction with automatic fallback
//! to in-process `rc_media::SwH264Encoder` (OpenH264).

use std::io::{Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::{Arc, Mutex};

use bytes::Bytes;
use rc_media::{EncodedPacket, SwH264Encoder, find_ffmpeg_tool};
use tracing::{debug, info, warn};

use crate::error::HostError;

/// Encoder backend preference.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum EncoderPreference {
    /// Rock-solid in-process OpenH264 encoder with immediate SPS/PPS + IDR and dynamic `force_keyframe`.
    #[default]
    Software,
    /// Attempt hardware acceleration (FFmpeg NVENC / Media Foundation) with automatic fallback to OpenH264.
    Auto,
    /// Prefer FFmpeg hardware encoder (`h264_nvenc` / `h264_mf`), falling back to OpenH264 if unavailable.
    FfmpegHardware,
}

/// Pluggable H.264 Annex-B encoder interface.
pub trait VideoEncoder: Send {
    fn name(&self) -> &'static str;
    fn width(&self) -> u32;
    fn height(&self) -> u32;
    fn encode_bgra(
        &mut self,
        bgra: &[u8],
        force_keyframe: bool,
    ) -> Result<Option<EncodedPacket>, HostError>;
}

/// In-process OpenH264 software encoder wrapper.
pub struct OpenH264VideoEncoder {
    inner: SwH264Encoder,
    width: u32,
    height: u32,
    frames_encoded: u64,
}

impl OpenH264VideoEncoder {
    pub fn new(width: u32, height: u32, fps: f32, bitrate_bps: u32) -> Result<Self, HostError> {
        let inner = SwH264Encoder::new(width, height, fps, bitrate_bps)?;
        Ok(Self {
            inner,
            width,
            height,
            frames_encoded: 0,
        })
    }
}

impl VideoEncoder for OpenH264VideoEncoder {
    fn name(&self) -> &'static str {
        "openh264"
    }

    fn width(&self) -> u32 {
        self.width
    }

    fn height(&self) -> u32 {
        self.height
    }

    fn encode_bgra(
        &mut self,
        bgra: &[u8],
        force_keyframe: bool,
    ) -> Result<Option<EncodedPacket>, HostError> {
        let need_idr = force_keyframe || self.frames_encoded == 0;
        let pkt = self.inner.encode_bgra(bgra, need_idr)?;
        self.frames_encoded = self.frames_encoded.wrapping_add(1);
        if pkt.data.is_empty() {
            return Ok(None);
        }
        Ok(Some(pkt))
    }
}

/// Hardware-accelerated H.264 encoder backed by `ffmpeg.exe` (`h264_nvenc` / `h264_mf`).
pub struct FfmpegHwVideoEncoder {
    codec_name: &'static str,
    width: u32,
    height: u32,
    child: Child,
    stdin: Option<ChildStdin>,
    out_buf: Arc<Mutex<Vec<u8>>>,
    reader_thread: Option<std::thread::JoinHandle<()>>,
}

impl FfmpegHwVideoEncoder {
    pub fn try_new(width: u32, height: u32, fps: f32, bitrate_bps: u32) -> Result<Self, HostError> {
        let ffmpeg = find_ffmpeg_tool("ffmpeg")
            .ok_or_else(|| HostError::Encoder("ffmpeg binary not found".to_string()))?;

        for codec in ["h264_nvenc", "h264_mf"] {
            if let Ok(enc) = Self::spawn_with_codec(&ffmpeg, codec, width, height, fps, bitrate_bps)
            {
                info!(
                    codec,
                    width, height, "initialized FFmpeg hardware H.264 encoder"
                );
                return Ok(enc);
            }
        }
        Err(HostError::Encoder(
            "no working FFmpeg hardware H.264 encoder (nvenc/mf) available".to_string(),
        ))
    }

    fn spawn_with_codec(
        ffmpeg: &std::path::Path,
        codec: &'static str,
        width: u32,
        height: u32,
        fps: f32,
        bitrate_bps: u32,
    ) -> Result<Self, HostError> {
        let size_arg = format!("{width}x{height}");
        let fps_arg = format!("{}", fps.max(1.0).round() as u32);
        let bitrate_arg = format!("{}k", (bitrate_bps / 1000).max(200));

        let mut args = vec![
            "-hide_banner".to_string(),
            "-loglevel".to_string(),
            "error".to_string(),
            "-f".to_string(),
            "rawvideo".to_string(),
            "-pix_fmt".to_string(),
            "bgra".to_string(),
            "-s".to_string(),
            size_arg,
            "-r".to_string(),
            fps_arg.clone(),
            "-i".to_string(),
            "pipe:0".to_string(),
            "-c:v".to_string(),
            codec.to_string(),
            "-b:v".to_string(),
            bitrate_arg,
            "-g".to_string(),
            fps_arg,
            "-bf".to_string(),
            "0".to_string(),
            "-pix_fmt".to_string(),
            "yuv420p".to_string(),
        ];

        if codec == "h264_nvenc" {
            args.extend([
                "-preset".to_string(),
                "p1".to_string(),
                "-tune".to_string(),
                "ull".to_string(),
            ]);
        }

        args.extend(["-f".to_string(), "h264".to_string(), "pipe:1".to_string()]);

        let mut cmd = Command::new(ffmpeg);
        cmd.args(&args)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        let mut child = cmd
            .spawn()
            .map_err(|e| HostError::Encoder(format!("failed to spawn ffmpeg ({codec}): {e}")))?;

        let stdin = child.stdin.take();
        let mut stdout = child
            .stdout
            .take()
            .ok_or_else(|| HostError::Encoder("ffmpeg stdout not piped".to_string()))?;

        let out_buf: Arc<Mutex<Vec<u8>>> = Arc::new(Mutex::new(Vec::new()));
        let out_bg = Arc::clone(&out_buf);
        let reader_thread = std::thread::Builder::new()
            .name("win-ffmpeg-enc-out".to_string())
            .spawn(move || {
                let mut tmp = [0u8; 65536];
                while let Ok(n) = stdout.read(&mut tmp) {
                    if n == 0 {
                        break;
                    }
                    if let Ok(mut guard) = out_bg.lock() {
                        guard.extend_from_slice(&tmp[..n]);
                    }
                }
            })
            .map_err(|e| {
                HostError::Encoder(format!("failed to spawn ffmpeg reader thread: {e}"))
            })?;

        Ok(Self {
            codec_name: codec,
            width,
            height,
            child,
            stdin,
            out_buf,
            reader_thread: Some(reader_thread),
        })
    }
}

impl VideoEncoder for FfmpegHwVideoEncoder {
    fn name(&self) -> &'static str {
        self.codec_name
    }

    fn width(&self) -> u32 {
        self.width
    }

    fn height(&self) -> u32 {
        self.height
    }

    fn encode_bgra(
        &mut self,
        bgra: &[u8],
        _force_keyframe: bool,
    ) -> Result<Option<EncodedPacket>, HostError> {
        let expected = (self.width as usize) * (self.height as usize) * 4;
        if bgra.len() < expected {
            return Err(HostError::Encoder(format!(
                "BGRA buffer too small: {} < {expected}",
                bgra.len()
            )));
        }
        let stdin = self
            .stdin
            .as_mut()
            .ok_or_else(|| HostError::Encoder("ffmpeg encoder stdin closed".to_string()))?;
        stdin
            .write_all(&bgra[..expected])
            .map_err(|e| HostError::Encoder(format!("ffmpeg write failed: {e}")))?;
        let _ = stdin.flush();

        let data = if let Ok(mut guard) = self.out_buf.lock() {
            if guard.is_empty() {
                return Ok(None);
            }
            std::mem::take(&mut *guard)
        } else {
            return Ok(None);
        };

        let is_keyframe = annex_b_contains_idr(&data);
        Ok(Some(EncodedPacket {
            data: Bytes::from(data),
            is_keyframe,
        }))
    }
}

impl Drop for FfmpegHwVideoEncoder {
    fn drop(&mut self) {
        self.stdin.take();
        let _ = self.child.kill();
        let _ = self.child.wait();
        if let Some(handle) = self.reader_thread.take() {
            let _ = handle.join();
        }
    }
}

/// Create a video encoder matching `preference`, automatically falling back to `OpenH264VideoEncoder`.
pub fn create_video_encoder(
    preference: EncoderPreference,
    width: u32,
    height: u32,
    fps: f32,
    bitrate_bps: u32,
) -> Result<Box<dyn VideoEncoder>, HostError> {
    match preference {
        EncoderPreference::Software => {
            let enc = OpenH264VideoEncoder::new(width, height, fps, bitrate_bps)?;
            debug!(width, height, fps, bitrate_bps, "created OpenH264 encoder");
            Ok(Box::new(enc))
        }
        EncoderPreference::FfmpegHardware | EncoderPreference::Auto => {
            if preference == EncoderPreference::FfmpegHardware {
                match FfmpegHwVideoEncoder::try_new(width, height, fps, bitrate_bps) {
                    Ok(hw) => return Ok(Box::new(hw)),
                    Err(e) => {
                        warn!(error = %e, "hardware H.264 encoder unavailable; falling back to OpenH264");
                    }
                }
            }
            let enc = OpenH264VideoEncoder::new(width, height, fps, bitrate_bps)?;
            Ok(Box::new(enc))
        }
    }
}

/// Scan Annex-B bitstream for H.264 NAL unit types (returns `(has_sps_or_pps, has_idr)`).
pub fn inspect_annex_b_nals(data: &[u8]) -> (bool, bool) {
    let mut has_config = false;
    let mut has_idr = false;
    let len = data.len();
    let mut i = 0;

    while i + 3 < len {
        let start_len = if i + 4 < len
            && data[i] == 0
            && data[i + 1] == 0
            && data[i + 2] == 0
            && data[i + 3] == 1
        {
            4
        } else if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            3
        } else {
            i += 1;
            continue;
        };

        let nal_pos = i + start_len;
        if nal_pos < len {
            let nal_type = data[nal_pos] & 0x1F;
            match nal_type {
                7 | 8 => has_config = true,
                5 => has_idr = true,
                _ => {}
            }
        }
        i = nal_pos + 1;
    }

    (has_config, has_idr)
}

/// Returns true if Annex-B bytes contain an H.264 IDR slice (NAL type 5).
pub fn annex_b_contains_idr(data: &[u8]) -> bool {
    inspect_annex_b_nals(data).1
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::capture::generate_synthetic_frame;
    use rc_media::SwH264Decoder;

    #[test]
    fn openh264_encoder_produces_decodable_idr_and_p_frames() {
        let mut enc =
            create_video_encoder(EncoderPreference::Software, 320, 240, 30.0, 1_000_000).unwrap();
        assert_eq!(enc.name(), "openh264");
        let mut dec = SwH264Decoder::new().unwrap();

        let mut decoded_count = 0usize;
        for idx in 0..6u64 {
            let frame = generate_synthetic_frame(320, 240, idx);
            let pkt = enc
                .encode_bgra(&frame.bgra, idx == 0 || idx == 3)
                .unwrap()
                .unwrap();
            assert!(!pkt.data.is_empty());
            if idx == 0 || idx == 3 {
                assert!(pkt.is_keyframe);
                let (has_cfg, has_idr) = inspect_annex_b_nals(&pkt.data);
                assert!(has_idr);
                if idx == 0 {
                    assert!(has_cfg);
                }
            }
            if let Some(df) = dec.decode(&pkt.data).unwrap() {
                assert_eq!(df.width, 320);
                assert_eq!(df.height, 240);
                decoded_count += 1;
            }
        }
        assert!(decoded_count >= 5);
    }
}
