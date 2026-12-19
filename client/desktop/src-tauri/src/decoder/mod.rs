//! Native video decoder subsystem (`libavcodec` via `ffmpeg-next`, Task C-06).
//!
//! Architecture (`docs/ARCHITECTURE.md` Section 4.2):
//! - Probing order: `AV_HWDEVICE_TYPE_VAAPI` on Linux, `AV_HWDEVICE_TYPE_D3D11VA` on Windows,
//!   automatically falling back to CPU software H.264/H.265 decoding (`SwCpu`) on failure.
//! - Zero WebView involvement in the video hot path.
//! - Bounded(1) [`LatestFrameSlot`] overwrites stale unread NV12 frames instead of buffering lag.
//!
//! ## FFmpeg Licensing Constraint (`docs/TECH_STACK.md`)
//! Desktop builds MUST dynamically link **LGPL-2.1 FFmpeg builds only**
//! (compiled without `--enable-gpl` or `--enable-nonfree`).

#[cfg(feature = "native-video")]
pub mod ffmpeg_hw;

use std::sync::Mutex;
use std::time::Instant;

use serde::{Deserialize, Serialize};
use thiserror::Error;

use crate::contracts::StreamCodec;

/// Active decode backend reported in the mirror viewport HUD.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DecoderBackend {
    HwVaapi,
    HwD3d11va,
    SwCpu,
}

impl DecoderBackend {
    #[must_use]
    pub const fn hud_label(self) -> &'static str {
        match self {
            Self::HwVaapi => "HW: VA-API",
            Self::HwD3d11va => "HW: D3D11VA",
            Self::SwCpu => "SW: CPU",
        }
    }

    #[must_use]
    pub const fn is_hardware(self) -> bool {
        matches!(self, Self::HwVaapi | Self::HwD3d11va)
    }
}

/// User or runtime preference for hardware vs software decoding.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DecoderPreference {
    #[default]
    Auto,
    ForceSoftware,
}

/// Configuration for initializing a video decoder instance.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DecoderConfig {
    pub codec: StreamCodec,
    pub preference: DecoderPreference,
    pub thread_count: u32,
}

impl Default for DecoderConfig {
    fn default() -> Self {
        Self {
            codec: StreamCodec::H264,
            preference: DecoderPreference::Auto,
            thread_count: 2,
        }
    }
}

#[derive(Debug, Error)]
pub enum DecoderError {
    #[error("invalid NV12 frame geometry or buffer size: {0}")]
    InvalidNv12Buffer(String),
    #[error("hardware decoder initialization failed: {0}")]
    HardwareInitFailed(String),
    #[error("video decode error: {0}")]
    DecodeFailed(String),
    #[error("unsupported video codec: {0:?}")]
    UnsupportedCodec(StreamCodec),
    #[error("native-video feature is not enabled in this build")]
    NativeVideoDisabled,
}

/// Running decode telemetry surfaced in the mirror HUD and C-06 spike benchmark logs.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct DecoderStats {
    pub active_backend: DecoderBackend,
    pub fallback_reason: Option<String>,
    pub frames_decoded: u64,
    pub last_decode_us: u64,
    pub avg_decode_us: u64,
    pub max_decode_us: u64,
    #[serde(skip)]
    total_decode_us: u64,
}

impl DecoderStats {
    #[must_use]
    pub fn new(active_backend: DecoderBackend, fallback_reason: Option<String>) -> Self {
        Self {
            active_backend,
            fallback_reason,
            frames_decoded: 0,
            last_decode_us: 0,
            avg_decode_us: 0,
            max_decode_us: 0,
            total_decode_us: 0,
        }
    }

    pub fn record_frame(&mut self, decode_time_us: u64) {
        self.frames_decoded = self.frames_decoded.saturating_add(1);
        self.last_decode_us = decode_time_us;
        self.total_decode_us = self.total_decode_us.saturating_add(decode_time_us);
        self.avg_decode_us = self.total_decode_us / self.frames_decoded;
        if decode_time_us > self.max_decode_us {
            self.max_decode_us = decode_time_us;
        }
    }
}

