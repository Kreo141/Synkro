/**
 * Zustand store managing the active native screen mirror session (Tasks C-08 & C-09):
 * launch/stop lifecycle, live HUD telemetry, screen-off toggle, global actions, and clipboard sync.
 */
import { create } from "zustand";
import type {
  CreateStreamSessionRequest,
  StreamSessionResponse,
} from "../../contracts/v1.ts";
import {
  getDesktopTransport,
  type DesktopTransport,
  type MirrorEventEnvelope,
  type MirrorStartResult,
  type MirrorTelemetry,
} from "../../lib/tauri.ts";

/** Canonical SBSP/1 `INPUT_GLOBAL_ACTION` action IDs (`STREAM_BINARY_PROTOCOL.md` §4.2). */
export const SBSP_GLOBAL_ACTIONS = {
  BACK: 0x01,
  HOME: 0x02,
  RECENTS: 0x03,
  NOTIFICATIONS_SHADE: 0x04,
  QUICK_SETTINGS: 0x05,
  POWER_WAKE_OR_LOCK: 0x06,
  VOLUME_UP: 0x07,
  VOLUME_DOWN: 0x08,
  ROTATE_DEVICE: 0x09,
} as const;

export type SbspGlobalActionId =
  (typeof SBSP_GLOBAL_ACTIONS)[keyof typeof SBSP_GLOBAL_ACTIONS];

export interface ReceivedClipboardItem {
  sequence: number;
  text: string;
  receivedAt: string;
}

export interface ScreenMirrorStoreState {
  activeDeviceId: string | null;
  activeSession: StreamSessionResponse | null;
  isRunning: boolean;
  busy: boolean;
  turnScreenOff: boolean;
  telemetry: MirrorTelemetry | null;
  receivedClipboard: ReceivedClipboardItem | null;
  statusMessage: string | null;
  error: string | null;

  startMirror: (
    deviceId: string,
    request?: CreateStreamSessionRequest,
  ) => Promise<MirrorStartResult>;
  stopMirror: () => Promise<void>;
  sendGlobalAction: (actionId: SbspGlobalActionId) => Promise<void>;
  pushClipboard: (text: string, pasteImmediately: boolean) => Promise<void>;
  sendText: (text: string) => Promise<void>;
  requestKeyframe: () => Promise<void>;
  toggleScreenOff: () => Promise<void>;
  handleMirrorEvent: (envelope: MirrorEventEnvelope) => void;
  clearError: () => void;
}

