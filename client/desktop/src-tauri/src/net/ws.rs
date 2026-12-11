//! Persistent SPKI-pinned TLS 1.3 WebSocket client (`/ws/v1/events`, Task C-04).
//!
//! Strictly conforms to `shared/contracts/WEBSOCKET_SPECIFICATION.md` and `VERSIONING.md`:
//! - Connects over TLS 1.3 with exact SPKI pinning via [`build_tls13_pinned_ws_config`].
//! - **Zero query-string tokens:** never places JWTs in URL query parameters; authenticates via
//!   initial `auth` JSON frame (plus optional `Authorization: Bearer` Upgrade header).
//! - Sends `ping` every `heartbeat_interval_ms`, computes RTT from `pong`, and trips a 5s watchdog
//!   timeout if `pong` does not arrive.
//! - Proactively refreshes expiring JWTs (<5m remaining) by sending a fresh `auth` frame in-place
//!   without dropping the socket.
//! - Tracks highest monotonic `seq` for `resume_from_seq` replay on reconnect, emits `SyncRequired`
//!   when the server signals a replay gap, parses `error` frames with `ErrorBody` directly in
//!   `payload`, and logs-and-ignores unknown event types (Postel's Law).
//! - Applies exponential backoff (`1s -> 2s -> 4s -> 8s -> 16s -> 30s` with `±20%` jitter) and
//!   enforces Synkro custom close codes (`4001`..`4008`).

use std::sync::Arc;
use std::time::Duration;

use chrono::Utc;
use futures_util::{SinkExt, StreamExt};
use rand::Rng;
use serde::Serialize;
use serde_json::Value;
use thiserror::Error;
use tokio::sync::{mpsc, watch};
use tokio::time::{self, Instant};
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::header::{HeaderName, HeaderValue, AUTHORIZATION};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::Connector;
use tracing::{debug, info, warn};
use uuid::Uuid;

use crate::auth::keystore::CredentialStore;
use crate::auth::manager::{AuthApiClient, AuthManager, PROACTIVE_REFRESH_MARGIN};
use crate::contracts::{
    ws_close_code, ErrorBody, WsAckPayload, WsAuthOkPayload, WsAuthPayload,
    WsCommandCancelPayload, WsEnvelope, WsPingPayload, WsPongPayload,
    WsServerShuttingDownPayload, WsSubscribePayload, WsSyncRequiredPayload, WsTopic,
    SYNKRO_CONTRACT_VERSION,
};
use crate::net::tls::{build_tls13_pinned_ws_config, TlsPinError};
use crate::net::DeviceEndpoint;

pub const DEFAULT_HEARTBEAT_INTERVAL_MS: u64 = 15_000;
/// Safety floor preventing zero-interval spin loops while honoring fast test intervals (e.g. 1000ms).
pub const MIN_HEARTBEAT_INTERVAL_MS: u64 = 250;
pub const DEFAULT_PONG_TIMEOUT: Duration = Duration::from_secs(5);
pub const AUTH_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);
pub const PROACTIVE_REFRESH_CHECK_INTERVAL: Duration = Duration::from_secs(30);

/// Exponential backoff base steps: `1s -> 2s -> 4s -> 8s -> 16s -> 30s` (`ARCHITECTURE.md` §2.3).
pub const BACKOFF_STEPS_MS: [u64; 6] = [1_000, 2_000, 4_000, 8_000, 16_000, 30_000];
pub const BACKOFF_JITTER_RATIO: f64 = 0.20;

/// Known domain event types from `WEBSOCKET_SPECIFICATION.md` §4.2.
pub const KNOWN_DOMAIN_EVENT_TYPES: &[&str] = &[
    "capability.changed",
    "notification.posted",
    "notification.updated",
    "notification.removed",
    "sms.received",
    "sms.status_updated",
    "command.output",
    "command.completed",
    "location.updated",
    "location.state_changed",
    "battery.changed",
    "battery.alert",
    "connectivity.changed",
    "stream.state_changed",
];

