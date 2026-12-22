//! Milestone 3, 4, 5 & Milestone 6 (`I-06` Security Sweep) Live Kotlin <-> Rust E2E Module.
//!
//! Invoked by `m1_e2e_integration.rs` against the live pinned TLS 1.3 `:core-server` harness.

use std::fs;
use std::sync::Arc;
use std::time::Duration;

use sha2::{Digest, Sha256};
use tokio::sync::broadcast;
use tokio::time::{self, Instant};
use uuid::Uuid;

use synkro_desktop_lib::auth::keystore::InMemoryCredentialStore;
use synkro_desktop_lib::auth::manager::AuthManager;
use synkro_desktop_lib::contracts::{
    BatteryConfig, ExecuteCommandMode, ExecuteCommandRequest, LocationAccuracyMode, MkdirRequest,
    MoveFileRequest, NotificationActionRequest, RadioToggleRequest, RadioType, SendSmsRequest,
    SynkroPowerSaveConfig, UpdateLocationConfigRequest,
};
use synkro_desktop_lib::net::http::SynkroHttpClient;
use synkro_desktop_lib::net::ws::WsClientEvent;
use synkro_desktop_lib::sync::DeviceEventEnvelope;
use synkro_desktop_lib::transfer::{TransferQueueManager, TransferStatus};

async fn wait_for_domain_event<F>(
    rx: &mut broadcast::Receiver<DeviceEventEnvelope>,
    timeout: Duration,
    label: &str,
    mut predicate: F,
) -> serde_json::Value
where
    F: FnMut(&str, &serde_json::Value) -> bool,
{
    let deadline = Instant::now() + timeout;
    loop {
        let now = Instant::now();
        assert!(now < deadline, "timed out waiting for domain WS event: {label}");
        let remaining = deadline - now;
        match time::timeout(remaining, rx.recv()).await {
            Ok(Ok(env)) => {
                if let WsClientEvent::DomainEvent { envelope: ws_env } = env.event {
                    let event_type = ws_env.event_type.as_str();
                    if predicate(event_type, &ws_env.payload) {
                        return ws_env.payload;
                    }
                }
            }
            Ok(Err(broadcast::error::RecvError::Lagged(_))) => continue,
            Ok(Err(broadcast::error::RecvError::Closed)) => {
                panic!("sync event channel closed while waiting for {label}");
            }
            Err(_) => panic!("timed out waiting for domain WS event: {label}"),
        }
    }
}

async fn wait_for_transfer_terminal(
    mgr: &TransferQueueManager,
    transfer_id: &str,
    timeout: Duration,
) -> synkro_desktop_lib::transfer::TransferItem {
    let deadline = Instant::now() + timeout;
    loop {
        if let Some(item) = mgr.get_transfer(transfer_id).await {
            if matches!(
                item.status,
                TransferStatus::Completed | TransferStatus::Failed | TransferStatus::Canceled
            ) {
                return item;
            }
        }
        assert!(
            Instant::now() < deadline,
            "timed out waiting for transfer {transfer_id} to complete"
        );
        time::sleep(Duration::from_millis(25)).await;
    }
}

