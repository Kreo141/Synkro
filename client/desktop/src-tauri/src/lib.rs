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
pub mod mirror;
pub mod net;
pub mod stream;
pub mod sync;
pub mod transfer;
pub mod viewport;

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Arc;

use base64::Engine as _;
use tokio::sync::{mpsc, watch, RwLock};

use crate::auth::keystore::{CredentialStore, KeyringCredentialStore};
use crate::auth::manager::AuthManager;
use crate::auth::AuthState;
use crate::contracts::{
    BatteryConfig, BatteryStatus, CapabilitiesSnapshot, ClientOs, CommandCatalogResponse,
    CommandJob, ConnectivityStatus, CreateStreamSessionRequest, DeviceStatus,
    ExecuteCommandRequest, FileEntry, FileListResponse, LocationAccuracyMode, LocationConfig,
    LocationFix, LocationHistoryResponse, MkdirRequest, MoveFileRequest,
    NotificationActionRequest, NotificationListResponse, RadioToggleRequest, SendSmsRequest,
    SendSmsResponse, SmsConversationListResponse, SmsMessageListResponse,
    SmsSubscriptionListResponse, StorageRootListResponse, StreamSessionResponse,
    UpdateLocationConfigRequest, SYNKRO_DEFAULT_API_PORT,
};
use crate::mirror::{MirrorSessionManager, MirrorStartResult};
use crate::net::http::{SynkroClientError, SynkroHttpClient};
use crate::net::ws::{WsClient, WsClientConfig, WsControlCommand};
use crate::net::DeviceEndpoint;
use crate::sync::{DeviceConnectionState, DeviceProfile, SyncManager};
use crate::transfer::{TransferItem, TransferQueueManager};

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

const MAX_ICON_CACHE_ENTRIES: usize = 256;

