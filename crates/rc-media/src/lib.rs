#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

use std::io::{BufWriter, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};

use bytes::Bytes;
use openh264::decoder::Decoder;
use openh264::encoder::{BitRate, Encoder, EncoderConfig, FrameRate, FrameType};
use openh264::formats::{RgbSliceU8, YUVBuffer, YUVSource};
use openh264::{OpenH264API, formats::BgraSliceU8};
use serde::{Deserialize, Serialize};
use thiserror::Error;
use tracing::debug;

#[derive(Debug, Error)]
pub enum MediaError {
    #[error("OpenH264 error: {0}")]
    OpenH264(String),

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("PNG encoding error: {0}")]
    Png(String),

    #[error("FFmpeg error: {0}")]
    Ffmpeg(String),

    #[error("invalid dimensions: {0}x{1}")]
    InvalidDimensions(u32, u32),
}

/// Encoded H.264 Annex-B packet produced by [`SwH264Encoder`].
#[derive(Debug, Clone)]
pub struct EncodedPacket {
    pub data: Bytes,
    pub is_keyframe: bool,
}

/// Decoded RGB24 frame produced by [`SwH264Decoder`].
#[derive(Debug, Clone)]
pub struct DecodedFrame {
    pub width: u32,
    pub height: u32,
    pub rgb: Vec<u8>,
}

impl DecodedFrame {
    /// Save this RGB24 frame as a PNG image.
    pub fn save_png(&self, path: impl AsRef<Path>) -> Result<(), MediaError> {
        let file = std::fs::File::create(path)?;
        let writer = BufWriter::new(file);
        let mut encoder = png::Encoder::new(writer, self.width, self.height);
        encoder.set_color(png::ColorType::Rgb);
        encoder.set_depth(png::BitDepth::Eight);
        let mut png_writer = encoder
            .write_header()
            .map_err(|e| MediaError::Png(e.to_string()))?;
        png_writer
            .write_image_data(&self.rgb)
            .map_err(|e| MediaError::Png(e.to_string()))?;
        Ok(())
    }

    /// Returns true if the frame contains non-trivial visual content (not all black / uniform).
    pub fn has_visual_content(&self) -> bool {
        if self.rgb.len() < 3 {
            return false;
        }
        let first = (self.rgb[0], self.rgb[1], self.rgb[2]);
        let mut non_zero = false;
        let mut varies = false;
        for px in self.rgb.as_chunks::<3>().0 {
            if px[0] > 8 || px[1] > 8 || px[2] > 8 {
                non_zero = true;
            }
            if px[0].abs_diff(first.0) > 8
                || px[1].abs_diff(first.1) > 8
                || px[2].abs_diff(first.2) > 8
            {
                varies = true;
            }
            if non_zero && varies {
                return true;
            }
        }
        non_zero
    }
}

/// In-process software H.264 encoder (OpenH264) used as a reliable cross-machine fallback
/// and for synthetic/headless integration testing.
pub struct SwH264Encoder {
    encoder: Encoder,
    width: usize,
    height: usize,
}

impl SwH264Encoder {
    pub fn new(width: u32, height: u32, fps: f32, bitrate_bps: u32) -> Result<Self, MediaError> {
        if width < 16 || height < 16 || !width.is_multiple_of(2) || !height.is_multiple_of(2) {
            return Err(MediaError::InvalidDimensions(width, height));
        }
        let config = EncoderConfig::new()
            .bitrate(BitRate::from_bps(bitrate_bps))
            .max_frame_rate(FrameRate::from_hz(fps.max(1.0)))
            .skip_frames(false);
        let encoder = Encoder::with_api_config(OpenH264API::from_source(), config)
            .map_err(|e| MediaError::OpenH264(e.to_string()))?;
        Ok(Self {
            encoder,
            width: width as usize,
            height: height as usize,
        })
    }

    pub fn encode_rgb(
        &mut self,
        rgb: &[u8],
        force_keyframe: bool,
    ) -> Result<EncodedPacket, MediaError> {
        let expected = self.width * self.height * 3;
        if rgb.len() < expected {
            return Err(MediaError::OpenH264(format!(
                "RGB buffer too small: {} < {expected}",
                rgb.len()
            )));
        }
        if force_keyframe {
            self.encoder.force_intra_frame();
        }
        let yuv = YUVBuffer::from_rgb_source(RgbSliceU8::new(
            &rgb[..expected],
            (self.width, self.height),
        ));
        let bitstream = self
            .encoder
            .encode(&yuv)
            .map_err(|e| MediaError::OpenH264(e.to_string()))?;
        let is_keyframe = matches!(bitstream.frame_type(), FrameType::IDR | FrameType::I);
        let data = Bytes::from(bitstream.to_vec());
        Ok(EncodedPacket { data, is_keyframe })
    }

