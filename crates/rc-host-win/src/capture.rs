//! Windows screen capture with DXGI Desktop Duplication primary backend,
//! Win32 GDI `BitBlt` fallback, and synthetic test-pattern fallback.

use std::ffi::c_void;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU16, Ordering};
use std::time::{Duration, Instant};

use rc_transport::now_micros;
use tokio::sync::mpsc;
use tracing::{debug, info, trace, warn};
use windows::Win32::Foundation::{E_ACCESSDENIED, HWND};
use windows::Win32::Graphics::Direct3D::{
    D3D_DRIVER_TYPE_HARDWARE, D3D_FEATURE_LEVEL_10_1, D3D_FEATURE_LEVEL_11_0,
};
use windows::Win32::Graphics::Direct3D11::{
    D3D11_CPU_ACCESS_READ, D3D11_CREATE_DEVICE_BGRA_SUPPORT, D3D11_MAP_READ,
    D3D11_MAPPED_SUBRESOURCE, D3D11_SDK_VERSION, D3D11_TEXTURE2D_DESC, D3D11_USAGE_STAGING,
    D3D11CreateDevice, ID3D11Device, ID3D11DeviceContext, ID3D11Texture2D,
};
use windows::Win32::Graphics::Dxgi::Common::{DXGI_FORMAT_B8G8R8A8_UNORM, DXGI_SAMPLE_DESC};
use windows::Win32::Graphics::Dxgi::{
    DXGI_ERROR_ACCESS_LOST, DXGI_ERROR_WAIT_TIMEOUT, DXGI_OUTDUPL_FRAME_INFO, IDXGIDevice,
    IDXGIOutput1, IDXGIOutputDuplication, IDXGIResource,
};
use windows::Win32::Graphics::Gdi::{
    BI_RGB, BITMAPINFO, BITMAPINFOHEADER, BitBlt, CAPTUREBLT, CreateCompatibleBitmap,
    CreateCompatibleDC, DIB_RGB_COLORS, DeleteDC, DeleteObject, GetDC, GetDIBits, HBITMAP, HDC,
    HGDIOBJ, ReleaseDC, SRCCOPY, SelectObject,
};
use windows::Win32::UI::WindowsAndMessaging::{
    CURSOR_SHOWING, CURSORINFO, GetCursorInfo, GetSystemMetrics, SM_CXSCREEN, SM_CYSCREEN,
};
use windows::core::Interface;

use crate::error::HostError;

/// Which capture backend produced a given frame.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CaptureBackend {
    Dxgi,
    Gdi,
    Synthetic,
}

/// Captured desktop frame in tightly-packed top-down BGRA8888 layout.
#[derive(Debug, Clone)]
pub struct CapturedFrame {
    pub width: u32,
    pub height: u32,
    pub bgra: Vec<u8>,
    pub backend: CaptureBackend,
    pub timestamp_us: u64,
}

/// Query primary Windows screen dimensions using `GetSystemMetrics`, with safe fallback.
pub fn query_primary_screen_size() -> (u32, u32) {
    // SAFETY: `GetSystemMetrics` is a thread-safe Win32 query with no pointers or side effects.
    let (w, h) = unsafe { (GetSystemMetrics(SM_CXSCREEN), GetSystemMetrics(SM_CYSCREEN)) };
    if w >= 16 && h >= 16 {
        (w as u32, h as u32)
    } else {
        (1280, 720)
    }
}

/// Fast visual-content check on a BGRA8888 buffer (samples up to 512 evenly spaced pixels).
pub fn bgra_has_visual_content(bgra: &[u8]) -> bool {
    let pixel_count = bgra.len() / 4;
    if pixel_count == 0 {
        return false;
    }
    let step = (pixel_count / 512).max(1);
    let mut idx = 0usize;
    while idx < pixel_count {
        let off = idx * 4;
        if bgra[off] > 8 || bgra[off + 1] > 8 || bgra[off + 2] > 8 {
            return true;
        }
        idx += step;
    }
    false
}

/// Compute even target dimensions (`>= 16`, divisible by 2 for H.264 YUV420) fitting
/// within `(req_w, req_h)` while preserving source aspect ratio.
/// If `req_w == 0 || req_h == 0`, source dimensions are capped at 1920x1080 (preserving aspect).
pub fn compute_target_dimensions(src_w: u32, src_h: u32, req_w: u32, req_h: u32) -> (u32, u32) {
    let sw = src_w.max(16);
    let sh = src_h.max(16);
    let (max_w, max_h) = if req_w == 0 || req_h == 0 {
        if sw <= 1921 && sh <= 1081 {
            return ((sw & !1).max(16), (sh & !1).max(16));
        }
        (1920u32, 1080u32)
    } else {
        ((req_w & !1).max(16), (req_h & !1).max(16))
    };

    if sw <= max_w && sh <= max_h {
        return ((sw & !1).max(16), (sh & !1).max(16));
    }

    let scale_x = f64::from(max_w) / f64::from(sw);
    let scale_y = f64::from(max_h) / f64::from(sh);
    let scale = scale_x.min(scale_y);

    let dst_w = ((f64::from(sw) * scale).round() as u32 & !1).clamp(16, max_w);
    let dst_h = ((f64::from(sh) * scale).round() as u32 & !1).clamp(16, max_h);
    (dst_w, dst_h)
}