export function createScreenMirrorStore(
  resolveTransport: () => DesktopTransport = getDesktopTransport,
) {
  return create<ScreenMirrorStoreState>((set, get) => ({
    activeDeviceId: null,
    activeSession: null,
    isRunning: false,
    busy: false,
    turnScreenOff: false,
    telemetry: null,
    receivedClipboard: null,
    statusMessage: null,
    error: null,

    startMirror: async (deviceId, request) => {
      set({ busy: true, error: null, statusMessage: "Negotiating stream session..." });
      try {
        const result = await resolveTransport().startMirrorSession(
          deviceId,
          request,
        );
        set({
          activeDeviceId: result.launched ? deviceId : null,
          activeSession: result.session,
          isRunning: result.launched,
          turnScreenOff: result.session.turn_screen_off,
          telemetry: null,
          statusMessage: result.message,
          error: null,
          busy: false,
        });
        return result;
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        set({
          busy: false,
          isRunning: false,
          error: msg,
          statusMessage: null,
        });
        throw err;
      }
    },

    stopMirror: async () => {
      set({ busy: true, error: null });
      try {
        await resolveTransport().stopMirrorSession();
        set({
          activeDeviceId: null,
          activeSession: null,
          isRunning: false,
          telemetry: null,
          turnScreenOff: false,
          statusMessage: "Mirror session stopped.",
          busy: false,
        });
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        set({ busy: false, error: msg });
        throw err;
      }
    },

    sendGlobalAction: async (actionId) => {
      if (!get().isRunning) return;
      try {
        await resolveTransport().sendMirrorGlobalAction(actionId);
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        set({ error: msg });
      }
    },

    pushClipboard: async (text, pasteImmediately) => {
      if (!get().isRunning) return;
      set({ error: null });
      try {
        await resolveTransport().sendMirrorClipboard(text, pasteImmediately);
        set({
          statusMessage: pasteImmediately
            ? "Desktop clipboard pushed & pasted on Android."
            : "Desktop clipboard synced to Android.",
        });
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        set({ error: msg });
      }
    },

    sendText: async (text) => {
      if (!get().isRunning || !text) return;
      try {
        await resolveTransport().sendMirrorText(text);
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        set({ error: msg });
      }
    },

    requestKeyframe: async () => {
      if (!get().isRunning) return;
      try {
        await resolveTransport().requestMirrorKeyframe();
        set({ statusMessage: "Requested IDR keyframe from Android encoder." });
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        set({ error: msg });
      }
    },

    toggleScreenOff: async () => {
      if (!get().isRunning) return;
      const next = !get().turnScreenOff;
      set({ busy: true, error: null });
      try {
        const updated = await resolveTransport().setMirrorScreenOff(next);
        set((state) => ({
          activeSession: updated,
          turnScreenOff: updated.turn_screen_off,
          telemetry: state.telemetry
            ? { ...state.telemetry, turn_screen_off: updated.turn_screen_off }
            : null,
          statusMessage: updated.turn_screen_off
            ? "Android physical display turned off (Shizuku power control)."
            : "Android physical display restored.",
          busy: false,
        }));
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        set({ busy: false, error: msg });
      }
    },

    handleMirrorEvent: (envelope) => {
      const { device_id: deviceId, event } = envelope;
      switch (event.kind) {
        case "connected":
          set((state) => ({
            activeDeviceId: deviceId,
            isRunning: true,
            statusMessage: `Streaming ${event.width}×${event.height} (${event.rotation_deg}°) via ${event.backend_mode} · ${event.decoder_backend}`,
            telemetry: state.telemetry ?? {
              fps: 0,
              rtt_ms: null,
              decoder_backend: event.decoder_backend,
              backend_mode: event.backend_mode,
              width: event.width,
              height: event.height,
              rotation_deg: event.rotation_deg,
              dropped_frames: 0,
              bitrate_bps: state.activeSession?.bitrate_bps ?? 0,
              screen_on: !state.turnScreenOff,
              flag_secure: false,
              turn_screen_off: state.turnScreenOff,
            },
          }));
          break;

        case "telemetry": {
          const telemetry: MirrorTelemetry = {
            fps: event.fps,
            rtt_ms: event.rtt_ms,
            decoder_backend: event.decoder_backend,
            backend_mode: event.backend_mode,
            width: event.width,
            height: event.height,
            rotation_deg: event.rotation_deg,
            dropped_frames: event.dropped_frames,
            bitrate_bps: event.bitrate_bps,
            screen_on: event.screen_on,
            flag_secure: event.flag_secure,
            turn_screen_off: event.turn_screen_off,
          };
          set({
            activeDeviceId: deviceId,
            isRunning: true,
            telemetry,
            turnScreenOff: telemetry.turn_screen_off,
          });
          break;
        }

        case "clipboard_received":
          set({
            receivedClipboard: {
              sequence: event.sequence,
              text: event.text,
              receivedAt: new Date().toISOString(),
            },
          });
          break;

        case "screen_off_toggle_requested":
          // Parent Rust controller already handles Alt+O PATCH; reflect intent cleanly in status.
          set({ statusMessage: "Toggling Android physical display state (Alt+O)..." });
          break;

        case "stalled":
          set({
            error: `Stream stalled (no frame or pong for ${event.silent_for_ms} ms).`,
          });
          break;

        case "stream_error":
          set({
            error: `Stream error (${event.code}): ${event.reason}`,
          });
          break;

        case "closed":
          set({
            activeDeviceId: null,
            activeSession: null,
            isRunning: false,
            telemetry: null,
            turnScreenOff: false,
            statusMessage: `Mirror window closed (${event.reason}).`,
          });
          break;
      }
    },

    clearError: () => set({ error: null }),
  }));
}

export const useScreenMirrorStore = createScreenMirrorStore();
