//! Native mirror viewport (`winit` + `wgpu` NV12 -> RGB BT.709 WGSL renderer & HiDPI input, Task C-06).
//!
//! Architecture (`docs/ARCHITECTURE.md` Section 4.2):
//! - Zero WebKitGTK/WebView involvement in the video hot path.
//! - Always-compiled [`ViewportTransform`], [`LetterboxRect`], and embedded [`NV12_BT709_WGSL`]
//!   enable deterministic headless CI testing on Linux and Windows without GPU drivers.
//! - Real `wgpu` + `winit` renderer/window live under `#[cfg(feature = "native-video")]`.

pub mod keymap;
#[cfg(feature = "native-video")]
pub mod renderer;
#[cfg(feature = "native-video")]
pub mod window;

use crate::decoder::{VideoColorRange, VideoColorSpace};

/// Embedded color-aware NV12 -> RGB WGSL shader source (BT.709/BT.601, limited/full, sRGB guard,
/// and 4-tap supersampled downscale filtering).
pub const NV12_BT709_WGSL: &str = include_str!("shader.wgsl");

/// Computed aspect-ratio-preserving letterbox/pillarbox destination rectangle in window pixels
/// and normalized NDC scale/offset uniforms for `shader.wgsl`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LetterboxRect {
    pub x: f32,
    pub y: f32,
    pub width: f32,
    pub height: f32,
    pub scale_x: f32,
    pub scale_y: f32,
    pub offset_x: f32,
    pub offset_y: f32,
}

impl LetterboxRect {
    /// Serializes `[scale_x, scale_y, offset_x, offset_y]` into a 16-byte GPU uniform buffer
    /// (zero external `bytemuck` dependency required).
    #[must_use]
    pub fn to_uniform_bytes(&self) -> [u8; 16] {
        let mut out = [0u8; 16];
        out[0..4].copy_from_slice(&self.scale_x.to_ne_bytes());
        out[4..8].copy_from_slice(&self.scale_y.to_ne_bytes());
        out[8..12].copy_from_slice(&self.offset_x.to_ne_bytes());
        out[12..16].copy_from_slice(&self.offset_y.to_ne_bytes());
        out
    }
}

/// Full 48-byte (`3 × vec4<f32>`) GPU uniform payload matching `ViewportUniforms` in `shader.wgsl`.
///
/// Layout (WGSL uniform address space):
/// - `0..16`: `[scale_x, scale_y, offset_x, offset_y]`
/// - `16..32`: `[src_width, src_height, dst_width, dst_height]`
/// - `32..48`: `[color_space (0=BT.709, 1=BT.601), color_range (0=Limited, 1=Full), surface_is_srgb (0|1), 0.0]`
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ViewportRenderUniforms {
    pub letterbox: LetterboxRect,
    pub src_width: u32,
    pub src_height: u32,
    pub color_space: VideoColorSpace,
    pub color_range: VideoColorRange,
    pub surface_is_srgb: bool,
}

impl ViewportRenderUniforms {
    pub const BYTE_SIZE: usize = 48;

    #[must_use]
    pub fn to_uniform_bytes(&self) -> [u8; Self::BYTE_SIZE] {
        let color_space = match self.color_space {
            VideoColorSpace::Bt709 => 0.0f32,
            VideoColorSpace::Bt601 => 1.0f32,
        };
        let color_range = match self.color_range {
            VideoColorRange::Limited => 0.0f32,
            VideoColorRange::Full => 1.0f32,
        };
        let surface_is_srgb = if self.surface_is_srgb { 1.0f32 } else { 0.0f32 };
        let values: [f32; 12] = [
            self.letterbox.scale_x,
            self.letterbox.scale_y,
            self.letterbox.offset_x,
            self.letterbox.offset_y,
            self.src_width.max(1) as f32,
            self.src_height.max(1) as f32,
            self.letterbox.width.max(1.0),
            self.letterbox.height.max(1.0),
            color_space,
            color_range,
            surface_is_srgb,
            0.0,
        ];
        let mut out = [0u8; Self::BYTE_SIZE];
        for (idx, val) in values.iter().enumerate() {
            let start = idx * 4;
            out[start..start + 4].copy_from_slice(&val.to_ne_bytes());
        }
        out
    }
}