/// Bilinear BGRA8888 resize into `dst`.
/// If dimensions already match, copies directly without resampling.
pub fn scale_bgra_bilinear(
    src: &[u8],
    src_w: u32,
    src_h: u32,
    dst_w: u32,
    dst_h: u32,
    dst: &mut Vec<u8>,
) -> Result<(), HostError> {
    let sw = src_w as usize;
    let sh = src_h as usize;
    let dw = dst_w as usize;
    let dh = dst_h as usize;

    let expected_src = sw
        .checked_mul(sh)
        .and_then(|v| v.checked_mul(4))
        .ok_or_else(|| HostError::Capture("source frame dimensions overflow".to_string()))?;
    if src.len() < expected_src {
        return Err(HostError::Capture(format!(
            "source BGRA buffer too small: {} < {expected_src}",
            src.len()
        )));
    }
    let expected_dst = dw
        .checked_mul(dh)
        .and_then(|v| v.checked_mul(4))
        .ok_or_else(|| HostError::Capture("target frame dimensions overflow".to_string()))?;

    dst.resize(expected_dst, 0);
    if sw == dw && sh == dh {
        dst.copy_from_slice(&src[..expected_src]);
        return Ok(());
    }
    if sw == 0 || sh == 0 || dw == 0 || dh == 0 {
        return Err(HostError::Capture(
            "cannot scale zero-sized frame".to_string(),
        ));
    }

    // 16.16 fixed-point bilinear interpolation for crisp text and low CPU usage.
    let x_ratio = ((sw as u64) << 16) / (dw as u64);
    let y_ratio = ((sh as u64) << 16) / (dh as u64);
    let max_x = sw - 1;
    let max_y = sh - 1;

    for dy in 0..dh {
        let sy_fp = (dy as u64) * y_ratio;
        let y0 = ((sy_fp >> 16) as usize).min(max_y);
        let y1 = (y0 + 1).min(max_y);
        let wy = (sy_fp & 0xFFFF) as u32;
        let wy_inv = 65536 - wy;

        let row0_off = y0 * sw * 4;
        let row1_off = y1 * sw * 4;
        let dst_row_off = dy * dw * 4;

        for dx in 0..dw {
            let sx_fp = (dx as u64) * x_ratio;
            let x0 = ((sx_fp >> 16) as usize).min(max_x);
            let x1 = (x0 + 1).min(max_x);
            let wx = (sx_fp & 0xFFFF) as u32;
            let wx_inv = 65536 - wx;

            let i00 = row0_off + x0 * 4;
            let i10 = row0_off + x1 * 4;
            let i01 = row1_off + x0 * 4;
            let i11 = row1_off + x1 * 4;
            let out = dst_row_off + dx * 4;

            // Compute blended weights in 8.8 precision (total = 65536) to avoid u32 overflow.
            let w00 = (wx_inv >> 8) * (wy_inv >> 8);
            let w10 = (wx >> 8) * (wy_inv >> 8);
            let w01 = (wx_inv >> 8) * (wy >> 8);
            let w11 = (wx >> 8) * (wy >> 8);

            for c in 0..3 {
                let p00 = u32::from(src[i00 + c]);
                let p10 = u32::from(src[i10 + c]);
                let p01 = u32::from(src[i01 + c]);
                let p11 = u32::from(src[i11 + c]);
                let val = (p00 * w00 + p10 * w10 + p01 * w01 + p11 * w11 + 32768) >> 16;
                dst[out + c] = val.min(255) as u8;
            }
            dst[out + 3] = 255;
        }
    }

    Ok(())
}

/// Internal result for a single DXGI acquisition attempt.
enum DxgiAcquireOutcome {
    Frame(CapturedFrame),
    TimeoutNoCache,
    AccessLost(String),
}

/// RAII guard ensuring `IDXGIOutputDuplication::ReleaseFrame` is always invoked.
struct DxgiFrameGuard<'a> {
    dupl: &'a IDXGIOutputDuplication,
}

impl Drop for DxgiFrameGuard<'_> {
    fn drop(&mut self) {
        // SAFETY: `self.dupl` is a live COM interface and this guard is only created
        // after `AcquireNextFrame` returned `Ok(())`.
        let _ = unsafe { self.dupl.ReleaseFrame() };
    }
}

/// Query the live Win32 cursor position scaled into the target capture dimensions.
fn query_cursor_pos_scaled(target_w: u32, target_h: u32) -> Option<(i32, i32)> {
    let mut ci = CURSORINFO {
        cbSize: std::mem::size_of::<CURSORINFO>() as u32,
        ..Default::default()
    };
    // SAFETY: `ci.cbSize` is initialized to the exact struct size as required by Win32.
    if unsafe { GetCursorInfo(&mut ci) }.is_err() || (ci.flags.0 & CURSOR_SHOWING.0) == 0 {
        return None;
    }
    let (sys_w, sys_h) = query_primary_screen_size();
    let x = ((i64::from(ci.ptScreenPos.x) * i64::from(target_w)) / i64::from(sys_w.max(1))) as i32;
    let y = ((i64::from(ci.ptScreenPos.y) * i64::from(target_h)) / i64::from(sys_h.max(1))) as i32;
    Some((x, y))
}

