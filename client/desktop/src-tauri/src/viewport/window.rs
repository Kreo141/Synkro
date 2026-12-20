//! Native `winit` 0.30 + `wgpu` 24 mirror window loop (Tasks C-06, C-08, C-09).
//!
//! Provides:
//! - [`run_native_mirror_window`]: Minimal frame-display loop used by `examples/mirror_spike.rs`.
//! - [`run_interactive_mirror_window`]: Full C-08/C-09 mirror window with live rotation/aspect-ratio
//!   resize, ~2 Hz HUD title updates, HiDPI touch/drag/right-click/middle-click/scroll input, and
//!   keyboard + shortcut mapping.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use tokio::sync::mpsc;
use tracing::{info, warn};
use winit::application::ApplicationHandler;
use winit::dpi::LogicalSize;
use winit::event::{ElementState, MouseButton, MouseScrollDelta, WindowEvent};
use winit::event_loop::{ActiveEventLoop, ControlFlow, EventLoop, EventLoopProxy};
use winit::keyboard::ModifiersState;
use winit::window::{Window, WindowAttributes, WindowId};

use crate::decoder::LatestFrameSlot;
use crate::mirror::ipc::MirrorTelemetry;
use crate::mirror::pipeline::{
    compute_target_window_logical_size, format_mirror_window_title, DEFAULT_MIRROR_MAX_LOGICAL_EDGE,
};
use crate::stream::protocol::{
    GlobalAction, InputScrollFrame, InputTouchFrame, SbspUplinkFrame, TouchAction,
};
use crate::viewport::keymap::{map_winit_key_event, MappedKeyAction};
use crate::viewport::renderer::Nv12WgpuRenderer;
use crate::viewport::ViewportTransform;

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

/// Runs the minimal native `winit` + `wgpu` mirror window on the calling thread until closed.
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

// ---------------------------------------------------------------------------
// Interactive Mirror Window (Tasks C-08 & C-09)
// ---------------------------------------------------------------------------

/// Custom `winit` user events sent by background decode and SBSP threads for immediate wakeup.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MirrorUserEvent {
    /// A freshly decoded NV12 frame was published into [`LatestFrameSlot`].
    FrameReady,
    /// Shared stream geometry, telemetry, or screen-off state changed.
    StateUpdated,
    /// Session teardown requested by background thread or parent process.
    Shutdown,
}

/// Typed `winit` event loop supporting cross-thread [`MirrorUserEvent`] wakeups.
pub type MirrorEventLoop = EventLoop<MirrorUserEvent>;
/// Cloneable `Send + Sync` wakeup proxy targeting [`MirrorEventLoop`].
pub type MirrorEventProxy = EventLoopProxy<MirrorUserEvent>;

/// Creates a `winit` 0.30 event loop supporting [`MirrorUserEvent`] cross-thread wakeups.
pub fn create_mirror_event_loop() -> Result<MirrorEventLoop, String> {
    EventLoop::<MirrorUserEvent>::with_user_event()
        .build()
        .map_err(|e| e.to_string())
}

/// Input actions emitted by the interactive mirror window to the async SBSP uplink task.
#[derive(Debug, Clone)]
pub enum MirrorWindowInput {
    Uplink(SbspUplinkFrame),
    ToggleScreenOff,
}

/// Shared telemetry & stream geometry updated by the decode/SBSP background thread and read by the window.
#[derive(Debug, Clone)]
pub struct SharedMirrorState {
    pub device_name: String,
    pub telemetry: MirrorTelemetry,
    pub resize_generation: u64,
    pub text_only: bool,
}

struct InteractiveMirrorApp {
    frame_slot: Arc<LatestFrameSlot>,
    shared_state: Arc<Mutex<SharedMirrorState>>,
    input_tx: mpsc::UnboundedSender<MirrorWindowInput>,
    telemetry_cb: Arc<dyn Fn(MirrorTelemetry) + Send + Sync>,
    shutdown_flag: Arc<AtomicBool>,

    window: Option<Arc<Window>>,
    renderer: Option<Nv12WgpuRenderer>,
    runtime: tokio::runtime::Runtime,

    physical_width: u32,
    physical_height: u32,
    video_width: u32,
    video_height: u32,
    rotation_deg: u16,
    seen_resize_gen: u64,

    cursor_phys: Option<(f64, f64)>,
    left_down: bool,
    right_down_pos: Option<(f64, f64)>,
    last_mapped_touch: Option<(u32, u32)>,
    modifiers: ModifiersState,

    fps_window_start: Instant,
    fps_window_frames: u32,
    last_hud_emit: Instant,
}

