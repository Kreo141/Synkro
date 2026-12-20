//! Parent-Side Native Mirror Session Controller (Tasks C-08 & C-09).
//!
//! Coordinates:
//! - REST session negotiation (`POST /api/v1/stream/sessions`), live screen-off `PATCH`, and
//!   guaranteed `DELETE /api/v1/stream/sessions/{sessionId}` cleanup on close.
//! - Spawning the isolated `--mirror-session` native child process (passing `MirrorLaunchConfig`
//!   exclusively over `stdin` — zero CLI token leakage!).
//! - Relaying child `stdout` JSON-lines `MirrorChildEvent`s to subscribers / Tauri WebView events.

#[cfg(feature = "native-video")]
pub mod child;
mod consent;
pub mod ipc;
pub mod pipeline;

use std::process::Stdio;
use std::sync::Arc;

use serde::Serialize;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, ChildStdin, Command};
use tokio::sync::{broadcast, watch, Mutex, RwLock};
use tracing::{info, warn};

use crate::auth::keystore::CredentialStore;
use crate::auth::manager::AuthManager;
use crate::contracts::{
    CreateStreamSessionRequest, PatchStreamSessionRequest, StreamSessionResponse, StreamState,
};
use crate::mirror::ipc::{
    MirrorChildEvent, MirrorLaunchConfig, MirrorParentCommand, MirrorTelemetry,
};
use crate::net::http::{SynkroClientError, SynkroHttpClient};

/// Tauri frontend event channel names for live mirror telemetry, state, and clipboard sync.
pub const TAURI_MIRROR_TELEMETRY_EVENT: &str = "synkro://mirror-telemetry";
pub const TAURI_MIRROR_STATE_EVENT: &str = "synkro://mirror-state";
pub const TAURI_MIRROR_CLIPBOARD_EVENT: &str = "synkro://mirror-clipboard";

/// Result returned to the frontend when initiating a mirror session.
#[derive(Debug, Clone, Serialize)]
pub struct MirrorStartResult {
    pub session: StreamSessionResponse,
    pub launched: bool,
    pub message: String,
}

/// Envelope broadcast from [`MirrorSessionManager`] to Tauri WebView listeners.
#[derive(Debug, Clone, Serialize)]
pub struct MirrorEventEnvelope {
    pub device_id: String,
    pub session_id: String,
    pub event: MirrorChildEvent,
}

struct ActiveMirrorHandle {
    device_id: String,
    session_id: String,
    http: Arc<SynkroHttpClient>,
    auth_token_source: Arc<dyn MirrorRestCleanup + Send + Sync>,
    stdin: Arc<Mutex<ChildStdin>>,
    child: Arc<Mutex<Child>>,
    turn_screen_off: bool,
    last_telemetry: Option<MirrorTelemetry>,
}

/// Minimal async cleanup/reconfigure trait erasing the generic `CredentialStore` type parameter
/// on `AuthManager` inside [`MirrorSessionManager`].
#[async_trait::async_trait]
trait MirrorRestCleanup: Send + Sync {
    async fn delete_session(&self, http: &SynkroHttpClient, session_id: &str);
    async fn patch_session(
        &self,
        http: &SynkroHttpClient,
        session_id: &str,
        req: PatchStreamSessionRequest,
    ) -> Result<StreamSessionResponse, SynkroClientError>;
}

struct AuthMirrorCleanup<S: CredentialStore + 'static> {
    auth: Arc<AuthManager<SynkroHttpClient, S>>,
}

