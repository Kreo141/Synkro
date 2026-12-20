//! Subprocess `--mirror-session` entry point running `SBSP/1` + `FfmpegVideoDecoder` + `winit`/`wgpu`
//! on its own clean OS process (eliminating GTK/Tauri vs `winit` event-loop conflicts!).
//!
//! - `tracing` logs are routed strictly to `stderr`.
//! - `stdin` receives 1 initial JSON line (`MirrorLaunchConfig`) followed by `MirrorParentCommand` JSON lines.
//! - `stdout` emits strictly JSON-lines `MirrorChildEvent` messages to the parent Tauri process.

use std::io::{self, BufRead, Write};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Instant;

use tokio::sync::mpsc;
use tracing::{error, info, warn};

use crate::contracts::StreamActiveBackend;
use crate::decoder::ffmpeg_hw::FfmpegVideoDecoder;
use crate::decoder::{DecoderConfig, DecoderPreference, LatestFrameSlot, VideoDecoder};
use crate::mirror::ipc::{
    MirrorChildEvent, MirrorLaunchConfig, MirrorParentCommand, MirrorTelemetry,
};
use crate::mirror::pipeline::StreamDecodeController;
use crate::stream::client::{SbspClient, SbspClientConfig, SbspStreamEvent};
use crate::stream::protocol::{
    GlobalAction, InputAckStatus, SbspBackendMode, SetClipboardFrame, INPUT_CAP_DISPLAY_POWER,
    INPUT_CAP_KEYCODES, INPUT_CAP_TEXT_UTF8,
};
use crate::viewport::window::{
    create_mirror_event_loop, run_interactive_mirror_window_with_loop, MirrorUserEvent,
    MirrorWindowInput, SharedMirrorState,
};

fn emit_child_event(stdout_lock: &Mutex<io::Stdout>, event: &MirrorChildEvent) {
    if let Ok(line) = serde_json::to_string(event) {
        let mut out = stdout_lock.lock().unwrap_or_else(|e| e.into_inner());
        let _ = writeln!(out, "{line}");
        let _ = out.flush();
    }
}

fn backend_label(mode: SbspBackendMode, fallback: &StreamActiveBackend) -> String {
    match mode {
        SbspBackendMode::ShizukuScrcpy => "Shizuku (scrcpy)".to_owned(),
        SbspBackendMode::MediaProjectionFallback => "Fallback (MediaProjection)".to_owned(),
        SbspBackendMode::Unknown(_) => match fallback {
            StreamActiveBackend::ShizukuScrcpy => "Shizuku (scrcpy)".to_owned(),
            StreamActiveBackend::MediaProjection => "Fallback (MediaProjection)".to_owned(),
            StreamActiveBackend::Unknown => "Unknown".to_owned(),
        },
    }
}

