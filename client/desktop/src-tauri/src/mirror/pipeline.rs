//! Headless-testable `SBSP/1` Decode Recovery Pipeline & Mirror HUD Helpers (Task C-08).
//!
//! Responsibilities:
//! - Reconfigures the video decoder cleanly on every `VIDEO_CONFIG` packet (resolution/rotation/SPS/PPS).
//! - Handles `VIDEO_FLAG_DISCONTINUITY` (from server congestion dropper OR client bounded(2) queue
//!   overflow) by switching into `awaiting_keyframe = true`, emitting a rate-limited `REQUEST_KEYFRAME`
//!   (500ms cooldown), and dropping delta frames until a clean IDR `VIDEO_FLAG_KEYFRAME` arrives.
//! - Computes aspect-ratio-preserving `winit` logical target sizes on live rotation changes.
//! - Formats live native window title HUD strings.

use std::time::{Duration, Instant};

use crate::decoder::{DecodedNv12Frame, VideoDecoder};
use crate::mirror::ipc::MirrorTelemetry;
use crate::stream::queue::VideoPacket;

pub const DEFAULT_KEYFRAME_COOLDOWN: Duration = Duration::from_millis(3000);
pub const DEFAULT_MIRROR_MAX_LOGICAL_EDGE: f64 = 860.0;
pub const MIN_MIRROR_LOGICAL_EDGE: f64 = 240.0;

/// Result of feeding one [`VideoPacket`] through [`StreamDecodeController`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DecodeStepOutcome {
    pub frame: Option<DecodedNv12Frame>,
    pub request_keyframe: bool,
    pub config_changed: Option<(u32, u32, u16)>,
    pub skipped_delta_for_recovery: bool,
}

/// Coordinates `VIDEO_CONFIG` reconfiguration and `FLAG_DISCONTINUITY` -> `REQUEST_KEYFRAME` recovery.
pub struct StreamDecodeController<D: VideoDecoder> {
    decoder: D,
    awaiting_keyframe: bool,
    last_keyframe_request: Option<Instant>,
    keyframe_cooldown: Duration,
    current_width: u32,
    current_height: u32,
    current_rotation_deg: u16,
    frames_decoded: u64,
    skipped_delta_frames: u64,
    keyframe_requests_sent: u64,
}

impl<D: VideoDecoder> StreamDecodeController<D> {
    #[must_use]
    pub fn new(decoder: D, initial_width: u32, initial_height: u32) -> Self {
        Self {
            decoder,
            awaiting_keyframe: false,
            last_keyframe_request: None,
            keyframe_cooldown: DEFAULT_KEYFRAME_COOLDOWN,
            current_width: initial_width,
            current_height: initial_height,
            current_rotation_deg: 0,
            frames_decoded: 0,
            skipped_delta_frames: 0,
            keyframe_requests_sent: 0,
        }
    }

    #[must_use]
    pub fn with_keyframe_cooldown(mut self, cooldown: Duration) -> Self {
        self.keyframe_cooldown = cooldown;
        self
    }

    #[must_use]
    pub fn decoder(&self) -> &D {
        &self.decoder
    }

    #[must_use]
    pub fn awaiting_keyframe(&self) -> bool {
        self.awaiting_keyframe
    }

    #[must_use]
    pub fn dimensions(&self) -> (u32, u32, u16) {
        (
            self.current_width,
            self.current_height,
            self.current_rotation_deg,
        )
    }

    #[must_use]
    pub fn skipped_delta_frames(&self) -> u64 {
        self.skipped_delta_frames
    }

    #[must_use]
    pub fn keyframe_requests_sent(&self) -> u64 {
        self.keyframe_requests_sent
    }

    fn maybe_trigger_keyframe(&mut self, now: Instant) -> bool {
        let allowed = match self.last_keyframe_request {
            Some(prev) => now.saturating_duration_since(prev) >= self.keyframe_cooldown,
            None => true,
        };
        if allowed {
            self.last_keyframe_request = Some(now);
            self.keyframe_requests_sent = self.keyframe_requests_sent.saturating_add(1);
            true
        } else {
            false
        }
    }