pub async fn run(
    device_id: &str,
    http: Arc<SynkroHttpClient>,
    auth: Arc<AuthManager<SynkroHttpClient, InMemoryCredentialStore>>,
    ws_rx: &mut broadcast::Receiver<DeviceEventEnvelope>,
) {
    let token = auth
        .execute_with_auth(|tok| async move { Ok(tok) })
        .await
        .expect("fetch valid access token for M3-M6 E2E");

    // =========================================================================
    // M3 E2E: Notifications, Battery, Connectivity
    // =========================================================================
    eprintln!("[M3-M6 E2E] Verifying Milestone 3 (Notifications, Battery, Connectivity)...");
    let notif_list = http
        .list_notifications(&token, true)
        .await
        .expect("list_notifications");
    assert_eq!(notif_list.items.len(), 1);
    let notif_key = notif_list.items[0].key.clone();

    let icon_bytes = http
        .fetch_notification_icon(&token, "com.synkro.chat")
        .await
        .expect("fetch_notification_icon");
    assert!(icon_bytes.starts_with(&[0x89, 0x50, 0x4E, 0x47]));

    http.invoke_notification_action(
        &token,
        &notif_key,
        "reply_0",
        Some(&NotificationActionRequest {
            reply_text: Some("E2E reply confirmed!".to_owned()),
        }),
    )
    .await
    .expect("invoke_notification_action");

    http.dismiss_notification(&token, &notif_key)
        .await
        .expect("dismiss_notification");
    wait_for_domain_event(ws_rx, Duration::from_secs(5), "notification.removed", |ty, payload| {
        ty == "notification.removed"
            && payload.get("key").and_then(|v| v.as_str()) == Some(notif_key.as_str())
    })
    .await;

    let battery = http.get_battery(&token).await.expect("get_battery");
    assert_eq!(battery.level_percent, 82);
    let updated_bat_cfg = http
        .update_battery_config(
            &token,
            &BatteryConfig {
                low_threshold_percent: 25,
                critical_threshold_percent: 12,
                high_temp_celsius: 44.0,
                local_notification_enabled: true,
                synkro_power_save: SynkroPowerSaveConfig {
                    enabled: true,
                    cap_stream_fps: 15,
                    cap_stream_max_dimension: 720,
                    pause_periodic_location: true,
                },
            },
        )
        .await
        .expect("update_battery_config");
    assert_eq!(updated_bat_cfg.low_threshold_percent, 25);

    let conn = http.get_connectivity(&token).await.expect("get_connectivity");
    assert!(conn.tailscale.vpn_active);
    let toggled = http
        .toggle_radio(
            &token,
            &RadioToggleRequest {
                radio: RadioType::Wifi,
                enabled: false,
                force: false,
            },
        )
        .await
        .expect("toggle_radio wifi off");
    assert!(!toggled.wifi.connected);

    // =========================================================================
    // M4 E2E: SMS & Transparent Location
    // =========================================================================
    eprintln!("[M3-M6 E2E] Verifying Milestone 4 (SMS idempotency & Location)...");
    let subs = http
        .list_sms_subscriptions(&token)
        .await
        .expect("list_sms_subscriptions");
    assert_eq!(subs.items.len(), 1);
    let convs = http
        .list_sms_conversations(&token, Some(20), None)
        .await
        .expect("list_sms_conversations");
    assert_eq!(convs.items.len(), 1);

    let client_msg_id = Uuid::new_v4().to_string();
    let sms_req = SendSmsRequest {
        client_message_id: client_msg_id.clone(),
        recipient: "+15550109988".to_owned(),
        body: "Live E2E SMS payload".to_owned(),
        subscription_id: Some(1),
    };
    let send1 = http.send_sms(&token, &sms_req).await.expect("send_sms #1");
    let send2 = http
        .send_sms(&token, &sms_req)
        .await
        .expect("send_sms idempotent retry #2");
    assert_eq!(
        send1.message_id, send2.message_id,
        "idempotent client_message_id retry must return identical message_id"
    );

    let fix = http
        .get_current_location(&token, Some(&LocationAccuracyMode::Balanced), Some(5000), Some(60_000))
        .await
        .expect("get_current_location");
    assert!((fix.latitude - 14.5995).abs() < 0.01);
    let loc_cfg = http
        .update_location_config(
            &token,
            &UpdateLocationConfigRequest {
                enabled: true,
                interval_seconds: 300,
                accuracy: LocationAccuracyMode::HighAccuracy,
            },
        )
        .await
        .expect("update_location_config");
    assert!(loc_cfg.enabled);
    let loc_hist = http
        .get_location_history(&token, None, Some(50), None)
        .await
        .expect("get_location_history");
    assert!(!loc_hist.items.is_empty());

    // =========================================================================
    // M5 E2E: Resumable File Transfer Queue (Chunked Upload + Range .part Resume)
    // =========================================================================
    eprintln!("[M3-M6 E2E] Verifying Milestone 5 (Resumable Chunked Upload & Range Download)...");
    let roots = http
        .list_storage_roots(&token)
        .await
        .expect("list_storage_roots");
    assert_eq!(roots.items[0].root_id, "primary");

    let listing = http
        .list_files(&token, "primary", "/Android", Some(50), None, Some("name"))
        .await
        .expect("list_files /Android");
    let android_data = listing
        .items
        .iter()
        .find(|e| e.name.eq_ignore_ascii_case("data"))
        .expect("Android/data entry should appear in listing");
    assert!(
        android_data.os_restricted,
        "Android/data must be flagged os_restricted=true"
    );

    http.create_directory(
        &token,
        &MkdirRequest {
            root_id: "primary".to_owned(),
            path: "/E2eUploads".to_owned(),
        },
    )
    .await
    .expect("create_directory");

    // Generate a 220 KiB deterministic binary payload spanning multiple 64 KiB chunks
    let temp_dir = std::env::temp_dir().join(format!("synkro-e2e-trf-{}", Uuid::new_v4().simple()));
    fs::create_dir_all(&temp_dir).expect("create local temp dir");
    let local_src = temp_dir.join("payload.bin");
    let payload: Vec<u8> = (0..(220 * 1024)).map(|i| ((i * 31 + 17) % 251) as u8).collect();
    let expected_sha = format!("{:x}", Sha256::digest(&payload));
    fs::write(&local_src, &payload).expect("write local upload source");

    let transfer_mgr = TransferQueueManager::new(65_536);
    let upload_item = transfer_mgr
        .enqueue_upload(
            device_id.to_owned(),
            Arc::clone(&http),
            Arc::clone(&auth),
            "primary".to_owned(),
            "/E2eUploads/payload.bin".to_owned(),
            local_src.clone(),
            true,
        )
        .await
        .expect("enqueue_upload");
    let upload_done =
        wait_for_transfer_terminal(&transfer_mgr, &upload_item.transfer_id, Duration::from_secs(15))
            .await;
    assert_eq!(
        upload_done.status,
        TransferStatus::Completed,
        "chunked upload failed: {:?}",
        upload_done.error
    );

    let remote_stat = http
        .stat_file(&token, "primary", "/E2eUploads/payload.bin", true)
        .await
        .expect("stat_file with SHA-256");
    assert_eq!(remote_stat.size_bytes as usize, payload.len());
    assert_eq!(remote_stat.sha256.as_deref(), Some(expected_sha.as_str()));

    // Move uploaded file & then test RFC 9110 Range download resuming from an existing .part prefix!
    http.move_file(
        &token,
        &MoveFileRequest {
            root_id: "primary".to_owned(),
            source_path: "/E2eUploads/payload.bin".to_owned(),
            destination_path: "/E2eUploads/payload_moved.bin".to_owned(),
            overwrite: true,
        },
    )
    .await
    .expect("move_file");

    let local_dst = temp_dir.join("downloaded.bin");
    let part_file = temp_dir.join("downloaded.bin.part");
    // Pre-seed the first 70 KiB in .part to force a true HTTP 206 Range resume from byte 71680!
    fs::write(&part_file, &payload[..(70 * 1024)]).expect("seed partial .part file");

    let dl_item = transfer_mgr
        .enqueue_download(
            device_id.to_owned(),
            Arc::clone(&http),
            Arc::clone(&auth),
            "primary".to_owned(),
            "/E2eUploads/payload_moved.bin".to_owned(),
            local_dst.clone(),
        )
        .await
        .expect("enqueue_download");
    let dl_done =
        wait_for_transfer_terminal(&transfer_mgr, &dl_item.transfer_id, Duration::from_secs(15))
            .await;
    assert_eq!(
        dl_done.status,
        TransferStatus::Completed,
        "resumed Range download failed: {:?}",
        dl_done.error
    );
    let downloaded_bytes = fs::read(&local_dst).expect("read downloaded file");
    assert_eq!(downloaded_bytes.len(), payload.len());
    assert_eq!(format!("{:x}", Sha256::digest(&downloaded_bytes)), expected_sha);
    assert!(!part_file.exists(), ".part file must be atomically renamed on completion");

    http.delete_file(&token, "primary", "/E2eUploads", true)
        .await
        .expect("delete_file recursive");
    let _ = fs::remove_dir_all(&temp_dir);

    // =========================================================================
    // M5 E2E: Remote Debugging Console (Streaming WSS + Cancellation)
    // =========================================================================
    eprintln!("[M3-M6 E2E] Verifying Milestone 5 (Remote Commands streaming & cancellation)...");
    let catalog = http
        .get_command_catalog(&token)
        .await
        .expect("get_command_catalog");
    assert!(catalog.policy.readonly_enabled);
    assert!(!catalog.policy.arbitrary_shell_enabled);

    // Synchronous template command
    let sync_job = http
        .execute_command(
            &token,
            &ExecuteCommandRequest {
                mode: ExecuteCommandMode::Template,
                template_id: Some("getprop_list".to_owned()),
                template_args: None,
                command: None,
                timeout_ms: Some(10_000),
                max_output_bytes: None,
                stream_output: Some(false),
            },
        )
        .await
        .expect("execute sync template");
    assert_eq!(sync_job.exit_code, Some(0));
    assert!(sync_job.stdout.as_deref().unwrap_or("").contains("15"));

    // Long-running streaming command + live WSS command.output + REST cancel -> command.completed(canceled)
    let mut long_args = serde_json::Map::new();
    long_args.insert("tag".to_owned(), serde_json::Value::String("LONG_STREAM".to_owned()));
    let stream_job = http
        .execute_command(
            &token,
            &ExecuteCommandRequest {
                mode: ExecuteCommandMode::Template,
                template_id: Some("logcat_tail".to_owned()),
                template_args: Some(long_args),
                command: None,
                timeout_ms: Some(30_000),
                max_output_bytes: None,
                stream_output: Some(true),
            },
        )
        .await
        .expect("execute streaming template");
    let stream_cmd_id = stream_job.command_id.clone();

    wait_for_domain_event(ws_rx, Duration::from_secs(5), "command.output", |ty, payload| {
        ty == "command.output"
            && payload.get("command_id").and_then(|v| v.as_str()) == Some(stream_cmd_id.as_str())
    })
    .await;

    http.cancel_command_job(&token, &stream_cmd_id)
        .await
        .expect("cancel_command_job");

    let completed_payload = wait_for_domain_event(
        ws_rx,
        Duration::from_secs(5),
        "command.completed (canceled)",
        |ty, payload| {
            ty == "command.completed"
                && payload.get("command_id").and_then(|v| v.as_str())
                    == Some(stream_cmd_id.as_str())
        },
    )
    .await;
    assert_eq!(
        completed_payload.get("status").and_then(|v| v.as_str()),
        Some("canceled")
    );

    // =========================================================================
    // I-06 Live Security Verification Sweep
    // =========================================================================
    eprintln!("[M3-M6 E2E] Running I-06 Live Security Verification Sweep...");

    // 1. Path traversal escape must be blocked with 403 PATH_OUTSIDE_ROOT
    let traversal_err = http
        .stat_file(&token, "primary", "/../../etc/passwd", false)
        .await
        .expect_err("path traversal must fail");
    assert_eq!(traversal_err.http_status(), Some(403));
    assert_eq!(traversal_err.error_code(), Some("PATH_OUTSIDE_ROOT"));

    // 2. Android/data scoped storage path must be blocked with 403 PATH_RESTRICTED_BY_OS
    let restricted_err = http
        .stat_file(&token, "primary", "/Android/data/com.secret/db", false)
        .await
        .expect_err("Android/data access must fail");
    assert_eq!(restricted_err.http_status(), Some(403));
    assert_eq!(restricted_err.error_code(), Some("PATH_RESTRICTED_BY_OS"));

    // 3. Arbitrary shell must be blocked when policy is disabled (403 COMMAND_POLICY_DISABLED)
    let shell_err = http
        .execute_command(
            &token,
            &ExecuteCommandRequest {
                mode: ExecuteCommandMode::Shell,
                template_id: None,
                template_args: None,
                command: Some("id".to_owned()),
                timeout_ms: Some(5000),
                max_output_bytes: None,
                stream_output: Some(false),
            },
        )
        .await
        .expect_err("arbitrary shell must fail when disabled");
    assert_eq!(shell_err.http_status(), Some(403));
    assert_eq!(shell_err.error_code(), Some("COMMAND_POLICY_DISABLED"));

    // 4. Mutating template must be blocked when Tier 2 is disabled (403 COMMAND_POLICY_DISABLED)
    let mutating_err = http
        .execute_command(
            &token,
            &ExecuteCommandRequest {
                mode: ExecuteCommandMode::Template,
                template_id: Some("am_force_stop".to_owned()),
                template_args: None,
                command: None,
                timeout_ms: Some(5000),
                max_output_bytes: None,
                stream_output: Some(false),
            },
        )
        .await
        .expect_err("mutating template must fail when disabled");
    assert_eq!(mutating_err.http_status(), Some(403));
    assert_eq!(mutating_err.error_code(), Some("COMMAND_POLICY_DISABLED"));

    // 5. Shell metacharacter injection in template args must be rejected with 400 VALIDATION_ERROR
    let mut inject_args = serde_json::Map::new();
    inject_args.insert(
        "prefix".to_owned(),
        serde_json::Value::String("ro.build; rm -rf /".to_owned()),
    );
    let inject_err = http
        .execute_command(
            &token,
            &ExecuteCommandRequest {
                mode: ExecuteCommandMode::Template,
                template_id: Some("getprop_list".to_owned()),
                template_args: Some(inject_args),
                command: None,
                timeout_ms: Some(5000),
                max_output_bytes: None,
                stream_output: Some(false),
            },
        )
        .await
        .expect_err("template arg shell injection must fail");
    assert_eq!(inject_err.http_status(), Some(400));
    assert_eq!(inject_err.error_code(), Some("VALIDATION_ERROR"));

    eprintln!("[M3-M6 E2E] ALL M3, M4, M5 & I-06 LIVE SECURITY CHECKS PASSED!");
}