#[async_trait::async_trait]
impl<S: CredentialStore + 'static> MirrorRestCleanup for AuthMirrorCleanup<S> {
    async fn delete_session(&self, http: &SynkroHttpClient, session_id: &str) {
        let sid = session_id.to_owned();
        let res = self
            .auth
            .execute_with_auth(|token| {
                let s = sid.clone();
                async move { http.delete_stream_session(&token, &s).await }
            })
            .await;
        if let Err(err) = res {
            warn!(session_id, error = %err, "DELETE /stream/sessions cleanup returned error");
        }
    }

    async fn patch_session(
        &self,
        http: &SynkroHttpClient,
        session_id: &str,
        req: PatchStreamSessionRequest,
    ) -> Result<StreamSessionResponse, SynkroClientError> {
        let sid = session_id.to_owned();
        self.auth
            .execute_with_auth(|token| {
                let s = sid.clone();
                let r = req.clone();
                async move { http.patch_stream_session(&token, &s, &r).await }
            })
            .await
    }
}

/// Manages the lifecycle of the active native `--mirror-session` child process.
#[derive(Clone)]
pub struct MirrorSessionManager {
    lifecycle: Arc<Mutex<()>>,
    cancel_consent: watch::Sender<()>,
    active: Arc<RwLock<Option<ActiveMirrorHandle>>>,
    event_tx: broadcast::Sender<MirrorEventEnvelope>,
}

impl Default for MirrorSessionManager {
    fn default() -> Self {
        Self::new()
    }
}

impl MirrorSessionManager {
    #[must_use]
    pub fn new() -> Self {
        let (event_tx, _) = broadcast::channel(128);
        Self {
            lifecycle: Arc::new(Mutex::new(())),
            cancel_consent: watch::channel(()).0,
            active: Arc::new(RwLock::new(None)),
            event_tx,
        }
    }

    pub fn subscribe(&self) -> broadcast::Receiver<MirrorEventEnvelope> {
        self.event_tx.subscribe()
    }

    pub async fn last_telemetry(&self) -> Option<MirrorTelemetry> {
        self.active
            .read()
            .await
            .as_ref()
            .and_then(|h| h.last_telemetry.clone())
    }

