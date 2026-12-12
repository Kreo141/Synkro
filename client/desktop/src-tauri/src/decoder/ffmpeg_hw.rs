//! Production `ffmpeg-next` hardware-accelerated decoder (`VA-API` on Linux / `D3D11VA` on Windows)
//! with automatic CPU software fallback (Task C-06).
//!
//! ## LGPL-2.1 FFmpeg Licensing Policy (`docs/TECH_STACK.md`)
//! Desktop builds MUST dynamically link **LGPL-2.1 FFmpeg builds only**
//! (built without `--enable-gpl` / `--enable-nonfree`). Standard H.264/H.265/AV1 decoders
//! in `libavcodec` are LGPL-2.1.

use std::ptr;
use std::time::Instant;

use ffmpeg_next as ffmpeg;
use ffmpeg_next::software::scaling::{Context as ScalerContext, Flags as ScalerFlags};
use ffmpeg_next::util::format::Pixel;
use ffmpeg_next::util::frame::video::Video as VideoFrame;
use tracing::{info, warn};

use crate::contracts::StreamCodec;
use crate::decoder::{
    init_with_fallback, select_hw_probe_order, DecodedNv12Frame, DecoderBackend, DecoderConfig,
    DecoderError, DecoderStats, VideoDecoder,
};

/// Real `libavcodec` decoder supporting VA-API (Linux), D3D11VA (Windows), and CPU fallback.
pub struct FfmpegVideoDecoder {
    config: DecoderConfig,
    decoder: Option<ffmpeg::decoder::Video>,
    scaler: Option<ScalerContext>,
    hw_device_ctx: *mut ffmpeg::ffi::AVBufferRef,
    stats: DecoderStats,
    extradata: Vec<u8>,
}

// SAFETY: `FfmpegVideoDecoder` is owned exclusively by a single dedicated decode thread.
unsafe impl Send for FfmpegVideoDecoder {}

impl Drop for FfmpegVideoDecoder {
    fn drop(&mut self) {
        if !self.hw_device_ctx.is_null() {
            unsafe {
                ffmpeg::ffi::av_buffer_unref(&mut self.hw_device_ctx);
            }
        }
    }
}

impl FfmpegVideoDecoder {
    pub fn new(config: DecoderConfig) -> Result<Self, DecoderError> {
        ffmpeg::init().map_err(|e| DecoderError::DecodeFailed(format!("ffmpeg init failed: {e}")))?;

        let probe_order = select_hw_probe_order(config.preference, std::env::consts::OS);
        let (active_backend, fallback_reason, hw_device_ctx) =
            init_with_fallback(&probe_order, |candidate| match candidate {
                DecoderBackend::HwVaapi => {
                    create_hw_device(ffmpeg::ffi::AVHWDeviceType::AV_HWDEVICE_TYPE_VAAPI)
                }
                DecoderBackend::HwD3d11va => {
                    create_hw_device(ffmpeg::ffi::AVHWDeviceType::AV_HWDEVICE_TYPE_D3D11VA)
                }
                DecoderBackend::SwCpu => Ok(ptr::null_mut()),
            })?;

        if let Some(reason) = &fallback_reason {
            warn!(backend = active_backend.hud_label(), reason = %reason, "hardware decode unavailable; fell back to CPU");
        } else {
            info!(backend = active_backend.hud_label(), "initialized FFmpeg decoder backend");
        }

        let mut instance = Self {
            config,
            decoder: None,
            scaler: None,
            hw_device_ctx,
            stats: DecoderStats::new(active_backend, fallback_reason),
            extradata: Vec::new(),
        };
        instance.open_codec_context()?;
        Ok(instance)
    }

    fn codec_id(&self) -> Result<ffmpeg::codec::Id, DecoderError> {
        match &self.config.codec {
            StreamCodec::H264 => Ok(ffmpeg::codec::Id::H264),
            StreamCodec::H265 => Ok(ffmpeg::codec::Id::HEVC),
            StreamCodec::Av1 => Ok(ffmpeg::codec::Id::AV1),
            other => Err(DecoderError::UnsupportedCodec(other.clone())),
        }
    }