/// 16x22 crisp high-contrast Windows arrow cursor bitmap (`B` = black outline, `W` = white fill).
const CURSOR_ARROW_BITMAP: [&str; 22] = [
    "B...............",
    "BB..............",
    "BWB.............",
    "BWWB............",
    "BWWWB...........",
    "BWWWWB..........",
    "BWWWWWB.........",
    "BWWWWWWB........",
    "BWWWWWWWB.......",
    "BWWWWWWWWB......",
    "BWWWWWWWWWB.....",
    "BWWWWWWWWWWB....",
    "BWWWWWWWWWWWB...",
    "BWWWWWWBBBBBBB..",
    "BWWWWBWB........",
    "BWWWB.BWB.......",
    "BWWB..BWB.......",
    "BWB....BWB......",
    "BB.....BWB......",
    "B.......BWB.....",
    "........BWB.....",
    ".........BB.....",
];

/// Composite a crisp, high-visibility Windows arrow cursor directly onto a BGRA8888 frame.
pub fn composite_cursor_arrow(
    bgra: &mut [u8],
    width: u32,
    height: u32,
    cursor_x: i32,
    cursor_y: i32,
) {
    let w = width as i32;
    let h = height as i32;
    if w <= 0 || h <= 0 {
        return;
    }
    let scale = ((height as f32) / 960.0).round().clamp(1.0, 3.0) as i32;
    let expected = (width as usize)
        .saturating_mul(height as usize)
        .saturating_mul(4);
    if bgra.len() < expected {
        return;
    }
    for (row_idx, row) in CURSOR_ARROW_BITMAP.iter().enumerate() {
        for (col_idx, ch) in row.bytes().enumerate() {
            let color: Option<[u8; 4]> = match ch {
                b'B' => Some([18, 22, 32, 255]),
                b'W' => Some([255, 255, 255, 255]),
                _ => None,
            };
            let Some(px) = color else { continue };
            let base_y = cursor_y + (row_idx as i32) * scale;
            let base_x = cursor_x + (col_idx as i32) * scale;
            for sy in 0..scale {
                let py = base_y + sy;
                if py < 0 || py >= h {
                    continue;
                }
                for sx in 0..scale {
                    let px_x = base_x + sx;
                    if px_x < 0 || px_x >= w {
                        continue;
                    }
                    let off = ((py as usize) * (width as usize) + (px_x as usize)) * 4;
                    if off + 4 <= bgra.len() {
                        bgra[off..off + 4].copy_from_slice(&px);
                    }
                }
            }
        }
    }
}

/// DXGI Desktop Duplication capturer (must stay on one dedicated OS thread).
struct DxgiCapturer {
    device: ID3D11Device,
    context: ID3D11DeviceContext,
    duplication: IDXGIOutputDuplication,
    staging: ID3D11Texture2D,
    width: u32,
    height: u32,
    last_frame: Option<Vec<u8>>,
    pointer_pos: Option<(i32, i32)>,
}

fn ensure_staging_matches(
    device: &ID3D11Device,
    staging: &mut ID3D11Texture2D,
    width: &mut u32,
    height: &mut u32,
    last_frame: &mut Option<Vec<u8>>,
    src_desc: &D3D11_TEXTURE2D_DESC,
) -> Result<(), HostError> {
    if src_desc.Width == *width && src_desc.Height == *height {
        return Ok(());
    }
    let staging_desc = D3D11_TEXTURE2D_DESC {
        Width: src_desc.Width,
        Height: src_desc.Height,
        MipLevels: 1,
        ArraySize: 1,
        Format: src_desc.Format,
        SampleDesc: DXGI_SAMPLE_DESC {
            Count: 1,
            Quality: 0,
        },
        Usage: D3D11_USAGE_STAGING,
        BindFlags: 0,
        CPUAccessFlags: D3D11_CPU_ACCESS_READ.0 as u32,
        MiscFlags: 0,
    };
    let mut new_staging: Option<ID3D11Texture2D> = None;
    // SAFETY: `staging_desc` matches the acquired DXGI surface dimensions and format.
    unsafe { device.CreateTexture2D(&staging_desc, None, Some(&mut new_staging)) }
        .map_err(|e| HostError::Capture(format!("recreate staging texture failed: {e}")))?;
    *staging = new_staging
        .ok_or_else(|| HostError::Capture("recreated staging texture was null".to_string()))?;
    *width = src_desc.Width;
    *height = src_desc.Height;
    *last_frame = None;
    info!(
        width = *width,
        height = *height,
        "resized DXGI staging texture to match physical desktop surface"
    );
    Ok(())
}

