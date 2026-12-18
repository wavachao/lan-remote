//! WASAPI Loopback system audio capture converting Windows output audio to
//! 48 kHz 2-channel `PCM_S16LE` [`AudioFrameMsg`] packets on a dedicated OS thread.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use bytes::Bytes;
use rc_proto::{AudioCodec, AudioFrameMsg};
use rc_transport::now_micros;
use tokio::sync::mpsc;
use tracing::{debug, info, trace, warn};
use windows::Win32::Foundation::RPC_E_CHANGED_MODE;
use windows::Win32::Media::Audio::{
    AUDCLNT_BUFFERFLAGS_SILENT, AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK,
    IAudioCaptureClient, IAudioClient, IMMDeviceEnumerator, MMDeviceEnumerator, WAVEFORMATEX,
    WAVEFORMATEXTENSIBLE, eConsole, eRender,
};
use windows::Win32::Media::KernelStreaming::{KSDATAFORMAT_SUBTYPE_PCM, WAVE_FORMAT_EXTENSIBLE};
use windows::Win32::Media::Multimedia::{KSDATAFORMAT_SUBTYPE_IEEE_FLOAT, WAVE_FORMAT_IEEE_FLOAT};
use windows::Win32::System::Com::{
    CLSCTX_ALL, COINIT_MULTITHREADED, CoCreateInstance, CoInitializeEx, CoTaskMemFree,
    CoUninitialize,
};

use crate::error::HostError;

pub const TARGET_SAMPLE_RATE: u32 = 48_000;
pub const TARGET_CHANNELS: u8 = 2;
const WAVE_FORMAT_PCM_TAG: u16 = 1;

/// RAII guard for COM initialization on the audio capture thread.
struct ComInitGuard {
    should_uninit: bool,
}

impl ComInitGuard {
    fn init_mta() -> Result<Self, HostError> {
        // SAFETY: Initializing COM on this dedicated OS thread.
        let hr = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
        if hr.is_ok() {
            Ok(Self {
                should_uninit: true,
            })
        } else if hr == RPC_E_CHANGED_MODE {
            Ok(Self {
                should_uninit: false,
            })
        } else {
            Err(HostError::Audio(format!("CoInitializeEx failed: {hr:?}")))
        }
    }
}

impl Drop for ComInitGuard {
    fn drop(&mut self) {
        if self.should_uninit {
            // SAFETY: Matches the successful `CoInitializeEx` call on the same thread.
            unsafe {
                CoUninitialize();
            }
        }
    }
}

/// RAII guard freeing a `CoTaskMemAlloc`-allocated `WAVEFORMATEX` pointer.
struct CoTaskMemGuard(*mut WAVEFORMATEX);

