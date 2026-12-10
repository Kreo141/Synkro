//! Synkro Desktop Client — Rust Core Library
//!
//! Architecture modules (see `docs/ARCHITECTURE.md` Section 4):
//! - [`contracts`]: Canonical `contracts-v1.0.0` serde DTOs (Postel's Law compliant)
//! - [`net`]: SPKI-pinned TLS 1.3 HTTP + WSS client (Tasks C-02, C-04)
//! - [`auth`]: Pairing, OS keychain storage, Ed25519 identity & JWT refresh (Tasks C-02, C-03)
//! - [`sync`]: Device profiles, event dispatcher, state cache (Tasks C-04, C-05)
//! - [`transfer`]: Resumable chunked file upload/download queue + SHA-256 (Task C-15)
//! - [`stream`]: SBSP/1 binary TLS `:8444` client framer & telemetry (Task C-07)
//! - [`decoder`]: Hardware/software FFmpeg `libavcodec` decoder (Task C-06)
//! - [`viewport`]: Native `winit` + `wgpu` NV12->RGB mirror window (Tasks C-06, C-08, C-09)

pub mod auth;
pub mod contracts;
pub mod decoder;
pub mod net;
pub mod stream;
pub mod sync;
pub mod transfer;
pub mod viewport;

use std::collections::HashMap;
use std::sync::Arc;

use tokio::sync::{mpsc, watch, RwLock};

use crate::auth::keystore::KeyringCredentialStore;
use crate::auth::manager::AuthManager;
use crate::auth::AuthState;
use crate::contracts::{
    CapabilitiesSnapshot, ClientOs, DeviceStatus, SYNKRO_DEFAULT_API_PORT,
};
use crate::net::http::{SynkroClientError, SynkroHttpClient};
use crate::net::ws::{WsClient, WsClientConfig, WsControlCommand};
use crate::net::DeviceEndpoint;
use crate::sync::{DeviceConnectionState, DeviceProfile, SyncManager};

/// Metadata returned by the Tauri IPC liveness command.
#[derive(Debug, Clone, serde::Serialize)]
pub struct DesktopRuntimeInfo {
    pub app_version: &'static str,
    pub contract_version: &'static str,
    pub sbsp_protocol: &'static str,
    pub native_video_enabled: bool,
}

/// Default desktop client identity suggested to the Pairing Wizard UI (Task C-05).
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct HostDefaults {
    pub client_os: ClientOs,
    pub client_name: String,
}

#[must_use]
pub fn host_defaults() -> HostDefaults {
    let client_os = if cfg!(target_os = "windows") {
        ClientOs::Windows
    } else {
        ClientOs::Linux
    };
    let client_name = std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .ok()
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "synkro-desktop".to_owned());

    HostDefaults {
        client_os,
        client_name,
    }
}

#[must_use]
pub fn runtime_info() -> DesktopRuntimeInfo {
    DesktopRuntimeInfo {
        app_version: env!("CARGO_PKG_VERSION"),
        contract_version: contracts::SYNKRO_CONTRACT_VERSION,
        sbsp_protocol: contracts::SYNKRO_SBSP_PROTOCOL,
        native_video_enabled: cfg!(feature = "native-video"),
    }
}

struct DeviceRuntimeHandle {
    http: Arc<SynkroHttpClient>,
    auth: Arc<AuthManager<SynkroHttpClient, KeyringCredentialStore>>,
    ws_cmd_tx: Option<mpsc::Sender<WsControlCommand>>,
    ws_shutdown_tx: Option<watch::Sender<bool>>,
}

/// Shared application state managing paired devices, auth managers, and WebSocket event loops.
pub struct DesktopAppState {
    pub sync: SyncManager,
    store: Arc<KeyringCredentialStore>,
    devices: RwLock<HashMap<String, DeviceRuntimeHandle>>,
}

impl Default for DesktopAppState {
    fn default() -> Self {
        Self::new()
    }
}

impl DesktopAppState {
    #[must_use]
    pub fn new() -> Self {
        Self {
            sync: SyncManager::new(),
            store: Arc::new(KeyringCredentialStore::default()),
            devices: RwLock::new(HashMap::new()),
        }
    }