#[derive(Debug, Error)]
pub enum WsClientError {
    #[error("TLS SPKI pinning error: {0}")]
    TlsPin(#[from] TlsPinError),
    #[error("invalid WebSocket frame JSON: {0}")]
    InvalidJson(#[from] serde_json::Error),
    #[error("WebSocket protocol error: {0}")]
    Protocol(String),
}

/// Action dictated by a WebSocket close code (`WEBSOCKET_SPECIFICATION.md` §5).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CloseCodeAction {
    /// `4001`: refresh access token before reconnecting.
    RefreshAndReconnect,
    /// `4002`, `4008`, or unexpected disconnect: reconnect with exponential backoff.
    Reconnect,
    /// `4003`: client revoked on Android — terminal stop, do NOT reconnect.
    TerminalRevoked,
    /// `4004`: contract major version mismatch — terminal stop.
    TerminalProtocolUnsupported,
    /// `4005`: owner tapped Kill Switch — pause auto-reconnect and notify UI.
    PauseOwnerStopped,
}

#[must_use]
pub fn classify_close_code(code: Option<u16>) -> CloseCodeAction {
    match code {
        Some(ws_close_code::AUTH_REQUIRED_OR_TIMEOUT) => CloseCodeAction::RefreshAndReconnect,
        Some(ws_close_code::HEARTBEAT_TIMEOUT | ws_close_code::SLOW_CONSUMER) => {
            CloseCodeAction::Reconnect
        }
        Some(ws_close_code::CLIENT_REVOKED) => CloseCodeAction::TerminalRevoked,
        Some(ws_close_code::PROTOCOL_UNSUPPORTED) => CloseCodeAction::TerminalProtocolUnsupported,
        Some(ws_close_code::SERVER_STOPPED_BY_OWNER) => CloseCodeAction::PauseOwnerStopped,
        _ => CloseCodeAction::Reconnect,
    }
}

/// Computes deterministic exponential backoff duration given `attempt` (0-indexed)
/// and `jitter_unit` in `[-1.0, 1.0]` (mapped to `±20%`).
#[must_use]
pub fn compute_backoff_duration(attempt: u32, jitter_unit: f64) -> Duration {
    let idx = (attempt as usize).min(BACKOFF_STEPS_MS.len() - 1);
    let base_ms = BACKOFF_STEPS_MS[idx] as f64;
    let clamped = jitter_unit.clamp(-1.0, 1.0);
    let jittered_ms = (base_ms * (1.0 + BACKOFF_JITTER_RATIO * clamped)).round();
    Duration::from_millis(jittered_ms.max(1.0) as u64)
}

/// Computes randomized exponential backoff duration (`1s..30s` with `±20%` jitter).
#[must_use]
pub fn next_backoff_duration(attempt: u32) -> Duration {
    let jitter_unit: f64 = rand::thread_rng().gen_range(-1.0..=1.0);
    compute_backoff_duration(attempt, jitter_unit)
}

/// Tracks the highest monotonically observed server event sequence number for `resume_from_seq`.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct SequenceTracker {
    highest_seq: Option<u64>,
}

impl SequenceTracker {
    #[must_use]
    pub fn new(initial_seq: Option<u64>) -> Self {
        Self {
            highest_seq: initial_seq,
        }
    }

    /// Records a server sequence number, advancing monotonically.
    pub fn record(&mut self, seq: u64) {
        match self.highest_seq {
            Some(current) if seq <= current => {}
            _ => self.highest_seq = Some(seq),
        }
    }

    #[must_use]
    pub fn resume_from_seq(&self) -> Option<u64> {
        self.highest_seq
    }

    pub fn reset(&mut self) {
        self.highest_seq = None;
    }
}

/// Parsed representation of a single inbound WebSocket JSON frame.
#[derive(Debug, Clone, PartialEq)]
pub enum WsInboundFrame {
    AuthOk {
        seq: Option<u64>,
        payload: WsAuthOkPayload,
    },
    Pong {
        payload: WsPongPayload,
    },
    SyncRequired {
        seq: Option<u64>,
        payload: WsSyncRequiredPayload,
    },
    ServerShuttingDown {
        seq: Option<u64>,
        payload: WsServerShuttingDownPayload,
    },
    /// WS `error` frame places `ErrorBody` directly inside `payload` (no outer `"error"` wrapper).
    ServerError {
        correlation_id: Option<String>,
        error: ErrorBody,
    },
    DomainEvent(WsEnvelope<Value>),
    /// Postel's Law (`VERSIONING.md` §2): unknown event types are logged and ignored safely.
    UnknownEvent {
        event_type: String,
        seq: Option<u64>,
    },
}

/// Parses an inbound WebSocket text frame into a typed [`WsInboundFrame`].
pub fn parse_ws_inbound_frame(raw_text: &str) -> Result<WsInboundFrame, WsClientError> {
    let envelope: WsEnvelope<Value> = serde_json::from_str(raw_text)?;
    match envelope.event_type.as_str() {
        "auth.ok" => {
            let payload: WsAuthOkPayload = serde_json::from_value(envelope.payload)?;
            Ok(WsInboundFrame::AuthOk {
                seq: envelope.seq,
                payload,
            })
        }
        "pong" => {
            let payload: WsPongPayload = serde_json::from_value(envelope.payload)?;
            Ok(WsInboundFrame::Pong { payload })
        }
        "sync.required" => {
            let payload: WsSyncRequiredPayload = serde_json::from_value(envelope.payload)?;
            Ok(WsInboundFrame::SyncRequired {
                seq: envelope.seq,
                payload,
            })
        }
        "server.shutting_down" => {
            let payload: WsServerShuttingDownPayload = serde_json::from_value(envelope.payload)?;
            Ok(WsInboundFrame::ServerShuttingDown {
                seq: envelope.seq,
                payload,
            })
        }
        "error" => {
            // Per WEBSOCKET_SPECIFICATION.md §4.1 & ERROR_HANDLING.md:
            // `payload` IS `ErrorBody` directly (no double `"error"` nesting).
            let error: ErrorBody = serde_json::from_value(envelope.payload)?;
            Ok(WsInboundFrame::ServerError {
                correlation_id: envelope.correlation_id,
                error,
            })
        }
        event_type if KNOWN_DOMAIN_EVENT_TYPES.contains(&event_type) => {
            Ok(WsInboundFrame::DomainEvent(envelope))
        }
        unknown => {
            warn!(
                event_type = unknown,
                seq = ?envelope.seq,
                "ignoring unrecognized WebSocket event type per Postel's Law"
            );
            Ok(WsInboundFrame::UnknownEvent {
                event_type: unknown.to_owned(),
                seq: envelope.seq,
            })
        }
    }
}

