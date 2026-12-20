import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import type {
  CapabilitiesSnapshot,
  NotificationItem,
  NotificationListResponse,
  NotificationRemovedEvent,
} from "../../contracts/v1.ts";
import type { DesktopTransport, DeviceProfile } from "../../lib/tauri.ts";
import { NotificationCenterPanel } from "./NotificationCenterPanel.tsx";
import { createNotificationsStore, filterNotifications } from "./store.ts";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const SHARED_VALID_FIXTURES_DIR = path.resolve(
  __dirname,
  "../../../../../shared/fixtures/json/valid",
);

function loadValidFixture<T>(filename: string): T {
  const raw = fs.readFileSync(
    path.join(SHARED_VALID_FIXTURES_DIR, filename),
    "utf8",
  );
  return JSON.parse(raw) as T;
}

const SAMPLE_DEVICE: DeviceProfile = {
  device_id: "dev_pixel9",
  device_name: "Pixel 9 Pro",
  client_id: "cli_desktop1",
  tailscale_host: "100.88.12.34",
  optional_lan_ip: null,
  spki_sha256_pin: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU",
  connection_state: "connected",
  last_rtt_ms: 14,
  last_seen_seq: 100,
  last_status: null,
  last_capabilities: null,
};

function createNotifMockTransport(
  overrides: Partial<DesktopTransport> = {},
): DesktopTransport {
  const listFixture = loadValidFixture<NotificationListResponse>(
    "notification-list.json",
  );
  return {
    isNativeTauri: () => true,
    getDesktopRuntimeInfo: async () => ({
      app_version: "0.1.0",
      contract_version: "1.0.0",
      sbsp_protocol: "sbsp/1",
      native_video_enabled: false,
    }),
    getHostDefaults: async () => ({
      client_os: "linux",
      client_name: "workstation",
    }),
    listDeviceProfiles: async () => [SAMPLE_DEVICE],
    getDeviceAuthState: async () => "authenticated",
    fetchDeviceHealth: async () => {
      throw new Error("unused");
    },
    pairDevice: async () => SAMPLE_DEVICE,
    fetchDeviceStatus: async () => {
      throw new Error("unused");
    },
    fetchDeviceCapabilities: async () => {
      throw new Error("unused");
    },
    connectDeviceEvents: async () => {},
    disconnectDeviceEvents: async () => {},
    revokeDevice: async () => {},
    removeLocalDeviceProfile: async () => {},
    startMirrorSession: async () => {
      throw new Error("unused");
    },
    stopMirrorSession: async () => {},
    sendMirrorGlobalAction: async () => {},
    sendMirrorClipboard: async () => {},
    sendMirrorText: async () => {},
    requestMirrorKeyframe: async () => {},
    updateMirrorSession: async () => {
      throw new Error("unused");
    },
    setMirrorScreenOff: async () => {
      throw new Error("unused");
    },
    listNotifications: async () => listFixture,
    dismissNotification: async () => {},
    dismissAllNotifications: async () => {},
    invokeNotificationAction: async () => {},
    fetchNotificationIcon: async () => "data:image/png;base64,iVBORw0KGgo=",
    getBattery: async () => {
      throw new Error("unused");
    },
    getBatteryConfig: async () => {
      throw new Error("unused");
    },
    updateBatteryConfig: async () => {
      throw new Error("unused");
    },
    getConnectivity: async () => {
      throw new Error("unused");
    },
    toggleRadio: async () => {
      throw new Error("unused");
    },
    listenDeviceEvents: async () => () => {},
    listenMirrorEvents: async () => () => {},
    ...overrides,
  };
}