impl DxgiCapturer {
    fn new() -> Result<Self, HostError> {
        let feature_levels = [D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_10_1];
        let mut device: Option<ID3D11Device> = None;
        let mut context: Option<ID3D11DeviceContext> = None;

        // SAFETY: Valid pointers and constants passed to `D3D11CreateDevice`.
        unsafe {
            D3D11CreateDevice(
                None,
                D3D_DRIVER_TYPE_HARDWARE,
                None,
                D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                Some(&feature_levels),
                D3D11_SDK_VERSION,
                Some(&mut device),
                None,
                Some(&mut context),
            )
        }
        .map_err(|e| HostError::Capture(format!("D3D11CreateDevice failed: {e}")))?;

        let device =
            device.ok_or_else(|| HostError::Capture("D3D11 device was null".to_string()))?;
        let context =
            context.ok_or_else(|| HostError::Capture("D3D11 context was null".to_string()))?;

        let dxgi_device: IDXGIDevice = device
            .cast()
            .map_err(|e| HostError::Capture(format!("cast IDXGIDevice failed: {e}")))?;

        // SAFETY: `dxgi_device` is a valid COM interface.
        let adapter = unsafe { dxgi_device.GetAdapter() }
            .map_err(|e| HostError::Capture(format!("GetAdapter failed: {e}")))?;

        // SAFETY: `adapter` is a valid COM interface; output 0 is primary desktop.
        let output = unsafe { adapter.EnumOutputs(0) }
            .map_err(|e| HostError::Capture(format!("EnumOutputs(0) failed: {e}")))?;

        // SAFETY: `output` is a valid COM interface.
        let desc = unsafe { output.GetDesc() }
            .map_err(|e| HostError::Capture(format!("IDXGIOutput::GetDesc failed: {e}")))?;
        let rect = desc.DesktopCoordinates;
        let width = (rect.right - rect.left).max(0) as u32;
        let height = (rect.bottom - rect.top).max(0) as u32;
        if width < 16 || height < 16 {
            return Err(HostError::Capture(format!(
                "invalid DXGI output dimensions: {width}x{height}"
            )));
        }

        let output1: IDXGIOutput1 = output
            .cast()
            .map_err(|e| HostError::Capture(format!("cast IDXGIOutput1 failed: {e}")))?;

        // SAFETY: `output1` and `device` are valid COM objects from the same adapter.
        let duplication = unsafe { output1.DuplicateOutput(&device) }
            .map_err(|e| HostError::Capture(format!("DuplicateOutput failed: {e}")))?;

        let staging_desc = D3D11_TEXTURE2D_DESC {
            Width: width,
            Height: height,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: 1,
                Quality: 0,
            },
            Usage: D3D11_USAGE_STAGING,
            BindFlags: 0,
            CPUAccessFlags: D3D11_CPU_ACCESS_READ.0 as u32,
            MiscFlags: 0,
        };

        let mut staging: Option<ID3D11Texture2D> = None;
        // SAFETY: `staging_desc` is fully initialized with valid dimensions and flags.
        unsafe { device.CreateTexture2D(&staging_desc, None, Some(&mut staging)) }
            .map_err(|e| HostError::Capture(format!("CreateTexture2D(staging) failed: {e}")))?;
        let staging =
            staging.ok_or_else(|| HostError::Capture("staging texture was null".to_string()))?;

