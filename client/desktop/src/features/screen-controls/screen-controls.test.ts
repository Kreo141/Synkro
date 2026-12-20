import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import type { StreamSessionResponse } from "../../contracts/v1.ts";
import type {
  DesktopTransport,
  DeviceProfile,
  MirrorTelemetry,
} from "../../lib/tauri.ts";
import { ScreenMirrorPanel } from "./ScreenMirrorPanel.tsx";
import {
  SBSP_GLOBAL_ACTIONS,
  DEFAULT_QUALITY,
  createScreenMirrorStore,
} from "./store.ts";

const SAMPLE_SESSION: StreamSessionResponse = {
  session_id: "str_01test",
  state: "ready",
  backend: "shizuku_scrcpy",
  protocol: "sbsp/1",
  stream_port: 8444,
  stream_token: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
  stream_token_expires_at: "2026-12-12T03:00:00Z",
  codec: "h264",
  width: 1080,
  height: 2400,
  max_fps: 60,
  bitrate_bps: 8_000_000,
  turn_screen_off: false,
  input_enabled: true,
  created_at: "2026-12-12T02:59:00Z",
};

const SAMPLE_DEVICE: DeviceProfile = {
  device_id: "dev_pixel9",
  device_name: "Pixel 9 Pro",
  client_id: "cli_desktop1",
  tailscale_host: "100.88.12.34",
  optional_lan_ip: null,
  spki_sha256_pin: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU",
  connection_state: "connected",
  last_rtt_ms: 11,
  last_seen_seq: 42,
  last_status: null,
  last_capabilities: null,
};

