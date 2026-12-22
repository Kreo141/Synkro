//! Milestone 1 Integration Gate (`IG-1` / Task `I-01`) — Live Kotlin `:core-server` ↔ Rust Desktop E2E Suite.
//!
//! Exercises the real production Desktop Rust client (`SynkroHttpClient`, `SpkiPinnedVerifier`,
//! `InMemoryCredentialStore`, `AuthManager`, `WsClient`, `SyncManager`) against the live
//! Kotlin `:core-server` TLS 1.3 harness configured via `SYNKRO_E2E_READY_FILE`.
//!
//! Marked `#[ignore]` so standard `cargo test --no-default-features` remains fast and self-contained.
//! Executed in CI (`.github/workflows/integration-m1.yml`) via:
//! ```bash
//! cargo test --manifest-path client/desktop/src-tauri/Cargo.toml \
//!   --no-default-features --test m1_e2e_integration -- --ignored --test-threads=1 --nocapture
//! ```

mod ig2;
mod m3_m6_e2e;

use std::collections::HashMap;
use std::env;
use std::fs;
use std::sync::Arc;
use std::time::Duration;

use reqwest::header::{HeaderName, HeaderValue};
use serde::Deserialize;
use tokio::sync::{broadcast, mpsc, watch};
use tokio::time::{self, Instant};

use synkro_desktop_lib::auth::keystore::{
    CredentialStore, Ed25519Identity, InMemoryCredentialStore,
};
use synkro_desktop_lib::auth::manager::AuthManager;
use synkro_desktop_lib::auth::AuthState;
use synkro_desktop_lib::contracts::{
    AuthChallengeRequest, ClientOs, HealthStatus, PairRequest, TokenRefreshRequest,
    VerifyChallengeRequest, WsReplayStatus, WsShutdownReason, WsSyncRequiredReason,
    SYNKRO_CONTRACT_VERSION,
};
use synkro_desktop_lib::net::http::{parse_error_response, SynkroHttpClient};
use synkro_desktop_lib::net::tls::build_tls13_pinned_http_config;
use synkro_desktop_lib::net::ws::{
    WsClient, WsClientConfig, WsClientEvent, WsControlCommand, WsStopReason,
};
use synkro_desktop_lib::net::DeviceEndpoint;
use synkro_desktop_lib::sync::{
    DeviceConnectionState, DeviceEventEnvelope, DeviceProfile, SyncManager,
};

#[derive(Debug, Deserialize)]
struct E2eReadyFile {
    host: String,
    port: u16,
    control_port: u16,
    device_id: String,
    device_name: String,
    spki_sha256: String,
    pairing_code: String,
    qr_uri: String,
}

#[derive(Debug, Deserialize)]
struct ControlOpenPairingResponse {
    pairing_code: String,
    qr_uri: String,
}

#[derive(Debug, Deserialize)]
struct ControlBurstResponse {
    first_seq: u64,
    last_seq: u64,
    count: u32,
}

#[derive(Debug, Deserialize)]
struct ControlEmitCapResponse {
    seq: u64,
    shizuku_active: bool,
}

struct ControlClient {
    base_url: String,
    http: reqwest::Client,
}

impl ControlClient {
    fn new(control_port: u16) -> Self {
        Self {
            base_url: format!("http://127.0.0.1:{control_port}"),
            http: reqwest::Client::builder()
                .timeout(Duration::from_secs(10))
                .build()
                .expect("failed to build plain control HTTP client"),
        }
    }

    async fn open_pairing(&self) -> ControlOpenPairingResponse {
        let resp = self
            .http
            .post(format!("{}/control/open-pairing", self.base_url))
            .send()
            .await
            .expect("POST /control/open-pairing failed");
        assert!(resp.status().is_success(), "open-pairing status={}", resp.status());
        resp.json().await.expect("decode open-pairing JSON")
    }

    async fn set_approval(&self, decision: &str) {
        let resp = self
            .http
            .post(format!(
                "{}/control/set-approval?decision={decision}",
                self.base_url
            ))
            .send()
            .await
            .expect("POST /control/set-approval failed");
        assert!(resp.status().is_success(), "set-approval status={}", resp.status());
    }