/// YCbCr color matrix standard extracted from decoded video frames.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum VideoColorSpace {
    #[default]
    Bt709,
    Bt601,
}

/// YCbCr luminance/chroma quantization range extracted from decoded video frames.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum VideoColorRange {
    /// Video / MPEG limited range (Y: 16..235, Cb/Cr: 16..240).
    #[default]
    Limited,
    /// Full / JPEG range (Y/Cb/Cr: 0..255).
    Full,
}

/// Owned NV12 (Y + interleaved UV) decoded video frame ready for GPU `R8Unorm` + `Rg8Unorm` upload.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DecodedNv12Frame {
    pub y_plane: Vec<u8>,
    pub uv_plane: Vec<u8>,
    pub stride_y: u32,
    pub stride_uv: u32,
    pub width: u32,
    pub height: u32,
    pub pts_us: u64,
    pub decode_time_us: u64,
    pub backend: DecoderBackend,
    pub color_space: VideoColorSpace,
    pub color_range: VideoColorRange,
}

impl DecodedNv12Frame {
    /// Validates NV12 geometry (even non-zero width/height) and plane buffer lengths.
    pub fn validate(&self) -> Result<(), DecoderError> {
        if self.width == 0 || self.height == 0 {
            return Err(DecoderError::InvalidNv12Buffer(
                "width and height must be > 0".into(),
            ));
        }
        if self.width % 2 != 0 || self.height % 2 != 0 {
            return Err(DecoderError::InvalidNv12Buffer(format!(
                "NV12 requires even dimensions, got {}x{}",
                self.width, self.height
            )));
        }
        if self.stride_y < self.width {
            return Err(DecoderError::InvalidNv12Buffer(format!(
                "stride_y ({}) < width ({})",
                self.stride_y, self.width
            )));
        }
        if self.stride_uv < self.width {
            return Err(DecoderError::InvalidNv12Buffer(format!(
                "stride_uv ({}) < width ({})",
                self.stride_uv, self.width
            )));
        }

        let required_y = (self.stride_y as usize)
            .checked_mul(self.height as usize)
            .ok_or_else(|| DecoderError::InvalidNv12Buffer("Y plane size overflow".into()))?;
        let uv_height = (self.height / 2) as usize;
        let required_uv = (self.stride_uv as usize)
            .checked_mul(uv_height)
            .ok_or_else(|| DecoderError::InvalidNv12Buffer("UV plane size overflow".into()))?;

        if self.y_plane.len() < required_y {
            return Err(DecoderError::InvalidNv12Buffer(format!(
                "y_plane too small: {} < {required_y}",
                self.y_plane.len()
            )));
        }
        if self.uv_plane.len() < required_uv {
            return Err(DecoderError::InvalidNv12Buffer(format!(
                "uv_plane too small: {} < {required_uv}",
                self.uv_plane.len()
            )));
        }
        Ok(())
    }

    /// Generates a valid BT.709 limited-range NV12 animated test frame (useful for C-06 spike & tests).
    #[must_use]
    pub fn synthetic_test_pattern(
        width: u32,
        height: u32,
        frame_index: u64,
        pts_us: u64,
        backend: DecoderBackend,
    ) -> Self {
        let w = width.max(2) & !1;
        let h = height.max(2) & !1;
        let mut y_plane = vec![16u8; (w * h) as usize];
        let mut uv_plane = vec![128u8; (w * (h / 2)) as usize];

        let shift = (frame_index * 4) as u32;
        for row in 0..h {
            let row_offset = (row * w) as usize;
            let luma_band = 16u8.saturating_add((((row + shift) % 220) as u8).min(219));
            y_plane[row_offset..row_offset + w as usize].fill(luma_band);
        }

        let uv_rows = h / 2;
        for row in 0..uv_rows {
            let row_offset = (row * w) as usize;
            let u = 64u8.saturating_add(((row + shift) % 128) as u8);
            let v = 192u8.saturating_sub(((row + shift) % 128) as u8);
            for pair in uv_plane[row_offset..row_offset + w as usize].chunks_exact_mut(2) {
                pair[0] = u;
                pair[1] = v;
            }
        }

        Self {
            y_plane,
            uv_plane,
            stride_y: w,
            stride_uv: w,
            width: w,
            height: h,
            pts_us,
            decode_time_us: 0,
            backend,
            color_space: VideoColorSpace::Bt709,
            color_range: VideoColorRange::Limited,
        }
    }
}

