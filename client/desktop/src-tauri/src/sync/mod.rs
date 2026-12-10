//! Device profiles, WebSocket event dispatcher, state cache, and Tauri IPC bridge (Task C-04).

use std::collections::HashMap;
use std::sync::Arc;

use serde::Serialize;
use tokio::sync::{broadcast, RwLock};
use tracing::{debug, warn};

use crate::contracts::{CapabilitiesSnapshot, DeviceStatus};
use crate::net::ws::WsClientEvent;

/// Tauri frontend event channel name used for real-time Synkro events.
pub const TAURI_SYNKRO_EVENT_CHANNEL: &str = "synkro://device-event";

/// Live connection state summary for a paired device.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum DeviceConnectionState {
    Disconnected,
    Connecting,
    Connected,
    Reconnecting,
    Revoked,
    OwnerStopped,
}

/// Non-secret metadata & cached snapshots stored per paired Android device.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct DeviceProfile {
    pub device_id: String,
    pub device_name: String,
    pub client_id: String,
    pub tailscale_host: String,
    pub optional_lan_ip: Option<String>,
    pub spki_sha256_pin: String,
    pub connection_state: DeviceConnectionState,
    pub last_rtt_ms: Option<u64>,
    pub last_seen_seq: Option<u64>,
    pub last_status: Option<DeviceStatus>,
    pub last_capabilities: Option<CapabilitiesSnapshot>,
}

/// Envelope forwarded to subscribers and the Tauri frontend (`TAURI_SYNKRO_EVENT_CHANNEL`).
#[derive(Debug, Clone, Serialize)]
pub struct DeviceEventEnvelope {
    pub device_id: String,
    pub event: WsClientEvent,
}

/// Coordinates device profile caches, sequence tracking, capability updates,
/// and event fan-out to internal subscribers and Tauri WebView listeners.
#[derive(Clone)]
pub struct SyncManager {
    profiles: Arc<RwLock<HashMap<String, DeviceProfile>>>,
    event_tx: broadcast::Sender<DeviceEventEnvelope>,
}

impl Default for SyncManager {
    fn default() -> Self {
        Self::new()
    }
}

impl SyncManager {
    #[must_use]
    pub fn new() -> Self {
        let (event_tx, _) = broadcast::channel(256);
        Self {
            profiles: Arc::new(RwLock::new(HashMap::new())),
            event_tx,
        }
    }

    pub fn subscribe(&self) -> broadcast::Receiver<DeviceEventEnvelope> {
        self.event_tx.subscribe()
    }

    pub async fn upsert_profile(&self, profile: DeviceProfile) {
        let mut guard = self.profiles.write().await;
        guard.insert(profile.device_id.clone(), profile);
    }

    pub async fn remove_profile(&self, device_id: &str) -> Option<DeviceProfile> {
        let mut guard = self.profiles.write().await;
        guard.remove(device_id)
    }

    pub async fn get_profile(&self, device_id: &str) -> Option<DeviceProfile> {
        self.profiles.read().await.get(device_id).cloned()
    }

    pub async fn list_profiles(&self) -> Vec<DeviceProfile> {
        self.profiles.read().await.values().cloned().collect()
    }

    pub async fn update_device_status(&self, device_id: &str, status: DeviceStatus) {
        if let Some(profile) = self.profiles.write().await.get_mut(device_id) {
            profile.last_status = Some(status);
        }
    }

    pub async fn update_capabilities(&self, device_id: &str, capabilities: CapabilitiesSnapshot) {
        if let Some(profile) = self.profiles.write().await.get_mut(device_id) {
            profile.last_capabilities = Some(capabilities);
        }
    }