describe("Notifications store & real-time WSS sync (Task C-11)", () => {
  it("loads golden notification fixture, caches icons, and handles icon 404 gracefully", async () => {
    const fetchIcon = vi.fn(async (_dev: string, pkg: string) => {
      if (pkg === "org.thoughtcrime.securesms") {
        return "data:image/png;base64,AAAA";
      }
      throw new Error("RESOURCE_NOT_FOUND");
    });
    const transport = createNotifMockTransport({
      fetchNotificationIcon: fetchIcon,
    });
    const store = createNotificationsStore(() => transport);

    await store.getState().loadNotifications("dev_pixel9");
    await store
      .getState()
      .ensureIcons("dev_pixel9", [
        "org.thoughtcrime.securesms",
        "com.missing.app",
      ]);

    const state = store.getState();
    const items = state.itemsByDevice.dev_pixel9 ?? [];
    const icons = state.iconsByDevice.dev_pixel9 ?? {};
    expect(items).toHaveLength(1);
    expect(items[0]?.app_name).toBe("Signal");
    expect(icons["org.thoughtcrime.securesms"]).toBe(
      "data:image/png;base64,AAAA",
    );
    expect(icons["com.missing.app"]).toBeNull();
    // Already cached packages must not trigger duplicate fetches
    const callCount = fetchIcon.mock.calls.length;
    await store
      .getState()
      .ensureIcons("dev_pixel9", [
        "org.thoughtcrime.securesms",
        "com.missing.app",
      ]);
    expect(fetchIcon.mock.calls.length).toBe(callCount);
  });

  it("applies live notification.posted, notification.updated, notification.removed, and sync.required", async () => {
    const listSpy = vi.fn(async () =>
      loadValidFixture<NotificationListResponse>("notification-list.json"),
    );
    const transport = createNotifMockTransport({ listNotifications: listSpy });
    const store = createNotificationsStore(() => transport);

    const posted: NotificationItem = {
      key: "0|com.whatsapp|99|null|10001",
      package_name: "com.whatsapp",
      app_name: "WhatsApp",
      title: "Sam",
      text: "Ping",
      big_text: null,
      sub_text: null,
      group_key: null,
      category: "msg",
      posted_at: "2026-12-10T10:25:00.000Z",
      is_clearable: true,
      is_ongoing: false,
      is_redacted_sensitive: false,
      actions: [],
    };

    store.getState().handleDeviceEvent({
      device_id: "dev_pixel9",
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_1",
          type: "notification.posted",
          seq: 101,
          timestamp: "2026-12-10T10:25:00.000Z",
          payload: posted as unknown as Record<string, unknown>,
        },
      },
    });
    expect(store.getState().itemsByDevice.dev_pixel9).toHaveLength(1);
    expect(store.getState().itemsByDevice.dev_pixel9?.[0]?.text).toBe("Ping");

    store.getState().handleDeviceEvent({
      device_id: "dev_pixel9",
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_2",
          type: "notification.updated",
          seq: 102,
          timestamp: "2026-12-10T10:26:00.000Z",
          payload: { ...posted, text: "Ping (edited)" } as unknown as Record<
            string,
            unknown
          >,
        },
      },
    });
    expect(store.getState().itemsByDevice.dev_pixel9?.[0]?.text).toBe(
      "Ping (edited)",
    );

    const removedFixture = loadValidFixture<NotificationRemovedEvent>(
      "notification-removed.json",
    );
    store.getState().handleDeviceEvent({
      device_id: "dev_pixel9",
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_3",
          type: "notification.removed",
          seq: 103,
          timestamp: "2026-12-10T10:27:00.000Z",
          payload: {
            ...removedFixture,
            key: posted.key,
          } as unknown as Record<string, unknown>,
        },
      },
    });
    expect(store.getState().itemsByDevice.dev_pixel9).toHaveLength(0);

    // sync.required for notifications triggers full REST snapshot reload
    store.getState().handleDeviceEvent({
      device_id: "dev_pixel9",
      event: {
        kind: "sync_required",
        payload: {
          reason: "buffer_overflow",
          domains: ["notifications"],
        },
      },
    });
    await vi.waitFor(() => {
      expect(listSpy).toHaveBeenCalledTimes(1);
      expect(store.getState().itemsByDevice.dev_pixel9).toHaveLength(1);
    });
  });

  it("handles inline RemoteInput reply, single dismiss, and dismissAll keeping ongoing items", async () => {
    const invokeSpy = vi.fn(async () => {});
    const dismissSpy = vi.fn(async () => {});
    const dismissAllSpy = vi.fn(async () => {});
    const base = loadValidFixture<NotificationListResponse>(
      "notification-list.json",
    ).items[0]!;
    const ongoing: NotificationItem = {
      ...base,
      key: "0|com.android.systemui|1|null|1000",
      package_name: "com.android.systemui",
      app_name: "System UI",
      title: "Synkro Server Running",
      text: "Tailscale connected",
      big_text: null,
      is_clearable: false,
      is_ongoing: true,
      actions: [],
    };

    const transport = createNotifMockTransport({
      listNotifications: async () => ({ items: [base, ongoing] }),
      invokeNotificationAction: invokeSpy,
      dismissNotification: dismissSpy,
      dismissAllNotifications: dismissAllSpy,
    });
    const store = createNotificationsStore(() => transport);
    await store.getState().loadNotifications("dev_pixel9");

    const ok = await store
      .getState()
      .invokeAction("dev_pixel9", base.key, "reply_0", "See you at 7!");
    expect(ok).toBe(true);
    expect(invokeSpy).toHaveBeenCalledWith(
      "dev_pixel9",
      base.key,
      "reply_0",
      "See you at 7!",
    );
    expect(store.getState().actionFeedback[base.key]?.kind).toBe("success");

    await store.getState().dismissAll("dev_pixel9");
    expect(dismissAllSpy).toHaveBeenCalledWith("dev_pixel9");
    expect(store.getState().itemsByDevice.dev_pixel9).toHaveLength(1);
    expect(store.getState().itemsByDevice.dev_pixel9?.[0]?.is_ongoing).toBe(true);

    // Search/filter helper
    expect(filterNotifications([base, ongoing], "signal", "", true)).toHaveLength(
      1,
    );
    expect(filterNotifications([base, ongoing], "", "", false)).toHaveLength(1);

    // Desktop toast toggle degrades gracefully in headless Node
    await store.getState().setDesktopToastEnabled(true);
    expect(store.getState().desktopToastEnabled).toBe(false);
    expect(store.getState().desktopToastNote).toContain("unavailable");
  });

  it("renders NotificationCenterPanel SSR with sensitive badge, reply form, and permission banner", () => {
    const base = loadValidFixture<NotificationListResponse>(
      "notification-list.json",
    ).items[0]!;
    const sensitiveItem: NotificationItem = {
      ...base,
      key: "0|com.bank.app|77|null|10235",
      package_name: "com.bank.app",
      app_name: "Bank OTP",
      title: "Security Code",
      text: null,
      big_text: null,
      is_redacted_sensitive: true,
      actions: [],
    };
    const caps = loadValidFixture<CapabilitiesSnapshot>(
      "device-capabilities.json",
    );
    const deviceWithPermIssue: DeviceProfile = {
      ...SAMPLE_DEVICE,
      last_capabilities: {
        ...caps,
        features: {
          ...caps.features,
          notifications: {
            status: "permission_required",
            degraded: false,
            remediation:
              "Enable Notification Access in Android Settings for Synkro.",
            details: {},
          },
        },
      },
    };

    const html = renderToStaticMarkup(
      React.createElement(NotificationCenterPanel, {
        device: deviceWithPermIssue,
        items: [base, sensitiveItem],
        icons: { [base.package_name]: "data:image/png;base64,AAAA" },
        loading: false,
        error: null,
        busyKeys: {},
        actionFeedback: {},
        includeOngoing: true,
        searchQuery: "",
        appFilter: "",
        desktopToastEnabled: false,
        desktopToastNote: null,
        onRefresh: () => {},
        onDismiss: () => {},
        onDismissAll: () => {},
        onInvokeAction: async () => true,
        onIncludeOngoingChange: () => {},
        onSearchQueryChange: () => {},
        onAppFilterChange: () => {},
        onDesktopToastChange: () => {},
        onClearFeedback: () => {},
      }),
    );

    expect(html).toContain("Notification Center");
    expect(html).toContain("Enable Notification Access in Android Settings");
    expect(html).toContain("Sensitive · Redacted (Android 15+)");
    expect(html).toContain("Message Alex");
    expect(html).toContain("Mark as read");
  });
});