/// Bounded(1) latest-frame overwrite mailbox between decoder thread and GPU render thread.
///
/// Guarantees deterministic sub-frame latency: if the renderer has not consumed the prior
/// decoded frame before a newer frame arrives, the stale frame is overwritten cleanly and counted.
#[derive(Debug, Default)]
pub struct LatestFrameSlot {
    inner: Mutex<LatestFrameSlotInner>,
}

#[derive(Debug, Default)]
struct LatestFrameSlotInner {
    frame: Option<DecodedNv12Frame>,
    dropped_frames: u64,
}

impl LatestFrameSlot {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Publishes a newly decoded frame, returning `true` if a stale unread frame was dropped.
    pub fn publish(&self, frame: DecodedNv12Frame) -> bool {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let overwritten = guard.frame.replace(frame).is_some();
        if overwritten {
            guard.dropped_frames = guard.dropped_frames.saturating_add(1);
        }
        overwritten
    }

    /// Takes the freshest decoded frame if available.
    #[must_use]
    pub fn take_latest(&self) -> Option<DecodedNv12Frame> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.frame.take()
    }

    #[must_use]
    pub fn dropped_frames(&self) -> u64 {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.dropped_frames
    }
}

/// Classification of an elementary H.264 / H.265 Annex-B NAL unit.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NalUnitKind {
    Vps,
    Sps,
    Pps,
    Idr,
    NonIdr,
    Sei,
    Aud,
    Other(u8),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NalUnit<'a> {
    pub kind: NalUnitKind,
    pub nal_type: u8,
    pub payload: &'a [u8],
}

/// Zero-copy Annex-B bitstream NAL unit parser supporting 3-byte (`00 00 01`)
/// and 4-byte (`00 00 00 01`) start codes for H.264 and H.265.
pub struct AnnexBNalParser;

impl AnnexBNalParser {
    /// Splits an Annex-B elementary stream buffer into classified [`NalUnit`] slices.
    #[must_use]
    pub fn parse<'a>(data: &'a [u8], codec: &StreamCodec) -> Vec<NalUnit<'a>> {
        let mut starts: Vec<(usize, usize)> = Vec::new();
        let mut i = 0usize;
        while i + 2 < data.len() {
            if data[i] == 0 && data[i + 1] == 0 {
                if data[i + 2] == 1 {
                    starts.push((i, i + 3));
                    i += 3;
                    continue;
                }
                if i + 3 < data.len() && data[i + 2] == 0 && data[i + 3] == 1 {
                    starts.push((i, i + 4));
                    i += 4;
                    continue;
                }
            }
            i += 1;
        }

        let mut units = Vec::with_capacity(starts.len());
        for idx in 0..starts.len() {
            let (_, payload_start) = starts[idx];
            let payload_end = if idx + 1 < starts.len() {
                starts[idx + 1].0
            } else {
                data.len()
            };
            if payload_start >= payload_end {
                continue;
            }
            let payload = &data[payload_start..payload_end];
            let (nal_type, kind) = classify_nal_header(payload[0], codec);
            units.push(NalUnit {
                kind,
                nal_type,
                payload,
            });
        }
        units
    }

    #[must_use]
    pub fn contains_idr(data: &[u8], codec: &StreamCodec) -> bool {
        Self::parse(data, codec)
            .iter()
            .any(|u| u.kind == NalUnitKind::Idr)
    }
}