/// Entry point invoked by `main.rs` when `--mirror-session` is passed.
pub fn run_mirror_child_process() -> i32 {
    // Route tracing logs strictly to stderr so stdout carries ONLY clean JSON lines.
    let _ = tracing_subscriber::fmt()
        .with_writer(io::stderr)
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "synkro_desktop_lib=info".into()),
        )
        .try_init();

    let stdout_lock = Arc::new(Mutex::new(io::stdout()));

    // Read single JSON-line MirrorLaunchConfig from stdin (never passed via CLI args!)
    let mut stdin_reader = io::BufReader::new(io::stdin());
    let mut first_line = String::new();
    if let Err(err) = stdin_reader.read_line(&mut first_line) {
        error!(error = %err, "failed to read MirrorLaunchConfig from stdin");
        return 1;
    }
    let launch: MirrorLaunchConfig = match serde_json::from_str(first_line.trim()) {
        Ok(cfg) => cfg,
        Err(err) => {
            error!(error = %err, "invalid MirrorLaunchConfig JSON on stdin");
            return 1;
        }
    };

    info!(
        session_id = %launch.session_id,
        host = %launch.host,
        port = launch.stream_port,
        "starting native mirror child session"
    );

    let decoder = match FfmpegVideoDecoder::new(DecoderConfig {
        codec: launch.codec.clone(),
        preference: DecoderPreference::Auto,
        thread_count: 2,
    }) {
        Ok(d) => d,
        Err(err) => {
            emit_child_event(
                &stdout_lock,
                &MirrorChildEvent::StreamError {
                    code: "DECODER_INIT_FAILED".to_owned(),
                    reason: err.to_string(),
                },
            );
            return 1;
        }
    };
    let decoder_label = decoder.backend().hud_label().to_owned();

    let frame_slot = Arc::new(LatestFrameSlot::new());
    let shutdown_flag = Arc::new(AtomicBool::new(false));
    let (input_tx, mut input_rx) = mpsc::unbounded_channel::<MirrorWindowInput>();
    let (parent_cmd_tx, mut parent_cmd_rx) = mpsc::unbounded_channel::<MirrorParentCommand>();

    let event_loop = match create_mirror_event_loop() {
        Ok(el) => el,
        Err(err) => {
            emit_child_event(
                &stdout_lock,
                &MirrorChildEvent::StreamError {
                    code: "VIEWPORT_ERROR".to_owned(),
                    reason: err,
                },
            );
            return 1;
        }
    };
    let event_proxy = event_loop.create_proxy();

    let init_w = launch.initial_width.max(360);
    let init_h = launch.initial_height.max(360);
    let shared_state = Arc::new(Mutex::new(SharedMirrorState {
        device_name: launch.device_name.clone(),
        telemetry: MirrorTelemetry {
            fps: 0.0,
            rtt_ms: None,
            decoder_backend: decoder_label.clone(),
            backend_mode: match launch.backend {
                StreamActiveBackend::ShizukuScrcpy => "Shizuku (scrcpy)".to_owned(),
                StreamActiveBackend::MediaProjection => "Fallback (MediaProjection)".to_owned(),
                StreamActiveBackend::Unknown => "Unknown".to_owned(),
            },
            width: init_w,
            height: init_h,
            rotation_deg: 0,
            dropped_frames: 0,
            bitrate_bps: 0,
            screen_on: !launch.turn_screen_off,
            flag_secure: false,
            turn_screen_off: launch.turn_screen_off,
        },
        resize_generation: 0,
        text_only: false,
    }));

    // Dedicated blocking stdin thread reading MirrorParentCommand lines from parent Tauri
    let cmd_shutdown_flag = Arc::clone(&shutdown_flag);
    let cmd_proxy = event_proxy.clone();
    thread::spawn(move || {
        let mut line = String::new();
        loop {
            line.clear();
            match stdin_reader.read_line(&mut line) {
                Ok(0) => {
                    // Parent closed stdin -> shut down mirror cleanly
                    cmd_shutdown_flag.store(true, Ordering::Relaxed);
                    let _ = parent_cmd_tx.send(MirrorParentCommand::Shutdown);
                    let _ = cmd_proxy.send_event(MirrorUserEvent::Shutdown);
                    break;
                }
                Ok(_) => {
                    let trimmed = line.trim();
                    if trimmed.is_empty() {
                        continue;
                    }
                    match serde_json::from_str::<MirrorParentCommand>(trimmed) {
                        Ok(cmd) => {
                            let is_shutdown = matches!(cmd, MirrorParentCommand::Shutdown);
                            let _ = parent_cmd_tx.send(cmd);
                            if is_shutdown {
                                cmd_shutdown_flag.store(true, Ordering::Relaxed);
                                let _ = cmd_proxy.send_event(MirrorUserEvent::Shutdown);
                                break;
                            }
                        }
                        Err(err) => warn!(error = %err, "ignoring invalid MirrorParentCommand JSON"),
                    }
                }
                Err(_) => {
                    cmd_shutdown_flag.store(true, Ordering::Relaxed);
                    let _ = cmd_proxy.send_event(MirrorUserEvent::Shutdown);
                    break;
                }
            }
        }
    });

    // Background Tokio runtime thread: SBSP/1 TLS :8444 + uplink forwarding
    // (Video decoding runs on its own dedicated OS thread so libavcodec never blocks Tokio!)
    let bg_slot = Arc::clone(&frame_slot);
    let bg_state = Arc::clone(&shared_state);
    let bg_stdout = Arc::clone(&stdout_lock);
    let bg_shutdown = Arc::clone(&shutdown_flag);
    let bg_launch = launch.clone();
    let bg_proxy = event_proxy.clone();

    let bg_thread = thread::spawn(move || {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .expect("failed to build mirror background tokio runtime");

        rt.block_on(async move {
            let mut sbsp_cfg = SbspClientConfig::new(
                bg_launch.host.clone(),
                bg_launch.expected_spki.clone(),
                bg_launch.stream_token.clone(),
            );
            sbsp_cfg.port = bg_launch.stream_port;

            let session = match SbspClient::connect(sbsp_cfg).await {
                Ok(s) => s,
                Err(err) => {
                    emit_child_event(
                        &bg_stdout,
                        &MirrorChildEvent::StreamError {
                            code: "SBSP_CONNECT_FAILED".to_owned(),
                            reason: err.to_string(),
                        },
                    );
                    bg_shutdown.store(true, Ordering::Relaxed);
                    let _ = bg_proxy.send_event(MirrorUserEvent::Shutdown);
                    return;
                }
            };

            let sh = session.server_hello;
            let resolved_backend = backend_label(sh.backend_mode, &bg_launch.backend);
            // Prefer authoritative non-zero dimensions from SBSP ServerHello rather than
            // mixing portrait/landscape dimensions via `.max(init_w)` / `.max(init_h)`.
            let resolved_w = if sh.initial_width > 0 {
                u32::from(sh.initial_width)
            } else {
                init_w
            };
            let resolved_h = if sh.initial_height > 0 {
                u32::from(sh.initial_height)
            } else {
                init_h
            };
            let resolved_rot = u16::from(sh.initial_rotation % 4) * 90;

            {
                let mut st = bg_state.lock().unwrap_or_else(|e| e.into_inner());
                st.text_only = sh.input_capabilities & INPUT_CAP_TEXT_UTF8 != 0
                    && sh.input_capabilities & INPUT_CAP_KEYCODES == 0;
                st.telemetry.width = resolved_w;
                st.telemetry.height = resolved_h;
                st.telemetry.rotation_deg = resolved_rot;
                st.telemetry.backend_mode = resolved_backend.clone();
                st.resize_generation = st.resize_generation.saturating_add(1);
            }
            let _ = bg_proxy.send_event(MirrorUserEvent::StateUpdated);

            emit_child_event(
                &bg_stdout,
                &MirrorChildEvent::Connected {
                    width: resolved_w,
                    height: resolved_h,
                    rotation_deg: resolved_rot,
                    decoder_backend: decoder_label,
                    backend_mode: resolved_backend,
                    input_capabilities: sh.input_capabilities,
                },
            );

            // Spawn a real dedicated OS decode thread so synchronous libavcodec decode and
            // VA-API/D3D11VA VRAM readback NEVER block the 2-worker Tokio network runtime.
            let mut video_rx = session.video_rx;
            let decode_sender = session.sender.clone();
            let decode_state = Arc::clone(&bg_state);
            let decode_slot = Arc::clone(&bg_slot);
            let decode_proxy = bg_proxy.clone();

            let decode_thread = thread::Builder::new()
                .name("synkro-video-decode".to_owned())
                .spawn(move || {
                    let mut decode_ctrl =
                        StreamDecodeController::new(decoder, resolved_w, resolved_h);
                    while let Some(packet) = video_rx.recv_blocking() {
                        let outcome = decode_ctrl.handle_packet(packet, Instant::now());
                        if let Some((w, h, rot)) = outcome.config_changed {
                            {
                                let mut st = decode_state
                                    .lock()
                                    .unwrap_or_else(|e| e.into_inner());
                                st.telemetry.width = w;
                                st.telemetry.height = h;
                                st.telemetry.rotation_deg = rot;
                                st.resize_generation = st.resize_generation.saturating_add(1);
                            }
                            let _ = decode_proxy.send_event(MirrorUserEvent::StateUpdated);
                        }
                        if outcome.request_keyframe {
                            let _ = decode_sender.try_request_keyframe();
                        }
                        if let Some(frame) = outcome.frame {
                            decode_slot.publish(frame);
                            let _ = decode_proxy.send_event(MirrorUserEvent::FrameReady);
                        }
                    }
                })
                .expect("failed to spawn dedicated video decode OS thread");

            let mut clipboard_seq: u64 = 1;
            let mut events_rx = session.events_rx;
            let sender = session.sender.clone();

            loop {
                if bg_shutdown.load(Ordering::Relaxed) {
                    break;
                }
                tokio::select! {
                    maybe_ev = events_rx.recv() => {
                        match maybe_ev {
                            Some(SbspStreamEvent::DisplayState(ds)) => {
                                let mut st = bg_state.lock().unwrap_or_else(|e| e.into_inner());
                                let dims_changed = u32::from(ds.width) != st.telemetry.width
                                    || u32::from(ds.height) != st.telemetry.height;
                                st.telemetry.width = u32::from(ds.width);
                                st.telemetry.height = u32::from(ds.height);
                                st.telemetry.rotation_deg = u16::from(ds.rotation % 4) * 90;
                                st.telemetry.screen_on = ds.screen_on;
                                st.telemetry.flag_secure = ds.is_flag_secure_active();
                                if dims_changed {
                                    st.resize_generation = st.resize_generation.saturating_add(1);
                                }
                                drop(st);
                                let _ = bg_proxy.send_event(MirrorUserEvent::StateUpdated);
                            }
                            Some(SbspStreamEvent::Clipboard(cb)) => {
                                emit_child_event(
                                    &bg_stdout,
                                    &MirrorChildEvent::ClipboardReceived {
                                        sequence: cb.sequence,
                                        text: cb.utf8_text,
                                    },
                                );
                            }
                            Some(SbspStreamEvent::KeepaliveTelemetry(t)) => {
                                let mut st = bg_state.lock().unwrap_or_else(|e| e.into_inner());
                                st.telemetry.rtt_ms = t.rtt_us.map(|us| us / 1000);
                                st.telemetry.bitrate_bps = t.current_bitrate_bps;
                                st.telemetry.dropped_frames = u64::from(t.server_dropped_frames_total)
                                    .saturating_add(t.local_dropped_stale_frames);
                            }
                            Some(SbspStreamEvent::StreamError(err)) => {
                                emit_child_event(
                                    &bg_stdout,
                                    &MirrorChildEvent::StreamError {
                                        code: format!("{:?}", err.error_code),
                                        reason: err.reason,
                                    },
                                );
                                bg_shutdown.store(true, Ordering::Relaxed);
                                let _ = bg_proxy.send_event(MirrorUserEvent::Shutdown);
                                break;
                            }
                            Some(SbspStreamEvent::Stalled { silent_for_ms }) => {
                                emit_child_event(
                                    &bg_stdout,
                                    &MirrorChildEvent::Stalled { silent_for_ms },
                                );
                                bg_shutdown.store(true, Ordering::Relaxed);
                                let _ = bg_proxy.send_event(MirrorUserEvent::Shutdown);
                                break;
                            }
                            Some(SbspStreamEvent::Disconnected { reason }) => {
                                emit_child_event(
                                    &bg_stdout,
                                    &MirrorChildEvent::ConnectionLost { reason },
                                );
                                bg_shutdown.store(true, Ordering::Relaxed);
                                let _ = bg_proxy.send_event(MirrorUserEvent::Shutdown);
                                break;
                            }
                            Some(SbspStreamEvent::Closed) | None => {
                                if !bg_shutdown.load(Ordering::Relaxed) {
                                    emit_child_event(&bg_stdout, &MirrorChildEvent::ConnectionLost {
                                        reason: "Stream socket closed.".into(),
                                    });
                                }
                                bg_shutdown.store(true, Ordering::Relaxed);
                                let _ = bg_proxy.send_event(MirrorUserEvent::Shutdown);
                                break;
                            }
                            Some(SbspStreamEvent::InputAck(ack)) => {
                                let reason = match ack.status {
                                    InputAckStatus::Ok => continue,
                                    InputAckStatus::UnsupportedInFallback => "This action is unavailable in fallback mode.",
                                    InputAckStatus::InputDisabled => "Remote input is disabled. Check Synkro permissions on the phone.",
                                    InputAckStatus::InjectFailed => "Android rejected this action. Check the focused view and permissions.",
                                    InputAckStatus::Unknown(_) => "Unknown input response from Android.",
                                };
                                emit_child_event(&bg_stdout, &MirrorChildEvent::ControlError { reason: reason.into() });
                            }
                            Some(SbspStreamEvent::VideoConfig(_)) => {}
                        }
                    }

                    maybe_input = input_rx.recv() => {
                        let Some(win_input) = maybe_input else {
                            // Window closed and dropped `input_tx` -> tear down session immediately
                            bg_shutdown.store(true, Ordering::Relaxed);
                            break;
                        };
                        match win_input {
                            MirrorWindowInput::Uplink(frame) => {
                                let res = match frame {
                                    crate::stream::protocol::SbspUplinkFrame::InputTouch(t) => sender.send_touch(t).await,
                                    crate::stream::protocol::SbspUplinkFrame::InputKey(k) => sender.send_key(k).await,
                                    crate::stream::protocol::SbspUplinkFrame::InputText(txt) => sender.send_text(txt).await,
                                    crate::stream::protocol::SbspUplinkFrame::InputScroll(sc) => sender.send_scroll(sc).await,
                                    crate::stream::protocol::SbspUplinkFrame::InputGlobalAction(a) => sender.send_global_action(a).await,
                                    crate::stream::protocol::SbspUplinkFrame::SetClipboard(c) => sender.send_clipboard(c).await,
                                    crate::stream::protocol::SbspUplinkFrame::RequestKeyframe => sender.request_keyframe().await,
                                    crate::stream::protocol::SbspUplinkFrame::KeepalivePing { .. } => Ok(()),
                                };
                                if let Err(err) = res {
                                    warn!(error = %err, "failed to enqueue mirror window uplink input");
                                }
                            }
                            MirrorWindowInput::ToggleScreenOff => {
                                if sh.input_capabilities & INPUT_CAP_DISPLAY_POWER != 0 && sh.backend_mode == SbspBackendMode::ShizukuScrcpy {
                                    emit_child_event(&bg_stdout, &MirrorChildEvent::ScreenOffToggleRequested);
                                } else {
                                    emit_child_event(&bg_stdout, &MirrorChildEvent::ControlError {
                                        reason: "Screen-off requires Shizuku display power control.".into(),
                                    });
                                }
                            }
                        }
                    }

                    Some(parent_cmd) = parent_cmd_rx.recv() => {
                        match parent_cmd {
                            MirrorParentCommand::GlobalAction { action_id } => {
                                if let Ok(action) = GlobalAction::from_u8(action_id) {
                                    let _ = sender.send_global_action(action).await;
                                }
                            }
                            MirrorParentCommand::SendClipboard { text, paste_immediately } => {
                                clipboard_seq = clipboard_seq.saturating_add(1);
                                let _ = sender.send_clipboard(SetClipboardFrame {
                                    paste_immediately,
                                    sequence: clipboard_seq,
                                    utf8_text: text,
                                }).await;
                            }
                            MirrorParentCommand::SendText { text } => {
                                let _ = sender.send_text(text).await;
                            }
                            MirrorParentCommand::RequestKeyframe => {
                                let _ = sender.request_keyframe().await;
                            }
                            MirrorParentCommand::SetScreenOffState { screen_off } => {
                                {
                                    let mut st = bg_state.lock().unwrap_or_else(|e| e.into_inner());
                                    st.telemetry.turn_screen_off = screen_off;
                                    st.telemetry.screen_on = !screen_off;
                                }
                                let _ = bg_proxy.send_event(MirrorUserEvent::StateUpdated);
                            }
                            MirrorParentCommand::Shutdown => {
                                bg_shutdown.store(true, Ordering::Relaxed);
                                let _ = bg_proxy.send_event(MirrorUserEvent::Shutdown);
                                break;
                            }
                        }
                    }
                }
            }

            // Drop `events_rx` BEFORE signaling shutdown so any in-flight `events_tx.send().await`
            // in the SBSP reader task unblocks immediately and closes `video_tx`, guaranteeing
            // `decode_thread` exits `recv_blocking()` without deadlock.
            drop(events_rx);
            sender.close();
            let _ = tokio::task::spawn_blocking(move || {
                let _ = decode_thread.join();
            })
            .await;
        });
    });

    // Run winit 0.30 + wgpu 24 interactive window on main thread
    let telemetry_stdout = Arc::clone(&stdout_lock);
    let telemetry_cb = Arc::new(move |telemetry: MirrorTelemetry| {
        emit_child_event(&telemetry_stdout, &MirrorChildEvent::Telemetry(telemetry));
    });

    let win_res = run_interactive_mirror_window_with_loop(
        event_loop,
        frame_slot,
        shared_state,
        input_tx,
        telemetry_cb,
        Arc::clone(&shutdown_flag),
    );
    shutdown_flag.store(true, Ordering::Relaxed);
    let _ = bg_thread.join();

    match win_res {
        Ok(()) => {
            emit_child_event(
                &stdout_lock,
                &MirrorChildEvent::Closed {
                    reason: "window_closed".to_owned(),
                },
            );
            0
        }
        Err(err) => {
            emit_child_event(
                &stdout_lock,
                &MirrorChildEvent::StreamError {
                    code: "VIEWPORT_ERROR".to_owned(),
                    reason: err,
                },
            );
            1
        }
    }
}