    /// Processes one ordered [`VideoPacket`] (`Config` or `Frame`) from the bounded(2) queue.
    pub fn handle_packet(&mut self, packet: VideoPacket, now: Instant) -> DecodeStepOutcome {
        match packet {
            VideoPacket::Config(cfg) => {
                let width = u32::from(cfg.width);
                let height = u32::from(cfg.height);
                let rotation_deg = u16::from(cfg.rotation % 4) * 90;
                let config_ok = self.decoder.configure(width, height, &cfg.extradata).is_ok();
                self.current_width = width;
                self.current_height = height;
                self.current_rotation_deg = rotation_deg;
                self.awaiting_keyframe = true;
                let request_keyframe = if config_ok {
                    false
                } else {
                    self.maybe_trigger_keyframe(now)
                };
                DecodeStepOutcome {
                    frame: None,
                    request_keyframe,
                    config_changed: Some((width, height, rotation_deg)),
                    skipped_delta_for_recovery: false,
                }
            }
            VideoPacket::Frame(vf) => {
                let is_keyframe = vf.is_keyframe();
                let has_discontinuity = vf.has_discontinuity();

                if has_discontinuity && !is_keyframe {
                    self.awaiting_keyframe = true;
                    self.skipped_delta_frames = self.skipped_delta_frames.saturating_add(1);
                    let request_keyframe = self.maybe_trigger_keyframe(now);
                    return DecodeStepOutcome {
                        frame: None,
                        request_keyframe,
                        config_changed: None,
                        skipped_delta_for_recovery: true,
                    };
                }

                if self.awaiting_keyframe && !is_keyframe {
                    self.skipped_delta_frames = self.skipped_delta_frames.saturating_add(1);
                    let request_keyframe = self.maybe_trigger_keyframe(now);
                    return DecodeStepOutcome {
                        frame: None,
                        request_keyframe,
                        config_changed: None,
                        skipped_delta_for_recovery: true,
                    };
                }

                match self
                    .decoder
                    .decode_access_unit(&vf.encoded_bytes, vf.pts_us)
                {
                    Ok(Some(frame)) => {
                        if is_keyframe {
                            self.awaiting_keyframe = false;
                        }
                        self.frames_decoded = self.frames_decoded.saturating_add(1);
                        DecodeStepOutcome {
                            frame: Some(frame),
                            request_keyframe: false,
                            config_changed: None,
                            skipped_delta_for_recovery: false,
                        }
                    }
                    Ok(None) => {
                        if is_keyframe {
                            self.awaiting_keyframe = false;
                        }
                        DecodeStepOutcome {
                            frame: None,
                            request_keyframe: false,
                            config_changed: None,
                            skipped_delta_for_recovery: false,
                        }
                    }
                    Err(_) => {
                        self.awaiting_keyframe = true;
                        let request_keyframe = self.maybe_trigger_keyframe(now);
                        DecodeStepOutcome {
                            frame: None,
                            request_keyframe,
                            config_changed: None,
                            skipped_delta_for_recovery: !is_keyframe,
                        }
                    }
                }
            }
        }
    }
}

/// Computes an aspect-ratio-preserving logical window size capped to `max_edge` pixels.
#[must_use]
pub fn compute_target_window_logical_size(
    video_width: u32,
    video_height: u32,
    max_edge: f64,
) -> (f64, f64) {
    if video_width == 0 || video_height == 0 {
        return (480.0, 854.0);
    }
    let vw = f64::from(video_width);
    let vh = f64::from(video_height);
    let cap = max_edge.max(MIN_MIRROR_LOGICAL_EDGE);
    let scale = cap / vw.max(vh);
    let w = (vw * scale).round().max(MIN_MIRROR_LOGICAL_EDGE);
    let h = (vh * scale).round().max(MIN_MIRROR_LOGICAL_EDGE);
    (w, h)
}