fn classify_nal_header(first_byte: u8, codec: &StreamCodec) -> (u8, NalUnitKind) {
    match codec {
        StreamCodec::H264 => {
            let nal_type = first_byte & 0x1F;
            let kind = match nal_type {
                1 => NalUnitKind::NonIdr,
                5 => NalUnitKind::Idr,
                6 => NalUnitKind::Sei,
                7 => NalUnitKind::Sps,
                8 => NalUnitKind::Pps,
                9 => NalUnitKind::Aud,
                other => NalUnitKind::Other(other),
            };
            (nal_type, kind)
        }
        StreamCodec::H265 => {
            let nal_type = (first_byte >> 1) & 0x3F;
            let kind = match nal_type {
                0 | 1 => NalUnitKind::NonIdr,
                19 | 20 => NalUnitKind::Idr,
                32 => NalUnitKind::Vps,
                33 => NalUnitKind::Sps,
                34 => NalUnitKind::Pps,
                35 => NalUnitKind::Aud,
                39 | 40 => NalUnitKind::Sei,
                other => NalUnitKind::Other(other),
            };
            (nal_type, kind)
        }
        _ => (first_byte, NalUnitKind::Other(first_byte)),
    }
}

/// Computes the deterministic hardware-to-software decoder probe order for a target OS.
#[must_use]
pub fn select_hw_probe_order(preference: DecoderPreference, target_os: &str) -> Vec<DecoderBackend> {
    if preference == DecoderPreference::ForceSoftware {
        return vec![DecoderBackend::SwCpu];
    }
    match target_os {
        "linux" => vec![DecoderBackend::HwVaapi, DecoderBackend::SwCpu],
        "windows" => vec![DecoderBackend::HwD3d11va, DecoderBackend::SwCpu],
        _ => vec![DecoderBackend::SwCpu],
    }
}

/// Probes decoder backends in priority order, automatically falling back to `SwCpu`
/// and recording the hardware failure reason when hardware initialization fails.
pub fn init_with_fallback<T, F>(
    probe_order: &[DecoderBackend],
    mut try_init: F,
) -> Result<(DecoderBackend, Option<String>, T), DecoderError>
where
    F: FnMut(DecoderBackend) -> Result<T, String>,
{
    let mut fallback_reason: Option<String> = None;
    let mut last_error: Option<String> = None;

    for &backend in probe_order {
        match try_init(backend) {
            Ok(instance) => return Ok((backend, fallback_reason, instance)),
            Err(err) => {
                if backend.is_hardware() && fallback_reason.is_none() {
                    fallback_reason = Some(format!("{} unavailable: {err}", backend.hud_label()));
                }
                last_error = Some(err);
            }
        }
    }

    Err(DecoderError::HardwareInitFailed(
        last_error.unwrap_or_else(|| "empty decoder probe order".into()),
    ))
}

/// Trait implemented by both the production `ffmpeg-next` decoder and the headless test double.
pub trait VideoDecoder: Send {
    fn backend(&self) -> DecoderBackend;
    fn stats(&self) -> DecoderStats;
    fn configure(&mut self, width: u32, height: u32, extradata: &[u8]) -> Result<(), DecoderError>;
    fn decode_access_unit(
        &mut self,
        access_unit: &[u8],
        pts_us: u64,
    ) -> Result<Option<DecodedNv12Frame>, DecoderError>;
    fn flush(&mut self) -> Result<(), DecoderError>;
}

/// Deterministic headless NV12 decoder test double for CI verification without system FFmpeg.
#[derive(Debug)]
pub struct SyntheticNv12Decoder {
    codec: StreamCodec,
    width: u32,
    height: u32,
    configured: bool,
    stats: DecoderStats,
}

impl SyntheticNv12Decoder {
    pub fn new(config: DecoderConfig, simulate_hw_failure: bool) -> Result<Self, DecoderError> {
        let probe_order = select_hw_probe_order(config.preference, std::env::consts::OS);
        let (backend, fallback_reason, ()) = init_with_fallback(&probe_order, |candidate| {
            if simulate_hw_failure && candidate.is_hardware() {
                Err("simulated hardware device unavailable".into())
            } else {
                Ok(())
            }
        })?;

        Ok(Self {
            codec: config.codec,
            width: 1920,
            height: 1080,
            configured: false,
            stats: DecoderStats::new(backend, fallback_reason),
        })
    }
}

impl VideoDecoder for SyntheticNv12Decoder {
    fn backend(&self) -> DecoderBackend {
        self.stats.active_backend
    }

