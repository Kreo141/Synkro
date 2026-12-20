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
  awaitingConsent: boolean;
  recovering: boolean;
  quality: StreamQuality;
  inputCapabilities: number | null;
  applyQuality: (quality: StreamQuality) => Promise<void>;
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

export const DEFAULT_QUALITY: StreamQuality = {
  max_dimension: 1920,
  max_fps: 60,
  bitrate_bps: 8_000_000,
  codec: "h264",
};

export type StreamQuality = Required<
  Pick<
    CreateStreamSessionRequest,
    "max_dimension" | "max_fps" | "bitrate_bps" | "codec"
  >
>;

const idle = {
  activeDeviceId: null,
  activeSession: null,
  isRunning: false,
  busy: false,
  turnScreenOff: false,
  telemetry: null,
  receivedClipboard: null,
  awaitingConsent: false,
  recovering: false,
  inputCapabilities: null,
};

export function createScreenMirrorStore(
  resolveTransport: () => DesktopTransport = getDesktopTransport,
) {
  let generation = 0;
  let recoveryTimer: ReturnType<typeof setTimeout> | undefined;
  let attempts = 0;
  let startedAt = 0;
  let launchRequest: CreateStreamSessionRequest = {};
  // Child startup can outrun the Tauri invoke response. Replay only matching events.
  let earlyEvents: MirrorEventEnvelope[] | null = null;

  return create<ScreenMirrorStoreState>((set, get) => {
    const recover = (deviceId: string) => {
      if (attempts >= 4) {
        set({
          ...idle,
          statusMessage: null,
          error:
            "Could not restore the mirror. Check the phone connection and launch again.",
        });
        return;
      }
      const delay = 500 * 2 ** attempts++;
      const current = generation;
      set({
        ...idle,
        activeDeviceId: deviceId,
        recovering: true,
        error: null,
        statusMessage: `Stream interrupted. Reconnecting to Shizuku (attempt ${attempts}/4)…`,
      });
      recoveryTimer = setTimeout(() => {
        if (generation === current)
          void launch(deviceId, launchRequest, true).catch(() => {});
      }, delay);
    };

    const launch = async (
      deviceId: string,
      request: CreateStreamSessionRequest = {},
      retry = false,
    ): Promise<MirrorStartResult> => {
      const current = ++generation;
      clearTimeout(recoveryTimer);
      if (!retry) attempts = 0;
      launchRequest = { ...request };
      earlyEvents = [];
      set({
        ...idle,
        activeDeviceId: deviceId,
        busy: true,
        recovering: retry,
        error: null,
        statusMessage: retry
          ? `Reconnecting to Shizuku (attempt ${attempts}/4)…`
          : "Negotiating stream session…",
      });
      try {
        const result = await resolveTransport().startMirrorSession(
          deviceId,
          request,
        );
        if (generation !== current) return result;
        startedAt = Date.now();
        set({
          activeSession: result.session,
          isRunning: result.launched,
          awaitingConsent: false,
          recovering: false,
          turnScreenOff: result.session.turn_screen_off,
          quality: {
            max_dimension: request.max_dimension ?? 1280,
            max_fps: result.session.max_fps,
            bitrate_bps: result.session.bitrate_bps,
            codec: result.session.codec === "h265" ? "h265" : "h264",
          },
          statusMessage: result.message,
          busy: false,
        });
        const queued = earlyEvents;
        earlyEvents = null;
        for (const envelope of queued) get().handleMirrorEvent(envelope);
        return result;
      } catch (err) {
        if (generation === current) {
          earlyEvents = null;
          const msg = err instanceof Error ? err.message : String(err);
          if (
            retry &&
            (msg.includes("HTTP transport error") ||
              msg.includes("STREAM_SESSION_ACTIVE"))
          ) {
            recover(deviceId);
          } else {
            set({ ...idle, error: msg, statusMessage: null });
          }
        }
        throw err;
      }
    };

    return {
      ...idle,
      quality: DEFAULT_QUALITY,
      statusMessage: null,
      error: null,
      startMirror: launch,

      applyQuality: async (quality) => {
        const {
          activeDeviceId,
          activeSession,
          isRunning,
          busy,
          turnScreenOff,
        } = get();
        if (!isRunning || busy || !activeDeviceId || !activeSession) return;
        if (quality.codec !== activeSession.codec) {
          // Codec is negotiated only at creation in v1. Keep the chosen backend.
          await launch(activeDeviceId, {
            ...launchRequest,
            ...quality,
            turn_screen_off: turnScreenOff,
            preferred_backend:
              activeSession.backend === "media_projection"
                ? "media_projection"
                : "shizuku_scrcpy",
            replace_existing: true,
          }).catch(() => {});
          return;
        }
        const { max_dimension, max_fps, bitrate_bps } = quality;
        const patch = { max_dimension, max_fps, bitrate_bps };
        const current = generation;
        set({ busy: true, error: null });
        try {
          const updated = await resolveTransport().updateMirrorSession(patch);
          if (current !== generation) return;
          launchRequest = { ...launchRequest, ...patch };
          set({
            activeSession: updated,
            busy: false,
            quality: {
              ...quality,
              max_fps: updated.max_fps,
              bitrate_bps: updated.bitrate_bps,
            },
            statusMessage: "Stream settings updated.",
          });
        } catch (err) {
          if (current === generation) set({ busy: false, error: String(err) });
        }
      },

      stopMirror: async () => {
        ++generation;
        earlyEvents = null;
        clearTimeout(recoveryTimer);
        set({
          ...idle,
          busy: true,
          error: null,
          statusMessage: "Stopping mirror…",
        });
        try {
          await resolveTransport().stopMirrorSession();
          set({ statusMessage: "Mirror session stopped.", busy: false });
        } catch (err) {
          set({ busy: false, error: String(err), statusMessage: null });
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
              ? "Sent clipboard and paste request to Android."
              : "Sent clipboard text to Android.",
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
          set({
            statusMessage: "Requested IDR keyframe from Android encoder.",
          });
        } catch (err) {
          const msg = err instanceof Error ? err.message : String(err);
          set({ error: msg });
        }
      },

      toggleScreenOff: async () => {
        if (!get().isRunning) return;
        if (get().activeSession?.backend !== "shizuku_scrcpy") return;
        const current = generation;
        const next = !get().turnScreenOff;
        set({ busy: true, error: null });
        try {
          const updated = await resolveTransport().setMirrorScreenOff(next);
          if (generation !== current) return;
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
          if (generation === current) set({ busy: false, error: msg });
        }
      },

      handleMirrorEvent: (envelope) => {
        const { device_id: deviceId, event } = envelope;
        if (deviceId !== get().activeDeviceId) return;
        if (earlyEvents) {
          if (event.kind === "awaiting_consent") {
            set({ awaitingConsent: true, statusMessage: null });
          } else if (earlyEvents.length < 32) {
            earlyEvents.push(envelope);
          }
          return;
        }
        const { activeSession, turnScreenOff } = get();
        if (!activeSession || activeSession.session_id !== envelope.session_id)
          return;
        switch (event.kind) {
          case "connected":
            set((state) => ({
              inputCapabilities: event.input_capabilities,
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
            set({
              statusMessage:
                "Toggling Android physical display state (Alt+O)...",
            });
            break;

          case "control_error":
            set({ error: event.reason });
            break;

          case "stalled":
          case "connection_lost":
            ++generation;
            if (activeSession.backend === "shizuku_scrcpy") {
              if (Date.now() - startedAt > 30_000) attempts = 0;
              launchRequest = {
                ...launchRequest,
                ...get().quality,
                preferred_backend: "shizuku_scrcpy",
                turn_screen_off: turnScreenOff,
                // Never evict a different session during automatic recovery.
                replace_existing: false,
              };
              recover(deviceId);
            } else {
              set({
                ...idle,
                statusMessage: null,
                error:
                  "Connection lost. Launch again and approve a new session on Android.",
              });
            }
            break;

          case "stream_error":
            ++generation;
            set({
              ...idle,
              statusMessage: null,
              error: `Stream error (${event.code}): ${event.reason}`,
            });
            break;

          case "closed":
            ++generation;
            set({
              ...idle,
              statusMessage: `Mirror window closed (${event.reason}).`,
            });
            break;
        }
      },

      clearError: () => set({ error: null }),
    };
  });
}

export const useScreenMirrorStore = createScreenMirrorStore();