        info!(
            width,
            height, "initialized DXGI Desktop Duplication capturer"
        );
        Ok(Self {
            device,
            context,
            duplication,
            staging,
            width,
            height,
            last_frame: None,
            pointer_pos: query_cursor_pos_scaled(width, height),
        })
    }

    fn build_output_frame(&self, raw_bgra: &[u8]) -> CapturedFrame {
        let mut bgra = raw_bgra.to_vec();
        let cursor = self
            .pointer_pos
            .or_else(|| query_cursor_pos_scaled(self.width, self.height));
        if let Some((cx, cy)) = cursor {
            composite_cursor_arrow(&mut bgra, self.width, self.height, cx, cy);
        }
        CapturedFrame {
            width: self.width,
            height: self.height,
            bgra,
            backend: CaptureBackend::Dxgi,
            timestamp_us: now_micros(),
        }
    }

    fn capture(&mut self, timeout_ms: u32) -> Result<DxgiAcquireOutcome, HostError> {
        let mut frame_info = DXGI_OUTDUPL_FRAME_INFO::default();
        let mut desktop_resource: Option<IDXGIResource> = None;

        // SAFETY: Valid out pointers passed to `AcquireNextFrame`.
        let acquire_res = unsafe {
            self.duplication
                .AcquireNextFrame(timeout_ms, &mut frame_info, &mut desktop_resource)
        };

        match acquire_res {
            Ok(()) => {}
            Err(e) if e.code() == DXGI_ERROR_WAIT_TIMEOUT => {
                if let Some(pos) = query_cursor_pos_scaled(self.width, self.height) {
                    self.pointer_pos = Some(pos);
                }
                if let Some(cached) = &self.last_frame {
                    return Ok(DxgiAcquireOutcome::Frame(self.build_output_frame(cached)));
                }
                return Ok(DxgiAcquireOutcome::TimeoutNoCache);
            }
            Err(e) if e.code() == DXGI_ERROR_ACCESS_LOST || e.code() == E_ACCESSDENIED => {
                return Ok(DxgiAcquireOutcome::AccessLost(e.to_string()));
            }
            Err(e) => {
                return Err(HostError::Capture(format!("AcquireNextFrame failed: {e}")));
            }
        }

        // Guard guarantees ReleaseFrame is called on every return path below.
        let _release_guard = DxgiFrameGuard {
            dupl: &self.duplication,
        };

        // Track live hardware mouse pointer updates even on mouse-only frames.
        if frame_info.LastMouseUpdateTime != 0 {
            if frame_info.PointerPosition.Visible.as_bool() {
                self.pointer_pos = Some((
                    frame_info.PointerPosition.Position.x,
                    frame_info.PointerPosition.Position.y,
                ));
            } else {
                self.pointer_pos = None;
            }
        }

        // DXGI often returns an unpopulated surface on initial acquisition (LastPresentTime == 0)
        // or on mouse-only updates where only PointerPosition changed.
        if frame_info.LastPresentTime == 0 && frame_info.AccumulatedFrames == 0 {
            if let Some(cached) = &self.last_frame {
                return Ok(DxgiAcquireOutcome::Frame(self.build_output_frame(cached)));
            }
            return Ok(DxgiAcquireOutcome::TimeoutNoCache);
        }

        let resource = desktop_resource.ok_or_else(|| {
            HostError::Capture("AcquireNextFrame returned null resource".to_string())
        })?;
        let src_tex: ID3D11Texture2D = resource
            .cast()
            .map_err(|e| HostError::Capture(format!("cast ID3D11Texture2D failed: {e}")))?;

        let mut src_desc = D3D11_TEXTURE2D_DESC::default();
        // SAFETY: `src_tex` is a valid D3D11 texture interface.
        unsafe {
            src_tex.GetDesc(&mut src_desc);
        }
        ensure_staging_matches(
            &self.device,
            &mut self.staging,
            &mut self.width,
            &mut self.height,
            &mut self.last_frame,
            &src_desc,
        )?;

        // SAFETY: Both textures have matching format/dimensions and belong to `self.device`.
        unsafe {
            self.context.CopyResource(&self.staging, &src_tex);
        }

        let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
        // SAFETY: `self.staging` was created with `D3D11_USAGE_STAGING` and `D3D11_CPU_ACCESS_READ`.
        unsafe {
            self.context
                .Map(&self.staging, 0, D3D11_MAP_READ, 0, Some(&mut mapped))
        }
        .map_err(|e| HostError::Capture(format!("Map staging texture failed: {e}")))?;

        let row_bytes = (self.width as usize) * 4;
        let total_bytes = row_bytes * (self.height as usize);
        let mut bgra = vec![0u8; total_bytes];

        if mapped.pData.is_null() || (mapped.RowPitch as usize) < row_bytes {
            // SAFETY: Matching Unmap for the successful Map call above.
            unsafe {
                self.context.Unmap(&self.staging, 0);
            }
            return Err(HostError::Capture(
                "DXGI mapped subresource pointer or pitch invalid".to_string(),
            ));
        }

        let src_pitch = mapped.RowPitch as usize;
        // SAFETY: `mapped.pData` is valid for `height * src_pitch` bytes while mapped.
        unsafe {
            let base = mapped.pData.cast::<u8>();
            for y in 0..(self.height as usize) {
                let src_row = std::slice::from_raw_parts(base.add(y * src_pitch), row_bytes);
                let dst_start = y * row_bytes;
                bgra[dst_start..dst_start + row_bytes].copy_from_slice(src_row);
            }
            self.context.Unmap(&self.staging, 0);
        }

        // Guard against initial all-black DXGI surface on hybrid GPU / virtual display setups.
        if self.last_frame.is_none() && !bgra_has_visual_content(&bgra) {
            debug!("DXGI returned initial all-black frame; deferring to GDI capture");
            return Ok(DxgiAcquireOutcome::TimeoutNoCache);
        }

        self.last_frame = Some(bgra);
        let out_frame = if let Some(cached) = &self.last_frame {
            self.build_output_frame(cached)
        } else {
            CapturedFrame {
                width: self.width,
                height: self.height,
                bgra: Vec::new(),
                backend: CaptureBackend::Dxgi,
                timestamp_us: now_micros(),
            }
        };
        Ok(DxgiAcquireOutcome::Frame(out_frame))
    }
}

/// RAII wrapper for Win32 `GetDC(None)` / `ReleaseDC`.
struct ScreenDcGuard(HDC);
impl Drop for ScreenDcGuard {
    fn drop(&mut self) {
        if !self.0.is_invalid() {
            // SAFETY: `self.0` was returned by `GetDC(None)`.
            unsafe {
                let _ = ReleaseDC(HWND::default(), self.0);
            }
        }
    }
}