impl InteractiveMirrorApp {
    fn current_transform(&self) -> ViewportTransform {
        ViewportTransform::new(self.video_width, self.video_height, self.rotation_deg)
    }

    fn map_cursor_to_video(&self) -> Option<(u32, u32)> {
        let (cx, cy) = self.cursor_phys?;
        self.current_transform().map_physical_point_to_video(
            cx,
            cy,
            self.physical_width,
            self.physical_height,
        )
    }

    fn send_touch(&mut self, action: TouchAction, x: u32, y: u32, pressure: u16, buttons: u8) {
        if self.video_width == 0 || self.video_height == 0 {
            return;
        }
        let frame = InputTouchFrame {
            action,
            pointer_id: 1,
            x,
            y,
            width: self.video_width.min(u32::from(u16::MAX)) as u16,
            height: self.video_height.min(u32::from(u16::MAX)) as u16,
            pressure,
            buttons,
        };
        let _ = self
            .input_tx
            .send(MirrorWindowInput::Uplink(SbspUplinkFrame::InputTouch(frame)));
    }

    fn sync_geometry_and_hud(&mut self) {
        let (resize_req, maybe_hud) = {
            let mut st = self
                .shared_state
                .lock()
                .unwrap_or_else(|e| e.into_inner());

            // Check for live rotation / VIDEO_CONFIG dimension change
            let resize_req = if st.resize_generation != self.seen_resize_gen {
                self.seen_resize_gen = st.resize_generation;
                self.video_width = st.telemetry.width;
                self.video_height = st.telemetry.height;
                self.rotation_deg = st.telemetry.rotation_deg;
                Some((st.telemetry.width, st.telemetry.height))
            } else {
                None
            };

            // Update FPS & emit ~2 Hz HUD title + parent stdout telemetry
            let now = Instant::now();
            let maybe_hud = if now.saturating_duration_since(self.last_hud_emit)
                >= Duration::from_millis(500)
            {
                let elapsed_secs = now
                    .saturating_duration_since(self.fps_window_start)
                    .as_secs_f32()
                    .max(0.001);
                st.telemetry.fps = (self.fps_window_frames as f32) / elapsed_secs;
                self.fps_window_frames = 0;
                self.fps_window_start = now;
                self.last_hud_emit = now;
                let title = format_mirror_window_title(&st.device_name, &st.telemetry);
                Some((title, st.telemetry.clone()))
            } else {
                None
            };
            (resize_req, maybe_hud)
        };

        if let Some((vw, vh)) = resize_req {
            if let Some(win) = self.window.as_ref() {
                let (tw, th) =
                    compute_target_window_logical_size(vw, vh, DEFAULT_MIRROR_MAX_LOGICAL_EDGE);
                let _ = win.request_inner_size(LogicalSize::new(tw, th));
            }
        }

        if let Some((title, telemetry)) = maybe_hud {
            if let Some(win) = self.window.as_ref() {
                win.set_title(&title);
            }
            (self.telemetry_cb)(telemetry);
        }
    }
}

impl ApplicationHandler<MirrorUserEvent> for InteractiveMirrorApp {
    fn resumed(&mut self, event_loop: &ActiveEventLoop) {
        if self.window.is_some() {
            return;
        }
        let (init_w, init_h, init_title) = {
            let st = self
                .shared_state
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            let (tw, th) = compute_target_window_logical_size(
                st.telemetry.width,
                st.telemetry.height,
                DEFAULT_MIRROR_MAX_LOGICAL_EDGE,
            );
            let title = format_mirror_window_title(&st.device_name, &st.telemetry);
            (tw, th, title)
        };

        let attrs = WindowAttributes::default()
            .with_title(init_title)
            .with_inner_size(LogicalSize::new(init_w, init_h));
        let window = Arc::new(
            event_loop
                .create_window(attrs)
                .expect("failed to create interactive winit mirror window"),
        );

        let size = window.inner_size();
        self.physical_width = size.width.max(1);
        self.physical_height = size.height.max(1);

        let renderer = self
            .runtime
            .block_on(Nv12WgpuRenderer::new(Arc::clone(&window)))
            .expect("failed to initialize wgpu NV12 renderer");

        window.request_redraw();
        self.window = Some(window);
        self.renderer = Some(renderer);
    }

    fn user_event(&mut self, event_loop: &ActiveEventLoop, event: MirrorUserEvent) {
        match event {
            MirrorUserEvent::FrameReady => {
                if let Some(win) = self.window.as_ref() {
                    win.request_redraw();
                }
            }
            MirrorUserEvent::StateUpdated => {
                self.sync_geometry_and_hud();
            }
            MirrorUserEvent::Shutdown => {
                self.shutdown_flag.store(true, Ordering::Relaxed);
                event_loop.exit();
            }
        }
    }