    pub async fn pair_device(
        &self,
        host: String,
        api_port: Option<u16>,
        spki_sha256_pin: String,
        pairing_code: String,
        client_name: String,
        client_os: ClientOs,
    ) -> Result<DeviceProfile, SynkroClientError> {
        let mut endpoint = DeviceEndpoint::new(host.clone(), spki_sha256_pin.clone());
        endpoint.api_port = api_port.unwrap_or(SYNKRO_DEFAULT_API_PORT);

        let http = Arc::new(SynkroHttpClient::new(endpoint)?);
        let auth = Arc::new(AuthManager::new(Arc::clone(&http), Arc::clone(&self.store)));
        let resp = auth
            .pair_device(&pairing_code, &client_name, client_os)
            .await?;

        let profile = DeviceProfile {
            device_id: resp.device_id.clone(),
            device_name: resp.device_name,
            client_id: resp.client_id,
            tailscale_host: host,
            optional_lan_ip: None,
            spki_sha256_pin: resp.spki_sha256,
            connection_state: DeviceConnectionState::Disconnected,
            last_rtt_ms: None,
            last_seen_seq: None,
            last_status: None,
            last_capabilities: None,
        };

        self.sync.upsert_profile(profile.clone()).await;
        self.devices.write().await.insert(
            resp.device_id,
            DeviceRuntimeHandle {
                http,
                auth,
                ws_cmd_tx: None,
                ws_shutdown_tx: None,
            },
        );
        Ok(profile)
    }

    pub async fn auth_state(&self, device_id: &str) -> AuthState {
        let auth = {
            let guard = self.devices.read().await;
            guard.get(device_id).map(|h| Arc::clone(&h.auth))
        };
        match auth {
            Some(a) => a.auth_state().await,
            None => AuthState::Unpaired,
        }
    }