/// Formats the live native mirror window title bar HUD (~2 Hz update).
#[must_use]
pub fn format_mirror_window_title(device_name: &str, telemetry: &MirrorTelemetry) -> String {
    let rtt_part = match telemetry.rtt_ms {
        Some(rtt) => format!("{rtt} ms"),
        None => "-- ms".to_owned(),
    };
    let mut title = format!(
        "Synkro Mirror · {device_name} · {}×{} ({}°) · {:.0} FPS · {rtt_part} · {} · {}",
        telemetry.width,
        telemetry.height,
        telemetry.rotation_deg,
        telemetry.fps,
        telemetry.decoder_backend,
        telemetry.backend_mode,
    );
    if telemetry.turn_screen_off || !telemetry.screen_on {
        title.push_str(" [Screen Off]");
    }
    if telemetry.flag_secure {
        title.push_str(" [FLAG_SECURE]");
    }
    title
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::decoder::{DecoderConfig, SyntheticNv12Decoder};
    use crate::stream::protocol::{
        SbspCodecId, VideoConfigFrame, VideoFrame, VIDEO_FLAG_DISCONTINUITY, VIDEO_FLAG_KEYFRAME,
    };

    fn sps_pps_extradata() -> Vec<u8> {
        vec![0, 0, 0, 1, 0x67, 0x42, 0xC0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE]
    }

    fn idr_bytes() -> Vec<u8> {
        vec![0, 0, 0, 1, 0x65, 0x88, 0x84, 0x00]
    }

    fn non_idr_bytes() -> Vec<u8> {
        vec![0, 0, 0, 1, 0x41, 0x9A, 0x01, 0x02]
    }

    #[test]
    fn discontinuity_triggers_rate_limited_keyframe_request_and_recovers_on_idr() {
        let dec = SyntheticNv12Decoder::new(DecoderConfig::default(), true).unwrap();
        let mut ctrl = StreamDecodeController::new(dec, 1080, 2400)
            .with_keyframe_cooldown(Duration::from_millis(500));

        let t0 = Instant::now();

        // 1. VIDEO_CONFIG configures decoder and waits for IDR
        let cfg_out = ctrl.handle_packet(
            VideoPacket::Config(VideoConfigFrame {
                seq: 1,
                width: 720,
                height: 1600,
                rotation: 1,
                codec_id: SbspCodecId::H264,
                reserved: 0,
                extradata: sps_pps_extradata(),
            }),
            t0,
        );
        assert_eq!(cfg_out.config_changed, Some((720, 1600, 90)));
        assert!(ctrl.awaiting_keyframe());

        // 2. First IDR decodes and clears awaiting_keyframe
        let idr_out = ctrl.handle_packet(
            VideoPacket::Frame(VideoFrame {
                seq: 2,
                flags: VIDEO_FLAG_KEYFRAME,
                pts_us: 16_667,
                encoded_bytes: idr_bytes(),
            }),
            t0 + Duration::from_millis(16),
        );
        assert!(idr_out.frame.is_some());
        assert!(!ctrl.awaiting_keyframe());

        // 3. Delta with FLAG_DISCONTINUITY triggers REQUEST_KEYFRAME & skips delta
        let disc_out = ctrl.handle_packet(
            VideoPacket::Frame(VideoFrame {
                seq: 4,
                flags: VIDEO_FLAG_DISCONTINUITY,
                pts_us: 50_000,
                encoded_bytes: non_idr_bytes(),
            }),
            t0 + Duration::from_millis(50),
        );
        assert!(disc_out.frame.is_none());
        assert!(disc_out.request_keyframe);
        assert!(disc_out.skipped_delta_for_recovery);
        assert!(ctrl.awaiting_keyframe());

        // 4. Subsequent delta within 500ms cooldown is skipped WITHOUT spamming REQUEST_KEYFRAME
        let cooled_out = ctrl.handle_packet(
            VideoPacket::Frame(VideoFrame {
                seq: 5,
                flags: 0,
                pts_us: 66_667,
                encoded_bytes: non_idr_bytes(),
            }),
            t0 + Duration::from_millis(120),
        );
        assert!(cooled_out.frame.is_none());
        assert!(!cooled_out.request_keyframe);
        assert!(cooled_out.skipped_delta_for_recovery);
        assert_eq!(ctrl.keyframe_requests_sent(), 1);

        // 5. Delta after 500ms cooldown re-triggers REQUEST_KEYFRAME
        let retry_out = ctrl.handle_packet(
            VideoPacket::Frame(VideoFrame {
                seq: 6,
                flags: 0,
                pts_us: 600_000,
                encoded_bytes: non_idr_bytes(),
            }),
            t0 + Duration::from_millis(600),
        );
        assert!(retry_out.request_keyframe);
        assert_eq!(ctrl.keyframe_requests_sent(), 2);

        // 6. Clean IDR recovers decoding immediately
        let recovered = ctrl.handle_packet(
            VideoPacket::Frame(VideoFrame {
                seq: 7,
                flags: VIDEO_FLAG_KEYFRAME | VIDEO_FLAG_DISCONTINUITY,
                pts_us: 616_667,
                encoded_bytes: idr_bytes(),
            }),
            t0 + Duration::from_millis(620),
        );
        assert!(recovered.frame.is_some());
        assert!(!ctrl.awaiting_keyframe());
        assert_eq!(ctrl.skipped_delta_frames(), 3);
    }

    #[test]
    fn default_keyframe_cooldown_is_3_seconds_to_prevent_reset_storms() {
        assert_eq!(DEFAULT_KEYFRAME_COOLDOWN, Duration::from_millis(3000));
        let dec = SyntheticNv12Decoder::new(DecoderConfig::default(), true).unwrap();
        let mut ctrl = StreamDecodeController::new(dec, 848, 1920);
        let t0 = Instant::now();

        let _ = ctrl.handle_packet(
            VideoPacket::Config(VideoConfigFrame {
                seq: 1,
                width: 848,
                height: 1920,
                rotation: 0,
                codec_id: SbspCodecId::H264,
                reserved: 0,
                extradata: sps_pps_extradata(),
            }),
            t0,
        );
        let _ = ctrl.handle_packet(
            VideoPacket::Frame(VideoFrame {
                seq: 2,
                flags: VIDEO_FLAG_KEYFRAME,
                pts_us: 16_667,
                encoded_bytes: idr_bytes(),
            }),
            t0 + Duration::from_millis(16),
        );

        let first = ctrl.handle_packet(
            VideoPacket::Frame(VideoFrame {
                seq: 4,
                flags: VIDEO_FLAG_DISCONTINUITY,
                pts_us: 50_000,
                encoded_bytes: non_idr_bytes(),
            }),
            t0 + Duration::from_millis(50),
        );
        assert!(first.request_keyframe);

        // Within 3000ms cooldown -> must NOT re-trigger REQUEST_KEYFRAME
        let cooled = ctrl.handle_packet(
            VideoPacket::Frame(VideoFrame {
                seq: 5,
                flags: 0,
                pts_us: 2_500_000,
                encoded_bytes: non_idr_bytes(),
            }),
            t0 + Duration::from_millis(2500),
        );
        assert!(!cooled.request_keyframe);

        // At >= 3000ms cooldown -> allowed to re-trigger
        let retry = ctrl.handle_packet(
            VideoPacket::Frame(VideoFrame {
                seq: 6,
                flags: 0,
                pts_us: 3_100_000,
                encoded_bytes: non_idr_bytes(),
            }),
            t0 + Duration::from_millis(3100),
        );
        assert!(retry.request_keyframe);
    }

    #[test]
    fn formats_hud_title_and_computes_rotation_resize() {
        let (pw, ph) = compute_target_window_logical_size(1080, 2400, 860.0);
        assert_eq!(ph, 860.0);
        assert!((pw - 387.0).abs() <= 1.0);

        let (lw, lh) = compute_target_window_logical_size(2400, 1080, 860.0);
        assert_eq!(lw, 860.0);
        assert!((lh - 387.0).abs() <= 1.0);

        let title = format_mirror_window_title(
            "Infinix X6853",
            &MirrorTelemetry {
                fps: 60.0,
                rtt_ms: Some(9),
                decoder_backend: "HW: VA-API".into(),
                backend_mode: "Shizuku".into(),
                width: 1080,
                height: 2400,
                rotation_deg: 0,
                dropped_frames: 0,
                bitrate_bps: 6_000_000,
                screen_on: false,
                flag_secure: true,
                turn_screen_off: true,
            },
        );
        assert!(title.contains("Infinix X6853"));
        assert!(title.contains("1080×2400 (0°)"));
        assert!(title.contains("60 FPS"));
        assert!(title.contains("9 ms"));
        assert!(title.contains("HW: VA-API"));
        assert!(title.contains("[Screen Off]"));
        assert!(title.contains("[FLAG_SECURE]"));
    }
}
