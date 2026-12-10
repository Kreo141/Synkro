//! Native video decoder subsystem (`libavcodec` via `ffmpeg-next`).
//!
//! Planned implementation:
//! - Task C-06: Hardware decode probing (`AV_HWDEVICE_TYPE_VAAPI` on Linux, `AV_HWDEVICE_TYPE_D3D11VA`
//!   on Windows) with automatic CPU software fallback and bounded(1) latest-frame NV12 output.
//!
//! LICENSING CONSTRAINT: Desktop builds MUST dynamically link LGPL-2.1 FFmpeg builds only
//! (no `--enable-gpl` / `--enable-nonfree`).

/// Active decode backend reported in the mirror viewport HUD.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DecoderBackend {
    HwVaapi,
    HwD3d11va,
    SwCpu,
}

#[must_use]
pub const fn is_native_video_compiled() -> bool {
    cfg!(feature = "native-video")
}
