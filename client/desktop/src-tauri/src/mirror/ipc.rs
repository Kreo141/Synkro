//! Subprocess JSON-lines IPC contract between parent Tauri app and `--mirror-session` native child.
//!
//! Security guarantee: `MirrorLaunchConfig` (containing `stream_token` and `expected_spki`) is
//! passed strictly over child `stdin` (never CLI args, preventing `ps aux` leakage), and implements
//! a custom redacted `Debug` formatter.

use std::fmt;

use serde::{Deserialize, Serialize};

use crate::contracts::{StreamActiveBackend, StreamCodec};

/// Single-line JSON launch payload written to `--mirror-session` child `stdin`.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MirrorLaunchConfig {
    pub host: String,
    pub stream_port: u16,
    pub expected_spki: String,
    pub stream_token: String,
    pub session_id: String,
    pub device_id: String,
    pub device_name: String,
    pub codec: StreamCodec,
    pub backend: StreamActiveBackend,
    pub initial_width: u32,
    pub initial_height: u32,
    pub turn_screen_off: bool,
}

impl fmt::Debug for MirrorLaunchConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("MirrorLaunchConfig")
            .field("host", &self.host)
            .field("stream_port", &self.stream_port)
            .field("expected_spki", &self.expected_spki)
            .field("stream_token", &"[REDACTED]")
            .field("session_id", &self.session_id)
            .field("device_id", &self.device_id)
            .field("device_name", &self.device_name)
            .field("codec", &self.codec)
            .field("backend", &self.backend)
            .field("initial_width", &self.initial_width)
            .field("initial_height", &self.initial_height)
            .field("turn_screen_off", &self.turn_screen_off)
            .finish()
    }
}

/// Live HUD telemetry emitted by the native mirror child (~2 Hz) and surfaced in React UI.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct MirrorTelemetry {
    pub fps: f32,
    pub rtt_ms: Option<u64>,
    pub decoder_backend: String,
    pub backend_mode: String,
    pub width: u32,
    pub height: u32,
    pub rotation_deg: u16,
    pub dropped_frames: u64,
    pub bitrate_bps: u32,
    pub screen_on: bool,
    pub flag_secure: bool,
    pub turn_screen_off: bool,
}

/// Child -> Parent JSON-line events emitted over child `stdout`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum MirrorChildEvent {
    AwaitingConsent,
    ControlError { reason: String },
    ConnectionLost { reason: String },
    Connected {
        width: u32,
        height: u32,
        rotation_deg: u16,
        decoder_backend: String,
        backend_mode: String,
        input_capabilities: u8,
    },
    Telemetry(MirrorTelemetry),
    ClipboardReceived {
        sequence: u64,
        text: String,
    },
    /// Emitted when the user presses `Alt+O` inside the native mirror window.
    ScreenOffToggleRequested,
    StreamError {
        code: String,
        reason: String,
    },
    Stalled {
        silent_for_ms: u64,
    },
    Closed {
        reason: String,
    },
}

/// Parent -> Child JSON-line commands sent over child `stdin` after [`MirrorLaunchConfig`].
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum MirrorParentCommand {
    GlobalAction {
        action_id: u8,
    },
    SendClipboard {
        text: String,
        paste_immediately: bool,
    },
    SendText {
        text: String,
    },
    RequestKeyframe,
    SetScreenOffState {
        screen_off: bool,
    },
    Shutdown,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mirror_launch_config_roundtrips_and_redacts_stream_token_in_debug() {
        let cfg = MirrorLaunchConfig {
            host: "100.88.12.34".into(),
            stream_port: 8444,
            expected_spki: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU".into(),
            stream_token: "SUPER_SECRET_43_CHAR_STREAM_TOKEN_012345678".into(),
            session_id: "str_01".into(),
            device_id: "dev_01".into(),
            device_name: "Infinix X6853".into(),
            codec: StreamCodec::H264,
            backend: StreamActiveBackend::ShizukuScrcpy,
            initial_width: 1080,
            initial_height: 2400,
            turn_screen_off: true,
        };

        let dbg = format!("{cfg:?}");
        assert!(!dbg.contains("SUPER_SECRET_43_CHAR_STREAM_TOKEN"));
        assert!(dbg.contains("[REDACTED]"));

        let json = serde_json::to_string(&cfg).unwrap();
        let restored: MirrorLaunchConfig = serde_json::from_str(&json).unwrap();
        assert_eq!(restored, cfg);
    }

    #[test]
    fn mirror_child_events_and_parent_commands_roundtrip_as_json_lines() {
        let events = vec![
            MirrorChildEvent::Connected {
                width: 1080,
                height: 2400,
                rotation_deg: 0,
                decoder_backend: "HW: VA-API".into(),
                backend_mode: "Shizuku (scrcpy)".into(),
                input_capabilities: 0x3F,
            },
            MirrorChildEvent::Telemetry(MirrorTelemetry {
                fps: 59.8,
                rtt_ms: Some(12),
                decoder_backend: "HW: VA-API".into(),
                backend_mode: "Shizuku (scrcpy)".into(),
                width: 1080,
                height: 2400,
                rotation_deg: 0,
                dropped_frames: 2,
                bitrate_bps: 6_000_000,
                screen_on: false,
                flag_secure: false,
                turn_screen_off: true,
            }),
            MirrorChildEvent::ClipboardReceived {
                sequence: 7,
                text: "copied from phone".into(),
            },
            MirrorChildEvent::ScreenOffToggleRequested,
            MirrorChildEvent::StreamError {
                code: "SHIZUKU_DIED".into(),
                reason: "binder lost".into(),
            },
            MirrorChildEvent::Stalled {
                silent_for_ms: 5100,
            },
            MirrorChildEvent::Closed {
                reason: "window_closed".into(),
            },
        ];
        for ev in events {
            let line = serde_json::to_string(&ev).unwrap();
            assert!(!line.contains('\n'));
            let parsed: MirrorChildEvent = serde_json::from_str(&line).unwrap();
            assert_eq!(parsed, ev);
        }

        let cmds = vec![
            MirrorParentCommand::GlobalAction { action_id: 0x01 },
            MirrorParentCommand::SendClipboard {
                text: "hello".into(),
                paste_immediately: true,
            },
            MirrorParentCommand::SendText {
                text: "abc".into(),
            },
            MirrorParentCommand::RequestKeyframe,
            MirrorParentCommand::SetScreenOffState { screen_off: true },
            MirrorParentCommand::Shutdown,
        ];
        for cmd in cmds {
            let line = serde_json::to_string(&cmd).unwrap();
            assert!(!line.contains('\n'));
            let parsed: MirrorParentCommand = serde_json::from_str(&line).unwrap();
            assert_eq!(parsed, cmd);
        }
    }
}