    pub fn encode_bgra(
        &mut self,
        bgra: &[u8],
        force_keyframe: bool,
    ) -> Result<EncodedPacket, MediaError> {
        let expected = self.width * self.height * 4;
        if bgra.len() < expected {
            return Err(MediaError::OpenH264(format!(
                "BGRA buffer too small: {} < {expected}",
                bgra.len()
            )));
        }
        if force_keyframe {
            self.encoder.force_intra_frame();
        }
        let yuv = YUVBuffer::from_rgb_source(BgraSliceU8::new(
            &bgra[..expected],
            (self.width, self.height),
        ));
        let bitstream = self
            .encoder
            .encode(&yuv)
            .map_err(|e| MediaError::OpenH264(e.to_string()))?;
        let is_keyframe = matches!(bitstream.frame_type(), FrameType::IDR | FrameType::I);
        let data = Bytes::from(bitstream.to_vec());
        Ok(EncodedPacket { data, is_keyframe })
    }
}

/// In-process software H.264 Annex-B decoder (OpenH264) for snapshots, fallback, and QA validation.
pub struct SwH264Decoder {
    decoder: Decoder,
}

impl SwH264Decoder {
    pub fn new() -> Result<Self, MediaError> {
        let decoder = Decoder::new().map_err(|e| MediaError::OpenH264(e.to_string()))?;
        Ok(Self { decoder })
    }

    /// Feed Annex-B H.264 bytes and return a decoded RGB24 frame if produced.
    pub fn decode(&mut self, annex_b: &[u8]) -> Result<Option<DecodedFrame>, MediaError> {
        let maybe_yuv = self
            .decoder
            .decode(annex_b)
            .map_err(|e| MediaError::OpenH264(e.to_string()))?;
        let Some(yuv) = maybe_yuv else {
            return Ok(None);
        };
        let (w, h) = yuv.dimensions();
        let mut rgb = vec![0u8; w * h * 3];
        yuv.write_rgb8(&mut rgb);
        Ok(Some(DecodedFrame {
            width: w as u32,
            height: h as u32,
            rgb,
        }))
    }
}

/// Locate `ffmpeg` / `ffprobe` (checks `FFMPEG_DIR` first, then `PATH`).
pub fn find_ffmpeg_tool(name: &str) -> Option<PathBuf> {
    let exe = if cfg!(windows) && !name.ends_with(".exe") {
        format!("{name}.exe")
    } else {
        name.to_string()
    };
    if let Ok(ffmpeg_dir) = std::env::var("FFMPEG_DIR") {
        let preferred = PathBuf::from(ffmpeg_dir).join(&exe);
        if preferred.exists() {
            return Some(preferred);
        }
    }
    if let Ok(path_var) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let candidate = dir.join(&exe);
            if candidate.exists() {
                return Some(candidate);
            }
        }
    }
    None
}

/// Zero-reencode `.mp4` recorder piping raw Annex-B H.264/H.265 into `ffmpeg -c:v copy`.
pub struct Mp4Recorder {
    child: Child,
    stdin: Option<ChildStdin>,
    output_path: PathBuf,
}

impl Mp4Recorder {
    pub fn start(
        output_path: impl AsRef<Path>,
        codec_format: &str,
        fps: u16,
    ) -> Result<Self, MediaError> {
        let ffmpeg = find_ffmpeg_tool("ffmpeg")
            .ok_or_else(|| MediaError::Ffmpeg("ffmpeg binary not found".to_string()))?;
        let output_path = output_path.as_ref().to_path_buf();
        if let Some(parent) = output_path.parent() {
            std::fs::create_dir_all(parent)?;
        }

        let mut cmd = Command::new(ffmpeg);
        cmd.args([
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-r",
            &fps.max(1).to_string(),
            "-f",
            codec_format,
            "-i",
            "pipe:0",
            "-c:v",
            "copy",
            "-movflags",
            "+faststart",
        ])
        .arg(&output_path)
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::piped());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        let mut child = cmd.spawn()?;