/// RAII wrapper for Win32 `CreateCompatibleDC` / `DeleteDC`.
struct MemDcGuard(HDC);
impl Drop for MemDcGuard {
    fn drop(&mut self) {
        if !self.0.is_invalid() {
            // SAFETY: `self.0` was created by `CreateCompatibleDC`.
            unsafe {
                let _ = DeleteDC(self.0);
            }
        }
    }
}

/// RAII wrapper for Win32 `CreateCompatibleBitmap` / `DeleteObject`.
struct BitmapGuard(HBITMAP);
impl Drop for BitmapGuard {
    fn drop(&mut self) {
        if !self.0.is_invalid() {
            // SAFETY: `self.0` was created by `CreateCompatibleBitmap` and deselected before drop.
            unsafe {
                let _ = DeleteObject(HGDIOBJ(self.0.0));
            }
        }
    }
}

/// RAII wrapper restoring the previous GDI object selected into a memory DC.
struct SelectGuard {
    dc: HDC,
    prev: HGDIOBJ,
}
impl Drop for SelectGuard {
    fn drop(&mut self) {
        if !self.dc.is_invalid() && !self.prev.is_invalid() {
            // SAFETY: Restores the original GDI object before bitmap/DC deletion.
            unsafe {
                let _ = SelectObject(self.dc, self.prev);
            }
        }
    }
}

/// Capture the primary desktop via Win32 GDI `BitBlt` + `GetDIBits`.
pub fn capture_gdi_frame() -> Result<CapturedFrame, HostError> {
    let (width, height) = query_primary_screen_size();
    let w = width as i32;
    let h = height as i32;

    // SAFETY: `GetDC(None)` acquires the screen device context; released by `ScreenDcGuard`.
    let screen_dc = unsafe { GetDC(HWND::default()) };
    if screen_dc.is_invalid() {
        return Err(HostError::Capture("GetDC(NULL) failed".to_string()));
    }
    let screen_dc = ScreenDcGuard(screen_dc);

    // SAFETY: `screen_dc.0` is valid; released by `MemDcGuard`.
    let mem_dc = unsafe { CreateCompatibleDC(screen_dc.0) };
    if mem_dc.is_invalid() {
        return Err(HostError::Capture("CreateCompatibleDC failed".to_string()));
    }
    let mem_dc = MemDcGuard(mem_dc);

    // SAFETY: `screen_dc.0` is valid and `w, h > 0`; released by `BitmapGuard`.
    let bmp = unsafe { CreateCompatibleBitmap(screen_dc.0, w, h) };
    if bmp.is_invalid() {
        return Err(HostError::Capture(
            "CreateCompatibleBitmap failed".to_string(),
        ));
    }
    let bmp = BitmapGuard(bmp);

    // SAFETY: Selecting `bmp` into `mem_dc`; `_select_guard` drops before `bmp` and `mem_dc`.
    let prev = unsafe { SelectObject(mem_dc.0, HGDIOBJ(bmp.0.0)) };
    if prev.is_invalid() {
        return Err(HostError::Capture("SelectObject failed".to_string()));
    }
    let _select_guard = SelectGuard { dc: mem_dc.0, prev };

    // SAFETY: Valid DCs and dimensions; `SRCCOPY | CAPTUREBLT` captures layered windows as well.
    unsafe {
        BitBlt(
            mem_dc.0,
            0,
            0,
            w,
            h,
            screen_dc.0,
            0,
            0,
            SRCCOPY | CAPTUREBLT,
        )
    }
    .map_err(|e| HostError::Capture(format!("BitBlt failed: {e}")))?;

    let mut bmi = BITMAPINFO {
        bmiHeader: BITMAPINFOHEADER {
            biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
            biWidth: w,
            biHeight: -h, // negative height = top-down DIB matching BGRA memory order
            biPlanes: 1,
            biBitCount: 32,
            biCompression: BI_RGB.0,
            biSizeImage: 0,
            biXPelsPerMeter: 0,
            biYPelsPerMeter: 0,
            biClrUsed: 0,
            biClrImportant: 0,
        },
        bmiColors: [Default::default()],
    };

    let buf_len = (width as usize)
        .checked_mul(height as usize)
        .and_then(|v| v.checked_mul(4))
        .ok_or_else(|| HostError::Capture("GDI buffer size overflow".to_string()))?;
    let mut bgra = vec![0u8; buf_len];

    // SAFETY: `bgra` is allocated to exact 32-bpp `width * height * 4` bytes matching `bmi`.
    let scanlines = unsafe {
        GetDIBits(
            mem_dc.0,
            bmp.0,
            0,
            height,
            Some(bgra.as_mut_ptr().cast::<c_void>()),
            &mut bmi,
            DIB_RGB_COLORS,
        )
    };
    if scanlines == 0 {
        return Err(HostError::Capture("GetDIBits returned 0 lines".to_string()));
    }

    if let Some((cx, cy)) = query_cursor_pos_scaled(width, height) {
        composite_cursor_arrow(&mut bgra, width, height, cx, cy);
    }

    Ok(CapturedFrame {
        width,
        height,
        bgra,
        backend: CaptureBackend::Gdi,
        timestamp_us: now_micros(),
    })
}