    pub async fn fetch_device_status(
        &self,
        device_id: &str,
    ) -> Result<DeviceStatus, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let status = auth
            .execute_with_auth(|token| {
                let client = Arc::clone(&http);
                async move { client.device_status(&token).await }
            })
            .await?;
        self.sync
            .update_device_status(device_id, status.clone())
            .await;
        Ok(status)
    }

    pub async fn fetch_device_capabilities(
        &self,
        device_id: &str,
    ) -> Result<CapabilitiesSnapshot, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let caps = auth
            .execute_with_auth(|token| {
                let client = Arc::clone(&http);
                async move { client.capabilities(&token).await }
            })
            .await?;
        self.sync
            .update_capabilities(device_id, caps.clone())
            .await;
        Ok(caps)
    }

    pub async fn connect_device_events(&self, device_id: &str) -> Result<(), SynkroClientError> {
        let mut devices = self.devices.write().await;
        let handle = devices
            .get_mut(device_id)
            .ok_or_else(|| SynkroClientError::Auth(format!("unknown device_id: {device_id}")))?;

        // Shut down any previous WS session before starting a fresh one
        if let Some(prev_shutdown) = handle.ws_shutdown_tx.take() {
            let _ = prev_shutdown.send(true);
        }

        let initial_seq = self
            .sync
            .get_profile(device_id)
            .await
            .and_then(|p| p.last_seen_seq);

        let mut ws_cfg = WsClientConfig::new(handle.http.endpoint().clone());
        ws_cfg.initial_resume_from_seq = initial_seq;

        let ws_client = WsClient::new(ws_cfg, Arc::clone(&handle.auth));
        let (event_tx, mut event_rx) = mpsc::channel(128);
        let (cmd_tx, cmd_rx) = mpsc::channel(32);
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        handle.ws_cmd_tx = Some(cmd_tx);
        handle.ws_shutdown_tx = Some(shutdown_tx);

        let sync = self.sync.clone();
        let dev_id = device_id.to_owned();
        tokio::spawn(async move {
            while let Some(event) = event_rx.recv().await {
                sync.handle_ws_event(&dev_id, event).await;
            }
        });

        tokio::spawn(async move {
            ws_client.run(event_tx, cmd_rx, shutdown_rx).await;
        });

        Ok(())
    }

    pub async fn disconnect_device_events(&self, device_id: &str) -> Result<(), SynkroClientError> {
        let mut devices = self.devices.write().await;
        let handle = devices
            .get_mut(device_id)
            .ok_or_else(|| SynkroClientError::Auth(format!("unknown device_id: {device_id}")))?;
        if let Some(shutdown_tx) = handle.ws_shutdown_tx.take() {
            let _ = shutdown_tx.send(true);
        }
        handle.ws_cmd_tx = None;
        Ok(())
    }

    pub async fn revoke_device(&self, device_id: &str) -> Result<(), SynkroClientError> {
        let _ = self.disconnect_device_events(device_id).await;
        let (_, auth) = self.require_device_handles(device_id).await?;
        auth.revoke_self().await?;
        self.devices.write().await.remove(device_id);
        self.sync.remove_profile(device_id).await;
        Ok(())
    }

    async fn require_device_handles(
        &self,
        device_id: &str,
    ) -> Result<
        (
            Arc<SynkroHttpClient>,
            Arc<AuthManager<SynkroHttpClient, KeyringCredentialStore>>,
        ),
        SynkroClientError,
    > {
        let guard = self.devices.read().await;
        let handle = guard
            .get(device_id)
            .ok_or_else(|| SynkroClientError::Auth(format!("unknown device_id: {device_id}")))?;
        Ok((Arc::clone(&handle.http), Arc::clone(&handle.auth)))
    }
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
fn get_desktop_runtime_info() -> DesktopRuntimeInfo {
    runtime_info()
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
fn get_host_defaults() -> HostDefaults {
    host_defaults()
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn list_device_profiles(
    state: tauri::State<'_, DesktopAppState>,
) -> Result<Vec<DeviceProfile>, String> {
    Ok(state.sync.list_profiles().await)
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn get_device_auth_state(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<AuthState, String> {
    Ok(state.auth_state(&device_id).await)
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn fetch_device_health(
    host: String,
    api_port: Option<u16>,
    spki_sha256_pin: String,
) -> Result<contracts::HealthResponse, String> {
    let mut endpoint = DeviceEndpoint::new(host, spki_sha256_pin);
    endpoint.api_port = api_port.unwrap_or(SYNKRO_DEFAULT_API_PORT);
    let client = SynkroHttpClient::new(endpoint).map_err(|e| e.to_string())?;
    client.health().await.map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn pair_device(
    state: tauri::State<'_, DesktopAppState>,
    host: String,
    api_port: Option<u16>,
    spki_sha256_pin: String,
    pairing_code: String,
    client_name: String,
    client_os: ClientOs,
) -> Result<DeviceProfile, String> {
    state
        .pair_device(
            host,
            api_port,
            spki_sha256_pin,
            pairing_code,
            client_name,
            client_os,
        )
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn fetch_device_status(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<DeviceStatus, String> {
    state
        .fetch_device_status(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn fetch_device_capabilities(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<CapabilitiesSnapshot, String> {
    state
        .fetch_device_capabilities(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn connect_device_events(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<(), String> {
    state
        .connect_device_events(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn disconnect_device_events(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<(), String> {
    state
        .disconnect_device_events(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn revoke_device(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<(), String> {
    state
        .revoke_device(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    use tauri::Manager as _;

    let _ = tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "synkro_desktop_lib=info".into()),
        )
        .try_init();

    tauri::Builder::default()
        .manage(DesktopAppState::new())
        .setup(|app| {
            let state = app.state::<DesktopAppState>();
            state.sync.spawn_tauri_event_bridge(app.handle().clone());
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_desktop_runtime_info,
            get_host_defaults,
            list_device_profiles,
            get_device_auth_state,
            fetch_device_health,
            pair_device,
            fetch_device_status,
            fetch_device_capabilities,
            connect_device_events,
            disconnect_device_events,
            revoke_device,
        ])
        .run(tauri::generate_context!())
        .expect("error while running Synkro Desktop Tauri application");
}