/// Constructs an outbound `WsEnvelope<T>` with a fresh UUIDv4 frame ID and RFC 3339 UTC timestamp.
#[must_use]
pub fn build_outbound_envelope<T: Serialize>(
    event_type: &str,
    payload: T,
    correlation_id: Option<String>,
) -> WsEnvelope<T> {
    WsEnvelope {
        id: format!("msg_{}", Uuid::new_v4().simple()),
        event_type: event_type.to_owned(),
        seq: None,
        timestamp: Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true),
        correlation_id,
        payload,
    }
}

#[must_use]
pub fn build_ws_auth_envelope(
    access_token: String,
    client_version: String,
    resume_from_seq: Option<u64>,
    subscriptions: Option<Vec<WsTopic>>,
) -> WsEnvelope<WsAuthPayload> {
    build_outbound_envelope(
        "auth",
        WsAuthPayload {
            access_token,
            client_version,
            protocol_version: SYNKRO_CONTRACT_VERSION.to_owned(),
            resume_from_seq,
            subscriptions,
        },
        None,
    )
}

#[must_use]
pub fn all_default_ws_topics() -> Vec<WsTopic> {
    vec![
        WsTopic::Notifications,
        WsTopic::Sms,
        WsTopic::Battery,
        WsTopic::Location,
        WsTopic::Connectivity,
        WsTopic::Commands,
        WsTopic::Stream,
        WsTopic::Capabilities,
    ]
}

/// Outbound control commands sent by desktop features over the active WebSocket.
#[derive(Debug, Clone)]
pub enum WsControlCommand {
    Subscribe(Vec<WsTopic>),
    Ack(u64),
    CancelCommand(String),
}

/// Terminal or paused stop reasons emitted by [`WsClient`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum WsStopReason {
    ShutdownRequested,
    ClientRevoked,
    ProtocolUnsupported,
    OwnerStoppedServer,
}

/// High-level events emitted by [`WsClient`] to [`crate::sync::SyncManager`] and the UI.
#[derive(Debug, Clone, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum WsClientEvent {
    Connected {
        auth_ok: WsAuthOkPayload,
    },
    Disconnected {
        will_reconnect: bool,
        backoff_ms: Option<u64>,
    },
    HeartbeatRtt {
        rtt_ms: u64,
        server_time_ms: u64,
    },
    SyncRequired {
        payload: WsSyncRequiredPayload,
    },
    ServerShuttingDown {
        payload: WsServerShuttingDownPayload,
    },
    ServerError {
        correlation_id: Option<String>,
        error: ErrorBody,
    },
    DomainEvent {
        envelope: WsEnvelope<Value>,
    },
    Stopped {
        reason: WsStopReason,
    },
}

/// Configuration for [`WsClient`].
#[derive(Debug, Clone)]
pub struct WsClientConfig {
    pub endpoint: DeviceEndpoint,
    pub client_version: String,
    pub subscriptions: Vec<WsTopic>,
    pub pong_timeout: Duration,
    pub proactive_refresh_window: Duration,
    pub initial_resume_from_seq: Option<u64>,
}

impl WsClientConfig {
    #[must_use]
    pub fn new(endpoint: DeviceEndpoint) -> Self {
        Self {
            endpoint,
            client_version: env!("CARGO_PKG_VERSION").to_owned(),
            subscriptions: all_default_ws_topics(),
            pong_timeout: DEFAULT_PONG_TIMEOUT,
            proactive_refresh_window: PROACTIVE_REFRESH_MARGIN,
            initial_resume_from_seq: None,
        }
    }
}

/// Persistent SPKI-pinned TLS 1.3 WebSocket client with automatic reconnect, replay,
/// heartbeat RTT estimation, and in-place JWT refresh.
pub struct WsClient<C: AuthApiClient, S: CredentialStore> {
    config: WsClientConfig,
    auth: Arc<AuthManager<C, S>>,
    seq_tracker: SequenceTracker,
}

impl<C: AuthApiClient + 'static, S: CredentialStore + 'static> WsClient<C, S> {
    pub fn new(config: WsClientConfig, auth: Arc<AuthManager<C, S>>) -> Self {
        let initial_seq = config.initial_resume_from_seq;
        Self {
            config,
            auth,
            seq_tracker: SequenceTracker::new(initial_seq),
        }
    }