/// Generate a synthetic colorful test pattern frame (last-resort fallback for Session 0 CI).
pub fn generate_synthetic_frame(width: u32, height: u32, frame_idx: u64) -> CapturedFrame {
    let w = (width & !1).max(16);
    let h = (height & !1).max(16);
    let mut bgra = vec![0u8; (w as usize) * (h as usize) * 4];
    let shift = ((frame_idx * 7) % 256) as u8;
    let bar_x = ((frame_idx * 13) % u64::from(w)) as u32;

    for y in 0..h {
        let g = ((y * 255) / h.max(1)) as u8;
        for x in 0..w {
            let idx = ((y * w + x) * 4) as usize;
            let on_bar = x.abs_diff(bar_x) < 16;
            if on_bar {
                bgra[idx] = 240;
                bgra[idx + 1] = 240;
                bgra[idx + 2] = 240;
                bgra[idx + 3] = 255;
            } else {
                let r = (((x * 255) / w.max(1)) as u8).wrapping_add(shift);
                let b = 255u8.saturating_sub(g / 2);
                bgra[idx] = b;
                bgra[idx + 1] = g;
                bgra[idx + 2] = r;
                bgra[idx + 3] = 255;
            }
        }
    }

    CapturedFrame {
        width: w,
        height: h,
        bgra,
        backend: CaptureBackend::Synthetic,
        timestamp_us: now_micros(),
    }
}

/// High-level screen capturer with automatic DXGI -> GDI -> Synthetic fallback and recovery.
pub struct ScreenCapturer {
    dxgi: Option<DxgiCapturer>,
    dxgi_retry_after: Option<Instant>,
    frame_counter: u64,
    fallback_width: u32,
    fallback_height: u32,
}

impl ScreenCapturer {
    pub fn new() -> Self {
        let (w, h) = query_primary_screen_size();
        let dxgi = match DxgiCapturer::new() {
            Ok(d) => Some(d),
            Err(e) => {
                warn!(error = %e, "DXGI Desktop Duplication unavailable; falling back to GDI");
                None
            }
        };
        Self {
            dxgi,
            dxgi_retry_after: None,
            frame_counter: 0,
            fallback_width: w,
            fallback_height: h,
        }
    }

    /// Capture one BGRA frame using DXGI (primary), falling back cleanly to GDI or synthetic.
    pub fn capture_frame(&mut self) -> CapturedFrame {
        self.frame_counter = self.frame_counter.wrapping_add(1);

        // Periodically attempt to re-acquire DXGI if it was previously lost (e.g. UAC / display change).
        if self.dxgi.is_none()
            && self
                .dxgi_retry_after
                .is_some_and(|when| Instant::now() >= when)
        {
            match DxgiCapturer::new() {
                Ok(d) => {
                    info!("re-acquired DXGI Desktop Duplication");
                    self.dxgi = Some(d);
                    self.dxgi_retry_after = None;
                }
                Err(e) => {
                    debug!(error = %e, "DXGI re-acquire failed; staying on GDI fallback");
                    self.dxgi_retry_after = Some(Instant::now() + Duration::from_secs(3));
                }
            }
        }

        if let Some(dxgi) = self.dxgi.as_mut() {
            match dxgi.capture(16) {
                Ok(DxgiAcquireOutcome::Frame(frame)) => return frame,
                Ok(DxgiAcquireOutcome::TimeoutNoCache) => {
                    trace!("DXGI initial frame timed out on static desktop; seeding via GDI");
                    if let Ok(gdi) = capture_gdi_frame() {
                        if gdi.width == dxgi.width && gdi.height == dxgi.height {
                            dxgi.last_frame = Some(gdi.bgra.clone());
                        }
                        return gdi;
                    }
                }
                Ok(DxgiAcquireOutcome::AccessLost(reason)) => {
                    warn!(%reason, "DXGI access lost; switching to GDI fallback");
                    self.dxgi = None;
                    self.dxgi_retry_after = Some(Instant::now() + Duration::from_secs(2));
                }
                Err(e) => {
                    warn!(error = %e, "DXGI capture error; switching to GDI fallback");
                    self.dxgi = None;
                    self.dxgi_retry_after = Some(Instant::now() + Duration::from_secs(2));
                }
            }
        }

        match capture_gdi_frame() {
            Ok(frame) => frame,
            Err(e) => {
                warn!(error = %e, "GDI BitBlt capture failed; emitting synthetic fallback frame");
                generate_synthetic_frame(
                    self.fallback_width,
                    self.fallback_height,
                    self.frame_counter,
                )
            }
        }
    }
}

impl Default for ScreenCapturer {
    fn default() -> Self {
        Self::new()
    }
}

/// Handle to a dedicated OS thread (`"win-capture"`) continuously capturing desktop frames.
pub struct CaptureThread {
    stop_flag: Arc<AtomicBool>,
    target_fps: Arc<AtomicU16>,
    join_handle: Option<std::thread::JoinHandle<()>>,
}

