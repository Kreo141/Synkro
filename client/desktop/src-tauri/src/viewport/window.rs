//! Native `winit` 0.30 mirror window loop consuming frames from [`LatestFrameSlot`] (Task C-06).

use std::sync::Arc;

use tracing::{info, warn};
use winit::application::ApplicationHandler;
use winit::dpi::LogicalSize;
use winit::event::WindowEvent;
use winit::event_loop::{ActiveEventLoop, ControlFlow, EventLoop};
use winit::window::{Window, WindowAttributes, WindowId};

use crate::decoder::LatestFrameSlot;
use crate::viewport::renderer::Nv12WgpuRenderer;

struct MirrorWindowApp {
    title: String,
    frame_slot: Arc<LatestFrameSlot>,
    window: Option<Arc<Window>>,
    renderer: Option<Nv12WgpuRenderer>,
    runtime: tokio::runtime::Runtime,
    frames_rendered: u64,
}

impl ApplicationHandler for MirrorWindowApp {
    fn resumed(&mut self, event_loop: &ActiveEventLoop) {
        if self.window.is_some() {
            return;
        }
        let attrs = WindowAttributes::default()
            .with_title(self.title.clone())
            .with_inner_size(LogicalSize::new(960.0, 540.0));
        let window = Arc::new(
            event_loop
                .create_window(attrs)
                .expect("failed to create native winit mirror window"),
        );

        let renderer = self
            .runtime
            .block_on(Nv12WgpuRenderer::new(Arc::clone(&window)))
            .expect("failed to initialize wgpu NV12 renderer");

        window.request_redraw();
        self.window = Some(window);
        self.renderer = Some(renderer);
    }

    fn window_event(
        &mut self,
        event_loop: &ActiveEventLoop,
        _window_id: WindowId,
        event: WindowEvent,
    ) {
        match event {
            WindowEvent::CloseRequested => event_loop.exit(),
            WindowEvent::Resized(new_size) => {
                if let Some(renderer) = self.renderer.as_mut() {
                    renderer.resize(new_size.width, new_size.height);
                }
            }
            WindowEvent::RedrawRequested => {
                if let Some(frame) = self.frame_slot.take_latest() {
                    if let Some(renderer) = self.renderer.as_mut() {
                        match renderer.upload_and_render(&frame) {
                            Ok(render_us) => {
                                self.frames_rendered += 1;
                                if self.frames_rendered % 60 == 0 {
                                    let total_ms =
                                        (frame.decode_time_us + render_us) as f64 / 1000.0;
                                    info!(
                                        frame = self.frames_rendered,
                                        backend = frame.backend.hud_label(),
                                        decode_us = frame.decode_time_us,
                                        render_us,
                                        total_ms = format!("{total_ms:.2}"),
                                        dropped = self.frame_slot.dropped_frames(),
                                        "mirror viewport frame stats"
                                    );
                                }
                            }
                            Err(err) => warn!(error = %err, "wgpu frame render error"),
                        }
                    }
                }
                if let Some(win) = self.window.as_ref() {
                    win.request_redraw();
                }
            }
            _ => {}
        }
    }
}

/// Runs the native `winit` + `wgpu` mirror window on the calling thread until closed.
pub fn run_native_mirror_window(
    title: impl Into<String>,
    frame_slot: Arc<LatestFrameSlot>,
) -> Result<(), String> {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|e| e.to_string())?;
    let event_loop = EventLoop::new().map_err(|e| e.to_string())?;
    event_loop.set_control_flow(ControlFlow::Poll);

    let mut app = MirrorWindowApp {
        title: title.into(),
        frame_slot,
        window: None,
        renderer: None,
        runtime,
        frames_rendered: 0,
    };

    event_loop.run_app(&mut app).map_err(|e| e.to_string())
}