    fn stats(&self) -> DecoderStats {
        self.stats.clone()
    }

    fn configure(&mut self, width: u32, height: u32, extradata: &[u8]) -> Result<(), DecoderError> {
        if width == 0 || height == 0 || width % 2 != 0 || height % 2 != 0 {
            return Err(DecoderError::InvalidNv12Buffer(format!(
                "invalid dimensions {width}x{height}"
            )));
        }
        let nals = AnnexBNalParser::parse(extradata, &self.codec);
        if nals.is_empty() {
            return Err(DecoderError::DecodeFailed(
                "extradata contains no Annex-B NAL units".into(),
            ));
        }
        self.width = width;
        self.height = height;
        self.configured = true;
        Ok(())
    }

    fn decode_access_unit(
        &mut self,
        access_unit: &[u8],
        pts_us: u64,
    ) -> Result<Option<DecodedNv12Frame>, DecoderError> {
        if !self.configured {
            return Err(DecoderError::DecodeFailed(
                "decoder must be configured with VIDEO_CONFIG extradata first".into(),
            ));
        }
        let start = Instant::now();
        let nals = AnnexBNalParser::parse(access_unit, &self.codec);
        let has_video_slice = nals
            .iter()
            .any(|n| matches!(n.kind, NalUnitKind::Idr | NalUnitKind::NonIdr));
        if !has_video_slice {
            return Ok(None);
        }

        let mut frame = DecodedNv12Frame::synthetic_test_pattern(
            self.width,
            self.height,
            self.stats.frames_decoded,
            pts_us,
            self.stats.active_backend,
        );
        let elapsed_us = start.elapsed().as_micros().max(1) as u64;
        frame.decode_time_us = elapsed_us;
        self.stats.record_frame(elapsed_us);
        Ok(Some(frame))
    }

    fn flush(&mut self) -> Result<(), DecoderError> {
        Ok(())
    }
}