    /// Processes an incoming [`WsClientEvent`] for `device_id`, updating cached profile state
    /// (`connection_state`, `last_rtt_ms`, `last_seen_seq`, `last_capabilities`) and broadcasting
    /// the event to subscribers.
    pub async fn handle_ws_event(&self, device_id: &str, event: WsClientEvent) {
        {
            let mut profiles = self.profiles.write().await;
            if let Some(profile) = profiles.get_mut(device_id) {
                match &event {
                    WsClientEvent::Connected { .. } => {
                        profile.connection_state = DeviceConnectionState::Connected;
                    }
                    WsClientEvent::Disconnected { will_reconnect, .. } => {
                        profile.connection_state = if *will_reconnect {
                            DeviceConnectionState::Reconnecting
                        } else {
                            DeviceConnectionState::Disconnected
                        };
                    }
                    WsClientEvent::HeartbeatRtt { rtt_ms, .. } => {
                        profile.last_rtt_ms = Some(*rtt_ms);
                    }
                    WsClientEvent::DomainEvent { envelope } => {
                        if let Some(seq) = envelope.seq {
                            match profile.last_seen_seq {
                                Some(cur) if seq <= cur => {}
                                _ => profile.last_seen_seq = Some(seq),
                            }
                        }
                        if envelope.event_type == "capability.changed" {
                            match serde_json::from_value::<CapabilitiesSnapshot>(
                                envelope.payload.clone(),
                            ) {
                                Ok(caps) => {
                                    profile.last_capabilities = Some(caps);
                                    debug!(device_id, "updated cached CapabilitiesSnapshot from WS");
                                }
                                Err(err) => {
                                    warn!(
                                        device_id,
                                        error = %err,
                                        "failed to decode capability.changed payload"
                                    );
                                }
                            }
                        }
                    }
                    WsClientEvent::Stopped { reason } => {
                        profile.connection_state = match reason {
                            crate::net::ws::WsStopReason::ClientRevoked => {
                                DeviceConnectionState::Revoked
                            }
                            crate::net::ws::WsStopReason::OwnerStoppedServer => {
                                DeviceConnectionState::OwnerStopped
                            }
                            _ => DeviceConnectionState::Disconnected,
                        };
                    }
                    WsClientEvent::SyncRequired { .. }
                    | WsClientEvent::ServerShuttingDown { .. }
                    | WsClientEvent::ServerError { .. } => {}
                }
            }
        }

        let _ = self.event_tx.send(DeviceEventEnvelope {
            device_id: device_id.to_owned(),
            event,
        });
    }