    #[must_use]
    pub fn last_seen_seq(&self) -> Option<u64> {
        self.seq_tracker.resume_from_seq()
    }

    /// Runs the persistent WebSocket connection loop until shutdown or a terminal close code.
    pub async fn run(
        mut self,
        event_tx: mpsc::Sender<WsClientEvent>,
        mut cmd_rx: mpsc::Receiver<WsControlCommand>,
        mut shutdown_rx: watch::Receiver<bool>,
    ) {
        let mut attempt: u32 = 0;
        let mut force_refresh_next = false;

        loop {
            if *shutdown_rx.borrow() {
                let _ = event_tx
                    .send(WsClientEvent::Stopped {
                        reason: WsStopReason::ShutdownRequested,
                    })
                    .await;
                return;
            }

            let access_token = if force_refresh_next {
                force_refresh_next = false;
                self.auth.refresh_token_coalesced(None).await
            } else {
                self.auth.current_or_refreshed_access_token().await
            };

            let access_token = match access_token {
                Ok(tok) => tok,
                Err(err) if err.is_client_revoked() => {
                    let _ = event_tx
                        .send(WsClientEvent::Stopped {
                            reason: WsStopReason::ClientRevoked,
                        })
                        .await;
                    return;
                }
                Err(err) => {
                    let delay = next_backoff_duration(attempt);
                    attempt = attempt.saturating_add(1);
                    warn!(error = %err, delay_ms = delay.as_millis() as u64, "failed to acquire JWT for WS connect; backing off");
                    let _ = event_tx
                        .send(WsClientEvent::Disconnected {
                            will_reconnect: true,
                            backoff_ms: Some(delay.as_millis() as u64),
                        })
                        .await;
                    if sleep_or_shutdown(delay, &mut shutdown_rx).await {
                        let _ = event_tx
                            .send(WsClientEvent::Stopped {
                                reason: WsStopReason::ShutdownRequested,
                            })
                            .await;
                        return;
                    }
                    continue;
                }
            };

            match self
                .run_single_session(&access_token, &event_tx, &mut cmd_rx, &mut shutdown_rx, &mut attempt)
                .await
            {
                SessionOutcome::Shutdown => {
                    let _ = event_tx
                        .send(WsClientEvent::Stopped {
                            reason: WsStopReason::ShutdownRequested,
                        })
                        .await;
                    return;
                }
                SessionOutcome::CloseAction(CloseCodeAction::TerminalRevoked) => {
                    self.auth.mark_revoked().await;
                    let _ = event_tx
                        .send(WsClientEvent::Stopped {
                            reason: WsStopReason::ClientRevoked,
                        })
                        .await;
                    return;
                }
                SessionOutcome::CloseAction(CloseCodeAction::TerminalProtocolUnsupported) => {
                    let _ = event_tx
                        .send(WsClientEvent::Stopped {
                            reason: WsStopReason::ProtocolUnsupported,
                        })
                        .await;
                    return;
                }
                SessionOutcome::CloseAction(CloseCodeAction::PauseOwnerStopped) => {
                    let _ = event_tx
                        .send(WsClientEvent::Stopped {
                            reason: WsStopReason::OwnerStoppedServer,
                        })
                        .await;
                    return;
                }
                SessionOutcome::CloseAction(CloseCodeAction::RefreshAndReconnect) => {
                    force_refresh_next = true;
                    let delay = next_backoff_duration(attempt);
                    attempt = attempt.saturating_add(1);
                    let _ = event_tx
                        .send(WsClientEvent::Disconnected {
                            will_reconnect: true,
                            backoff_ms: Some(delay.as_millis() as u64),
                        })
                        .await;
                    if sleep_or_shutdown(delay, &mut shutdown_rx).await {
                        let _ = event_tx
                            .send(WsClientEvent::Stopped {
                                reason: WsStopReason::ShutdownRequested,
                            })
                            .await;
                        return;
                    }
                }
                SessionOutcome::CloseAction(CloseCodeAction::Reconnect) => {
                    let delay = next_backoff_duration(attempt);
                    attempt = attempt.saturating_add(1);
                    let _ = event_tx
                        .send(WsClientEvent::Disconnected {
                            will_reconnect: true,
                            backoff_ms: Some(delay.as_millis() as u64),
                        })
                        .await;
                    if sleep_or_shutdown(delay, &mut shutdown_rx).await {
                        let _ = event_tx
                            .send(WsClientEvent::Stopped {
                                reason: WsStopReason::ShutdownRequested,
                            })
                            .await;
                        return;
                    }
                }
            }
        }
    }