    fn open_codec_context(&mut self) -> Result<(), DecoderError> {
        let codec_id = self.codec_id()?;
        let codec = ffmpeg::codec::decoder::find(codec_id)
            .ok_or_else(|| DecoderError::UnsupportedCodec(self.config.codec.clone()))?;

        let mut ctx = ffmpeg::codec::context::Context::new_with_codec(codec);
        unsafe {
            let raw = ctx.as_mut_ptr();
            (*raw).flags |= ffmpeg::ffi::AV_CODEC_FLAG_LOW_DELAY as i32;
            (*raw).thread_count = self.config.thread_count as i32;
            if !self.hw_device_ctx.is_null() {
                (*raw).hw_device_ctx = ffmpeg::ffi::av_buffer_ref(self.hw_device_ctx);
            }
        }

        let opened = ctx
            .decoder()
            .video()
            .map_err(|e| DecoderError::DecodeFailed(format!("failed to open video decoder: {e}")))?;
        self.decoder = Some(opened);
        self.scaler = None;
        Ok(())
    }

    fn extract_nv12_frame(
        &mut self,
        decoded: &VideoFrame,
        pts_us: u64,
        decode_time_us: u64,
    ) -> Result<DecodedNv12Frame, DecoderError> {
        // If frame resides on a hardware surface (VAAPI / D3D11VA), transfer to system memory first.
        let mut sw_frame = VideoFrame::empty();
        let cpu_frame: &VideoFrame = if is_hw_frame(decoded) {
            let ret = unsafe {
                ffmpeg::ffi::av_hwframe_transfer_data(
                    sw_frame.as_mut_ptr(),
                    decoded.as_ptr(),
                    0,
                )
            };
            if ret < 0 {
                return Err(DecoderError::DecodeFailed(format!(
                    "av_hwframe_transfer_data failed with code {ret}"
                )));
            }
            &sw_frame
        } else {
            decoded
        };

        // Ensure pixel format is NV12 (zero-copy when HW/SW outputs NV12 directly; swscale fallback otherwise).
        let mut converted = VideoFrame::empty();
        let nv12_frame: &VideoFrame = if cpu_frame.format() == Pixel::NV12 {
            cpu_frame
        } else {
            let w = cpu_frame.width();
            let h = cpu_frame.height();
            let needs_new_scaler = match &self.scaler {
                Some(s) => {
                    s.input().width != w
                        || s.input().height != h
                        || s.input().format != cpu_frame.format()
                }
                None => true,
            };
            if needs_new_scaler {
                self.scaler = Some(
                    ScalerContext::get(
                        cpu_frame.format(),
                        w,
                        h,
                        Pixel::NV12,
                        w,
                        h,
                        ScalerFlags::BILINEAR,
                    )
                    .map_err(|e| DecoderError::DecodeFailed(format!("swscale init failed: {e}")))?,
                );
            }
            if let Some(scaler) = self.scaler.as_mut() {
                scaler
                    .run(cpu_frame, &mut converted)
                    .map_err(|e| DecoderError::DecodeFailed(format!("swscale convert failed: {e}")))?;
            }
            &converted
        };

        let width = nv12_frame.width();
        let height = nv12_frame.height();
        let stride_y = nv12_frame.stride(0) as u32;
        let stride_uv = nv12_frame.stride(1) as u32;

        let y_bytes = (stride_y as usize) * (height as usize);
        let uv_bytes = (stride_uv as usize) * ((height / 2) as usize);

        let y_plane = nv12_frame
            .data(0)
            .get(..y_bytes)
            .ok_or_else(|| {
                DecoderError::DecodeFailed(format!(
                    "NV12 Y plane buffer shorter than expected ({} < {y_bytes})",
                    nv12_frame.data(0).len()
                ))
            })?
            .to_vec();
        let uv_plane = nv12_frame
            .data(1)
            .get(..uv_bytes)
            .ok_or_else(|| {
                DecoderError::DecodeFailed(format!(
                    "NV12 UV plane buffer shorter than expected ({} < {uv_bytes})",
                    nv12_frame.data(1).len()
                ))
            })?
            .to_vec();

        let frame = DecodedNv12Frame {
            y_plane,
            uv_plane,
            stride_y,
            stride_uv,
            width,
            height,
            pts_us,
            decode_time_us,
            backend: self.stats.active_backend,
        };
        frame.validate()?;
        Ok(frame)
    }
}