    async fn emit_capability_changed(&self, shizuku_active: bool) -> ControlEmitCapResponse {
        let resp = self
            .http
            .post(format!(
                "{}/control/emit-capability-changed?shizuku_active={shizuku_active}",
                self.base_url
            ))
            .send()
            .await
            .expect("POST /control/emit-capability-changed failed");
        assert!(
            resp.status().is_success(),
            "emit-capability-changed status={}",
            resp.status()
        );
        resp.json().await.expect("decode emit-capability-changed JSON")
    }

    async fn emit_burst(&self, count: u32) -> ControlBurstResponse {
        let resp = self
            .http
            .post(format!("{}/control/emit-burst?count={count}", self.base_url))
            .send()
            .await
            .expect("POST /control/emit-burst failed");
        assert!(resp.status().is_success(), "emit-burst status={}", resp.status());
        resp.json().await.expect("decode emit-burst JSON")
    }

    async fn drop_ws(&self) {
        let resp = self
            .http
            .post(format!("{}/control/drop-ws", self.base_url))
            .send()
            .await
            .expect("POST /control/drop-ws failed");
        assert!(resp.status().is_success(), "drop-ws status={}", resp.status());
    }

    async fn kill_switch(&self) {
        let resp = self
            .http
            .post(format!("{}/control/kill-switch", self.base_url))
            .send()
            .await
            .expect("POST /control/kill-switch failed");
        assert!(resp.status().is_success(), "kill-switch status={}", resp.status());
    }
}

/// Minimal percent-decoder for verifying cross-app `synkro://pair?...` QR URIs.
fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b'%' if i + 2 < bytes.len() => {
                if let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                    out.push((hi << 4) | lo);
                    i += 3;
                    continue;
                }
                out.push(bytes[i]);
                i += 1;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8(out).expect("QR URI param must be valid UTF-8")
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn parse_qr_uri_params(uri: &str) -> HashMap<String, String> {
    let query = uri
        .strip_prefix("synkro://pair?")
        .unwrap_or_else(|| panic!("QR URI must start with 'synkro://pair?': {uri}"));
    let mut map = HashMap::new();
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            map.insert(k.to_owned(), percent_decode(v));
        }
    }
    map
}

fn make_endpoint(ready: &E2eReadyFile, spki_pin: &str) -> DeviceEndpoint {
    let mut ep = DeviceEndpoint::new(ready.host.clone(), spki_pin.to_owned());
    ep.api_port = ready.port;
    ep
}

async fn wait_for_sync_event<F>(
    rx: &mut broadcast::Receiver<DeviceEventEnvelope>,
    timeout: Duration,
    label: &str,
    mut predicate: F,
) -> DeviceEventEnvelope
where
    F: FnMut(&WsClientEvent) -> bool,
{
    let deadline = Instant::now() + timeout;
    loop {
        let now = Instant::now();
        assert!(now < deadline, "timed out waiting for SyncEvent: {label}");
        let remaining = deadline - now;
        match time::timeout(remaining, rx.recv()).await {
            Ok(Ok(env)) => {
                if predicate(&env.event) {
                    return env;
                }
            }
            Ok(Err(broadcast::error::RecvError::Lagged(skipped))) => {
                eprintln!("[IG-1] broadcast receiver lagged by {skipped} events while waiting for {label}");
            }
            Ok(Err(broadcast::error::RecvError::Closed)) => {
                panic!("broadcast channel closed while waiting for {label}");
            }
            Err(_) => {
                panic!("timed out after {timeout:?} waiting for SyncEvent: {label}");
            }
        }
    }
}

struct RunningWsSession {
    _cmd_tx: mpsc::Sender<WsControlCommand>,
    shutdown_tx: watch::Sender<bool>,
    ws_handle: tokio::task::JoinHandle<()>,
    pump_handle: tokio::task::JoinHandle<()>,
}