function createMirrorMockTransport(
  overrides: Partial<DesktopTransport> = {},
): DesktopTransport {
  return {
    isNativeTauri: () => true,
    getDesktopRuntimeInfo: async () => ({
      app_version: "0.1.0",
      contract_version: "1.0.0",
      sbsp_protocol: "sbsp/1",
      native_video_enabled: true,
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
    startMirrorSession: async () => ({
      session: SAMPLE_SESSION,
      launched: true,
      message: "Native mirror window launched.",
    }),
    stopMirrorSession: async () => {},
    sendMirrorGlobalAction: async () => {},
    sendMirrorClipboard: async () => {},
    sendMirrorText: async () => {},
    requestMirrorKeyframe: async () => {},
    updateMirrorSession: async () => {
      throw new Error("unused");
    },
    setMirrorScreenOff: async (turnScreenOff) => ({
      ...SAMPLE_SESSION,
      turn_screen_off: turnScreenOff,
    }),
    listNotifications: async () => ({ items: [] }),
    dismissNotification: async () => {},
    dismissAllNotifications: async () => {},
    invokeNotificationAction: async () => {},
    fetchNotificationIcon: async () => "data:image/png;base64,",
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

describe("ScreenMirrorStore lifecycle & live child telemetry (C-08 & C-09)", () => {
  it("tracks launch, telemetry, clipboard sync, screen-off PATCH, global actions, and close", async () => {
    const sentActions: number[] = [];
    let pushedClip: { text: string; paste: boolean } | null = null;
    const transport = createMirrorMockTransport({
      sendMirrorGlobalAction: async (id) => {
        sentActions.push(id);
      },
      sendMirrorClipboard: async (text, pasteImmediately) => {
        pushedClip = { text, paste: pasteImmediately };
      },
    });
    const store = createScreenMirrorStore(() => transport);

    await store.getState().startMirror(SAMPLE_DEVICE.device_id);
    expect(store.getState().isRunning).toBe(true);
    expect(store.getState().activeDeviceId).toBe(SAMPLE_DEVICE.device_id);

    // Telemetry event updates live HUD fields
    store.getState().handleMirrorEvent({
      device_id: SAMPLE_DEVICE.device_id,
      session_id: SAMPLE_SESSION.session_id,
      event: {
        kind: "telemetry",
        fps: 59.7,
        rtt_ms: 9,
        decoder_backend: "HW: VA-API",
        backend_mode: "Shizuku (scrcpy)",
        width: 1080,
        height: 2400,
        rotation_deg: 0,
        dropped_frames: 1,
        bitrate_bps: 8_000_000,
        screen_on: true,
        flag_secure: false,
        turn_screen_off: false,
      },
    });
    expect(store.getState().telemetry?.fps).toBeCloseTo(59.7, 1);
    expect(store.getState().telemetry?.decoder_backend).toBe("HW: VA-API");

    // Global action & clipboard push
    await store.getState().sendGlobalAction(SBSP_GLOBAL_ACTIONS.BACK);
    await store.getState().pushClipboard("hello android", true);
    expect(sentActions).toEqual([0x01]);
    expect(pushedClip).toEqual({ text: "hello android", paste: true });

    // Android clipboard received
    store.getState().handleMirrorEvent({
      device_id: SAMPLE_DEVICE.device_id,
      session_id: SAMPLE_SESSION.session_id,
      event: {
        kind: "clipboard_received",
        sequence: 3,
        text: "from phone",
      },
    });
    expect(store.getState().receivedClipboard?.text).toBe("from phone");

    // Toggle screen off calls PATCH
    await store.getState().toggleScreenOff();
    expect(store.getState().turnScreenOff).toBe(true);

    // Close event resets running state cleanly
    store.getState().handleMirrorEvent({
      device_id: SAMPLE_DEVICE.device_id,
      session_id: SAMPLE_SESSION.session_id,
      event: { kind: "closed", reason: "window_closed" },
    });
    expect(store.getState().isRunning).toBe(false);
    expect(store.getState().telemetry).toBeNull();
  });
});

describe("ScreenMirrorPanel SSR rendering (Node environment)", () => {
  it("renders live HUD telemetry, HW badge, FLAG_SECURE, Screen Off, toolbar & Android clipboard", () => {
    const telemetry: MirrorTelemetry = {
      fps: 60.0,
      rtt_ms: 14,
      decoder_backend: "HW: D3D11VA",
      backend_mode: "Shizuku (scrcpy)",
      width: 2400,
      height: 1080,
      rotation_deg: 90,
      dropped_frames: 3,
      bitrate_bps: 8_000_000,
      screen_on: false,
      flag_secure: true,
      turn_screen_off: true,
    };

    const html = renderToStaticMarkup(
      React.createElement(ScreenMirrorPanel, {
        device: SAMPLE_DEVICE,
        activeDeviceId: SAMPLE_DEVICE.device_id,
        activeSession: { ...SAMPLE_SESSION, turn_screen_off: true },
        isRunning: true,
        busy: false,
        awaitingConsent: false,
        recovering: false,
        inputCapabilities: null,
        quality: DEFAULT_QUALITY,
        onApplyQuality: () => {},
        onSendText: () => {},
        turnScreenOff: true,
        telemetry,
        receivedClipboard: {
          sequence: 9,
          text: "OTP-942183",
          receivedAt: "2026-12-12T03:00:00Z",
        },
        statusMessage: "Streaming active",
        error: null,
        onStartMirror: () => {},
        onStopMirror: () => {},
        onGlobalAction: () => {},
        onPushClipboard: () => {},
        onRequestKeyframe: () => {},
        onToggleScreenOff: () => {},
        onClearError: () => {},
      }),
    );

    expect(html).toContain("Stop Mirror");
    expect(html).toContain("HW: D3D11VA");
    expect(html).toContain("Shizuku (scrcpy)");
    expect(html).toContain("FLAG_SECURE");
    expect(html).toContain("Screen Off: ON");
    expect(html).toContain("2400×1080 (90°)");
    expect(html).toContain("14 ms");
    expect(html).toContain("Force Keyframe");
    expect(html).toContain("Quick Settings");
    expect(html).toContain("OTP-942183");
  });

  it("disables Launch Native Mirror when the device is disconnected", () => {
    const disconnected: DeviceProfile = {
      ...SAMPLE_DEVICE,
      connection_state: "disconnected",
    };

    const html = renderToStaticMarkup(
      React.createElement(ScreenMirrorPanel, {
        device: disconnected,
        activeDeviceId: null,
        activeSession: null,
        isRunning: false,
        busy: false,
        awaitingConsent: false,
        recovering: false,
        inputCapabilities: null,
        quality: DEFAULT_QUALITY,
        onApplyQuality: () => {},
        onSendText: () => {},
        turnScreenOff: false,
        telemetry: null,
        receivedClipboard: null,
        statusMessage: null,
        error: null,
        onStartMirror: () => {},
        onStopMirror: () => {},
        onGlobalAction: () => {},
        onPushClipboard: () => {},
        onRequestKeyframe: () => {},
        onToggleScreenOff: () => {},
        onClearError: () => {},
      }),
    );

    expect(html).toContain("Launch Native Mirror");
    expect(html).toContain("disabled");
    expect(html).toContain("Connect WSS");
  });
});

describe("C-10 stream settings, consent and recovery", () => {
  const deviceId = SAMPLE_DEVICE.device_id;
  const envelope = {
    device_id: deviceId,
    session_id: SAMPLE_SESSION.session_id,
  };

  it("patches quality only, restarting with explicit backend for a codec change", async () => {
    const patch = vi.fn(async () => ({ ...SAMPLE_SESSION, max_fps: 30 }));
    const launch = vi.fn(async () => ({
      session: SAMPLE_SESSION,
      launched: true,
      message: "Ready",
    }));
    const transport = createMirrorMockTransport({
      startMirrorSession: launch,
      updateMirrorSession: patch,
    });
    const store = createScreenMirrorStore(() => transport);
    await store.getState().startMirror(deviceId, DEFAULT_QUALITY);
    const quality = { ...DEFAULT_QUALITY, max_fps: 30 };
    await store.getState().applyQuality(quality);
    expect(patch).toHaveBeenCalledWith({
      max_dimension: 1920,
      max_fps: 30,
      bitrate_bps: 8_000_000,
    });
    expect(store.getState().activeSession?.max_fps).toBe(30);
    await store.getState().applyQuality({ ...quality, codec: "h265" });
    expect(patch).toHaveBeenCalledTimes(1);
    expect(launch).toHaveBeenLastCalledWith(
      deviceId,
      expect.objectContaining({
        codec: "h265",
        preferred_backend: "shizuku_scrcpy",
        replace_existing: true,
      }),
    );
  });

  it("cancels consent without allowing late approval to reopen the mirror", async () => {
    let finish!: () => void;
    const wait = new Promise<void>((resolve) => {
      finish = resolve;
    });
    const stop = vi.fn(async () => {});
    const transport = createMirrorMockTransport({
      stopMirrorSession: stop,
      startMirrorSession: async () => {
        await wait;
        return { session: SAMPLE_SESSION, launched: true, message: "Ready" };
      },
    });
    const store = createScreenMirrorStore(() => transport);
    const launching = store.getState().startMirror(deviceId);
    store
      .getState()
      .handleMirrorEvent({ ...envelope, event: { kind: "awaiting_consent" } });
    expect(store.getState().awaitingConsent).toBe(true);
    await store.getState().stopMirror();
    finish();
    await launching;
    expect(stop).toHaveBeenCalledOnce();
    expect(store.getState().isRunning).toBe(false);
    expect(store.getState().awaitingConsent).toBe(false);
  });

  it("recovers only matching stalled streams and cancels queued retries", async () => {
    vi.useFakeTimers();
    try {
      const launch = vi.fn(async () => ({
        session: SAMPLE_SESSION,
        launched: true,
        message: "Ready",
      }));
      const store = createScreenMirrorStore(() =>
        createMirrorMockTransport({ startMirrorSession: launch }),
      );
      await store.getState().startMirror(deviceId, DEFAULT_QUALITY);
      const event = { kind: "stalled", silent_for_ms: 5001 } as const;
      store
        .getState()
        .handleMirrorEvent({ ...envelope, event, session_id: "old" });
      expect(store.getState().recovering).toBe(false);
      store.getState().handleMirrorEvent({ ...envelope, event });
      store
        .getState()
        .handleMirrorEvent({
          ...envelope,
          event: { kind: "closed", reason: "process_exited" },
        });
      expect(store.getState().recovering).toBe(true);
      await vi.advanceTimersByTimeAsync(500);
      expect(launch).toHaveBeenCalledTimes(2);
      expect(launch).toHaveBeenLastCalledWith(
        deviceId,
        expect.objectContaining({
          ...DEFAULT_QUALITY,
          preferred_backend: "shizuku_scrcpy",
          replace_existing: false,
        }),
      );
      store.getState().handleMirrorEvent({ ...envelope, event });
      await store.getState().stopMirror();
      await vi.runAllTimersAsync();
      expect(launch).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it("requires fresh consent after fallback disconnect and blocks power controls", async () => {
    const session = {
      ...SAMPLE_SESSION,
      backend: "media_projection" as const,
      input_enabled: false,
    };
    const power = vi.fn(async () => session);
    const store = createScreenMirrorStore(() =>
      createMirrorMockTransport({
        startMirrorSession: async () => ({
          session,
          launched: true,
          message: "Ready",
        }),
        setMirrorScreenOff: power,
      }),
    );
    await store.getState().startMirror(deviceId);
    await store.getState().toggleScreenOff();
    expect(power).not.toHaveBeenCalled();
    const html = renderToStaticMarkup(
      React.createElement(ScreenMirrorPanel, {
        ...store.getState(),
        device: SAMPLE_DEVICE,
        onStartMirror: () => {},
        onStopMirror: () => {},
        onGlobalAction: () => {},
        onPushClipboard: () => {},
        onRequestKeyframe: () => {},
        onToggleScreenOff: () => {},
        onClearError: () => {},
        onSendText: () => {},
        onApplyQuality: () => {},
      }),
    );
    expect(html).toContain("View only");
    expect(html).toContain("Stream settings");
    expect(html).toContain("H.265");
    expect(html).not.toContain("Push Desktop Clipboard");
    store
      .getState()
      .handleMirrorEvent({
        ...envelope,
        event: { kind: "connection_lost", reason: "EOF" },
      });
    expect(store.getState().recovering).toBe(false);
    expect(store.getState().error).toContain("approve a new session");
  });
});