impl VideoDecoder for FfmpegVideoDecoder {
    fn backend(&self) -> DecoderBackend {
        self.stats.active_backend
    }

    fn stats(&self) -> DecoderStats {
        self.stats.clone()
    }

    fn configure(&mut self, _width: u32, _height: u32, extradata: &[u8]) -> Result<(), DecoderError> {
        self.extradata = extradata.to_vec();
        self.open_codec_context()?;
        if !self.extradata.is_empty() {
            let pkt = ffmpeg::Packet::copy(&self.extradata);
            if let Some(dec) = self.decoder.as_mut() {
                let _ = dec.send_packet(&pkt);
            }
        }
        Ok(())
    }

    fn decode_access_unit(
        &mut self,
        access_unit: &[u8],
        pts_us: u64,
    ) -> Result<Option<DecodedNv12Frame>, DecoderError> {
        let start = Instant::now();
        let mut pkt = ffmpeg::Packet::copy(access_unit);
        pkt.set_pts(Some(pts_us as i64));

        let dec = self
            .decoder
            .as_mut()
            .ok_or_else(|| DecoderError::DecodeFailed("decoder not initialized".into()))?;

        dec.send_packet(&pkt)
            .map_err(|e| DecoderError::DecodeFailed(format!("send_packet failed: {e}")))?;

        let mut decoded = VideoFrame::empty();
        match dec.receive_frame(&mut decoded) {
            Ok(()) => {
                let elapsed_us = start.elapsed().as_micros().max(1) as u64;
                let nv12 = self.extract_nv12_frame(&decoded, pts_us, elapsed_us)?;
                self.stats.record_frame(elapsed_us);
                Ok(Some(nv12))
            }
            Err(ffmpeg::Error::Other { errno }) if errno == ffmpeg::util::error::EAGAIN => Ok(None),
            Err(e) => Err(DecoderError::DecodeFailed(format!("receive_frame failed: {e}"))),
        }
    }

    fn flush(&mut self) -> Result<(), DecoderError> {
        if let Some(dec) = self.decoder.as_mut() {
            dec.flush();
        }
        Ok(())
    }
}

fn create_hw_device(
    device_type: ffmpeg::ffi::AVHWDeviceType,
) -> Result<*mut ffmpeg::ffi::AVBufferRef, String> {
    let mut ctx: *mut ffmpeg::ffi::AVBufferRef = ptr::null_mut();
    let ret = unsafe {
        ffmpeg::ffi::av_hwdevice_ctx_create(
            &mut ctx,
            device_type,
            ptr::null(),
            ptr::null_mut(),
            0,
        )
    };
    if ret < 0 || ctx.is_null() {
        Err(format!("av_hwdevice_ctx_create returned {ret}"))
    } else {
        Ok(ctx)
    }
}

fn is_hw_frame(frame: &VideoFrame) -> bool {
    let raw_fmt = unsafe { (*frame.as_ptr()).format };
    raw_fmt == ffmpeg::ffi::AVPixelFormat::AV_PIX_FMT_VAAPI as i32
        || raw_fmt == ffmpeg::ffi::AVPixelFormat::AV_PIX_FMT_D3D11 as i32
}