/// Shared application state managing paired devices, auth managers, WebSocket event loops,
/// cached notification package icons, and the native mirror subprocess controller.
pub struct DesktopAppState {
    pub sync: SyncManager,
    pub mirror: MirrorSessionManager,
    pub transfers: Arc<TransferQueueManager>,
    store: Arc<KeyringCredentialStore>,
    devices: RwLock<HashMap<String, DeviceRuntimeHandle>>,
    icon_cache: RwLock<HashMap<(String, String), String>>,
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
            mirror: MirrorSessionManager::new(),
            transfers: Arc::new(TransferQueueManager::default()),
            store: Arc::new(KeyringCredentialStore::default()),
            devices: RwLock::new(HashMap::new()),
            icon_cache: RwLock::new(HashMap::new()),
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
        self.clear_device_icon_cache(device_id).await;
        Ok(())
    }

    /// Removes a stale or duplicate device profile locally (disconnecting WS and deleting OS keychain
    /// credentials) without requiring the remote Android server to be reachable.
    pub async fn remove_local_device_profile(&self, device_id: &str) {
        let _ = self.disconnect_device_events(device_id).await;
        self.devices.write().await.remove(device_id);
        self.sync.remove_profile(device_id).await;
        self.clear_device_icon_cache(device_id).await;
        let _ = self.store.delete(device_id);
    }

    async fn clear_device_icon_cache(&self, device_id: &str) {
        self.icon_cache
            .write()
            .await
            .retain(|(dev_id, _), _| dev_id != device_id);
    }

    // -----------------------------------------------------------------------
    // Milestone 3 — Notifications, Battery & Connectivity (`C-11`, `C-12`)
    // -----------------------------------------------------------------------

    pub async fn list_notifications(
        &self,
        device_id: &str,
        include_ongoing: bool,
    ) -> Result<NotificationListResponse, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            async move { client.list_notifications(&token, include_ongoing).await }
        })
        .await
    }

    pub async fn dismiss_notification(
        &self,
        device_id: &str,
        notification_key: &str,
    ) -> Result<(), SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let key = notification_key.to_owned();
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let key = key.clone();
            async move { client.dismiss_notification(&token, &key).await }
        })
        .await
    }

    pub async fn dismiss_all_notifications(&self, device_id: &str) -> Result<(), SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            async move { client.dismiss_all_notifications(&token).await }
        })
        .await
    }

    pub async fn invoke_notification_action(
        &self,
        device_id: &str,
        notification_key: &str,
        action_id: &str,
        reply_text: Option<String>,
    ) -> Result<(), SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let key = notification_key.to_owned();
        let action = action_id.to_owned();
        let req = reply_text.map(|text| NotificationActionRequest {
            reply_text: Some(text),
        });
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let key = key.clone();
            let action = action.clone();
            let req = req.clone();
            async move {
                client
                    .invoke_notification_action(&token, &key, &action, req.as_ref())
                    .await
            }
        })
        .await
    }

    pub async fn fetch_notification_icon(
        &self,
        device_id: &str,
        package_name: &str,
    ) -> Result<String, SynkroClientError> {
        let cache_key = (device_id.to_owned(), package_name.to_owned());
        if let Some(cached) = self.icon_cache.read().await.get(&cache_key).cloned() {
            return Ok(cached);
        }

        let (http, auth) = self.require_device_handles(device_id).await?;
        let pkg = package_name.to_owned();
        let png_bytes = auth
            .execute_with_auth(|token| {
                let client = Arc::clone(&http);
                let pkg = pkg.clone();
                async move { client.fetch_notification_icon(&token, &pkg).await }
            })
            .await?;

        let data_url = format!(
            "data:image/png;base64,{}",
            base64::engine::general_purpose::STANDARD.encode(&png_bytes)
        );

        let mut cache = self.icon_cache.write().await;
        if cache.len() >= MAX_ICON_CACHE_ENTRIES {
            cache.clear();
        }
        cache.insert(cache_key, data_url.clone());
        Ok(data_url)
    }

    pub async fn get_battery(&self, device_id: &str) -> Result<BatteryStatus, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            async move { client.get_battery(&token).await }
        })
        .await
    }

    pub async fn get_battery_config(
        &self,
        device_id: &str,
    ) -> Result<BatteryConfig, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            async move { client.get_battery_config(&token).await }
        })
        .await
    }

    pub async fn update_battery_config(
        &self,
        device_id: &str,
        config: BatteryConfig,
    ) -> Result<BatteryConfig, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let cfg = config.clone();
            async move { client.update_battery_config(&token, &cfg).await }
        })
        .await
    }

    pub async fn get_connectivity(
        &self,
        device_id: &str,
    ) -> Result<ConnectivityStatus, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            async move { client.get_connectivity(&token).await }
        })
        .await
    }

    pub async fn toggle_radio(
        &self,
        device_id: &str,
        request: RadioToggleRequest,
    ) -> Result<ConnectivityStatus, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let req = request.clone();
            async move { client.toggle_radio(&token, &req).await }
        })
        .await
    }

    pub async fn list_sms_conversations(
        &self,
        device_id: &str,
        limit: Option<u32>,
        cursor: Option<String>,
    ) -> Result<SmsConversationListResponse, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let cursor_ref = cursor.clone();
            async move {
                client
                    .list_sms_conversations(&token, limit, cursor_ref.as_deref())
                    .await
            }
        })
        .await
    }

    pub async fn list_sms_messages(
        &self,
        device_id: &str,
        thread_id: &str,
        limit: Option<u32>,
        cursor: Option<String>,
    ) -> Result<SmsMessageListResponse, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let thread = thread_id.to_owned();
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let t = thread.clone();
            let cursor_ref = cursor.clone();
            async move {
                client
                    .list_sms_messages(&token, &t, limit, cursor_ref.as_deref())
                    .await
            }
        })
        .await
    }

    pub async fn send_sms(
        &self,
        device_id: &str,
        request: SendSmsRequest,
    ) -> Result<SendSmsResponse, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let req = request.clone();
            async move { client.send_sms(&token, &req).await }
        })
        .await
    }

    pub async fn list_sms_subscriptions(
        &self,
        device_id: &str,
    ) -> Result<SmsSubscriptionListResponse, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            async move { client.list_sms_subscriptions(&token).await }
        })
        .await
    }

    pub async fn get_current_location(
        &self,
        device_id: &str,
        accuracy: Option<LocationAccuracyMode>,
        timeout_ms: Option<u32>,
        max_age_ms: Option<u64>,
    ) -> Result<LocationFix, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let acc = accuracy.clone();
            async move {
                client
                    .get_current_location(&token, acc.as_ref(), timeout_ms, max_age_ms)
                    .await
            }
        })
        .await
    }

    pub async fn get_location_config(
        &self,
        device_id: &str,
    ) -> Result<LocationConfig, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            async move { client.get_location_config(&token).await }
        })
        .await
    }

    pub async fn update_location_config(
        &self,
        device_id: &str,
        request: UpdateLocationConfigRequest,
    ) -> Result<LocationConfig, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let req = request.clone();
            async move { client.update_location_config(&token, &req).await }
        })
        .await
    }

    pub async fn get_location_history(
        &self,
        device_id: &str,
        since: Option<String>,
        limit: Option<u32>,
        cursor: Option<String>,
    ) -> Result<LocationHistoryResponse, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let since_ref = since.clone();
            let cursor_ref = cursor.clone();
            async move {
                client
                    .get_location_history(&token, since_ref.as_deref(), limit, cursor_ref.as_deref())
                    .await
            }
        })
        .await
    }

    // -----------------------------------------------------------------------
    // Milestone 5 — Resumable File Management & Remote Commands (`C-15`, `C-16`, `C-17`)
    // -----------------------------------------------------------------------

    pub async fn list_storage_roots(
        &self,
        device_id: &str,
    ) -> Result<StorageRootListResponse, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            async move { client.list_storage_roots(&token).await }
        })
        .await
    }

    pub async fn list_files(
        &self,
        device_id: &str,
        root_id: &str,
        remote_path: &str,
        limit: Option<u32>,
        cursor: Option<String>,
        sort: Option<String>,
    ) -> Result<FileListResponse, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let root = root_id.to_owned();
        let path = remote_path.to_owned();
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let root = root.clone();
            let path = path.clone();
            let cursor_ref = cursor.clone();
            let sort_ref = sort.clone();
            async move {
                client
                    .list_files(
                        &token,
                        &root,
                        &path,
                        limit,
                        cursor_ref.as_deref(),
                        sort_ref.as_deref(),
                    )
                    .await
            }
        })
        .await
    }

    pub async fn stat_file(
        &self,
        device_id: &str,
        root_id: &str,
        remote_path: &str,
        compute_sha256: bool,
    ) -> Result<FileEntry, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let root = root_id.to_owned();
        let path = remote_path.to_owned();
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let root = root.clone();
            let path = path.clone();
            async move { client.stat_file(&token, &root, &path, compute_sha256).await }
        })
        .await
    }

    pub async fn create_directory(
        &self,
        device_id: &str,
        request: MkdirRequest,
    ) -> Result<FileEntry, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let req = request.clone();
            async move { client.create_directory(&token, &req).await }
        })
        .await
    }

    pub async fn move_file(
        &self,
        device_id: &str,
        request: MoveFileRequest,
    ) -> Result<FileEntry, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let req = request.clone();
            async move { client.move_file(&token, &req).await }
        })
        .await
    }

    pub async fn delete_file(
        &self,
        device_id: &str,
        root_id: &str,
        remote_path: &str,
        recursive: bool,
    ) -> Result<(), SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let root = root_id.to_owned();
        let path = remote_path.to_owned();
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let root = root.clone();
            let path = path.clone();
            async move { client.delete_file(&token, &root, &path, recursive).await }
        })
        .await
    }

    pub async fn enqueue_file_upload(
        &self,
        device_id: &str,
        root_id: String,
        remote_path: String,
        local_path: String,
        overwrite: bool,
    ) -> Result<TransferItem, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        self.transfers
            .enqueue_upload(
                device_id.to_owned(),
                http,
                auth,
                root_id,
                remote_path,
                PathBuf::from(local_path),
                overwrite,
            )
            .await
    }

    pub async fn enqueue_file_download(
        &self,
        device_id: &str,
        root_id: String,
        remote_path: String,
        local_path: String,
    ) -> Result<TransferItem, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        self.transfers
            .enqueue_download(
                device_id.to_owned(),
                http,
                auth,
                root_id,
                remote_path,
                PathBuf::from(local_path),
            )
            .await
    }

    pub async fn list_file_transfers(&self, device_id: Option<&str>) -> Vec<TransferItem> {
        self.transfers.list_transfers(device_id).await
    }

    pub async fn pause_file_transfer(
        &self,
        transfer_id: &str,
    ) -> Result<TransferItem, SynkroClientError> {
        self.transfers.pause_transfer(transfer_id).await
    }

    pub async fn resume_file_transfer(
        &self,
        transfer_id: &str,
    ) -> Result<TransferItem, SynkroClientError> {
        let existing = self
            .transfers
            .get_transfer(transfer_id)
            .await
            .ok_or_else(|| {
                SynkroClientError::Transport(format!("unknown transfer_id: {transfer_id}"))
            })?;
        let (http, auth) = self.require_device_handles(&existing.device_id).await?;
        self.transfers
            .resume_transfer(transfer_id, http, auth)
            .await
    }

    pub async fn cancel_file_transfer(
        &self,
        transfer_id: &str,
    ) -> Result<TransferItem, SynkroClientError> {
        let device_id = self
            .transfers
            .get_transfer(transfer_id)
            .await
            .map(|t| t.device_id);
        let (http, auth) = match device_id {
            Some(ref d) => match self.require_device_handles(d).await {
                Ok((h, a)) => (Some(h), Some(a)),
                Err(_) => (None, None),
            },
            None => (None, None),
        };
        self.transfers
            .cancel_transfer(transfer_id, http, auth)
            .await
    }

    pub async fn get_command_catalog(
        &self,
        device_id: &str,
    ) -> Result<CommandCatalogResponse, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            async move { client.get_command_catalog(&token).await }
        })
        .await
    }

    pub async fn execute_command(
        &self,
        device_id: &str,
        request: ExecuteCommandRequest,
    ) -> Result<CommandJob, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let req = request.clone();
            async move { client.execute_command(&token, &req).await }
        })
        .await
    }

    pub async fn get_command_job(
        &self,
        device_id: &str,
        command_id: &str,
    ) -> Result<CommandJob, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let cid = command_id.to_owned();
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let cid = cid.clone();
            async move { client.get_command_job(&token, &cid).await }
        })
        .await
    }

    pub async fn cancel_command_job(
        &self,
        device_id: &str,
        command_id: &str,
    ) -> Result<(), SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let cid = command_id.to_owned();
        auth.execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let cid = cid.clone();
            async move { client.cancel_command_job(&token, &cid).await }
        })
        .await
    }

    pub async fn start_mirror_session(
        &self,
        device_id: &str,
        req: CreateStreamSessionRequest,
    ) -> Result<MirrorStartResult, SynkroClientError> {
        let (http, auth) = self.require_device_handles(device_id).await?;
        let device_name = self
            .sync
            .get_profile(device_id)
            .await
            .map(|p| p.device_name)
            .unwrap_or_else(|| device_id.to_owned());
        self.mirror
            .start_mirror_session(device_id.to_owned(), device_name, http, auth, req, self.sync.subscribe())
            .await
    }

    pub async fn stop_mirror_session(&self) -> Result<(), SynkroClientError> {
        self.mirror.stop_mirror_session().await
    }

    pub async fn send_mirror_global_action(&self, action_id: u8) -> Result<(), SynkroClientError> {
        self.mirror.send_global_action(action_id).await
    }

    pub async fn send_mirror_clipboard(
        &self,
        text: String,
        paste_immediately: bool,
    ) -> Result<(), SynkroClientError> {
        self.mirror.send_clipboard(text, paste_immediately).await
    }

    pub async fn send_mirror_text(&self, text: String) -> Result<(), SynkroClientError> {
        self.mirror.send_text(text).await
    }

    pub async fn request_mirror_keyframe(&self) -> Result<(), SynkroClientError> {
        self.mirror.request_keyframe().await
    }

    pub async fn set_mirror_screen_off(
        &self,
        turn_screen_off: bool,
    ) -> Result<StreamSessionResponse, SynkroClientError> {
        self.mirror.set_screen_off(turn_screen_off).await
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
#[tauri::command]
async fn remove_local_device_profile(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<(), String> {
    state.remove_local_device_profile(&device_id).await;
    Ok(())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn start_mirror_session(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    request: Option<CreateStreamSessionRequest>,
) -> Result<MirrorStartResult, String> {
    state
        .start_mirror_session(&device_id, request.unwrap_or_default())
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn stop_mirror_session(state: tauri::State<'_, DesktopAppState>) -> Result<(), String> {
    state
        .stop_mirror_session()
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn send_mirror_global_action(
    state: tauri::State<'_, DesktopAppState>,
    action_id: u8,
) -> Result<(), String> {
    state
        .send_mirror_global_action(action_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn send_mirror_clipboard(
    state: tauri::State<'_, DesktopAppState>,
    text: String,
    paste_immediately: bool,
) -> Result<(), String> {
    state
        .send_mirror_clipboard(text, paste_immediately)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn send_mirror_text(
    state: tauri::State<'_, DesktopAppState>,
    text: String,
) -> Result<(), String> {
    state
        .send_mirror_text(text)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn request_mirror_keyframe(state: tauri::State<'_, DesktopAppState>) -> Result<(), String> {
    state
        .request_mirror_keyframe()
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn update_mirror_session(
    state: tauri::State<'_, DesktopAppState>,
    request: crate::contracts::PatchStreamSessionRequest,
) -> Result<StreamSessionResponse, String> {
    state.mirror.update_session(request).await.map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn set_mirror_screen_off(
    state: tauri::State<'_, DesktopAppState>,
    turn_screen_off: bool,
) -> Result<StreamSessionResponse, String> {
    state
        .set_mirror_screen_off(turn_screen_off)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn list_notifications(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    include_ongoing: Option<bool>,
) -> Result<NotificationListResponse, String> {
    state
        .list_notifications(&device_id, include_ongoing.unwrap_or(true))
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn dismiss_notification(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    notification_key: String,
) -> Result<(), String> {
    state
        .dismiss_notification(&device_id, &notification_key)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn dismiss_all_notifications(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<(), String> {
    state
        .dismiss_all_notifications(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn invoke_notification_action(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    notification_key: String,
    action_id: String,
    reply_text: Option<String>,
) -> Result<(), String> {
    state
        .invoke_notification_action(&device_id, &notification_key, &action_id, reply_text)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn fetch_notification_icon(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    package_name: String,
) -> Result<String, String> {
    state
        .fetch_notification_icon(&device_id, &package_name)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn get_battery(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<BatteryStatus, String> {
    state
        .get_battery(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn get_battery_config(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<BatteryConfig, String> {
    state
        .get_battery_config(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn update_battery_config(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    config: BatteryConfig,
) -> Result<BatteryConfig, String> {
    state
        .update_battery_config(&device_id, config)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn get_connectivity(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<ConnectivityStatus, String> {
    state
        .get_connectivity(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn toggle_radio(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    request: RadioToggleRequest,
) -> Result<ConnectivityStatus, String> {
    state
        .toggle_radio(&device_id, request)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn list_sms_conversations(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    limit: Option<u32>,
    cursor: Option<String>,
) -> Result<SmsConversationListResponse, String> {
    state
        .list_sms_conversations(&device_id, limit, cursor)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn list_sms_messages(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    thread_id: String,
    limit: Option<u32>,
    cursor: Option<String>,
) -> Result<SmsMessageListResponse, String> {
    state
        .list_sms_messages(&device_id, &thread_id, limit, cursor)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn send_sms(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    request: SendSmsRequest,
) -> Result<SendSmsResponse, String> {
    state
        .send_sms(&device_id, request)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn list_sms_subscriptions(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<SmsSubscriptionListResponse, String> {
    state
        .list_sms_subscriptions(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn get_current_location(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    accuracy: Option<LocationAccuracyMode>,
    timeout_ms: Option<u32>,
    max_age_ms: Option<u64>,
) -> Result<LocationFix, String> {
    state
        .get_current_location(&device_id, accuracy, timeout_ms, max_age_ms)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn get_location_config(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<LocationConfig, String> {
    state
        .get_location_config(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn update_location_config(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    request: UpdateLocationConfigRequest,
) -> Result<LocationConfig, String> {
    state
        .update_location_config(&device_id, request)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn get_location_history(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    since: Option<String>,
    limit: Option<u32>,
    cursor: Option<String>,
) -> Result<LocationHistoryResponse, String> {
    state
        .get_location_history(&device_id, since, limit, cursor)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn list_storage_roots(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<StorageRootListResponse, String> {
    state
        .list_storage_roots(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn list_files(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    root_id: String,
    remote_path: String,
    limit: Option<u32>,
    cursor: Option<String>,
    sort: Option<String>,
) -> Result<FileListResponse, String> {
    state
        .list_files(&device_id, &root_id, &remote_path, limit, cursor, sort)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn stat_file(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    root_id: String,
    remote_path: String,
    compute_sha256: Option<bool>,
) -> Result<FileEntry, String> {
    state
        .stat_file(&device_id, &root_id, &remote_path, compute_sha256.unwrap_or(false))
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn create_directory(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    request: MkdirRequest,
) -> Result<FileEntry, String> {
    state
        .create_directory(&device_id, request)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn move_file(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    request: MoveFileRequest,
) -> Result<FileEntry, String> {
    state
        .move_file(&device_id, request)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn delete_file(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    root_id: String,
    remote_path: String,
    recursive: Option<bool>,
) -> Result<(), String> {
    state
        .delete_file(&device_id, &root_id, &remote_path, recursive.unwrap_or(false))
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn enqueue_file_upload(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    root_id: String,
    remote_path: String,
    local_path: String,
    overwrite: Option<bool>,
) -> Result<TransferItem, String> {
    state
        .enqueue_file_upload(
            &device_id,
            root_id,
            remote_path,
            local_path,
            overwrite.unwrap_or(true),
        )
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn enqueue_file_download(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    root_id: String,
    remote_path: String,
    local_path: String,
) -> Result<TransferItem, String> {
    state
        .enqueue_file_download(&device_id, root_id, remote_path, local_path)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn list_file_transfers(
    state: tauri::State<'_, DesktopAppState>,
    device_id: Option<String>,
) -> Result<Vec<TransferItem>, String> {
    Ok(state.list_file_transfers(device_id.as_deref()).await)
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn pause_file_transfer(
    state: tauri::State<'_, DesktopAppState>,
    transfer_id: String,
) -> Result<TransferItem, String> {
    state
        .pause_file_transfer(&transfer_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn resume_file_transfer(
    state: tauri::State<'_, DesktopAppState>,
    transfer_id: String,
) -> Result<TransferItem, String> {
    state
        .resume_file_transfer(&transfer_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn cancel_file_transfer(
    state: tauri::State<'_, DesktopAppState>,
    transfer_id: String,
) -> Result<TransferItem, String> {
    state
        .cancel_file_transfer(&transfer_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn get_command_catalog(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
) -> Result<CommandCatalogResponse, String> {
    state
        .get_command_catalog(&device_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn execute_command(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    request: ExecuteCommandRequest,
) -> Result<CommandJob, String> {
    state
        .execute_command(&device_id, request)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn get_command_job(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    command_id: String,
) -> Result<CommandJob, String> {
    state
        .get_command_job(&device_id, &command_id)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "desktop-shell")]
#[tauri::command]
async fn cancel_command_job(
    state: tauri::State<'_, DesktopAppState>,
    device_id: String,
    command_id: String,
) -> Result<(), String> {
    state
        .cancel_command_job(&device_id, &command_id)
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
            state.mirror.spawn_tauri_event_bridge(app.handle().clone());
            state.transfers.spawn_tauri_event_bridge(app.handle().clone());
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
            remove_local_device_profile,
            start_mirror_session,
            stop_mirror_session,
            send_mirror_global_action,
            send_mirror_clipboard,
            send_mirror_text,
            request_mirror_keyframe,
            set_mirror_screen_off,
            update_mirror_session,
            list_notifications,
            dismiss_notification,
            dismiss_all_notifications,
            invoke_notification_action,
            fetch_notification_icon,
            get_battery,
            get_battery_config,
            update_battery_config,
            get_connectivity,
            toggle_radio,
            list_sms_conversations,
            list_sms_messages,
            send_sms,
            list_sms_subscriptions,
            get_current_location,
            get_location_config,
            update_location_config,
            get_location_history,
            list_storage_roots,
            list_files,
            stat_file,
            create_directory,
            move_file,
            delete_file,
            enqueue_file_upload,
            enqueue_file_download,
            list_file_transfers,
            pause_file_transfer,
            resume_file_transfer,
            cancel_file_transfer,
            get_command_catalog,
            execute_command,
            get_command_job,
            cancel_command_job,
        ])
        .run(tauri::generate_context!())
        .expect("error while running Synkro Desktop Tauri application");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn remove_local_device_profile_clears_stale_profile_without_network() {
        let state = DesktopAppState::new();
        state
            .sync
            .upsert_profile(DeviceProfile {
                device_id: "dev_stale_01".to_owned(),
                device_name: "Old Stale Device".to_owned(),
                client_id: "cli_stale".to_owned(),
                tailscale_host: "100.64.0.99".to_owned(),
                optional_lan_ip: None,
                spki_sha256_pin: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU".to_owned(),
                connection_state: DeviceConnectionState::Disconnected,
                last_rtt_ms: None,
                last_seen_seq: None,
                last_status: None,
                last_capabilities: None,
            })
            .await;

        assert!(state.sync.get_profile("dev_stale_01").await.is_some());
        state.remove_local_device_profile("dev_stale_01").await;
        assert!(state.sync.get_profile("dev_stale_01").await.is_none());
        assert_eq!(state.auth_state("dev_stale_01").await, AuthState::Unpaired);
    }
}
