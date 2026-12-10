import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import {
  SYNKRO_CONTRACT_VERSION,
  SYNKRO_SBSP_PROTOCOL,
  isCapabilitiesSnapshot,
  isDeviceStatus,
  isErrorEnvelope,
  isHealthResponse,
  isStreamSessionResponse,
  isValidSha256Hex,
  isWsEnvelope,
  type BatteryConfig,
  type BatteryStatus,
  type CapabilitiesSnapshot,
  type CommandCatalogResponse,
  type CommandJob,
  type ConnectivityStatus,
  type CreateStreamSessionRequest,
  type DeviceStatus,
  type ErrorEnvelope,
  type ExecuteCommandRequest,
  type FileListResponse,
  type HealthResponse,
  type InitUploadRequest,
  type LocationConfig,
  type LocationFix,
  type LocationHistoryResponse,
  type NotificationListResponse,
  type NotificationRemovedEvent,
  type PairRequest,
  type PairResponse,
  type RadioToggleRequest,
  type SendSmsRequest,
  type SmsConversationListResponse,
  type SmsStatusEvent,
  type StorageRootListResponse,
  type StreamSessionResponse,
  type UpdateLocationConfigRequest,
  type WsAuthOkPayload,
  type WsAuthPayload,
  type WsEnvelope,
  type WsServerShuttingDownPayload,
  type WsSyncRequiredPayload,
} from "./v1.ts";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const SHARED_FIXTURES_DIR = path.resolve(
  __dirname,
  "../../../../shared/fixtures/json",
);

function loadFixture<T>(relativePath: string): T {
  const fullPath = path.join(SHARED_FIXTURES_DIR, relativePath);
  const raw = fs.readFileSync(fullPath, "utf8");
  return JSON.parse(raw) as T;
}