async fn spawn_ws_session(
    endpoint: DeviceEndpoint,
    auth: Arc<AuthManager<SynkroHttpClient, InMemoryCredentialStore>>,
    sync: &SyncManager,
    device_id: &str,
    initial_resume_from_seq: Option<u64>,
) -> RunningWsSession {
    let mut ws_cfg = WsClientConfig::new(endpoint);
    ws_cfg.initial_resume_from_seq = initial_resume_from_seq;

    let ws_client = WsClient::new(ws_cfg, auth);
    let (event_tx, mut event_rx) = mpsc::channel(256);
    let (cmd_tx, cmd_rx) = mpsc::channel(32);
    let (shutdown_tx, shutdown_rx) = watch::channel(false);

    let sync_clone = sync.clone();
    let dev_id = device_id.to_owned();
    let pump_handle = tokio::spawn(async move {
        while let Some(ev) = event_rx.recv().await {
            sync_clone.handle_ws_event(&dev_id, ev).await;
        }
    });

    let ws_handle = tokio::spawn(async move {
        ws_client.run(event_tx, cmd_rx, shutdown_rx).await;
    });

    RunningWsSession {
        _cmd_tx: cmd_tx,
        shutdown_tx,
        ws_handle,
        pump_handle,
    }
}

#[tokio::test]
#[ignore = "Requires live Kotlin Synkro E2E server (SYNKRO_E2E_READY_FILE)"]
async fn m1_live_kotlin_server_e2e_gate_ig1() {
    let ready_path = env::var("SYNKRO_E2E_READY_FILE")
        .expect("SYNKRO_E2E_READY_FILE must point to live Kotlin harness ready JSON");
    let ready_raw = fs::read_to_string(&ready_path)
        .unwrap_or_else(|e| panic!("failed to read ready file {ready_path}: {e}"));
    let ready: E2eReadyFile =
        serde_json::from_str(&ready_raw).expect("failed to parse SYNKRO_E2E_READY_FILE JSON");

    eprintln!(
        "[IG-1] Connected to live Kotlin harness: {}:{} (control:{}) device_id={} spki={}",
        ready.host, ready.port, ready.control_port, ready.device_id, ready.spki_sha256
    );
    let control = ControlClient::new(ready.control_port);

    // =========================================================================
    // Phase 1: TLS 1.3 SPKI Pinning, Liveness, Auth Guard & Protocol Version
    // =========================================================================
    eprintln!("[IG-1] Phase 1: TLS 1.3 SPKI Pinning, /health, 401 AUTH_REQUIRED, 426 version check");

    let wrong_pin = "sha256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    let wrong_client = SynkroHttpClient::new(make_endpoint(&ready, wrong_pin))
        .expect("build wrong-pin client");
    let wrong_res = wrong_client.health().await;
    assert!(
        wrong_res.is_err(),
        "wrong SPKI pin MUST hard-fail TLS 1.3 handshake"
    );

    let endpoint = make_endpoint(&ready, &ready.spki_sha256);
    let http = Arc::new(SynkroHttpClient::new(endpoint.clone()).expect("build pinned client"));
    let health = http.health().await.expect("GET /api/v1/health with exact SPKI pin");
    assert_eq!(health.status, HealthStatus::Ok);
    assert_eq!(health.contract_version, SYNKRO_CONTRACT_VERSION);
    assert_eq!(health.device_id, ready.device_id);
    assert!(health.supported_major_versions.contains(&1));

    // Unauthenticated protected route -> 401 AUTH_REQUIRED
    let tls_cfg = build_tls13_pinned_http_config(&ready.spki_sha256).expect("pinned TLS config");
    let raw_http = reqwest::Client::builder()
        .use_preconfigured_tls(tls_cfg)
        .timeout(Duration::from_secs(10))
        .build()
        .expect("build raw pinned reqwest client");

    let unauth_resp = raw_http
        .get(format!("{}/device/status", endpoint.api_base_url()))
        .header(
            HeaderName::from_static("x-synkro-protocol-version"),
            HeaderValue::from_static(SYNKRO_CONTRACT_VERSION),
        )
        .send()
        .await
        .expect("unauthenticated GET /device/status request");
    let unauth_status = unauth_resp.status();
    let unauth_body = unauth_resp.bytes().await.expect("read 401 body");
    let unauth_err = parse_error_response(unauth_status, &unauth_body);
    assert_eq!(unauth_err.http_status(), Some(401));
    assert_eq!(unauth_err.error_code(), Some("AUTH_REQUIRED"));

    // Unsupported major protocol version 2.0.0 -> 426 INVALID_PROTOCOL_VERSION
    let v2_resp = raw_http
        .get(format!("{}/health", endpoint.api_base_url()))
        .header(
            HeaderName::from_static("x-synkro-protocol-version"),
            HeaderValue::from_static("2.0.0"),
        )
        .send()
        .await
        .expect("v2.0.0 GET /health request");
    let v2_status = v2_resp.status();
    let v2_body = v2_resp.bytes().await.expect("read 426 body");
    let v2_err = parse_error_response(v2_status, &v2_body);
    assert_eq!(v2_err.http_status(), Some(426));
    assert_eq!(v2_err.error_code(), Some("INVALID_PROTOCOL_VERSION"));

    // =========================================================================
    // Phase 2: Cross-App QR URI & Pairing (denied -> 403, approved -> 201)
    // =========================================================================
    eprintln!("[IG-1] Phase 2: QR URI parsing, denied pairing (403), approved pairing (201)");

    let qr_params = parse_qr_uri_params(&ready.qr_uri);
    assert_eq!(qr_params.get("v").map(String::as_str), Some("1"));
    assert_eq!(qr_params.get("host").map(String::as_str), Some(ready.host.as_str()));
    assert_eq!(
        qr_params.get("port").and_then(|p| p.parse::<u16>().ok()),
        Some(ready.port)
    );
    assert_eq!(
        qr_params.get("code").map(String::as_str),
        Some(ready.pairing_code.as_str())
    );
    assert_eq!(
        qr_params.get("spki").map(String::as_str),
        Some(ready.spki_sha256.as_str())
    );
    assert_eq!(
        qr_params.get("name").map(String::as_str),
        Some(ready.device_name.as_str())
    );

    // Denied pairing flow -> 403 PAIRING_REJECTED
    control.set_approval("denied").await;
    let denied_window = control.open_pairing().await;
    assert!(denied_window.qr_uri.starts_with("synkro://pair?"));
    let denied_store = Arc::new(InMemoryCredentialStore::new());
    let denied_auth = AuthManager::new(Arc::clone(&http), denied_store);
    let denied_err = denied_auth
        .pair_device(&denied_window.pairing_code, "e2e-denied-client", ClientOs::Linux)
        .await
        .expect_err("denied pairing must fail with 403 PAIRING_REJECTED");
    assert_eq!(denied_err.http_status(), Some(403));
    assert_eq!(denied_err.error_code(), Some("PAIRING_REJECTED"));

    // Approved pairing flow -> 201 Created + authenticated status & capabilities
    control.set_approval("approved").await;
    let approved_window = control.open_pairing().await;
    let store1 = Arc::new(InMemoryCredentialStore::new());
    let auth1 = AuthManager::new(Arc::clone(&http), Arc::clone(&store1));
    let pair1 = auth1
        .pair_device(&approved_window.pairing_code, "e2e-desktop-1", ClientOs::Linux)
        .await
        .expect("approved pairing must succeed with 201 Created");
    assert_eq!(pair1.device_id, ready.device_id);
    assert_eq!(pair1.spki_sha256, ready.spki_sha256);
    assert_eq!(auth1.auth_state().await, AuthState::Authenticated);

    let status = http
        .device_status(&pair1.access_token)
        .await
        .expect("GET /api/v1/device/status");
    assert_eq!(status.device_id, ready.device_id);
    assert!(status.api_level >= 29);

    let caps = http
        .capabilities(&pair1.access_token)
        .await
        .expect("GET /api/v1/capabilities");
    assert!(caps.shizuku_active, "initial E2E capabilities must report shizuku_active=true");
    time::timeout(Duration::from_secs(20), ig2::verify(&http, &ready, &pair1.access_token))
        .await
        .expect("IG-2 stream protocol timeout");

    // =========================================================================
    // Phase 3: Token Rotation, Ed25519 Challenge-Response & Reuse Revocation
    // =========================================================================
    eprintln!("[IG-1] Phase 3: Refresh token rotation, Ed25519 challenge-verify, reuse revocation");

    let creds1 = store1
        .load(&ready.device_id)
        .expect("load creds1")
        .expect("creds1 must exist");
    let refresh_token_1 = creds1
        .refresh_token
        .clone()
        .expect("refresh_token_1 must exist");

    // Rotate refresh_token_1 -> access_token_2 + refresh_token_2
    let rotated = http
        .refresh_token(&TokenRefreshRequest {
            client_id: creds1.client_id.clone(),
            refresh_token: refresh_token_1.clone(),
        })
        .await
        .expect("POST /api/v1/auth/token rotation");
    assert_ne!(rotated.refresh_token, refresh_token_1);
    let refresh_token_2 = rotated.refresh_token.clone();

    // Ed25519 challenge-response: /auth/challenge -> sign raw 32-byte nonce -> /auth/verify
    let challenge = http
        .auth_challenge(&AuthChallengeRequest {
            client_id: creds1.client_id.clone(),
        })
        .await
        .expect("POST /api/v1/auth/challenge");
    let identity = Ed25519Identity::from_secret_b64url(&creds1.ed25519_private_key_b64url)
        .expect("restore Ed25519 identity");
    let signature_b64url = identity
        .sign_challenge_nonce_b64url(&challenge.nonce_b64url)
        .expect("sign challenge nonce");
    let verified = http
        .auth_verify(&VerifyChallengeRequest {
            client_id: creds1.client_id.clone(),
            challenge_id: challenge.challenge_id,
            signature_b64url,
        })
        .await
        .expect("POST /api/v1/auth/verify");
    let status_after_verify = http
        .device_status(&verified.access_token)
        .await
        .expect("access_token_3 from Ed25519 verify must work on /device/status");
    assert_eq!(status_after_verify.device_id, ready.device_id);

    // Reuse stale refresh_token_1 -> 401 REFRESH_TOKEN_REVOKED + family revocation
    let reuse_err = http
        .refresh_token(&TokenRefreshRequest {
            client_id: creds1.client_id.clone(),
            refresh_token: refresh_token_1,
        })
        .await
        .expect_err("reusing rotated refresh_token_1 must fail");
    assert_eq!(reuse_err.http_status(), Some(401));
    assert_eq!(reuse_err.error_code(), Some("REFRESH_TOKEN_REVOKED"));

    let family_revoked_err = http
        .refresh_token(&TokenRefreshRequest {
            client_id: creds1.client_id.clone(),
            refresh_token: refresh_token_2,
        })
        .await
        .expect_err("family revocation must invalidate refresh_token_2");
    assert_eq!(family_revoked_err.http_status(), Some(401));
    assert_eq!(family_revoked_err.error_code(), Some("REFRESH_TOKEN_REVOKED"));

    // =========================================================================
    // Phase 4: WSS Auth, Heartbeat RTT, capability.changed, Drop+Replay, sync.required Gap
    // =========================================================================
    eprintln!("[IG-1] Phase 4: Full-duplex WSS auth, RTT, capability.changed, drop+replay, sync.required");

    control.set_approval("approved").await;
    let ws_window = control.open_pairing().await;
    let ws_store = Arc::new(InMemoryCredentialStore::new());
    let ws_auth = Arc::new(AuthManager::new(Arc::clone(&http), Arc::clone(&ws_store)));
    let ws_pair = ws_auth
        .pair_device(&ws_window.pairing_code, "e2e-ws-client", ClientOs::Linux)
        .await
        .expect("pair WS client");

    let sync = SyncManager::new();
    sync.upsert_profile(DeviceProfile {
        device_id: ready.device_id.clone(),
        device_name: ready.device_name.clone(),
        client_id: ws_pair.client_id.clone(),
        tailscale_host: ready.host.clone(),
        optional_lan_ip: None,
        spki_sha256_pin: ready.spki_sha256.clone(),
        connection_state: DeviceConnectionState::Disconnected,
        last_rtt_ms: None,
        last_seen_seq: None,
        last_status: None,
        last_capabilities: None,
    })
    .await;

    let mut rx = sync.subscribe();
    let ws_session =
        spawn_ws_session(endpoint.clone(), Arc::clone(&ws_auth), &sync, &ready.device_id, None)
            .await;

    // 4a. Connected (auth.ok)
    wait_for_sync_event(&mut rx, Duration::from_secs(10), "initial auth.ok Connected", |ev| {
        matches!(ev, WsClientEvent::Connected { .. })
    })
    .await;
    assert_eq!(
        sync.get_profile(&ready.device_id).await.unwrap().connection_state,
        DeviceConnectionState::Connected
    );

    // 4b. Heartbeat RTT (< 5000 ms; server heartbeatIntervalMs = 1000)
    let rtt_env = wait_for_sync_event(&mut rx, Duration::from_secs(8), "HeartbeatRtt", |ev| {
        matches!(ev, WsClientEvent::HeartbeatRtt { .. })
    })
    .await;
    if let WsClientEvent::HeartbeatRtt { rtt_ms, .. } = rtt_env.event {
        assert!(rtt_ms < 5000, "unexpectedly high loopback RTT: {rtt_ms}ms");
    }
    assert!(sync.get_profile(&ready.device_id).await.unwrap().last_rtt_ms.is_some());

    // 4c. Live capability.changed (shizuku_active=false)
    let emitted_cap = control.emit_capability_changed(false).await;
    assert!(!emitted_cap.shizuku_active);
    wait_for_sync_event(
        &mut rx,
        Duration::from_secs(8),
        "capability.changed domain event",
        |ev| {
            matches!(
                ev,
                WsClientEvent::DomainEvent { envelope }
                    if envelope.event_type == "capability.changed"
                        && envelope.seq == Some(emitted_cap.seq)
            )
        },
    )
    .await;
    let cached_caps = sync
        .get_profile(&ready.device_id)
        .await
        .unwrap()
        .last_capabilities
        .expect("SyncManager must cache capability.changed snapshot");
    assert!(!cached_caps.shizuku_active);

    // 4d. Sudden WS drop + 3 missed events -> auto-reconnect & exact resume_from_seq replay
    control.drop_ws().await;
    let burst3 = control.emit_burst(3).await;
    assert_eq!(burst3.count, 3);
    eprintln!(
        "[IG-1] Dropped WS and emitted 3 burst events: seq {}..={}",
        burst3.first_seq, burst3.last_seq
    );

    let mut saw_replayed_auth_ok = false;
    let mut replayed_seqs = Vec::new();
    let replay_deadline = Instant::now() + Duration::from_secs(15);
    while !(saw_replayed_auth_ok && replayed_seqs.len() == 3) {
        let remaining = replay_deadline
            .checked_duration_since(Instant::now())
            .expect("timed out waiting for reconnect replay_status=replayed + 3 battery.changed events");
        let ev = wait_for_sync_event(
            &mut rx,
            remaining,
            "reconnected auth.ok or replayed battery.changed event",
            |ev| {
                matches!(ev, WsClientEvent::Connected { .. })
                    || matches!(
                        ev,
                        WsClientEvent::DomainEvent { envelope }
                            if envelope.event_type == "battery.changed"
                                && envelope.seq.is_some_and(|s| s >= burst3.first_seq && s <= burst3.last_seq)
                    )
            },
        )
        .await;
        match ev.event {
            WsClientEvent::Connected { auth_ok } => {
                assert_eq!(auth_ok.replay_status, WsReplayStatus::Replayed);
                assert!(
                    auth_ok.replayed_count >= 3,
                    "expected >= 3 replayed events, got {}",
                    auth_ok.replayed_count
                );
                saw_replayed_auth_ok = true;
            }
            WsClientEvent::DomainEvent { envelope } => {
                replayed_seqs.push(envelope.seq.unwrap());
            }
            _ => {}
        }
    }
    let expected_seqs: Vec<u64> = (burst3.first_seq..=burst3.last_seq).collect();
    assert_eq!(
        replayed_seqs, expected_seqs,
        "replayed events must arrive in exact monotonic seq order"
    );
    assert!(
        sync.get_profile(&ready.device_id)
            .await
            .unwrap()
            .last_seen_seq
            .unwrap_or(0)
            >= burst3.last_seq
    );

    // 4e. Ring-buffer overflow (>500 events while offline) -> GapDetected + sync.required
    let _ = ws_session.shutdown_tx.send(true);
    let _ = time::timeout(Duration::from_secs(5), ws_session.ws_handle).await;
    let _ = time::timeout(Duration::from_secs(5), ws_session.pump_handle).await;

    let stale_seq = sync
        .get_profile(&ready.device_id)
        .await
        .unwrap()
        .last_seen_seq
        .expect("stale_seq recorded");
    let burst510 = control.emit_burst(510).await;
    assert_eq!(burst510.count, 510);
    eprintln!(
        "[IG-1] Emitted 510-event burst ({}..={}) while offline (stale_seq={stale_seq})",
        burst510.first_seq, burst510.last_seq
    );

    let mut rx_gap = sync.subscribe();
    let ws_gap_session = spawn_ws_session(
        endpoint.clone(),
        Arc::clone(&ws_auth),
        &sync,
        &ready.device_id,
        Some(stale_seq),
    )
    .await;

    let mut saw_gap_detected = false;
    let mut saw_sync_required = false;
    let gap_deadline = Instant::now() + Duration::from_secs(10);
    while !(saw_gap_detected && saw_sync_required) {
        let remaining = gap_deadline
            .checked_duration_since(Instant::now())
            .expect("timed out waiting for GapDetected + sync.required");
        let env = wait_for_sync_event(
            &mut rx_gap,
            remaining,
            "GapDetected or SyncRequired",
            |ev| {
                matches!(
                    ev,
                    WsClientEvent::Connected { .. } | WsClientEvent::SyncRequired { .. }
                )
            },
        )
        .await;
        match env.event {
            WsClientEvent::Connected { auth_ok } => {
                assert_eq!(auth_ok.replay_status, WsReplayStatus::GapDetected);
                saw_gap_detected = true;
            }
            WsClientEvent::SyncRequired { payload } => {
                assert_eq!(payload.reason, WsSyncRequiredReason::BufferOverflow);
                saw_sync_required = true;
            }
            _ => {}
        }
    }

    // =========================================================================
    // Phase 5: Self-Revocation (4003) & Owner Kill Switch (4005)
    // =========================================================================
    eprintln!("[IG-1] Phase 5: Self-revocation (4003 CLIENT_REVOKED) & Kill Switch (4005)");

    // 5a. Self-revoke while connected on WS -> 4003 CLIENT_REVOKED terminal stop
    ws_auth
        .revoke_self()
        .await
        .expect("POST /api/v1/auth/revoke must succeed with 204");

    wait_for_sync_event(
        &mut rx_gap,
        Duration::from_secs(10),
        "Stopped(ClientRevoked) after self-revoke",
        |ev| {
            matches!(
                ev,
                WsClientEvent::Stopped {
                    reason: WsStopReason::ClientRevoked
                }
            )
        },
    )
    .await;
    assert_eq!(
        sync.get_profile(&ready.device_id).await.unwrap().connection_state,
        DeviceConnectionState::Revoked
    );
    time::timeout(Duration::from_secs(5), ws_gap_session.ws_handle)
        .await
        .expect("WsClient must exit promptly on 4003 CLIENT_REVOKED")
        .expect("ws_gap_handle join");
    let _ = time::timeout(Duration::from_secs(5), ws_gap_session.pump_handle).await;
    drop(ws_gap_session._cmd_tx);
    drop(ws_gap_session.shutdown_tx);

    // 5b. Owner Kill Switch -> server.shutting_down + 4005 SERVER_STOPPED_BY_OWNER
    control.set_approval("approved").await;
    let ks_window = control.open_pairing().await;
    let ks_store = Arc::new(InMemoryCredentialStore::new());
    let ks_auth = Arc::new(AuthManager::new(Arc::clone(&http), Arc::clone(&ks_store)));
    let ks_pair = ks_auth
        .pair_device(&ks_window.pairing_code, "e2e-killswitch-client", ClientOs::Windows)
        .await
        .expect("pair kill-switch test client");

    let sync_ks = SyncManager::new();
    sync_ks
        .upsert_profile(DeviceProfile {
            device_id: ready.device_id.clone(),
            device_name: ready.device_name.clone(),
            client_id: ks_pair.client_id.clone(),
            tailscale_host: ready.host.clone(),
            optional_lan_ip: None,
            spki_sha256_pin: ready.spki_sha256.clone(),
            connection_state: DeviceConnectionState::Disconnected,
            last_rtt_ms: None,
            last_seen_seq: None,
            last_status: None,
            last_capabilities: None,
        })
        .await;

    let mut rx_ks = sync_ks.subscribe();
    let ws_ks_session =
        spawn_ws_session(endpoint.clone(), Arc::clone(&ks_auth), &sync_ks, &ready.device_id, None)
            .await;

    wait_for_sync_event(&mut rx_ks, Duration::from_secs(10), "kill-switch WS Connected", |ev| {
        matches!(ev, WsClientEvent::Connected { .. })
    })
    .await;

    // Exercise M3, M4, M5 (resumable transfers & streaming commands) and I-06 security sweep live!
    m3_m6_e2e::run(&ready.device_id, Arc::clone(&http), Arc::clone(&ks_auth), &mut rx_ks).await;

    control.kill_switch().await;

    let mut saw_shutting_down = false;
    let mut saw_owner_stopped = false;
    let ks_deadline = Instant::now() + Duration::from_secs(10);
    while !(saw_shutting_down && saw_owner_stopped) {
        let remaining = ks_deadline
            .checked_duration_since(Instant::now())
            .expect("timed out waiting for ServerShuttingDown + Stopped(OwnerStoppedServer)");
        let env = wait_for_sync_event(
            &mut rx_ks,
            remaining,
            "ServerShuttingDown or OwnerStoppedServer",
            |ev| {
                matches!(
                    ev,
                    WsClientEvent::ServerShuttingDown { .. } | WsClientEvent::Stopped { .. }
                )
            },
        )
        .await;
        match env.event {
            WsClientEvent::ServerShuttingDown { payload } => {
                assert_eq!(payload.reason, WsShutdownReason::OwnerKillSwitch);
                saw_shutting_down = true;
            }
            WsClientEvent::Stopped {
                reason: WsStopReason::OwnerStoppedServer,
            } => {
                saw_owner_stopped = true;
            }
            _ => {}
        }
    }
    assert_eq!(
        sync_ks.get_profile(&ready.device_id).await.unwrap().connection_state,
        DeviceConnectionState::OwnerStopped
    );
    time::timeout(Duration::from_secs(5), ws_ks_session.ws_handle)
        .await
        .expect("WsClient must exit cleanly on 4005 SERVER_STOPPED_BY_OWNER")
        .expect("ws_ks_handle join");
    let _ = time::timeout(Duration::from_secs(5), ws_ks_session.pump_handle).await;
    drop(ws_ks_session._cmd_tx);
    drop(ws_ks_session.shutdown_tx);

    // =========================================================================
    // Phase 6: Pairing Brute-Force Lockout (429 PAIRING_LOCKED) — Run Last
    // =========================================================================
    eprintln!("[IG-1] Phase 6: Pairing brute-force lockout (5 invalid codes -> 429 PAIRING_LOCKED)");

    control.set_approval("approved").await;
    let _lockout_window = control.open_pairing().await;
    let probe_key = Ed25519Identity::generate().public_key_b64url();

    let mut saw_locked = false;
    for attempt in 1..=6 {
        let err = http
            .pair(&PairRequest {
                pairing_code: format!("WRONG00{attempt}"),
                client_name: "e2e-bruteforce-probe".to_owned(),
                client_os: ClientOs::Linux,
                client_public_key: probe_key.clone(),
            })
            .await
            .expect_err("invalid pairing code must fail");

        if err.http_status() == Some(429) && err.error_code() == Some("PAIRING_LOCKED") {
            eprintln!("[IG-1] Pairing lockout triggered on attempt #{attempt} (429 PAIRING_LOCKED)");
            saw_locked = true;
            break;
        }
        assert_eq!(
            err.http_status(),
            Some(401),
            "expected 401 PAIRING_CODE_INVALID before lockout on attempt #{attempt}, got {err:?}"
        );
        assert_eq!(err.error_code(), Some("PAIRING_CODE_INVALID"));
    }
    assert!(
        saw_locked,
        "server must enforce 429 PAIRING_LOCKED after 5 failed pairing attempts"
    );

    eprintln!("[IG-1] ALL 6 E2E INTEGRATION GATE PHASES PASSED!");
}
