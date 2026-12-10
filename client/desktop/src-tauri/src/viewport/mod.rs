//! Native mirror viewport (`winit` + `wgpu` NV12 -> RGB BT.709 WGSL renderer & HiDPI input).
//!
//! Planned implementation:
//! - Task C-06: Native `winit` + `wgpu` NV12->RGB rendering prototype (Linux X11/Wayland + Windows)
//! - Task C-08: Live rotation/aspect-ratio resize & HUD overlay
//! - Task C-09: HiDPI cursor/touch/scroll/key coordinate transform into SBSP/1 input frames
//!
//! Zero WebKitGTK/WebView involvement in the video hot path.

/// Display letterbox geometry used for HiDPI pointer-to-Android coordinate mapping.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ViewportTransform {
    pub video_width: u32,
    pub video_height: u32,
    pub rotation_deg: u16,
}