        let stdin = child.stdin.take();
        debug!(path = %output_path.display(), "started zero-reencode MP4 recorder");
        Ok(Self {
            child,
            stdin,
            output_path,
        })
    }

    pub fn write_annex_b(&mut self, data: &[u8]) -> Result<(), MediaError> {
        if let Some(stdin) = &mut self.stdin {
            stdin.write_all(data)?;
        }
        Ok(())
    }

    pub fn finish(mut self) -> Result<PathBuf, MediaError> {
        if let Some(mut stdin) = self.stdin.take() {
            let _ = stdin.flush();
            drop(stdin);
        }
        let output = self.child.wait_with_output()?;
        if !output.status.success() {
            let err = String::from_utf8_lossy(&output.stderr);
            return Err(MediaError::Ffmpeg(format!(
                "ffmpeg exited with {}: {}",
                output.status,
                err.trim()
            )));
        }
        Ok(self.output_path)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProbeVideoStream {
    pub codec_name: String,
    pub width: u32,
    pub height: u32,
}

/// Inspect a media file (`.mp4` or raw `.h264`) using `ffprobe`.
pub fn probe_video(path: impl AsRef<Path>) -> Result<ProbeVideoStream, MediaError> {
    let ffprobe = find_ffmpeg_tool("ffprobe")
        .ok_or_else(|| MediaError::Ffmpeg("ffprobe binary not found".to_string()))?;
    let mut cmd = Command::new(ffprobe);
    cmd.args([
        "-v",
        "error",
        "-select_streams",
        "v:0",
        "-show_entries",
        "stream=codec_name,width,height",
        "-of",
        "json",
    ])
    .arg(path.as_ref());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000);
    }
    let output = cmd.output()?;

    if !output.status.success() {
        return Err(MediaError::Ffmpeg(
            String::from_utf8_lossy(&output.stderr).trim().to_string(),
        ));
    }

    #[derive(Deserialize)]
    struct FfprobeOut {
        streams: Vec<ProbeVideoStream>,
    }

    let parsed: FfprobeOut = serde_json::from_slice(&output.stdout)
        .map_err(|e| MediaError::Ffmpeg(format!("ffprobe JSON parse failed: {e}")))?;
    parsed
        .streams
        .into_iter()
        .next()
        .ok_or_else(|| MediaError::Ffmpeg("no video stream found".to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encode_decode_h264_and_record_mp4() {
        let width = 320u32;
        let height = 240u32;
        let mut enc = SwH264Encoder::new(width, height, 30.0, 800_000).unwrap();
        let mut dec = SwH264Decoder::new().unwrap();

        let mut rgb = vec![0u8; (width * height * 3) as usize];
        let mut decoded_ok = false;

        let tmp_dir = std::env::temp_dir().join("rc_media_test");
        let mp4_path = tmp_dir.join("test_recording.mp4");
        let mut recorder = if find_ffmpeg_tool("ffmpeg").is_some() {
            Some(Mp4Recorder::start(&mp4_path, "h264", 30).unwrap())
        } else {
            None
        };

        for frame_idx in 0..10u32 {
            for y in 0..height {
                for x in 0..width {
                    let i = ((y * width + x) * 3) as usize;
                    rgb[i] = ((x + frame_idx * 10) % 256) as u8;
                    rgb[i + 1] = ((y * 2) % 256) as u8;
                    rgb[i + 2] = 180;
                }
            }
            let pkt = enc.encode_rgb(&rgb, frame_idx == 0).unwrap();
            assert!(!pkt.data.is_empty());
            if frame_idx == 0 {
                assert!(pkt.is_keyframe);
            }
            if let Some(rec) = &mut recorder {
                rec.write_annex_b(&pkt.data).unwrap();
            }
            if let Some(dec_frame) = dec.decode(&pkt.data).unwrap() {
                assert_eq!(dec_frame.width, width);
                assert_eq!(dec_frame.height, height);
                assert!(dec_frame.has_visual_content());
                decoded_ok = true;
            }
        }
        assert!(decoded_ok, "OpenH264 must decode at least one frame");

        if let Some(rec) = recorder {
            let out = rec.finish().unwrap();
            let probe = probe_video(&out).unwrap();
            assert_eq!(probe.codec_name, "h264");
            assert_eq!(probe.width, width);
            assert_eq!(probe.height, height);
            let _ = std::fs::remove_file(out);
        }
    }
}
