//! Standalone Task C-06 Spike Harness: FFmpeg HW/SW Decode + wgpu NV12 Mirror Window.
//!
//! Usage:
//! ```bash
//! # Synthetic 1080p60 NV12 GPU shader smoke test (no H.264 file required):
//! cargo run --manifest-path client/desktop/src-tauri/Cargo.toml \
//!   --no-default-features --features native-video --example mirror_spike
//!
//! # Decode & render an Annex-B H.264 elementary stream via VA-API / D3D11VA / SW fallback:
//! cargo run --manifest-path client/desktop/src-tauri/Cargo.toml \
//!   --no-default-features --features native-video --example mirror_spike -- path/to/sample.h264
//! ```

use std::env;
use std::fs;
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use synkro_desktop_lib::contracts::StreamCodec;
use synkro_desktop_lib::decoder::ffmpeg_hw::FfmpegVideoDecoder;
use synkro_desktop_lib::decoder::{
    DecodedNv12Frame, DecoderBackend, DecoderConfig, DecoderPreference, LatestFrameSlot,
    VideoDecoder,
};
use synkro_desktop_lib::viewport::window::run_native_mirror_window;
use tracing::{info, warn};

fn main() {
    let _ = tracing_subscriber::fmt()
        .with_env_filter("info")
        .try_init();

    let h264_path = env::args().nth(1);
    let slot = Arc::new(LatestFrameSlot::new());
    let producer_slot = Arc::clone(&slot);

    thread::spawn(move || {
        if let Some(path) = h264_path {
            info!(file = %path, "starting Annex-B H.264 FFmpeg decode loop");
            let data = fs::read(&path).expect("failed to read Annex-B H.264 input file");
            let mut decoder = FfmpegVideoDecoder::new(DecoderConfig {
                codec: StreamCodec::H264,
                preference: DecoderPreference::Auto,
                thread_count: 2,
            })
            .expect("failed to initialize FfmpegVideoDecoder");
            info!(
                backend = decoder.backend().hud_label(),
                fallback_reason = ?decoder.stats().fallback_reason,
                "FFmpeg decoder ready"
            );

            let mut frame_idx: u64 = 0;
            loop {
                for chunk in data.chunks(32 * 1024) {
                    let pts_us = frame_idx * 16_667;
                    match decoder.decode_access_unit(chunk, pts_us) {
                        Ok(Some(frame)) => {
                            producer_slot.publish(frame);
                            frame_idx += 1;
                            thread::sleep(Duration::from_millis(16));
                        }
                        Ok(None) => {}
                        Err(err) => warn!(error = %err, "decode chunk error"),
                    }
                }
                let _ = decoder.flush();
            }
        } else {
            info!("no H.264 file passed; generating synthetic 1080p60 NV12 frames");
            let mut frame_idx: u64 = 0;
            loop {
                let start = Instant::now();
                let mut frame = DecodedNv12Frame::synthetic_test_pattern(
                    1920,
                    1080,
                    frame_idx,
                    frame_idx * 16_667,
                    DecoderBackend::SwCpu,
                );
                frame.decode_time_us = start.elapsed().as_micros().max(1) as u64;
                producer_slot.publish(frame);
                frame_idx += 1;
                thread::sleep(Duration::from_millis(16));
            }
        }
    });

    run_native_mirror_window("Synkro Native NV12 Mirror Spike (C-06)", slot)
        .expect("mirror spike window exited with error");
}