    fn about_to_wait(&mut self, event_loop: &ActiveEventLoop) {
        if self.shutdown_flag.load(Ordering::Relaxed) {
            event_loop.exit();
            return;
        }
        self.sync_geometry_and_hud();
        // Wait up to 500ms for HUD telemetry/shutdown housekeeping; FrameReady user events
        // wake the loop immediately with zero polling jitter or idle CPU burn.
        event_loop.set_control_flow(ControlFlow::WaitUntil(
            Instant::now() + Duration::from_millis(500),
        ));
    }

    fn window_event(
        &mut self,
        event_loop: &ActiveEventLoop,
        _window_id: WindowId,
        event: WindowEvent,
    ) {
        match event {
            WindowEvent::CloseRequested => {
                self.shutdown_flag.store(true, Ordering::Relaxed);
                event_loop.exit();
            }
            WindowEvent::Resized(new_size) => {
                self.physical_width = new_size.width.max(1);
                self.physical_height = new_size.height.max(1);
                if let Some(renderer) = self.renderer.as_mut() {
                    renderer.resize(self.physical_width, self.physical_height);
                }
                if let Some(win) = self.window.as_ref() {
                    win.request_redraw();
                }
            }
            WindowEvent::Focused(false) => {
                // Cancel any active touch gesture if the mirror window loses focus
                if self.left_down {
                    self.left_down = false;
                    if let Some((x, y)) = self.last_mapped_touch.take() {
                        self.send_touch(TouchAction::Cancel, x, y, 0, 0);
                    }
                }
                self.right_down_pos = None;
            }
            WindowEvent::CursorMoved { position, .. } => {
                self.cursor_phys = Some((position.x, position.y));
                if self.left_down {
                    if let Some((x, y)) = self.map_cursor_to_video() {
                        self.last_mapped_touch = Some((x, y));
                        self.send_touch(TouchAction::Move, x, y, 65_535, 1);
                    }
                }
            }
            WindowEvent::MouseInput { state, button, .. } => match (button, state) {
                (MouseButton::Left, ElementState::Pressed) => {
                    if let Some((x, y)) = self.map_cursor_to_video() {
                        self.left_down = true;
                        self.last_mapped_touch = Some((x, y));
                        self.send_touch(TouchAction::Down, x, y, 65_535, 1);
                    }
                }
                (MouseButton::Left, ElementState::Released) => {
                    if self.left_down {
                        self.left_down = false;
                        if let Some((x, y)) =
                            self.map_cursor_to_video().or(self.last_mapped_touch)
                        {
                            self.send_touch(TouchAction::Up, x, y, 0, 0);
                        }
                        self.last_mapped_touch = None;
                    }
                }
                (MouseButton::Right, ElementState::Pressed) => {
                    self.right_down_pos = self.cursor_phys;
                }
                (MouseButton::Right, ElementState::Released) => {
                    if let (Some((sx, sy)), Some((ex, ey))) =
                        (self.right_down_pos.take(), self.cursor_phys)
                    {
                        let dist_sq = (ex - sx).powi(2) + (ey - sy).powi(2);
                        if dist_sq <= 64.0 {
                            let _ = self.input_tx.send(MirrorWindowInput::Uplink(
                                SbspUplinkFrame::InputGlobalAction(GlobalAction::Back),
                            ));
                        }
                    }
                }
                (MouseButton::Middle, ElementState::Pressed) => {
                    let _ = self.input_tx.send(MirrorWindowInput::Uplink(
                        SbspUplinkFrame::InputGlobalAction(GlobalAction::Home),
                    ));
                }
                _ => {}
            },
            WindowEvent::MouseWheel { delta, .. } => {
                if let Some((x, y)) = self.map_cursor_to_video() {
                    let (hscroll, vscroll) = match delta {
                        MouseScrollDelta::LineDelta(dx, dy) => {
                            (dx.clamp(-1.0, 1.0), dy.clamp(-1.0, 1.0))
                        }
                        MouseScrollDelta::PixelDelta(pos) => (
                            ((pos.x as f32) / 120.0).clamp(-1.0, 1.0),
                            ((pos.y as f32) / 120.0).clamp(-1.0, 1.0),
                        ),
                    };
                    if hscroll.abs() > f32::EPSILON || vscroll.abs() > f32::EPSILON {
                        let frame = InputScrollFrame {
                            x,
                            y,
                            width: self.video_width.min(u32::from(u16::MAX)) as u16,
                            height: self.video_height.min(u32::from(u16::MAX)) as u16,
                            hscroll,
                            vscroll,
                        };
                        let _ = self.input_tx.send(MirrorWindowInput::Uplink(
                            SbspUplinkFrame::InputScroll(frame),
                        ));
                    }
                }
            }
            WindowEvent::ModifiersChanged(mods) => {
                self.modifiers = mods.state();
            }
            WindowEvent::KeyboardInput { event, .. } => {
                let text_only = self.shared_state.lock().unwrap_or_else(|e| e.into_inner()).text_only;
                match map_winit_key_event(&event, self.modifiers, text_only) {
                    MappedKeyAction::GlobalAction(action) => {
                        let _ = self.input_tx.send(MirrorWindowInput::Uplink(
                            SbspUplinkFrame::InputGlobalAction(action),
                        ));
                    }
                    MappedKeyAction::ToggleScreenOff => {
                        let _ = self.input_tx.send(MirrorWindowInput::ToggleScreenOff);
                    }
                    MappedKeyAction::InputKey(key_frame) => {
                        let _ = self.input_tx.send(MirrorWindowInput::Uplink(
                            SbspUplinkFrame::InputKey(key_frame),
                        ));
                    }
                    MappedKeyAction::InputText(text) => {
                        let _ = self.input_tx.send(MirrorWindowInput::Uplink(
                            SbspUplinkFrame::InputText(text),
                        ));
                    }
                    MappedKeyAction::Ignore => {}
                }
            }
            WindowEvent::RedrawRequested => {
                if let Some(frame) = self.frame_slot.take_latest() {
                    if frame.width != self.video_width || frame.height != self.video_height {
                        self.video_width = frame.width;
                        self.video_height = frame.height;
                    }
                    if let Some(renderer) = self.renderer.as_mut() {
                        match renderer.upload_and_render(&frame) {
                            Ok(_) => {
                                self.fps_window_frames = self.fps_window_frames.saturating_add(1);
                            }
                            Err(err) => warn!(error = %err, "wgpu frame render error"),
                        }
                    }
                } else if let Some(renderer) = self.renderer.as_mut() {
                    if let Err(err) = renderer.render_last_frame() {
                        warn!(error = %err, "wgpu static frame re-render error");
                    }
                }
            }
            _ => {}
        }
    }
}