    async fn run_single_session(
        &mut self,
        access_token: &str,
        event_tx: &mpsc::Sender<WsClientEvent>,
        cmd_rx: &mut mpsc::Receiver<WsControlCommand>,
        shutdown_rx: &mut watch::Receiver<bool>,
        attempt: &mut u32,
    ) -> SessionOutcome {
        let tls_cfg = match build_tls13_pinned_ws_config(&self.config.endpoint.spki_sha256_pin) {
            Ok(cfg) => cfg,
            Err(err) => {
                warn!(error = %err, "failed to configure TLS 1.3 SPKI pinning for WS");
                return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
            }
        };

        let url = self.config.endpoint.ws_events_url();
        debug_assert!(
            !url.contains("token="),
            "access tokens must NEVER appear in WebSocket URL query strings"
        );

        let mut request = match url.into_client_request() {
            Ok(req) => req,
            Err(err) => {
                warn!(error = %err, "invalid WebSocket endpoint URL");
                return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
            }
        };

        let headers = request.headers_mut();
        if let Ok(v) = HeaderValue::from_str(&self.config.client_version) {
            headers.insert(HeaderName::from_static("x-synkro-client-version"), v);
        }
        headers.insert(
            HeaderName::from_static("x-synkro-protocol-version"),
            HeaderValue::from_static(SYNKRO_CONTRACT_VERSION),
        );
        if let Ok(v) = HeaderValue::from_str(&Uuid::new_v4().to_string()) {
            headers.insert(HeaderName::from_static("x-request-id"), v);
        }
        if let Ok(mut auth_hdr) = HeaderValue::from_str(&format!("Bearer {access_token}")) {
            auth_hdr.set_sensitive(true);
            headers.insert(AUTHORIZATION, auth_hdr);
        }

        let connector = Connector::Rustls(Arc::new(tls_cfg));
        let (ws_stream, _) =
            match tokio_tungstenite::connect_async_tls_with_config(request, None, false, Some(connector))
                .await
            {
                Ok(pair) => pair,
                Err(err) => {
                    warn!(error = %err, "WebSocket TLS connect failed");
                    return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
                }
            };

        let (mut write, mut read) = ws_stream.split();

        // Send mandatory initial `auth` frame within 5s of socket open
        let auth_env = build_ws_auth_envelope(
            access_token.to_owned(),
            self.config.client_version.clone(),
            self.seq_tracker.resume_from_seq(),
            Some(self.config.subscriptions.clone()),
        );
        let auth_json = match serde_json::to_string(&auth_env) {
            Ok(j) => j,
            Err(_) => return SessionOutcome::CloseAction(CloseCodeAction::Reconnect),
        };
        if let Err(err) = write.send(Message::text(auth_json)).await {
            warn!(error = %err, "failed to send initial WS auth frame");
            return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
        }

        // Wait for `auth.ok` within AUTH_HANDSHAKE_TIMEOUT (5s)
        let auth_wait = time::timeout(AUTH_HANDSHAKE_TIMEOUT, async {
            while let Some(next_msg) = read.next().await {
                match next_msg {
                    Ok(Message::Text(text)) => match parse_ws_inbound_frame(text.as_str()) {
                        Ok(WsInboundFrame::AuthOk { seq, payload }) => {
                            if let Some(s) = seq {
                                self.seq_tracker.record(s);
                            }
                            return Ok(payload);
                        }
                        Ok(WsInboundFrame::ServerError {
                            correlation_id,
                            error,
                        }) => {
                            let is_revoked = error.code == "CLIENT_REVOKED";
                            let _ = event_tx
                                .send(WsClientEvent::ServerError {
                                    correlation_id,
                                    error,
                                })
                                .await;
                            if is_revoked {
                                return Err(CloseCodeAction::TerminalRevoked);
                            }
                            return Err(CloseCodeAction::RefreshAndReconnect);
                        }
                        _ => {}
                    },
                    Ok(Message::Close(frame)) => {
                        let code = frame.as_ref().map(|f| u16::from(f.code));
                        return Err(classify_close_code(code));
                    }
                    Err(_) => return Err(CloseCodeAction::Reconnect),
                    _ => {}
                }
            }
            Err(CloseCodeAction::Reconnect)
        })
        .await;

        let initial_heartbeat_ms = match auth_wait {
            Ok(Ok(auth_ok)) => {
                let hb = auth_ok.heartbeat_interval_ms.max(MIN_HEARTBEAT_INTERVAL_MS);
                *attempt = 0;
                info!(
                    device_id = %auth_ok.device_id,
                    heartbeat_ms = hb,
                    replay_status = ?auth_ok.replay_status,
                    replayed_count = auth_ok.replayed_count,
                    "WebSocket session authenticated"
                );
                let _ = event_tx.send(WsClientEvent::Connected { auth_ok }).await;
                hb
            }
            Ok(Err(action)) => return SessionOutcome::CloseAction(action),
            Err(_) => {
                warn!("timed out waiting for WS auth.ok");
                return SessionOutcome::CloseAction(CloseCodeAction::RefreshAndReconnect);
            }
        };

        let mut heartbeat_interval = time::interval(Duration::from_millis(initial_heartbeat_ms));
        heartbeat_interval.set_missed_tick_behavior(time::MissedTickBehavior::Delay);
        heartbeat_interval.tick().await; // consume immediate initial tick

        let mut refresh_check_interval = time::interval(PROACTIVE_REFRESH_CHECK_INTERVAL);
        refresh_check_interval.set_missed_tick_behavior(time::MissedTickBehavior::Delay);
        refresh_check_interval.tick().await;

        let mut pong_deadline: Option<Instant> = None;
        let mut cmd_closed = false;

        loop {
            let pong_sleep = async {
                match pong_deadline {
                    Some(deadline) => time::sleep_until(deadline).await,
                    None => std::future::pending::<()>().await,
                }
            };

            tokio::select! {
                res = shutdown_rx.changed() => {
                    if res.is_err() || *shutdown_rx.borrow() {
                        let _ = write.send(Message::Close(None)).await;
                        return SessionOutcome::Shutdown;
                    }
                }

                _ = pong_sleep => {
                    warn!("WebSocket heartbeat pong watchdog timed out (5s); reconnecting");
                    let _ = write.send(Message::Close(None)).await;
                    return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
                }

                _ = heartbeat_interval.tick() => {
                    let ping_env = build_outbound_envelope(
                        "ping",
                        WsPingPayload {
                            client_time_ms: Utc::now().timestamp_millis().max(0) as u64,
                        },
                        None,
                    );
                    if let Ok(json) = serde_json::to_string(&ping_env) {
                        if write.send(Message::text(json)).await.is_err() {
                            return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
                        }
                        pong_deadline = Some(Instant::now() + self.config.pong_timeout);
                    }
                }

                _ = refresh_check_interval.tick() => {
                    if self.auth.needs_proactive_refresh(self.config.proactive_refresh_window).await {
                        match self.auth.refresh_token_coalesced(None).await {
                            Ok(fresh_jwt) => {
                                let reauth = build_ws_auth_envelope(
                                    fresh_jwt,
                                    self.config.client_version.clone(),
                                    None,
                                    None,
                                );
                                if let Ok(json) = serde_json::to_string(&reauth) {
                                    if write.send(Message::text(json)).await.is_err() {
                                        return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
                                    }
                                    debug!("sent proactive in-place WS JWT refresh auth frame");
                                }
                            }
                            Err(err) if err.is_client_revoked() => {
                                let _ = write.send(Message::Close(None)).await;
                                return SessionOutcome::CloseAction(CloseCodeAction::TerminalRevoked);
                            }
                            Err(err) => {
                                warn!(error = %err, "proactive WS JWT refresh failed; will retry");
                            }
                        }
                    }
                }

                cmd_opt = cmd_rx.recv(), if !cmd_closed => {
                    let Some(cmd) = cmd_opt else {
                        cmd_closed = true;
                        continue;
                    };
                    let outbound_json = match cmd {
                        WsControlCommand::Subscribe(topics) => {
                            self.config.subscriptions = topics.clone();
                            serde_json::to_string(&build_outbound_envelope(
                                "subscribe",
                                WsSubscribePayload { topics },
                                None,
                            ))
                        }
                        WsControlCommand::Ack(seq) => serde_json::to_string(&build_outbound_envelope(
                            "ack",
                            WsAckPayload { seq },
                            None,
                        )),
                        WsControlCommand::CancelCommand(command_id) => {
                            serde_json::to_string(&build_outbound_envelope(
                                "command.cancel",
                                WsCommandCancelPayload { command_id },
                                None,
                            ))
                        }
                    };
                    if let Ok(json) = outbound_json {
                        if write.send(Message::text(json)).await.is_err() {
                            return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
                        }
                    }
                }

                maybe_msg = read.next() => {
                    match maybe_msg {
                        Some(Ok(Message::Text(text))) => {
                            match parse_ws_inbound_frame(text.as_str()) {
                                Ok(WsInboundFrame::AuthOk { seq, payload }) => {
                                    if let Some(s) = seq {
                                        self.seq_tracker.record(s);
                                    }
                                    let updated_heartbeat_ms =
                                        payload.heartbeat_interval_ms.max(MIN_HEARTBEAT_INTERVAL_MS);
                                    heartbeat_interval =
                                        time::interval(Duration::from_millis(updated_heartbeat_ms));
                                    heartbeat_interval.set_missed_tick_behavior(time::MissedTickBehavior::Delay);
                                    heartbeat_interval.tick().await;
                                }
                                Ok(WsInboundFrame::Pong { payload }) => {
                                    pong_deadline = None;
                                    let now_ms = Utc::now().timestamp_millis().max(0) as u64;
                                    let rtt_ms = now_ms.saturating_sub(payload.client_time_ms);
                                    let _ = event_tx.send(WsClientEvent::HeartbeatRtt {
                                        rtt_ms,
                                        server_time_ms: payload.server_time_ms,
                                    }).await;
                                }
                                Ok(WsInboundFrame::SyncRequired { seq, payload }) => {
                                    if let Some(s) = seq {
                                        self.seq_tracker.record(s);
                                    }
                                    let _ = event_tx.send(WsClientEvent::SyncRequired { payload }).await;
                                }
                                Ok(WsInboundFrame::ServerShuttingDown { seq, payload }) => {
                                    if let Some(s) = seq {
                                        self.seq_tracker.record(s);
                                    }
                                    let _ = event_tx.send(WsClientEvent::ServerShuttingDown { payload }).await;
                                }
                                Ok(WsInboundFrame::ServerError { correlation_id, error }) => {
                                    let _ = event_tx.send(WsClientEvent::ServerError { correlation_id, error }).await;
                                }
                                Ok(WsInboundFrame::DomainEvent(envelope)) => {
                                    if let Some(s) = envelope.seq {
                                        self.seq_tracker.record(s);
                                    }
                                    let _ = event_tx.send(WsClientEvent::DomainEvent { envelope }).await;
                                }
                                Ok(WsInboundFrame::UnknownEvent { seq, .. }) => {
                                    if let Some(s) = seq {
                                        self.seq_tracker.record(s);
                                    }
                                }
                                Err(err) => {
                                    warn!(error = %err, "failed to parse inbound WS JSON frame; ignoring");
                                }
                            }
                        }
                        Some(Ok(Message::Ping(payload))) => {
                            let _ = write.send(Message::Pong(payload)).await;
                        }
                        Some(Ok(Message::Pong(_))) => {}
                        Some(Ok(Message::Binary(_))) => {
                            debug!("ignoring unexpected binary frame on JSON event socket");
                        }
                        Some(Ok(Message::Frame(_))) => {}
                        Some(Ok(Message::Close(frame))) => {
                            let code = frame.as_ref().map(|f| u16::from(f.code));
                            info!(close_code = ?code, "WebSocket closed by server");
                            return SessionOutcome::CloseAction(classify_close_code(code));
                        }
                        Some(Err(err)) => {
                            warn!(error = %err, "WebSocket stream read error");
                            return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
                        }
                        None => {
                            info!("WebSocket stream ended cleanly (EOF)");
                            return SessionOutcome::CloseAction(CloseCodeAction::Reconnect);
                        }
                    }
                }
            }
        }
    }
}

