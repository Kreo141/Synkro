//! Resumable file upload/download queue with SHA-256 verification (Task C-15).
//!
//! - Chunked `PATCH /api/v1/files/uploads/{uploadId}` with `X-Upload-Offset` & per-chunk `X-Chunk-Sha256`
//! - Automatic `409 UPLOAD_OFFSET_MISMATCH` offset resync via `GET /api/v1/files/uploads/{uploadId}`
//! - RFC 9110 `Range` downloads into `<local_path>.part` with pause/resume & atomic final rename
//! - Broadcasts live [`TransferItem`] updates (`synkro://transfer-updated` in Tauri shell)

use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::sync::{broadcast, RwLock};
use uuid::Uuid;

use crate::auth::keystore::CredentialStore;
use crate::auth::manager::AuthManager;
use crate::contracts::InitUploadRequest;
use crate::net::http::{SynkroClientError, SynkroHttpClient};

pub const DEFAULT_TRANSFER_CHUNK_BYTES: usize = 1_048_576; // 1 MiB
pub const TAURI_TRANSFER_EVENT_CHANNEL: &str = "synkro://transfer-updated";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransferDirection {
    Upload,
    Download,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransferStatus {
    Queued,
    Running,
    Paused,
    Verifying,
    Completed,
    Failed,
    Canceled,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferItem {
    pub transfer_id: String,
    pub device_id: String,
    pub direction: TransferDirection,
    pub root_id: String,
    pub remote_path: String,
    pub local_path: String,
    pub upload_id: Option<String>,
    pub overwrite: bool,
    pub total_bytes: u64,
    pub transferred_bytes: u64,
    pub status: TransferStatus,
    pub sha256: Option<String>,
    pub error: Option<String>,
    pub created_at_ms: u64,
    pub updated_at_ms: u64,
}

struct TransferControl {
    pause_requested: AtomicBool,
    cancel_requested: AtomicBool,
}

impl TransferControl {
    fn new() -> Self {
        Self {
            pause_requested: AtomicBool::new(false),
            cancel_requested: AtomicBool::new(false),
        }
    }
}

/// Manages active and historical resumable file uploads & downloads across devices.
pub struct TransferQueueManager {
    items: Arc<RwLock<HashMap<String, TransferItem>>>,
    controls: Arc<RwLock<HashMap<String, Arc<TransferControl>>>>,
    events_tx: broadcast::Sender<TransferItem>,
    chunk_size_bytes: usize,
}

impl Default for TransferQueueManager {
    fn default() -> Self {
        Self::new(DEFAULT_TRANSFER_CHUNK_BYTES)
    }
}

impl TransferQueueManager {
    #[must_use]
    pub fn new(chunk_size_bytes: usize) -> Self {
        let (events_tx, _) = broadcast::channel(256);
        Self {
            items: Arc::new(RwLock::new(HashMap::new())),
            controls: Arc::new(RwLock::new(HashMap::new())),
            events_tx,
            chunk_size_bytes: chunk_size_bytes.max(65_536),
        }
    }

    pub fn subscribe(&self) -> broadcast::Receiver<TransferItem> {
        self.events_tx.subscribe()
    }

    #[cfg(feature = "desktop-shell")]
    pub fn spawn_tauri_event_bridge(&self, app_handle: tauri::AppHandle) {
        use tauri::Emitter as _;
        let mut rx = self.subscribe();
        tauri::async_runtime::spawn(async move {
            loop {
                match rx.recv().await {
                    Ok(item) => {
                        let _ = app_handle.emit(TAURI_TRANSFER_EVENT_CHANNEL, &item);
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
        });
    }

    pub async fn list_transfers(&self, device_id: Option<&str>) -> Vec<TransferItem> {
        let guard = self.items.read().await;
        let mut list: Vec<TransferItem> = guard
            .values()
            .filter(|item| device_id.map_or(true, |d| item.device_id == d))
            .cloned()
            .collect();
        list.sort_by(|a, b| b.created_at_ms.cmp(&a.created_at_ms));
        list
    }

    pub async fn get_transfer(&self, transfer_id: &str) -> Option<TransferItem> {
        self.items.read().await.get(transfer_id).cloned()
    }

    pub async fn enqueue_upload<S>(
        &self,
        device_id: String,
        http: Arc<SynkroHttpClient>,
        auth: Arc<AuthManager<SynkroHttpClient, S>>,
        root_id: String,
        remote_path: String,
        local_path: PathBuf,
        overwrite: bool,
    ) -> Result<TransferItem, SynkroClientError>
    where
        S: CredentialStore + Send + Sync + 'static,
    {
        let meta = fs::metadata(&local_path).map_err(|e| {
            SynkroClientError::Transport(format!(
                "Cannot read local file '{}': {e}",
                local_path.display()
            ))
        })?;
        if !meta.is_file() {
            return Err(SynkroClientError::Transport(format!(
                "Local path '{}' is not a regular file",
                local_path.display()
            )));
        }
        let total_bytes = meta.len();
        let sha256 = compute_file_sha256_hex(&local_path)
            .map_err(|e| SynkroClientError::Transport(format!("Failed to hash local file: {e}")))?;

        let now_ms = unix_ms();
        let transfer_id = format!("trf_{}", Uuid::new_v4().simple());
        let item = TransferItem {
            transfer_id: transfer_id.clone(),
            device_id,
            direction: TransferDirection::Upload,
            root_id,
            remote_path,
            local_path: local_path.to_string_lossy().into_owned(),
            upload_id: None,
            overwrite,
            total_bytes,
            transferred_bytes: 0,
            status: TransferStatus::Queued,
            sha256: Some(sha256),
            error: None,
            created_at_ms: now_ms,
            updated_at_ms: now_ms,
        };

        let control = Arc::new(TransferControl::new());
        self.items
            .write()
            .await
            .insert(transfer_id.clone(), item.clone());
        self.controls
            .write()
            .await
            .insert(transfer_id.clone(), Arc::clone(&control));
        let _ = self.events_tx.send(item.clone());

        self.spawn_upload_worker(transfer_id, http, auth, control);
        Ok(item)
    }

    pub async fn enqueue_download<S>(
        &self,
        device_id: String,
        http: Arc<SynkroHttpClient>,
        auth: Arc<AuthManager<SynkroHttpClient, S>>,
        root_id: String,
        remote_path: String,
        local_path: PathBuf,
    ) -> Result<TransferItem, SynkroClientError>
    where
        S: CredentialStore + Send + Sync + 'static,
    {
        let now_ms = unix_ms();
        let transfer_id = format!("trf_{}", Uuid::new_v4().simple());
        let part_path = part_path_for(&local_path);
        let existing_part_len = fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0);

        let item = TransferItem {
            transfer_id: transfer_id.clone(),
            device_id,
            direction: TransferDirection::Download,
            root_id,
            remote_path,
            local_path: local_path.to_string_lossy().into_owned(),
            upload_id: None,
            overwrite: true,
            total_bytes: 0,
            transferred_bytes: existing_part_len,
            status: TransferStatus::Queued,
            sha256: None,
            error: None,
            created_at_ms: now_ms,
            updated_at_ms: now_ms,
        };

        let control = Arc::new(TransferControl::new());
        self.items
            .write()
            .await
            .insert(transfer_id.clone(), item.clone());
        self.controls
            .write()
            .await
            .insert(transfer_id.clone(), Arc::clone(&control));
        let _ = self.events_tx.send(item.clone());

        self.spawn_download_worker(transfer_id, http, auth, control);
        Ok(item)
    }

    pub async fn pause_transfer(&self, transfer_id: &str) -> Result<TransferItem, SynkroClientError> {
        if let Some(ctrl) = self.controls.read().await.get(transfer_id) {
            ctrl.pause_requested.store(true, Ordering::SeqCst);
        }
        self.update_item(transfer_id, |item| {
            if matches!(item.status, TransferStatus::Queued | TransferStatus::Running) {
                item.status = TransferStatus::Paused;
            }
        })
        .await
        .ok_or_else(|| SynkroClientError::Transport(format!("unknown transfer_id: {transfer_id}")))
    }

    pub async fn resume_transfer<S>(
        &self,
        transfer_id: &str,
        http: Arc<SynkroHttpClient>,
        auth: Arc<AuthManager<SynkroHttpClient, S>>,
    ) -> Result<TransferItem, SynkroClientError>
    where
        S: CredentialStore + Send + Sync + 'static,
    {
        let existing = self
            .items
            .read()
            .await
            .get(transfer_id)
            .cloned()
            .ok_or_else(|| {
                SynkroClientError::Transport(format!("unknown transfer_id: {transfer_id}"))
            })?;
        if matches!(
            existing.status,
            TransferStatus::Running | TransferStatus::Completed | TransferStatus::Canceled
        ) {
            return Ok(existing);
        }

        let control = Arc::new(TransferControl::new());
        self.controls
            .write()
            .await
            .insert(transfer_id.to_owned(), Arc::clone(&control));

        let updated = self
            .update_item(transfer_id, |item| {
                item.status = TransferStatus::Queued;
                item.error = None;
            })
            .await
            .unwrap_or(existing);

        match updated.direction {
            TransferDirection::Upload => {
                self.spawn_upload_worker(transfer_id.to_owned(), http, auth, control);
            }
            TransferDirection::Download => {
                self.spawn_download_worker(transfer_id.to_owned(), http, auth, control);
            }
        }
        Ok(updated)
    }

    pub async fn cancel_transfer<S>(
        &self,
        transfer_id: &str,
        http: Option<Arc<SynkroHttpClient>>,
        auth: Option<Arc<AuthManager<SynkroHttpClient, S>>>,
    ) -> Result<TransferItem, SynkroClientError>
    where
        S: CredentialStore + Send + Sync + 'static,
    {
        if let Some(ctrl) = self.controls.read().await.get(transfer_id) {
            ctrl.cancel_requested.store(true, Ordering::SeqCst);
        }
        let item = self
            .update_item(transfer_id, |item| {
                if !matches!(item.status, TransferStatus::Completed) {
                    item.status = TransferStatus::Canceled;
                }
            })
            .await
            .ok_or_else(|| {
                SynkroClientError::Transport(format!("unknown transfer_id: {transfer_id}"))
            })?;

        // Best-effort cleanup of remote staging upload or local .part file
        if item.direction == TransferDirection::Upload {
            if let (Some(upload_id), Some(client), Some(auth_mgr)) =
                (item.upload_id.clone(), http, auth)
            {
                let _ = auth_mgr
                    .execute_with_auth(|token| {
                        let c = Arc::clone(&client);
                        let uid = upload_id.clone();
                        async move { c.abort_upload(&token, &uid).await }
                    })
                    .await;
            }
        } else {
            let _ = fs::remove_file(part_path_for(Path::new(&item.local_path)));
        }

        Ok(item)
    }

    fn spawn_upload_worker<S>(
        &self,
        transfer_id: String,
        http: Arc<SynkroHttpClient>,
        auth: Arc<AuthManager<SynkroHttpClient, S>>,
        control: Arc<TransferControl>,
    ) where
        S: CredentialStore + Send + Sync + 'static,
    {
        let items = Arc::clone(&self.items);
        let events_tx = self.events_tx.clone();
        let default_chunk = self.chunk_size_bytes;

        tokio::spawn(async move {
            let res = run_upload_loop(
                &transfer_id,
                &items,
                &events_tx,
                http,
                auth,
                &control,
                default_chunk,
            )
            .await;

            if let Err(err) = res {
                if control.cancel_requested.load(Ordering::SeqCst) {
                    set_item_state(&items, &events_tx, &transfer_id, |it| {
                        it.status = TransferStatus::Canceled;
                    })
                    .await;
                } else if control.pause_requested.load(Ordering::SeqCst) {
                    set_item_state(&items, &events_tx, &transfer_id, |it| {
                        it.status = TransferStatus::Paused;
                    })
                    .await;
                } else {
                    set_item_state(&items, &events_tx, &transfer_id, |it| {
                        it.status = TransferStatus::Failed;
                        it.error = Some(err.to_string());
                    })
                    .await;
                }
            }
        });
    }

    fn spawn_download_worker<S>(
        &self,
        transfer_id: String,
        http: Arc<SynkroHttpClient>,
        auth: Arc<AuthManager<SynkroHttpClient, S>>,
        control: Arc<TransferControl>,
    ) where
        S: CredentialStore + Send + Sync + 'static,
    {
        let items = Arc::clone(&self.items);
        let events_tx = self.events_tx.clone();
        let chunk_size = self.chunk_size_bytes as u64;

        tokio::spawn(async move {
            let res = run_download_loop(
                &transfer_id,
                &items,
                &events_tx,
                http,
                auth,
                &control,
                chunk_size,
            )
            .await;

            if let Err(err) = res {
                if control.cancel_requested.load(Ordering::SeqCst) {
                    set_item_state(&items, &events_tx, &transfer_id, |it| {
                        it.status = TransferStatus::Canceled;
                    })
                    .await;
                } else if control.pause_requested.load(Ordering::SeqCst) {
                    set_item_state(&items, &events_tx, &transfer_id, |it| {
                        it.status = TransferStatus::Paused;
                    })
                    .await;
                } else {
                    set_item_state(&items, &events_tx, &transfer_id, |it| {
                        it.status = TransferStatus::Failed;
                        it.error = Some(err.to_string());
                    })
                    .await;
                }
            }
        });
    }

    async fn update_item<F>(&self, transfer_id: &str, f: F) -> Option<TransferItem>
    where
        F: FnOnce(&mut TransferItem),
    {
        set_item_state(&self.items, &self.events_tx, transfer_id, f).await
    }
}

async fn set_item_state<F>(
    items: &Arc<RwLock<HashMap<String, TransferItem>>>,
    events_tx: &broadcast::Sender<TransferItem>,
    transfer_id: &str,
    f: F,
) -> Option<TransferItem>
where
    F: FnOnce(&mut TransferItem),
{
    let updated = {
        let mut guard = items.write().await;
        let entry = guard.get_mut(transfer_id)?;
        f(entry);
        entry.updated_at_ms = unix_ms();
        entry.clone()
    };
    let _ = events_tx.send(updated.clone());
    Some(updated)
}

async fn run_upload_loop<S>(
    transfer_id: &str,
    items: &Arc<RwLock<HashMap<String, TransferItem>>>,
    events_tx: &broadcast::Sender<TransferItem>,
    http: Arc<SynkroHttpClient>,
    auth: Arc<AuthManager<SynkroHttpClient, S>>,
    control: &TransferControl,
    default_chunk: usize,
) -> Result<(), SynkroClientError>
where
    S: CredentialStore + Send + Sync + 'static,
{
    let snapshot = set_item_state(items, events_tx, transfer_id, |it| {
        it.status = TransferStatus::Running;
        it.error = None;
    })
    .await
    .ok_or_else(|| SynkroClientError::Transport("transfer disappeared".to_owned()))?;

    let expected_sha256 = snapshot.sha256.clone().unwrap_or_default();

    // 1. Resume existing upload_id or initialize a new session
    let mut session = if let Some(uid) = snapshot.upload_id.clone() {
        let c = Arc::clone(&http);
        match auth
            .execute_with_auth(|token| {
                let client = Arc::clone(&c);
                let id = uid.clone();
                async move { client.get_upload_status(&token, &id).await }
            })
            .await
        {
            Ok(s) => s,
            Err(_) => {
                init_new_upload(&http, &auth, &snapshot, &expected_sha256).await?
            }
        }
    } else {
        init_new_upload(&http, &auth, &snapshot, &expected_sha256).await?
    };

    let upload_id = session.upload_id.clone();
    let chunk_size = (session.chunk_size_bytes as usize).clamp(65_536, default_chunk.max(65_536));
    set_item_state(items, events_tx, transfer_id, |it| {
        it.upload_id = Some(upload_id.clone());
        it.transferred_bytes = session.offset;
    })
    .await;

    // 2. Stream chunks sequentially with per-chunk SHA-256
    let local_path = PathBuf::from(&snapshot.local_path);
    while session.offset < session.total_size {
        if control.cancel_requested.load(Ordering::SeqCst) {
            set_item_state(items, events_tx, transfer_id, |it| {
                it.status = TransferStatus::Canceled;
            })
            .await;
            return Ok(());
        }
        if control.pause_requested.load(Ordering::SeqCst) {
            set_item_state(items, events_tx, transfer_id, |it| {
                it.status = TransferStatus::Paused;
            })
            .await;
            return Ok(());
        }

        let offset = session.offset;
        let to_read = ((session.total_size - offset) as usize).min(chunk_size);
        let chunk_bytes = read_file_slice(&local_path, offset, to_read).map_err(|e| {
            SynkroClientError::Transport(format!("Failed to read upload chunk at {offset}: {e}"))
        })?;
        let chunk_sha = sha256_hex_slice(&chunk_bytes);

        let patch_result = auth
            .execute_with_auth(|token| {
                let client = Arc::clone(&http);
                let uid = upload_id.clone();
                let sha = chunk_sha.clone();
                let body = chunk_bytes.clone();
                async move {
                    client
                        .upload_chunk(&token, &uid, offset, Some(&sha), body)
                        .await
                }
            })
            .await;

        match patch_result {
            Ok(next_session) => {
                session = next_session;
                set_item_state(items, events_tx, transfer_id, |it| {
                    it.transferred_bytes = session.offset;
                })
                .await;
            }
            Err(err) if err.error_code() == Some("UPLOAD_OFFSET_MISMATCH") => {
                // Resync offset from server and retry loop cleanly
                session = auth
                    .execute_with_auth(|token| {
                        let client = Arc::clone(&http);
                        let uid = upload_id.clone();
                        async move { client.get_upload_status(&token, &uid).await }
                    })
                    .await?;
                set_item_state(items, events_tx, transfer_id, |it| {
                    it.transferred_bytes = session.offset;
                })
                .await;
            }
            Err(err) => return Err(err),
        }
    }

    // 3. Finalize & verify full SHA-256 on Android server
    set_item_state(items, events_tx, transfer_id, |it| {
        it.status = TransferStatus::Verifying;
    })
    .await;

    let completed = auth
        .execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let uid = upload_id.clone();
            async move { client.complete_upload(&token, &uid).await }
        })
        .await?;

    set_item_state(items, events_tx, transfer_id, |it| {
        it.status = TransferStatus::Completed;
        it.transferred_bytes = it.total_bytes;
        it.sha256 = Some(completed.verified_sha256);
    })
    .await;
    Ok(())
}

async fn init_new_upload<S>(
    http: &Arc<SynkroHttpClient>,
    auth: &Arc<AuthManager<SynkroHttpClient, S>>,
    snapshot: &TransferItem,
    expected_sha256: &str,
) -> Result<crate::contracts::UploadSession, SynkroClientError>
where
    S: CredentialStore + Send + Sync + 'static,
{
    let req = InitUploadRequest {
        root_id: snapshot.root_id.clone(),
        path: snapshot.remote_path.clone(),
        total_size: snapshot.total_bytes,
        sha256: expected_sha256.to_owned(),
        overwrite: snapshot.overwrite,
    };
    auth.execute_with_auth(|token| {
        let client = Arc::clone(http);
        let r = req.clone();
        async move { client.init_upload(&token, &r).await }
    })
    .await
}

async fn run_download_loop<S>(
    transfer_id: &str,
    items: &Arc<RwLock<HashMap<String, TransferItem>>>,
    events_tx: &broadcast::Sender<TransferItem>,
    http: Arc<SynkroHttpClient>,
    auth: Arc<AuthManager<SynkroHttpClient, S>>,
    control: &TransferControl,
    chunk_size: u64,
) -> Result<(), SynkroClientError>
where
    S: CredentialStore + Send + Sync + 'static,
{
    let snapshot = set_item_state(items, events_tx, transfer_id, |it| {
        it.status = TransferStatus::Running;
        it.error = None;
    })
    .await
    .ok_or_else(|| SynkroClientError::Transport("transfer disappeared".to_owned()))?;

    let final_path = PathBuf::from(&snapshot.local_path);
    if let Some(parent) = final_path.parent() {
        fs::create_dir_all(parent).map_err(|e| {
            SynkroClientError::Transport(format!(
                "Cannot create download parent directory '{}': {e}",
                parent.display()
            ))
        })?;
    }
    let part_path = part_path_for(&final_path);

    // Query remote stat for authoritative size
    let stat = auth
        .execute_with_auth(|token| {
            let client = Arc::clone(&http);
            let root = snapshot.root_id.clone();
            let rpath = snapshot.remote_path.clone();
            async move { client.stat_file(&token, &root, &rpath, false).await }
        })
        .await?;
    let total_size = stat.size_bytes;

    let mut offset = fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0);
    if offset > total_size {
        // Stale .part larger than remote file -> reset cleanly
        let _ = fs::remove_file(&part_path);
        offset = 0;
    }

    set_item_state(items, events_tx, transfer_id, |it| {
        it.total_bytes = total_size;
        it.transferred_bytes = offset;
    })
    .await;

    // Handle 0-byte empty files cleanly
    if total_size == 0 {
        File::create(&part_path)
            .map_err(|e| SynkroClientError::Transport(format!("Failed to create empty file: {e}")))?;
    }

    while offset < total_size {
        if control.cancel_requested.load(Ordering::SeqCst) {
            set_item_state(items, events_tx, transfer_id, |it| {
                it.status = TransferStatus::Canceled;
            })
            .await;
            return Ok(());
        }
        if control.pause_requested.load(Ordering::SeqCst) {
            set_item_state(items, events_tx, transfer_id, |it| {
                it.status = TransferStatus::Paused;
            })
            .await;
            return Ok(());
        }

        let end = (offset + chunk_size - 1).min(total_size - 1);
        let range = auth
            .execute_with_auth(|token| {
                let client = Arc::clone(&http);
                let root = snapshot.root_id.clone();
                let rpath = snapshot.remote_path.clone();
                async move {
                    client
                        .download_file_range(&token, &root, &rpath, Some((offset, end)))
                        .await
                }
            })
            .await?;

        if range.bytes.is_empty() {
            return Err(SynkroClientError::Transport(format!(
                "Server returned empty body for range {offset}-{end}"
            )));
        }

        append_bytes_to_file(&part_path, &range.bytes).map_err(|e| {
            SynkroClientError::Transport(format!("Failed to write download chunk: {e}"))
        })?;
        offset += range.bytes.len() as u64;

        set_item_state(items, events_tx, transfer_id, |it| {
            it.transferred_bytes = offset;
        })
        .await;
    }

    set_item_state(items, events_tx, transfer_id, |it| {
        it.status = TransferStatus::Verifying;
    })
    .await;

    let local_sha256 = compute_file_sha256_hex(&part_path)
        .map_err(|e| SynkroClientError::Transport(format!("Failed to hash downloaded file: {e}")))?;

    // Atomic rename .part -> final target
    fs::rename(&part_path, &final_path).map_err(|e| {
        SynkroClientError::Transport(format!(
            "Failed atomic rename '{}' -> '{}': {e}",
            part_path.display(),
            final_path.display()
        ))
    })?;

    set_item_state(items, events_tx, transfer_id, |it| {
        it.status = TransferStatus::Completed;
        it.transferred_bytes = total_size;
        it.sha256 = Some(local_sha256);
    })
    .await;
    Ok(())
}

pub fn part_path_for(final_path: &Path) -> PathBuf {
    let mut os = final_path.as_os_str().to_os_string();
    os.push(".part");
    PathBuf::from(os)
}

pub fn compute_file_sha256_hex(path: &Path) -> std::io::Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex_lower(&hasher.finalize()))
}