    /// Bridges [`SyncManager`] events to the Tauri v2 WebView frontend (`TAURI_SYNKRO_EVENT_CHANNEL`).
    #[cfg(feature = "desktop-shell")]
    pub fn spawn_tauri_event_bridge(&self, app_handle: tauri::AppHandle) {
        use tauri::Emitter as _;
        let mut rx = self.subscribe();
        tauri::async_runtime::spawn(async move {
            loop {
                match rx.recv().await {
                    Ok(envelope) => {
                        if let Err(err) = app_handle.emit(TAURI_SYNKRO_EVENT_CHANNEL, envelope) {
                            warn!(error = %err, "failed to emit Synkro event to Tauri WebView");
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(skipped)) => {
                        warn!(skipped, "Tauri event bridge lagged behind broadcast buffer");
                    }
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::contracts::{WsAuthOkPayload, WsEnvelope, WsReplayStatus};

    #[tokio::test]
    async fn sync_manager_tracks_connection_rtt_seq_and_capability_updates() {
        let sync = SyncManager::new();
        let mut rx = sync.subscribe();

        sync.upsert_profile(DeviceProfile {
            device_id: "dev_01".to_owned(),
            device_name: "Pixel 9 Pro".to_owned(),
            client_id: "cli_01".to_owned(),
            tailscale_host: "pixel9.tailnet.ts.net".to_owned(),
            optional_lan_ip: None,
            spki_sha256_pin: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU".to_owned(),
            connection_state: DeviceConnectionState::Disconnected,
            last_rtt_ms: None,
            last_seen_seq: None,
            last_status: None,
            last_capabilities: None,
        })
        .await;

        sync.handle_ws_event(
            "dev_01",
            WsClientEvent::Connected {
                auth_ok: WsAuthOkPayload {
                    device_id: "dev_01".to_owned(),
                    client_id: "cli_01".to_owned(),
                    server_version: "0.1.0".to_owned(),
                    contract_version: "1.0.0".to_owned(),
                    heartbeat_interval_ms: 15_000,
                    replay_status: WsReplayStatus::None,
                    replayed_count: 0,
                },
            },
        )
        .await;

        sync.handle_ws_event(
            "dev_01",
            WsClientEvent::HeartbeatRtt {
                rtt_ms: 18,
                server_time_ms: 1_765_361_730_000,
            },
        )
        .await;

        sync.handle_ws_event(
            "dev_01",
            WsClientEvent::DomainEvent {
                envelope: WsEnvelope {
                    id: "evt_1".to_owned(),
                    event_type: "battery.changed".to_owned(),
                    seq: Some(77),
                    timestamp: "2026-12-10T10:20:00.000Z".to_owned(),
                    correlation_id: None,
                    payload: serde_json::json!({ "level_percent": 80 }),
                },
            },
        )
        .await;

        let profile = sync.get_profile("dev_01").await.unwrap();
        assert_eq!(profile.connection_state, DeviceConnectionState::Connected);
        assert_eq!(profile.last_rtt_ms, Some(18));
        assert_eq!(profile.last_seen_seq, Some(77));

        let first = rx.recv().await.unwrap();
        assert_eq!(first.device_id, "dev_01");
    }

    #[tokio::test]
    async fn sync_manager_updates_capabilities_and_handles_revoked_stopped_and_resync() {
        let sync = SyncManager::new();
        let mut rx = sync.subscribe();

        sync.upsert_profile(DeviceProfile {
            device_id: "dev_02".to_owned(),
            device_name: "Pixel 9".to_owned(),
            client_id: "cli_02".to_owned(),
            tailscale_host: "pixel9.tailnet.ts.net".to_owned(),
            optional_lan_ip: None,
            spki_sha256_pin: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU".to_owned(),
            connection_state: DeviceConnectionState::Connected,
            last_rtt_ms: None,
            last_seen_seq: Some(10),
            last_status: None,
            last_capabilities: None,
        })
        .await;

        let caps_path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../../shared/fixtures/json/valid/device-capabilities.json");
        let caps_json: serde_json::Value =
            serde_json::from_str(&std::fs::read_to_string(caps_path).unwrap()).unwrap();

        sync.handle_ws_event(
            "dev_02",
            WsClientEvent::DomainEvent {
                envelope: WsEnvelope {
                    id: "evt_cap_1".to_owned(),
                    event_type: "capability.changed".to_owned(),
                    seq: Some(11),
                    timestamp: "2026-12-10T10:20:00.000Z".to_owned(),
                    correlation_id: None,
                    payload: caps_json,
                },
            },
        )
        .await;

        let after_cap = sync.get_profile("dev_02").await.unwrap();
        assert!(after_cap.last_capabilities.is_some());
        assert_eq!(after_cap.last_seen_seq, Some(11));

        sync.handle_ws_event(
            "dev_02",
            WsClientEvent::SyncRequired {
                payload: crate::contracts::WsSyncRequiredPayload {
                    reason: crate::contracts::WsSyncRequiredReason::BufferOverflow,
                    domains: vec![crate::contracts::WsTopic::Capabilities],
                },
            },
        )
        .await;

        sync.handle_ws_event(
            "dev_02",
            WsClientEvent::Stopped {
                reason: crate::net::ws::WsStopReason::OwnerStoppedServer,
            },
        )
        .await;
        assert_eq!(
            sync.get_profile("dev_02").await.unwrap().connection_state,
            DeviceConnectionState::OwnerStopped
        );

        sync.handle_ws_event(
            "dev_02",
            WsClientEvent::Stopped {
                reason: crate::net::ws::WsStopReason::ClientRevoked,
            },
        )
        .await;
        assert_eq!(
            sync.get_profile("dev_02").await.unwrap().connection_state,
            DeviceConnectionState::Revoked
        );

        // Verify broadcast delivered all 4 events in order
        assert!(matches!(
            rx.recv().await.unwrap().event,
            WsClientEvent::DomainEvent { .. }
        ));
        assert!(matches!(
            rx.recv().await.unwrap().event,
            WsClientEvent::SyncRequired { .. }
        ));
        assert!(matches!(
            rx.recv().await.unwrap().event,
            WsClientEvent::Stopped {
                reason: crate::net::ws::WsStopReason::OwnerStoppedServer
            }
        ));
        assert!(matches!(
            rx.recv().await.unwrap().event,
            WsClientEvent::Stopped {
                reason: crate::net::ws::WsStopReason::ClientRevoked
            }
        ));
    }
}