impl Drop for CoTaskMemGuard {
    fn drop(&mut self) {
        if !self.0.is_null() {
            // SAFETY: Pointer was allocated by `IAudioClient::GetMixFormat`.
            unsafe {
                CoTaskMemFree(Some(self.0.cast()));
            }
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SampleEncoding {
    Float32,
    Int16,
}

/// Convert interleaved float32 samples (`src_channels`, `src_sample_rate`) to
/// 48 kHz stereo `PCM_S16LE` bytes suitable for [`AudioFrameMsg`].
pub fn convert_f32_to_pcm_s16le_48k_stereo(
    src: &[f32],
    src_channels: usize,
    src_sample_rate: u32,
) -> Vec<u8> {
    if src.is_empty() || src_channels == 0 || src_sample_rate == 0 {
        return Vec::new();
    }
    let src_frames = src.len() / src_channels;
    if src_frames == 0 {
        return Vec::new();
    }

    // First downmix/upmix each frame to stereo `(L, R)`.
    let mut stereo = Vec::with_capacity(src_frames * 2);
    for frame in src.chunks_exact(src_channels) {
        let (l, r) = match src_channels {
            1 => (frame[0], frame[0]),
            2 => (frame[0], frame[1]),
            _ => {
                // Standard surround layout: front-left = 0, front-right = 1; blend center if present.
                let center = frame.get(2).copied().unwrap_or(0.0) * 0.5;
                (frame[0] + center, frame[1] + center)
            }
        };
        stereo.push(l);
        stereo.push(r);
    }

    let out_frames = if src_sample_rate == TARGET_SAMPLE_RATE {
        src_frames
    } else {
        ((src_frames as u64) * u64::from(TARGET_SAMPLE_RATE) / u64::from(src_sample_rate)).max(1)
            as usize
    };

    let mut out = Vec::with_capacity(out_frames * 4);
    if src_sample_rate == TARGET_SAMPLE_RATE {
        for sample in stereo {
            let clamped = sample.clamp(-1.0, 1.0);
            let s16 = (clamped * 32767.0).round() as i16;
            out.extend_from_slice(&s16.to_le_bytes());
        }
        return out;
    }

    // Linear interpolation resampling to 48 kHz.
    let step = f64::from(src_sample_rate) / f64::from(TARGET_SAMPLE_RATE);
    for out_idx in 0..out_frames {
        let pos = (out_idx as f64) * step;
        let idx0 = (pos.floor() as usize).min(src_frames - 1);
        let idx1 = (idx0 + 1).min(src_frames - 1);
        let frac = (pos - (idx0 as f64)) as f32;

        let l0 = stereo[idx0 * 2];
        let r0 = stereo[idx0 * 2 + 1];
        let l1 = stereo[idx1 * 2];
        let r1 = stereo[idx1 * 2 + 1];

        let l = (l0 + (l1 - l0) * frac).clamp(-1.0, 1.0);
        let r = (r0 + (r1 - r0) * frac).clamp(-1.0, 1.0);
        out.extend_from_slice(&((l * 32767.0).round() as i16).to_le_bytes());
        out.extend_from_slice(&((r * 32767.0).round() as i16).to_le_bytes());
    }
    out
}

/// Handle to the dedicated `"win-audio"` WASAPI loopback capture OS thread.
pub struct AudioCaptureThread {
    stop_flag: Arc<AtomicBool>,
    join_handle: Option<std::thread::JoinHandle<()>>,
}

impl AudioCaptureThread {
    /// Spawn WASAPI loopback capture on a dedicated OS thread.
    /// If no audio endpoint exists or the device is unavailable, logs a warning and exits gracefully
    /// without panicking or tearing down video.
    pub fn spawn() -> Result<(Self, mpsc::Receiver<AudioFrameMsg>), HostError> {
        let stop_flag = Arc::new(AtomicBool::new(false));
        let (tx, rx) = mpsc::channel(32);
        let stop_bg = Arc::clone(&stop_flag);

        let join_handle = std::thread::Builder::new()
            .name("win-audio".to_string())
            .spawn(move || {
                if let Err(e) = run_wasapi_loopback(&stop_bg, &tx) {
                    warn!(error = %e, "WASAPI loopback audio capture stopped gracefully");
                } else {
                    debug!("win-audio OS thread exiting");
                }
            })
            .map_err(|e| HostError::Audio(format!("failed to spawn win-audio thread: {e}")))?;

        Ok((
            Self {
                stop_flag,
                join_handle: Some(join_handle),
            },
            rx,
        ))
    }

    pub fn stop(mut self) {
        self.stop_flag.store(true, Ordering::Relaxed);
        if let Some(handle) = self.join_handle.take() {
            let _ = handle.join();
        }
    }
}

impl Drop for AudioCaptureThread {
    fn drop(&mut self) {
        self.stop_flag.store(true, Ordering::Relaxed);
        if let Some(handle) = self.join_handle.take() {
            let _ = handle.join();
        }
    }
}

fn detect_sample_encoding(
    mix_ptr: *const WAVEFORMATEX,
) -> Result<(SampleEncoding, usize, u32), HostError> {
    if mix_ptr.is_null() {
        return Err(HostError::Audio("mix format pointer was null".to_string()));
    }
    // SAFETY: `mix_ptr` points to a valid `WAVEFORMATEX` returned by `GetMixFormat`.
    let base = unsafe { std::ptr::read_unaligned(mix_ptr) };
    let format_tag = base.wFormatTag;
    let channels = usize::from(base.nChannels);
    let sample_rate = base.nSamplesPerSec;
    let bits_per_sample = base.wBitsPerSample;

    let encoding = if format_tag == WAVE_FORMAT_IEEE_FLOAT as u16 && bits_per_sample == 32 {
        SampleEncoding::Float32
    } else if format_tag == WAVE_FORMAT_PCM_TAG && bits_per_sample == 16 {
        SampleEncoding::Int16
    } else if format_tag == WAVE_FORMAT_EXTENSIBLE as u16 {
        // SAFETY: When `wFormatTag == WAVE_FORMAT_EXTENSIBLE`, the struct is `WAVEFORMATEXTENSIBLE`.
        let ext = unsafe { std::ptr::read_unaligned(mix_ptr.cast::<WAVEFORMATEXTENSIBLE>()) };
        let sub_format = ext.SubFormat;
        if sub_format == KSDATAFORMAT_SUBTYPE_IEEE_FLOAT && bits_per_sample == 32 {
            SampleEncoding::Float32
        } else if sub_format == KSDATAFORMAT_SUBTYPE_PCM && bits_per_sample == 16 {
            SampleEncoding::Int16
        } else {
            return Err(HostError::Audio(format!(
                "unsupported extensible audio format: bits={bits_per_sample}"
            )));
        }
    } else {
        return Err(HostError::Audio(format!(
            "unsupported audio format tag={format_tag}, bits={bits_per_sample}"
        )));
    };

    if channels == 0 || sample_rate == 0 {
        return Err(HostError::Audio(format!(
            "invalid mix format channels={channels} rate={sample_rate}"
        )));
    }
    Ok((encoding, channels, sample_rate))
}

fn run_wasapi_loopback(
    stop_flag: &AtomicBool,
    tx: &mpsc::Sender<AudioFrameMsg>,
) -> Result<(), HostError> {
    let _com = ComInitGuard::init_mta()?;

    // SAFETY: Standard Core Audio COM activation on initialized MTA thread.
    let enumerator: IMMDeviceEnumerator =
        unsafe { CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL) }
            .map_err(|e| HostError::Audio(format!("CoCreateInstance(MMDeviceEnumerator): {e}")))?;

    // SAFETY: Valid COM interface; retrieves default render device for loopback capture.
    let device = unsafe { enumerator.GetDefaultAudioEndpoint(eRender, eConsole) }
        .map_err(|e| HostError::Audio(format!("GetDefaultAudioEndpoint(eRender): {e}")))?;

    // SAFETY: Valid COM device activating `IAudioClient`.
    let audio_client: IAudioClient = unsafe { device.Activate(CLSCTX_ALL, None) }
        .map_err(|e| HostError::Audio(format!("IMMDevice::Activate(IAudioClient): {e}")))?;

    // SAFETY: Valid `IAudioClient`; returned pointer is owned and freed by `CoTaskMemGuard`.
    let mix_ptr = unsafe { audio_client.GetMixFormat() }
        .map_err(|e| HostError::Audio(format!("IAudioClient::GetMixFormat: {e}")))?;
    let _mix_guard = CoTaskMemGuard(mix_ptr);

    let (encoding, channels, sample_rate) = detect_sample_encoding(mix_ptr)?;

    // 100 ms buffer in 100-nanosecond units.
    let buffer_duration_100ns = 1_000_000i64;
    // SAFETY: `mix_ptr` is valid and matches the endpoint's shared-mode mix format.
    unsafe {
        audio_client.Initialize(
            AUDCLNT_SHAREMODE_SHARED,
            AUDCLNT_STREAMFLAGS_LOOPBACK,
            buffer_duration_100ns,
            0,
            mix_ptr,
            None,
        )
    }
    .map_err(|e| HostError::Audio(format!("IAudioClient::Initialize(LOOPBACK): {e}")))?;

    // SAFETY: `audio_client` is initialized.
    let capture_client: IAudioCaptureClient = unsafe { audio_client.GetService() }
        .map_err(|e| HostError::Audio(format!("GetService(IAudioCaptureClient): {e}")))?;

    // SAFETY: Starts the initialized audio client stream.
    unsafe { audio_client.Start() }
        .map_err(|e| HostError::Audio(format!("IAudioClient::Start: {e}")))?;

    info!(
        ?encoding,
        channels, sample_rate, "started WASAPI loopback audio capture"
    );

    let mut f32_scratch: Vec<f32> = Vec::new();
    while !stop_flag.load(Ordering::Relaxed) {
        // SAFETY: Valid `IAudioCaptureClient`.
        let packet_frames = unsafe { capture_client.GetNextPacketSize() }
            .map_err(|e| HostError::Audio(format!("GetNextPacketSize: {e}")))?;

        if packet_frames == 0 {
            std::thread::sleep(Duration::from_millis(10));
            continue;
        }

        let mut data_ptr: *mut u8 = std::ptr::null_mut();
        let mut num_frames = 0u32;
        let mut flags = 0u32;

        // SAFETY: Valid pointers passed to `GetBuffer`; paired with `ReleaseBuffer` below.
        unsafe { capture_client.GetBuffer(&mut data_ptr, &mut num_frames, &mut flags, None, None) }
            .map_err(|e| HostError::Audio(format!("GetBuffer: {e}")))?;

        let pcm_bytes = if num_frames == 0 {
            Vec::new()
        } else if (flags & (AUDCLNT_BUFFERFLAGS_SILENT.0 as u32)) != 0 || data_ptr.is_null() {
            let out_frames = ((u64::from(num_frames)) * u64::from(TARGET_SAMPLE_RATE)
                / u64::from(sample_rate))
            .max(1) as usize;
            vec![0u8; out_frames * 4]
        } else {
            let total_samples = (num_frames as usize) * channels;
            f32_scratch.clear();
            f32_scratch.reserve(total_samples);

            match encoding {
                SampleEncoding::Float32 => {
                    let byte_len = total_samples * std::mem::size_of::<f32>();
                    // SAFETY: `data_ptr` holds `num_frames * channels` float32 samples until `ReleaseBuffer`.
                    let raw = unsafe { std::slice::from_raw_parts(data_ptr, byte_len) };
                    for chunk in raw.as_chunks::<4>().0 {
                        f32_scratch.push(f32::from_le_bytes(*chunk));
                    }
                }
                SampleEncoding::Int16 => {
                    let byte_len = total_samples * std::mem::size_of::<i16>();
                    // SAFETY: `data_ptr` holds `num_frames * channels` i16 samples until `ReleaseBuffer`.
                    let raw = unsafe { std::slice::from_raw_parts(data_ptr, byte_len) };
                    for chunk in raw.as_chunks::<2>().0 {
                        let s16 = i16::from_le_bytes(*chunk);
                        f32_scratch.push(f32::from(s16) / 32768.0);
                    }
                }
            }
            convert_f32_to_pcm_s16le_48k_stereo(&f32_scratch, channels, sample_rate)
        };

        // SAFETY: Always release buffer matching the `GetBuffer` call above.
        if let Err(e) = unsafe { capture_client.ReleaseBuffer(num_frames) } {
            warn!(error = %e, "IAudioCaptureClient::ReleaseBuffer failed");
            break;
        }

        if !pcm_bytes.is_empty() {
            let msg = AudioFrameMsg {
                codec: AudioCodec::PcmS16Le,
                sample_rate: TARGET_SAMPLE_RATE,
                channels: TARGET_CHANNELS,
                pts_us: now_micros(),
                data: Bytes::from(pcm_bytes),
            };
            match tx.try_send(msg) {
                Ok(()) => {}
                Err(mpsc::error::TrySendError::Full(_)) => {
                    trace!("audio channel full; dropping stale audio packet");
                }
                Err(mpsc::error::TrySendError::Closed(_)) => break,
            }
        }
    }

    // SAFETY: Stop the audio client stream before dropping COM objects.
    let _ = unsafe { audio_client.Stop() };
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn converts_mono_44100_f32_to_stereo_48000_s16le() {
        let src: Vec<f32> = (0..441).map(|i| ((i as f32) / 441.0) * 2.0 - 1.0).collect();
        let pcm = convert_f32_to_pcm_s16le_48k_stereo(&src, 1, 44_100);
        // 441 frames @ 44.1kHz -> 480 frames @ 48kHz * 2ch * 2 bytes = 1920 bytes
        assert_eq!(pcm.len(), 480 * 4);
        // Check clamping / stereo equality on first frame (value ~ -1.0)
        let l = i16::from_le_bytes([pcm[0], pcm[1]]);
        let r = i16::from_le_bytes([pcm[2], pcm[3]]);
        assert_eq!(l, r);
        assert!(l <= -32000);
    }

    #[test]
    fn converts_stereo_48000_with_clamping() {
        let src = [1.5f32, -1.5f32, 0.5f32, -0.5f32];
        let pcm = convert_f32_to_pcm_s16le_48k_stereo(&src, 2, 48_000);
        assert_eq!(pcm.len(), 8);
        assert_eq!(i16::from_le_bytes([pcm[0], pcm[1]]), 32767);
        assert_eq!(i16::from_le_bytes([pcm[2], pcm[3]]), -32767);
    }

    #[test]
    fn audio_capture_thread_spawns_and_stops_gracefully() {
        let (thread, _rx) = AudioCaptureThread::spawn().unwrap();
        std::thread::sleep(Duration::from_millis(50));
        thread.stop();
    }
}