#[must_use]
pub const fn is_native_video_compiled() -> bool {
    cfg!(feature = "native-video")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::path::Path;

    #[test]
    fn parses_golden_sbsp_video_config_and_idr_annex_b_nals() {
        let sbsp_dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../shared/fixtures/sbsp");

        // SBSP/1 VIDEO_CONFIG frame: 12-byte common header + 8-byte config metadata -> Annex-B extradata at offset 20
        let config_bin = fs::read(sbsp_dir.join("video_config.bin")).unwrap();
        assert!(config_bin.len() > 20);
        let width = u16::from_be_bytes([config_bin[12], config_bin[13]]) as u32;
        let height = u16::from_be_bytes([config_bin[14], config_bin[15]]) as u32;
        let extradata = &config_bin[20..];

        let cfg_nals = AnnexBNalParser::parse(extradata, &StreamCodec::H264);
        assert_eq!(cfg_nals.len(), 2);
        assert_eq!(cfg_nals[0].kind, NalUnitKind::Sps);
        assert_eq!(cfg_nals[1].kind, NalUnitKind::Pps);

        // SBSP/1 VIDEO_FRAME IDR: 12-byte header + 8-byte pts_us -> Annex-B IDR NAL at offset 20
        let idr_bin = fs::read(sbsp_dir.join("video_frame_idr.bin")).unwrap();
        assert!(idr_bin.len() > 20);
        let pts_us = u64::from_be_bytes(idr_bin[12..20].try_into().unwrap());
        let encoded_bytes = &idr_bin[20..];

        let idr_nals = AnnexBNalParser::parse(encoded_bytes, &StreamCodec::H264);
        assert_eq!(idr_nals.len(), 1);
        assert_eq!(idr_nals[0].kind, NalUnitKind::Idr);
        assert!(AnnexBNalParser::contains_idr(encoded_bytes, &StreamCodec::H264));

        // Decode end-to-end via SyntheticNv12Decoder with simulated HW failure -> SwCpu fallback
        let mut decoder = SyntheticNv12Decoder::new(DecoderConfig::default(), true).unwrap();
        assert_eq!(decoder.backend(), DecoderBackend::SwCpu);
        assert!(decoder.stats().fallback_reason.is_some());

        decoder.configure(width, height, extradata).unwrap();
        let frame = decoder
            .decode_access_unit(encoded_bytes, pts_us)
            .unwrap()
            .expect("IDR access unit must yield NV12 frame");
        frame.validate().unwrap();
        assert_eq!(frame.width, 1080);
        assert_eq!(frame.height, 2400);
        assert_eq!(frame.pts_us, 33_333);
        assert_eq!(decoder.stats().frames_decoded, 1);
    }

    #[test]
    fn parses_3byte_and_4byte_start_codes_for_h265() {
        // H.265: VPS (32 -> 0x40), SPS (33 -> 0x42), PPS (34 -> 0x44), IDR (19 -> 0x26)
        let stream = [
            0x00, 0x00, 0x01, 0x40, 0x01, // 3-byte start code VPS
            0x00, 0x00, 0x00, 0x01, 0x42, 0x01, // 4-byte start code SPS
            0x00, 0x00, 0x01, 0x44, 0x01, // 3-byte start code PPS
            0x00, 0x00, 0x00, 0x01, 0x26, 0x01, // 4-byte start code IDR
        ];
        let nals = AnnexBNalParser::parse(&stream, &StreamCodec::H265);
        assert_eq!(nals.len(), 4);
        assert_eq!(nals[0].kind, NalUnitKind::Vps);
        assert_eq!(nals[1].kind, NalUnitKind::Sps);
        assert_eq!(nals[2].kind, NalUnitKind::Pps);
        assert_eq!(nals[3].kind, NalUnitKind::Idr);
    }

    #[test]
    fn latest_frame_slot_overwrites_stale_frames_and_counts_drops() {
        let slot = LatestFrameSlot::new();
        assert!(slot.take_latest().is_none());

        let f1 = DecodedNv12Frame::synthetic_test_pattern(320, 240, 1, 1000, DecoderBackend::SwCpu);
        let f2 = DecodedNv12Frame::synthetic_test_pattern(320, 240, 2, 2000, DecoderBackend::SwCpu);
        let f3 = DecodedNv12Frame::synthetic_test_pattern(320, 240, 3, 3000, DecoderBackend::SwCpu);

        assert!(!slot.publish(f1));
        assert!(slot.publish(f2));
        assert!(slot.publish(f3));
        assert_eq!(slot.dropped_frames(), 2);

        let latest = slot.take_latest().expect("latest frame available");
        assert_eq!(latest.pts_us, 3000);
        assert!(slot.take_latest().is_none());
    }

    #[test]
    fn nv12_validation_and_hw_fallback_policy_work_accurately() {
        let valid = DecodedNv12Frame::synthetic_test_pattern(64, 64, 0, 0, DecoderBackend::SwCpu);
        valid.validate().unwrap();

        let mut odd = valid.clone();
        odd.width = 63;
        assert!(odd.validate().is_err());

        let mut short_uv = valid;
        short_uv.uv_plane.truncate(10);
        assert!(short_uv.validate().is_err());

        assert_eq!(
            select_hw_probe_order(DecoderPreference::Auto, "linux"),
            vec![DecoderBackend::HwVaapi, DecoderBackend::SwCpu]
        );
        assert_eq!(
            select_hw_probe_order(DecoderPreference::Auto, "windows"),
            vec![DecoderBackend::HwD3d11va, DecoderBackend::SwCpu]
        );
        assert_eq!(
            select_hw_probe_order(DecoderPreference::ForceSoftware, "linux"),
            vec![DecoderBackend::SwCpu]
        );

        let (chosen, reason, val) = init_with_fallback(
            &[DecoderBackend::HwVaapi, DecoderBackend::SwCpu],
            |b| match b {
                DecoderBackend::HwVaapi => Err("no /dev/dri/renderD128".into()),
                DecoderBackend::SwCpu => Ok("sw-ok"),
                DecoderBackend::HwD3d11va => unreachable!(),
            },
        )
        .unwrap();
        assert_eq!(chosen, DecoderBackend::SwCpu);
        assert_eq!(val, "sw-ok");
        assert!(reason.unwrap().contains("VA-API"));
    }
}