/// Display letterbox geometry used for HiDPI pointer-to-Android coordinate mapping.
///
/// Per `SBSP/1` `VIDEO_CONFIG`, `video_width` and `video_height` represent the post-rotation
/// encoded video dimensions matching `INPUT_TOUCH` / `INPUT_SCROLL` coordinate space.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ViewportTransform {
    pub video_width: u32,
    pub video_height: u32,
    pub rotation_deg: u16,
}

impl ViewportTransform {
    #[must_use]
    pub const fn new(video_width: u32, video_height: u32, rotation_deg: u16) -> Self {
        Self {
            video_width,
            video_height,
            rotation_deg,
        }
    }

    /// Computes the centered aspect-ratio-preserving letterbox/pillarbox rect inside a window.
    #[must_use]
    pub fn compute_letterbox(&self, window_width: u32, window_height: u32) -> LetterboxRect {
        if self.video_width == 0
            || self.video_height == 0
            || window_width == 0
            || window_height == 0
        {
            return LetterboxRect {
                x: 0.0,
                y: 0.0,
                width: 0.0,
                height: 0.0,
                scale_x: 1.0,
                scale_y: 1.0,
                offset_x: 0.0,
                offset_y: 0.0,
            };
        }

        let vw = self.video_width as f32;
        let vh = self.video_height as f32;
        let ww = window_width as f32;
        let wh = window_height as f32;

        let video_aspect = vw / vh;
        let window_aspect = ww / wh;

        let (rect_w, rect_h) = if window_aspect > video_aspect {
            // Pillarbox: constrain by height
            (wh * video_aspect, wh)
        } else {
            // Letterbox: constrain by width
            (ww, ww / video_aspect)
        };

        let x = (ww - rect_w) * 0.5;
        let y = (wh - rect_h) * 0.5;

        LetterboxRect {
            x,
            y,
            width: rect_w,
            height: rect_h,
            scale_x: rect_w / ww,
            scale_y: rect_h / wh,
            offset_x: 0.0,
            offset_y: 0.0,
        }
    }

    /// Maps physical window coordinates `(win_x, win_y)` into Android video coordinates
    /// `(0..video_width-1, 0..video_height-1)`. Returns `None` if the point lies in a black bar.
    #[must_use]
    pub fn map_physical_point_to_video(
        &self,
        win_x: f64,
        win_y: f64,
        window_width: u32,
        window_height: u32,
    ) -> Option<(u32, u32)> {
        if self.video_width == 0 || self.video_height == 0 {
            return None;
        }
        let rect = self.compute_letterbox(window_width, window_height);
        if rect.width <= 0.0 || rect.height <= 0.0 {
            return None;
        }

        let rx = win_x as f32 - rect.x;
        let ry = win_y as f32 - rect.y;
        if rx < 0.0 || ry < 0.0 || rx > rect.width || ry > rect.height {
            return None;
        }

        let norm_x = (rx / rect.width).clamp(0.0, 1.0);
        let norm_y = (ry / rect.height).clamp(0.0, 1.0);

        let mapped_x = ((norm_x * self.video_width as f32).floor() as u32)
            .min(self.video_width.saturating_sub(1));
        let mapped_y = ((norm_y * self.video_height as f32).floor() as u32)
            .min(self.video_height.saturating_sub(1));

        Some((mapped_x, mapped_y))
    }