impl CaptureThread {
    /// Spawn a dedicated `"win-capture"` OS thread pushing frames into a bounded channel.
    /// Never blocks Tokio worker threads; stale frames are dropped when consumer is behind.
    pub fn spawn(fps: u16) -> Result<(Self, mpsc::Receiver<CapturedFrame>), HostError> {
        let stop_flag = Arc::new(AtomicBool::new(false));
        let target_fps = Arc::new(AtomicU16::new(fps.clamp(1, 120)));
        let (tx, rx) = mpsc::channel(2);

        let stop_bg = Arc::clone(&stop_flag);
        let fps_bg = Arc::clone(&target_fps);

        let join_handle = std::thread::Builder::new()
            .name("win-capture".to_string())
            .spawn(move || {
                let mut capturer = ScreenCapturer::new();
                while !stop_bg.load(Ordering::Relaxed) {
                    let frame_start = Instant::now();
                    let frame = capturer.capture_frame();

                    match tx.try_send(frame) {
                        Ok(()) => {}
                        Err(mpsc::error::TrySendError::Full(_)) => {
                            trace!("capture channel full; dropping stale captured frame");
                        }
                        Err(mpsc::error::TrySendError::Closed(_)) => break,
                    }

                    let current_fps = u64::from(fps_bg.load(Ordering::Relaxed).clamp(1, 120));
                    let interval = Duration::from_micros(1_000_000 / current_fps);
                    let elapsed = frame_start.elapsed();
                    if let Some(remaining) = interval.checked_sub(elapsed) {
                        std::thread::sleep(remaining);
                    }
                }
                debug!("win-capture OS thread exiting");
            })
            .map_err(|e| HostError::Capture(format!("failed to spawn win-capture thread: {e}")))?;

        Ok((
            Self {
                stop_flag,
                target_fps,
                join_handle: Some(join_handle),
            },
            rx,
        ))
    }

    pub fn set_fps(&self, fps: u16) {
        self.target_fps.store(fps.clamp(1, 120), Ordering::Relaxed);
    }

    pub fn stop(mut self) {
        self.stop_flag.store(true, Ordering::Relaxed);
        if let Some(handle) = self.join_handle.take() {
            let _ = handle.join();
        }
    }
}

impl Drop for CaptureThread {
    fn drop(&mut self) {
        self.stop_flag.store(true, Ordering::Relaxed);
        if let Some(handle) = self.join_handle.take() {
            let _ = handle.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn target_dimensions_preserve_aspect_and_evenness() {
        assert_eq!(
            compute_target_dimensions(1920, 1080, 1280, 720),
            (1280, 720)
        );
        assert_eq!(compute_target_dimensions(1921, 1081, 0, 0), (1920, 1080));
        let (w, h) = compute_target_dimensions(2560, 1440, 1280, 720);
        assert_eq!((w, h), (1280, 720));
        assert_eq!(w % 2, 0);
        assert_eq!(h % 2, 0);
    }

    #[test]
    fn bilinear_scale_produces_valid_bgra() {
        let src = generate_synthetic_frame(320, 240, 1);
        let mut dst = Vec::new();
        scale_bgra_bilinear(&src.bgra, 320, 240, 160, 120, &mut dst).unwrap();
        assert_eq!(dst.len(), 160 * 120 * 4);
        assert!(dst.iter().any(|&b| b > 10));
    }

    #[test]
    fn screen_capturer_produces_non_empty_bgra_frame() {
        let mut capturer = ScreenCapturer::new();
        let frame = capturer.capture_frame();
        assert!(frame.width >= 16);
        assert!(frame.height >= 16);
        assert_eq!(
            frame.bgra.len(),
            (frame.width as usize) * (frame.height as usize) * 4
        );
    }

    #[test]
    fn composite_cursor_draws_within_bounds_and_handles_edges() {
        let mut bgra = vec![0u8; 160 * 120 * 4];
        composite_cursor_arrow(&mut bgra, 160, 120, 10, 10);
        // Tip pixel at (10, 10) should be dark outline
        let tip = (10 * 160 + 10) * 4;
        assert_eq!(&bgra[tip..tip + 4], &[18, 22, 32, 255]);
        // Interior white pixel at (11, 12)
        let inner = (12 * 160 + 11) * 4;
        assert_eq!(&bgra[inner..inner + 4], &[255, 255, 255, 255]);
        // Edge clipping must never panic
        composite_cursor_arrow(&mut bgra, 160, 120, 155, 115);
        composite_cursor_arrow(&mut bgra, 160, 120, -5, -5);
    }

    #[tokio::test]
    async fn capture_thread_delivers_frame_and_stops_cleanly() {
        let (thread, mut rx) = CaptureThread::spawn(30).unwrap();
        let frame = tokio::time::timeout(Duration::from_secs(3), rx.recv())
            .await
            .unwrap()
            .unwrap();
        assert!(frame.width >= 16 && frame.height >= 16);
        assert_eq!(
            frame.bgra.len(),
            (frame.width as usize) * (frame.height as usize) * 4
        );
        thread.stop();
    }
}