describe("Synkro contracts-v1.0.0 TypeScript compatibility", () => {
  it("matches canonical common & auth fixtures", () => {
    const health = loadFixture<HealthResponse>("valid/common-health.json");
    expect(isHealthResponse(health)).toBe(true);
    expect(health.contract_version).toBe(SYNKRO_CONTRACT_VERSION);
    expect(health.supported_major_versions).toContain(1);

    const err = loadFixture<ErrorEnvelope>("valid/common-error-envelope.json");
    expect(isErrorEnvelope(err)).toBe(true);
    expect(err.error.code).toBe("PERMISSION_DENIED");

    const pairReq = loadFixture<PairRequest>("valid/common-pair-request.json");
    expect(pairReq.client_os).toBe("linux");

    const pairRes = loadFixture<PairResponse>("valid/common-pair-response.json");
    expect(pairRes.spki_sha256.startsWith("sha256:")).toBe(true);
  });

  it("matches canonical device status & capabilities fixtures", () => {
    const status = loadFixture<DeviceStatus>("valid/device-status.json");
    expect(isDeviceStatus(status)).toBe(true);
    expect(status.api_level).toBeGreaterThanOrEqual(29);

    const caps = loadFixture<CapabilitiesSnapshot>(
      "valid/device-capabilities.json",
    );
    expect(isCapabilitiesSnapshot(caps)).toBe(true);
    expect(caps.features.screen_stream.status).toBe("available");
  });

  it("matches canonical stream fixtures", () => {
    const req = loadFixture<CreateStreamSessionRequest>(
      "valid/stream-create-request.json",
    );
    expect(req.codec).toBe("h264");

    const ready = loadFixture<StreamSessionResponse>(
      "valid/stream-session-response.json",
    );
    expect(isStreamSessionResponse(ready)).toBe(true);
    expect(ready.protocol).toBe(SYNKRO_SBSP_PROTOCOL);
    expect(ready.stream_token?.length).toBe(43);

    const awaiting = loadFixture<StreamSessionResponse>(
      "valid/stream-awaiting-consent.json",
    );
    expect(isStreamSessionResponse(awaiting)).toBe(true);
    expect(awaiting.state).toBe("awaiting_device_consent");
    expect(awaiting.stream_token).toBeNull();
  });

  it("matches canonical websocket envelope and control payload fixtures", () => {
    const env = loadFixture<WsEnvelope<WsAuthPayload>>(
      "valid/ws-envelope-auth.json",
    );
    expect(isWsEnvelope(env)).toBe(true);
    expect(env.type).toBe("auth");

    const authPayload = loadFixture<WsAuthPayload>("valid/ws-auth-payload.json");
    expect(authPayload.protocol_version).toBe(SYNKRO_CONTRACT_VERSION);

    const authOk = loadFixture<WsAuthOkPayload>("valid/ws-auth-ok-payload.json");
    expect(authOk.heartbeat_interval_ms).toBeGreaterThanOrEqual(5000);

    const syncReq = loadFixture<WsSyncRequiredPayload>(
      "valid/ws-sync-required.json",
    );
    expect(syncReq.domains.length).toBeGreaterThan(0);

    const shutdown = loadFixture<WsServerShuttingDownPayload>(
      "valid/ws-server-shutting-down.json",
    );
    expect(shutdown.reason).toBe("owner_kill_switch");
  });

  it("matches canonical feature domain fixtures (notifications, sms, commands, location, files, connectivity, battery)", () => {
    const notifs = loadFixture<NotificationListResponse>(
      "valid/notification-list.json",
    );
    expect(notifs.items.length).toBeGreaterThan(0);

    const notifRemoved = loadFixture<NotificationRemovedEvent>(
      "valid/notification-removed.json",
    );
    expect(notifRemoved.reason).toBe("remote_dismissed");

    const convs = loadFixture<SmsConversationListResponse>(
      "valid/sms-conversations.json",
    );
    expect(convs.items.length).toBeGreaterThan(0);

    const smsSend = loadFixture<SendSmsRequest>("valid/sms-send-request.json");
    expect(smsSend.recipient.length).toBeGreaterThanOrEqual(2);

    const smsStatus = loadFixture<SmsStatusEvent>(
      "valid/sms-status-event.json",
    );
    expect(smsStatus.status).toBe("delivered");

    const catalog = loadFixture<CommandCatalogResponse>(
      "valid/command-catalog.json",
    );
    expect(catalog.templates.length).toBeGreaterThan(0);

    const execReq = loadFixture<ExecuteCommandRequest>(
      "valid/command-execute-template.json",
    );
    expect(execReq.mode).toBe("template");

    const job = loadFixture<CommandJob>("valid/command-job.json");
    expect(job.status).toBe("completed");

    const fix = loadFixture<LocationFix>("valid/location-fix.json");
    expect(fix.latitude).toBeGreaterThanOrEqual(-90);
    expect(fix.latitude).toBeLessThanOrEqual(90);

    const locCfg = loadFixture<LocationConfig>("valid/location-config.json");
    expect([60, 300, 900, 3600]).toContain(locCfg.interval_seconds);

    const locUpdate = loadFixture<UpdateLocationConfigRequest>(
      "valid/location-update-config.json",
    );
    expect(typeof locUpdate.enabled).toBe("boolean");

    const locHist = loadFixture<LocationHistoryResponse>(
      "valid/location-history.json",
    );
    expect(Array.isArray(locHist.items)).toBe(true);

    const roots = loadFixture<StorageRootListResponse>("valid/file-roots.json");
    expect(roots.items.length).toBeGreaterThan(0);

    const files = loadFixture<FileListResponse>("valid/file-list.json");
    expect(Array.isArray(files.items)).toBe(true);

    const uploadInit = loadFixture<InitUploadRequest>(
      "valid/file-upload-init.json",
    );
    expect(isValidSha256Hex(uploadInit.sha256)).toBe(true);

    const conn = loadFixture<ConnectivityStatus>(
      "valid/connectivity-status.json",
    );
    expect(conn.tailscale.vpn_active).toBe(true);

    const radio = loadFixture<RadioToggleRequest>(
      "valid/connectivity-radio-toggle.json",
    );
    expect(radio.radio).toBe("wifi");

    const batt = loadFixture<BatteryStatus>("valid/battery-status.json");
    expect(batt.level_percent).toBeGreaterThanOrEqual(0);
    expect(batt.level_percent).toBeLessThanOrEqual(100);

    const battCfg = loadFixture<BatteryConfig>("valid/battery-config.json");
    expect(battCfg.critical_threshold_percent).toBeLessThan(
      battCfg.low_threshold_percent,
    );
  });

  it("enforces Postel's Law unknown-field tolerance and rejects invalid contract fixtures", () => {
    const healthWithExtra = {
      ...loadFixture<HealthResponse>("valid/common-health.json"),
      future_minor_field: "ignored-safely",
    };
    expect(isHealthResponse(healthWithExtra)).toBe(true);

    const badError = loadFixture<unknown>("invalid/common-error-bad-code.json");
    expect(isErrorEnvelope(badError)).toBe(false);

    const badRotation = loadFixture<unknown>("invalid/device-bad-rotation.json");
    expect(isDeviceStatus(badRotation)).toBe(false);

    const badProto = loadFixture<unknown>(
      "invalid/stream-bad-protocol-const.json",
    );
    expect(isStreamSessionResponse(badProto)).toBe(false);

    const badToken = loadFixture<unknown>(
      "invalid/stream-bad-token-length.json",
    );
    expect(isStreamSessionResponse(badToken)).toBe(false);

    const badWsType = loadFixture<unknown>("invalid/ws-envelope-bad-type.json");
    expect(isWsEnvelope(badWsType)).toBe(false);
  });
});