/// Runs the interactive C-08/C-09 native mirror window using a pre-created [`MirrorEventLoop`]
/// so background decode threads can wake it via [`MirrorEventProxy`].
pub fn run_interactive_mirror_window_with_loop(
    event_loop: MirrorEventLoop,
    frame_slot: Arc<LatestFrameSlot>,
    shared_state: Arc<Mutex<SharedMirrorState>>,
    input_tx: mpsc::UnboundedSender<MirrorWindowInput>,
    telemetry_cb: Arc<dyn Fn(MirrorTelemetry) + Send + Sync>,
    shutdown_flag: Arc<AtomicBool>,
) -> Result<(), String> {
    let (init_w, init_h, init_rot) = {
        let st = shared_state.lock().unwrap_or_else(|e| e.into_inner());
        (
            st.telemetry.width,
            st.telemetry.height,
            st.telemetry.rotation_deg,
        )
    };

    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|e| e.to_string())?;
    event_loop.set_control_flow(ControlFlow::WaitUntil(
        Instant::now() + Duration::from_millis(500),
    ));

    let now = Instant::now();
    let mut app = InteractiveMirrorApp {
        frame_slot,
        shared_state,
        input_tx,
        telemetry_cb,
        shutdown_flag,
        window: None,
        renderer: None,
        runtime,
        physical_width: 1,
        physical_height: 1,
        video_width: init_w,
        video_height: init_h,
        rotation_deg: init_rot,
        seen_resize_gen: 0,
        cursor_phys: None,
        left_down: false,
        right_down_pos: None,
        last_mapped_touch: None,
        modifiers: ModifiersState::default(),
        fps_window_start: now,
        fps_window_frames: 0,
        last_hud_emit: now,
    };

    event_loop.run_app(&mut app).map_err(|e| e.to_string())
}

/// Runs the interactive C-08/C-09 native mirror window on the calling thread until closed.
pub fn run_interactive_mirror_window(
    frame_slot: Arc<LatestFrameSlot>,
    shared_state: Arc<Mutex<SharedMirrorState>>,
    input_tx: mpsc::UnboundedSender<MirrorWindowInput>,
    telemetry_cb: Arc<dyn Fn(MirrorTelemetry) + Send + Sync>,
    shutdown_flag: Arc<AtomicBool>,
) -> Result<(), String> {
    let event_loop = create_mirror_event_loop()?;
    run_interactive_mirror_window_with_loop(
        event_loop,
        frame_slot,
        shared_state,
        input_tx,
        telemetry_cb,
        shutdown_flag,
    )
}