fn sha256_hex_slice(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    hex_lower(&hasher.finalize())
}

fn hex_lower(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        use std::fmt::Write as _;
        let _ = write!(&mut out, "{b:02x}");
    }
    out
}

fn read_file_slice(path: &Path, offset: u64, len: usize) -> std::io::Result<Vec<u8>> {
    let mut file = File::open(path)?;
    file.seek(SeekFrom::Start(offset))?;
    let mut buf = vec![0u8; len];
    file.read_exact(&mut buf)?;
    Ok(buf)
}

fn append_bytes_to_file(path: &Path, data: &[u8]) -> std::io::Result<()> {
    let mut file = OpenOptions::new().create(true).append(true).open(path)?;
    file.write_all(data)?;
    file.flush()
}

fn unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn part_path_and_streaming_sha256_match_expected_digest() {
        let dir = std::env::temp_dir().join(format!("synkro_trf_test_{}", Uuid::new_v4().simple()));
        fs::create_dir_all(&dir).unwrap();
        let file = dir.join("sample.bin");
        let payload: Vec<u8> = (0..150_000u32).map(|i| ((i * 17 + 3) & 0xFF) as u8).collect();
        fs::write(&file, &payload).unwrap();

        let expected = sha256_hex_slice(&payload);
        let actual = compute_file_sha256_hex(&file).unwrap();
        assert_eq!(actual, expected);

        let part = part_path_for(&file);
        assert!(part.to_string_lossy().ends_with("sample.bin.part"));

        let slice = read_file_slice(&file, 1024, 512).unwrap();
        assert_eq!(slice.as_slice(), &payload[1024..1536]);

        let _ = fs::remove_dir_all(&dir);
    }
}