    /// Negotiates `POST /api/v1/stream/sessions` and spawns the isolated `--mirror-session` process.
    #[allow(clippy::too_many_arguments)]
    pub async fn start_mirror_session<S: CredentialStore + 'static>(
        &self,
        device_id: String,
        device_name: String,
        http: Arc<SynkroHttpClient>,
        auth: Arc<AuthManager<SynkroHttpClient, S>>,
        req: CreateStreamSessionRequest,
        events: broadcast::Receiver<crate::sync::DeviceEventEnvelope>,
    ) -> Result<MirrorStartResult, SynkroClientError> {
        if !cfg!(feature = "native-video") {
            return Err(SynkroClientError::Auth(
                "Native video mirror is unavailable because this binary was compiled without the `native-video` feature.".into(),
            ));
        }

        // Stop any existing mirror session cleanly before launching a new one
        self.cancel_consent.send_replace(());
        let _operation = self.lifecycle.lock().await;
        let cancel = self.cancel_consent.subscribe();
        self.stop_active().await?;

        let session = auth
            .execute_with_auth(|token| {
                let client = Arc::clone(&http);
                let payload = req.clone();
                async move { client.create_stream_session(&token, &payload).await }
            })
            .await?;

        let sid = session.session_id.clone();
        let cleanup: Arc<dyn MirrorRestCleanup + Send + Sync> = Arc::new(AuthMirrorCleanup {
            auth: Arc::clone(&auth),
        });

        let result = async {
            let session = if session.state == StreamState::AwaitingDeviceConsent {
                let _ = self.event_tx.send(MirrorEventEnvelope {
                    device_id: device_id.clone(),
                    session_id: sid.clone(),
                    event: MirrorChildEvent::AwaitingConsent,
                });
                consent::wait_for_consent(&device_id, &sid, events, cancel, || {
                    auth.execute_with_auth(|token| {
                        let http = Arc::clone(&http);
                        let sid = sid.clone();
                        async move { http.get_stream_session(&token, &sid).await }
                    })
                })
                .await?
            } else {
                session
            };
            self.launch(
                device_id,
                device_name,
                Arc::clone(&http),
                Arc::clone(&cleanup),
                session,
            )
            .await
        }
        .await;
        if result.is_err() {
            cleanup.delete_session(&http, &sid).await;
        }
        result
    }

    async fn launch(
        &self,
        device_id: String,
        device_name: String,
        http: Arc<SynkroHttpClient>,
        cleanup: Arc<dyn MirrorRestCleanup + Send + Sync>,
        mut session: StreamSessionResponse,
    ) -> Result<MirrorStartResult, SynkroClientError> {
        if session.state != StreamState::Ready || !session.is_supported_sbsp_protocol() {
            return Err(SynkroClientError::Auth(
                "Screen sharing is no longer ready. Start a new session.".into(),
            ));
        }
        // The single-use token must never reach the WebView.
        let stream_token = session.stream_token.take().ok_or_else(|| {
            SynkroClientError::Auth("Missing or expired screen sharing token.".into())
        })?;

        let launch_cfg = MirrorLaunchConfig {
            host: http.endpoint().host.clone(),
            stream_port: session.stream_port,
            expected_spki: http.endpoint().spki_sha256_pin.clone(),
            stream_token,
            session_id: session.session_id.clone(),
            device_id: device_id.clone(),
            device_name,
            codec: session.codec.clone(),
            backend: session.backend.clone(),
            initial_width: session.width,
            initial_height: session.height,
            turn_screen_off: session.turn_screen_off,
        };

        let exe = std::env::current_exe().map_err(|e| {
            SynkroClientError::Transport(format!("failed to locate current executable: {e}"))
        })?;

        let mut child = Command::new(exe)
            .arg("--mirror-session")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .kill_on_drop(true)
            .spawn()
            .map_err(|e| {
                SynkroClientError::Transport(format!("failed to spawn mirror subprocess: {e}"))
            })?;

        let mut stdin = child.stdin.take().ok_or_else(|| {
            SynkroClientError::Transport("mirror subprocess stdin unavailable".into())
        })?;
        let stdout = child.stdout.take().ok_or_else(|| {
            SynkroClientError::Transport("mirror subprocess stdout unavailable".into())
        })?;

        let launch_line = serde_json::to_string(&launch_cfg)?;
        stdin
            .write_all(format!("{launch_line}\n").as_bytes())
            .await
            .map_err(|e| {
                SynkroClientError::Transport(format!("write mirror config failed: {e}"))
            })?;
        stdin.flush().await.map_err(|e| {
            SynkroClientError::Transport(format!("flush mirror config failed: {e}"))
        })?;

        let stdin_arc = Arc::new(Mutex::new(stdin));
        let child_arc = Arc::new(Mutex::new(child));

        let session_id = session.session_id.clone();
        {
            let mut guard = self.active.write().await;
            *guard = Some(ActiveMirrorHandle {
                device_id: device_id.clone(),
                session_id: session_id.clone(),
                http: Arc::clone(&http),
                auth_token_source: Arc::clone(&cleanup),
                stdin: Arc::clone(&stdin_arc),
                child: Arc::clone(&child_arc),
                turn_screen_off: session.turn_screen_off,
                last_telemetry: None,
            });
        }

        // Spawn stdout JSON-lines relay + guaranteed REST DELETE cleanup on child exit
        let manager_clone = self.clone();
        let dev_id_clone = device_id.clone();
        let sid_clone = session_id.clone();
        tokio::spawn(async move {
            let mut lines = BufReader::new(stdout).lines();
            while let Ok(Some(line)) = lines.next_line().await {
                let trimmed = line.trim();
                if trimmed.is_empty() {
                    continue;
                }
                match serde_json::from_str::<MirrorChildEvent>(trimmed) {
                    Ok(ev) => {
                        if let MirrorChildEvent::Telemetry(ref t) = ev {
                            if let Some(active) = manager_clone.active.write().await.as_mut() {
                                if active.session_id == sid_clone {
                                    active.last_telemetry = Some(t.clone());
                                }
                            }
                        } else if matches!(ev, MirrorChildEvent::ScreenOffToggleRequested) {
                            let _operation = manager_clone.lifecycle.lock().await;
                            let next_off = {
                                manager_clone
                                    .active
                                    .read()
                                    .await
                                    .as_ref()
                                    .filter(|a| a.session_id == sid_clone)
                                    .map(|a| !a.turn_screen_off)
                            };
                            let Some(next_off) = next_off else { continue };
                            if let Err(err) = manager_clone
                                .patch_session(PatchStreamSessionRequest {
                                    turn_screen_off: Some(next_off),
                                    ..Default::default()
                                })
                                .await
                            {
                                let _ = manager_clone.event_tx.send(MirrorEventEnvelope {
                                    device_id: dev_id_clone.clone(),
                                    session_id: sid_clone.clone(),
                                    event: MirrorChildEvent::ControlError {
                                        reason: err.to_string(),
                                    },
                                });
                            }
                            continue;
                        }
                        let _ = manager_clone.event_tx.send(MirrorEventEnvelope {
                            device_id: dev_id_clone.clone(),
                            session_id: sid_clone.clone(),
                            event: ev,
                        });
                    }
                    Err(err) => {
                        warn!(error = %err, line = trimmed, "ignoring non-JSON line from mirror child stdout");
                    }
                }
            }

            // Child stdout closed -> wait for process & clean up Android session if still active
            let _ = child_arc.lock().await.wait().await;
            let removed = {
                let mut guard = manager_clone.active.write().await;
                if guard.as_ref().is_some_and(|a| a.session_id == sid_clone) {
                    guard.take()
                } else {
                    None
                }
            };
            if let Some(handle) = removed {
                info!(session_id = %handle.session_id, "mirror child exited; cleaning up Android stream session");
                handle
                    .auth_token_source
                    .delete_session(&handle.http, &handle.session_id)
                    .await;
                let _ = manager_clone.event_tx.send(MirrorEventEnvelope {
                    device_id: handle.device_id,
                    session_id: handle.session_id,
                    event: MirrorChildEvent::Closed {
                        reason: "process_exited".to_owned(),
                    },
                });
            }
        });

        Ok(MirrorStartResult {
            session,
            launched: true,
            message: "Native mirror window launched.".into(),
        })
    }

    async fn send_command_to_child(
        &self,
        cmd: &MirrorParentCommand,
    ) -> Result<(), SynkroClientError> {
        let stdin = {
            let guard = self.active.read().await;
            let Some(handle) = guard.as_ref() else {
                return Err(SynkroClientError::Auth("no active mirror session".into()));
            };
            Arc::clone(&handle.stdin)
        };
        let line = serde_json::to_string(cmd)?;
        let mut guard = stdin.lock().await;
        guard
            .write_all(format!("{line}\n").as_bytes())
            .await
            .map_err(|e| {
                SynkroClientError::Transport(format!("write mirror command failed: {e}"))
            })?;
        guard.flush().await.map_err(|e| {
            SynkroClientError::Transport(format!("flush mirror command failed: {e}"))
        })?;
        Ok(())
    }

    pub async fn send_global_action(&self, action_id: u8) -> Result<(), SynkroClientError> {
        self.send_command_to_child(&MirrorParentCommand::GlobalAction { action_id })
            .await
    }

    pub async fn send_clipboard(
        &self,
        text: String,
        paste_immediately: bool,
    ) -> Result<(), SynkroClientError> {
        self.send_command_to_child(&MirrorParentCommand::SendClipboard {
            text,
            paste_immediately,
        })
        .await
    }

    pub async fn send_text(&self, text: String) -> Result<(), SynkroClientError> {
        self.send_command_to_child(&MirrorParentCommand::SendText { text })
            .await
    }

    pub async fn request_keyframe(&self) -> Result<(), SynkroClientError> {
        self.send_command_to_child(&MirrorParentCommand::RequestKeyframe)
            .await
    }

    /// Calls `PATCH /api/v1/stream/sessions/{sessionId}` with `{ turn_screen_off }` and notifies child HUD.
    pub async fn set_screen_off(
        &self,
        turn_screen_off: bool,
    ) -> Result<StreamSessionResponse, SynkroClientError> {
        self.update_session(PatchStreamSessionRequest {
            turn_screen_off: Some(turn_screen_off),
            ..Default::default()
        })
        .await
    }

    pub async fn update_session(
        &self,
        req: PatchStreamSessionRequest,
    ) -> Result<StreamSessionResponse, SynkroClientError> {
        let _operation = self.lifecycle.lock().await;
        self.patch_session(req).await
    }

    async fn patch_session(
        &self,
        req: PatchStreamSessionRequest,
    ) -> Result<StreamSessionResponse, SynkroClientError> {
        let (http, cleanup, session_id) = {
            let guard = self.active.read().await;
            let Some(handle) = guard.as_ref() else {
                return Err(SynkroClientError::Auth("no active mirror session".into()));
            };
            (
                Arc::clone(&handle.http),
                Arc::clone(&handle.auth_token_source),
                handle.session_id.clone(),
            )
        };

        let mut updated = cleanup.patch_session(&http, &session_id, req).await?;
        updated.stream_token = None;
        let turn_screen_off = updated.turn_screen_off;

        if let Some(handle) = self.active.write().await.as_mut() {
            if handle.session_id == session_id {
                handle.turn_screen_off = turn_screen_off;
            }
        }
        let _ = self
            .send_command_to_child(&MirrorParentCommand::SetScreenOffState {
                screen_off: turn_screen_off,
            })
            .await;

        Ok(updated)
    }

    /// Stops the active native mirror child and guarantees `DELETE /api/v1/stream/sessions/{sessionId}`.
    pub async fn stop_mirror_session(&self) -> Result<(), SynkroClientError> {
        self.cancel_consent.send_replace(());
        let _operation = self.lifecycle.lock().await;
        self.stop_active().await
    }

    async fn stop_active(&self) -> Result<(), SynkroClientError> {
        let handle = self.active.write().await.take();
        let Some(handle) = handle else {
            return Ok(());
        };

        // Best-effort graceful shutdown command to child
        if let Ok(line) = serde_json::to_string(&MirrorParentCommand::Shutdown) {
            let mut stdin = handle.stdin.lock().await;
            let _ = stdin.write_all(format!("{line}\n").as_bytes()).await;
            let _ = stdin.flush().await;
        }

        // Wait briefly for graceful exit before force-killing
        let mut child = handle.child.lock().await;
        if tokio::time::timeout(std::time::Duration::from_secs(2), child.wait())
            .await
            .is_err()
        {
            let _ = child.kill().await;
        }

        handle
            .auth_token_source
            .delete_session(&handle.http, &handle.session_id)
            .await;

        let _ = self.event_tx.send(MirrorEventEnvelope {
            device_id: handle.device_id,
            session_id: handle.session_id,
            event: MirrorChildEvent::Closed {
                reason: "stopped_by_user".to_owned(),
            },
        });
        Ok(())
    }

    /// Bridges [`MirrorSessionManager`] events to the Tauri v2 WebView frontend.
    #[cfg(feature = "desktop-shell")]
    pub fn spawn_tauri_event_bridge(&self, app_handle: tauri::AppHandle) {
        use tauri::Emitter as _;
        let mut rx = self.subscribe();
        tauri::async_runtime::spawn(async move {
            loop {
                match rx.recv().await {
                    Ok(envelope) => {
                        let channel = match &envelope.event {
                            MirrorChildEvent::Telemetry(_) => TAURI_MIRROR_TELEMETRY_EVENT,
                            MirrorChildEvent::ClipboardReceived { .. } => {
                                TAURI_MIRROR_CLIPBOARD_EVENT
                            }
                            _ => TAURI_MIRROR_STATE_EVENT,
                        };
                        if let Err(err) = app_handle.emit(channel, envelope) {
                            warn!(error = %err, channel, "failed to emit mirror event to Tauri WebView");
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(skipped)) => {
                        warn!(skipped, "mirror Tauri event bridge lagged");
                    }
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
        });
    }
}