enum SessionOutcome {
    Shutdown,
    CloseAction(CloseCodeAction),
}

async fn sleep_or_shutdown(delay: Duration, shutdown_rx: &mut watch::Receiver<bool>) -> bool {
    tokio::select! {
        _ = time::sleep(delay) => false,
        res = shutdown_rx.changed() => res.is_err() || *shutdown_rx.borrow(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::contracts::{ErrorCategory, WsReplayStatus, WsShutdownReason, WsSyncRequiredReason};

    #[test]
    fn backoff_progression_and_jitter_bounds_match_spec() {
        let expected_bases = [1_000u64, 2_000, 4_000, 8_000, 16_000, 30_000, 30_000];
        for (attempt, base_ms) in expected_bases.iter().enumerate() {
            let min = compute_backoff_duration(attempt as u32, -1.0);
            let mid = compute_backoff_duration(attempt as u32, 0.0);
            let max = compute_backoff_duration(attempt as u32, 1.0);

            assert_eq!(min, Duration::from_millis((base_ms * 80) / 100));
            assert_eq!(mid, Duration::from_millis(*base_ms));
            assert_eq!(max, Duration::from_millis((base_ms * 120) / 100));
        }

        // Randomized helper always stays within ±20% bounds
        for _ in 0..50 {
            let d = next_backoff_duration(2); // base = 4000ms -> [3200ms, 4800ms]
            assert!(d >= Duration::from_millis(3_200) && d <= Duration::from_millis(4_800));
        }
    }

    #[test]
    fn close_code_classification_matches_websocket_spec() {
        assert_eq!(
            classify_close_code(Some(ws_close_code::AUTH_REQUIRED_OR_TIMEOUT)),
            CloseCodeAction::RefreshAndReconnect
        );
        assert_eq!(
            classify_close_code(Some(ws_close_code::HEARTBEAT_TIMEOUT)),
            CloseCodeAction::Reconnect
        );
        assert_eq!(
            classify_close_code(Some(ws_close_code::SLOW_CONSUMER)),
            CloseCodeAction::Reconnect
        );
        assert_eq!(
            classify_close_code(Some(ws_close_code::CLIENT_REVOKED)),
            CloseCodeAction::TerminalRevoked
        );
        assert_eq!(
            classify_close_code(Some(ws_close_code::PROTOCOL_UNSUPPORTED)),
            CloseCodeAction::TerminalProtocolUnsupported
        );
        assert_eq!(
            classify_close_code(Some(ws_close_code::SERVER_STOPPED_BY_OWNER)),
            CloseCodeAction::PauseOwnerStopped
        );
        assert_eq!(classify_close_code(Some(1006)), CloseCodeAction::Reconnect);
        assert_eq!(classify_close_code(None), CloseCodeAction::Reconnect);
    }

    #[test]
    fn sequence_tracker_preserves_monotonic_resume_from_seq() {
        let mut tracker = SequenceTracker::new(None);
        assert_eq!(tracker.resume_from_seq(), None);

        tracker.record(100);
        assert_eq!(tracker.resume_from_seq(), Some(100));

        // Out-of-order lower sequence number must not regress resume_from_seq
        tracker.record(95);
        assert_eq!(tracker.resume_from_seq(), Some(100));

        tracker.record(105);
        assert_eq!(tracker.resume_from_seq(), Some(105));
    }

    #[test]
    fn parses_ws_error_frame_with_direct_error_body_without_outer_wrapper() {
        let frame = r#"{
            "id": "evt_err_01",
            "type": "error",
            "seq": null,
            "timestamp": "2026-12-10T10:20:00.000Z",
            "correlation_id": "cmd_01",
            "payload": {
                "code": "COMMAND_TIMEOUT",
                "category": "internal",
                "message": "Command timed out after 30000ms.",
                "details": { "timeout_ms": 30000 },
                "retryable": true,
                "retry_after_ms": null,
                "remediation": null,
                "request_id": "req_ws_01",
                "timestamp": "2026-12-10T10:20:00.000Z"
            }
        }"#;

        match parse_ws_inbound_frame(frame).unwrap() {
            WsInboundFrame::ServerError {
                correlation_id,
                error,
            } => {
                assert_eq!(correlation_id.as_deref(), Some("cmd_01"));
                assert_eq!(error.code, "COMMAND_TIMEOUT");
                assert_eq!(error.category, ErrorCategory::Internal);
                assert!(error.retryable);
            }
            other => panic!("expected ServerError, got {other:?}"),
        }
    }

    #[test]
    fn parses_system_events_and_ignores_unknown_event_types_per_postels_law() {
        let auth_ok = r#"{
            "id": "evt_01",
            "type": "auth.ok",
            "seq": 42,
            "timestamp": "2026-12-10T10:20:00.000Z",
            "payload": {
                "device_id": "dev_1",
                "client_id": "cli_1",
                "server_version": "0.1.0",
                "contract_version": "1.0.0",
                "heartbeat_interval_ms": 15000,
                "replay_status": "replayed",
                "replayed_count": 2,
                "extra_minor_field": true
            }
        }"#;
        match parse_ws_inbound_frame(auth_ok).unwrap() {
            WsInboundFrame::AuthOk { seq, payload } => {
                assert_eq!(seq, Some(42));
                assert_eq!(payload.replay_status, WsReplayStatus::Replayed);
                assert_eq!(payload.replayed_count, 2);
            }
            other => panic!("expected AuthOk, got {other:?}"),
        }

        let sync_req = r#"{
            "id": "evt_02",
            "type": "sync.required",
            "seq": 43,
            "timestamp": "2026-12-10T10:20:01.000Z",
            "payload": {
                "reason": "buffer_overflow",
                "domains": ["notifications", "battery"]
            }
        }"#;
        match parse_ws_inbound_frame(sync_req).unwrap() {
            WsInboundFrame::SyncRequired { payload, .. } => {
                assert_eq!(payload.reason, WsSyncRequiredReason::BufferOverflow);
                assert_eq!(payload.domains.len(), 2);
            }
            other => panic!("expected SyncRequired, got {other:?}"),
        }

        let shutdown = r#"{
            "id": "evt_03",
            "type": "server.shutting_down",
            "seq": 44,
            "timestamp": "2026-12-10T10:20:02.000Z",
            "payload": {
                "reason": "owner_kill_switch",
                "reconnect_after_ms": null
            }
        }"#;
        match parse_ws_inbound_frame(shutdown).unwrap() {
            WsInboundFrame::ServerShuttingDown { payload, .. } => {
                assert_eq!(payload.reason, WsShutdownReason::OwnerKillSwitch);
            }
            other => panic!("expected ServerShuttingDown, got {other:?}"),
        }

        // Unknown future minor-version WS event type must NOT error
        let unknown = r#"{
            "id": "evt_future_99",
            "type": "audio.routing_changed",
            "seq": 45,
            "timestamp": "2026-12-10T10:20:03.000Z",
            "payload": { "sink": "bluetooth" }
        }"#;
        match parse_ws_inbound_frame(unknown).unwrap() {
            WsInboundFrame::UnknownEvent { event_type, seq } => {
                assert_eq!(event_type, "audio.routing_changed");
                assert_eq!(seq, Some(45));
            }
            other => panic!("expected UnknownEvent, got {other:?}"),
        }
    }

    #[test]
    fn builds_auth_envelope_with_resume_from_seq() {
        let env = build_ws_auth_envelope(
            "jwt_abc".to_owned(),
            "0.1.0".to_owned(),
            Some(1042),
            Some(all_default_ws_topics()),
        );
        assert_eq!(env.event_type, "auth");
        assert_eq!(env.payload.protocol_version, SYNKRO_CONTRACT_VERSION);
        assert_eq!(env.payload.resume_from_seq, Some(1042));
        assert_eq!(env.payload.subscriptions.as_ref().map(Vec::len), Some(8));
    }
}