    /// Maps HiDPI logical cursor coordinates into Android video coordinates using `scale_factor`.
    #[must_use]
    pub fn map_logical_point_to_video(
        &self,
        logical_x: f64,
        logical_y: f64,
        scale_factor: f64,
        physical_window_width: u32,
        physical_window_height: u32,
    ) -> Option<(u32, u32)> {
        self.map_physical_point_to_video(
            logical_x * scale_factor,
            logical_y * scale_factor,
            physical_window_width,
            physical_window_height,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn computes_pillarbox_letterbox_and_exact_fit_rects() {
        // Portrait phone (1080x2400) inside landscape 1920x1080 window -> pillarbox
        let portrait = ViewportTransform::new(1080, 2400, 0);
        let rect = portrait.compute_letterbox(1920, 1080);
        assert!((rect.height - 1080.0).abs() < 0.01);
        assert!((rect.width - 486.0).abs() < 0.01);
        assert!((rect.x - 717.0).abs() < 0.01);
        assert!((rect.y - 0.0).abs() < 0.01);
        assert!((rect.scale_x - (486.0 / 1920.0)).abs() < 0.0001);
        assert!((rect.scale_y - 1.0).abs() < 0.0001);

        // Landscape video (2400x1080) inside 800x900 window -> letterbox
        let landscape = ViewportTransform::new(2400, 1080, 90);
        let lrect = landscape.compute_letterbox(800, 900);
        assert!((lrect.width - 800.0).abs() < 0.01);
        assert!((lrect.height - 360.0).abs() < 0.01);
        assert!((lrect.y - 270.0).abs() < 0.01);

        // Exact aspect fit
        let exact = ViewportTransform::new(1920, 1080, 90);
        let erect = exact.compute_letterbox(1920, 1080);
        assert_eq!(erect.scale_x, 1.0);
        assert_eq!(erect.scale_y, 1.0);
        assert_eq!(erect.to_uniform_bytes().len(), 16);
    }

    #[test]
    fn maps_hidpi_pointer_coordinates_and_rejects_letterbox_bars() {
        let vt = ViewportTransform::new(1080, 2400, 0);

        // Inside left pillarbox bar (x < 717) -> None
        assert_eq!(vt.map_physical_point_to_video(100.0, 540.0, 1920, 1080), None);
        // Inside right pillarbox bar (x > 717 + 486 = 1203) -> None
        assert_eq!(vt.map_physical_point_to_video(1500.0, 540.0, 1920, 1080), None);

        // Center of 1920x1080 window -> center of 1080x2400 video (540, 1200)
        assert_eq!(
            vt.map_physical_point_to_video(960.0, 540.0, 1920, 1080),
            Some((540, 1200))
        );

        // Top-left & bottom-right corners of video rect
        assert_eq!(
            vt.map_physical_point_to_video(717.0, 0.0, 1920, 1080),
            Some((0, 0))
        );
        assert_eq!(
            vt.map_physical_point_to_video(1203.0, 1080.0, 1920, 1080),
            Some((1079, 2399))
        );

        // HiDPI 2.0x scale factor: logical (480, 270) -> physical (960, 540) -> video (540, 1200)
        assert_eq!(
            vt.map_logical_point_to_video(480.0, 270.0, 2.0, 1920, 1080),
            Some((540, 1200))
        );
    }

    #[test]
    fn embedded_wgsl_shader_declares_nv12_bindings_and_bt709_entries() {
        assert!(NV12_BT709_WGSL.contains("fn vs_main"));
        assert!(NV12_BT709_WGSL.contains("fn fs_main"));
        assert!(NV12_BT709_WGSL.contains("y_tex"));
        assert!(NV12_BT709_WGSL.contains("uv_tex"));
        assert!(NV12_BT709_WGSL.contains("1.5748"));
        assert!(NV12_BT709_WGSL.contains("1.8556"));
        assert!(NV12_BT709_WGSL.contains("1.402"));
        assert!(NV12_BT709_WGSL.contains("srgb_to_linear_channel"));
    }

    #[test]
    fn packs_48_byte_viewport_render_uniforms_for_color_space_range_and_srgb() {
        let vt = ViewportTransform::new(848, 1920, 0);
        let rect = vt.compute_letterbox(380, 860);
        let uniforms = ViewportRenderUniforms {
            letterbox: rect,
            src_width: 848,
            src_height: 1920,
            color_space: VideoColorSpace::Bt601,
            color_range: VideoColorRange::Full,
            surface_is_srgb: true,
        };
        let bytes = uniforms.to_uniform_bytes();
        assert_eq!(bytes.len(), 48);

        let read_f32 = |offset: usize| -> f32 {
            f32::from_ne_bytes(bytes[offset..offset + 4].try_into().unwrap())
        };
        assert!((read_f32(0) - rect.scale_x).abs() < 1e-6);
        assert!((read_f32(4) - rect.scale_y).abs() < 1e-6);
        assert_eq!(read_f32(16), 848.0);
        assert_eq!(read_f32(20), 1920.0);
        assert!((read_f32(24) - rect.width).abs() < 1e-4);
        assert!((read_f32(28) - rect.height).abs() < 1e-4);
        assert_eq!(read_f32(32), 1.0); // BT.601
        assert_eq!(read_f32(36), 1.0); // Full range
        assert_eq!(read_f32(40), 1.0); // sRGB surface EOTF enabled
        assert_eq!(read_f32(44), 0.0);
    }
}
