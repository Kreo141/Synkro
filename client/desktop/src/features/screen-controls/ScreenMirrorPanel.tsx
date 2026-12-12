import { useState } from "react";
import type { CreateStreamSessionRequest, StreamSessionResponse } from "../../contracts/v1.ts";
import type { DeviceProfile, MirrorTelemetry } from "../../lib/tauri.ts";
import {
  SBSP_GLOBAL_ACTIONS,
  type ReceivedClipboardItem,
  type SbspGlobalActionId,
} from "./store.ts";

export interface ScreenMirrorPanelProps {
  device: DeviceProfile;
  activeDeviceId: string | null;
  activeSession: StreamSessionResponse | null;
  isRunning: boolean;
  busy: boolean;
  turnScreenOff: boolean;
  telemetry: MirrorTelemetry | null;
  receivedClipboard: ReceivedClipboardItem | null;
  statusMessage: string | null;
  error: string | null;
  onStartMirror: (
    deviceId: string,
    request?: CreateStreamSessionRequest,
  ) => void;
  onStopMirror: () => void;
  onGlobalAction: (actionId: SbspGlobalActionId) => void;
  onPushClipboard: (text: string, pasteImmediately: boolean) => void;
  onRequestKeyframe: () => void;
  onToggleScreenOff: () => void;
  onClearError: () => void;
}

interface NavActionButton {
  id: SbspGlobalActionId;
  label: string;
  shortcut: string;
}

const NAV_ACTIONS: readonly NavActionButton[] = [
  { id: SBSP_GLOBAL_ACTIONS.BACK, label: "Back", shortcut: "Alt+Left / Right-click" },
  { id: SBSP_GLOBAL_ACTIONS.HOME, label: "Home", shortcut: "Alt+H / Middle-click" },
  { id: SBSP_GLOBAL_ACTIONS.RECENTS, label: "Recents", shortcut: "Alt+S" },
  { id: SBSP_GLOBAL_ACTIONS.NOTIFICATIONS_SHADE, label: "Notifications", shortcut: "Alt+N" },
  { id: SBSP_GLOBAL_ACTIONS.QUICK_SETTINGS, label: "Quick Settings", shortcut: "Alt+Q" },
  { id: SBSP_GLOBAL_ACTIONS.POWER_WAKE_OR_LOCK, label: "Power", shortcut: "Alt+P" },
  { id: SBSP_GLOBAL_ACTIONS.VOLUME_UP, label: "Vol +", shortcut: "Alt+Up" },
  { id: SBSP_GLOBAL_ACTIONS.VOLUME_DOWN, label: "Vol -", shortcut: "Alt+Down" },
  { id: SBSP_GLOBAL_ACTIONS.ROTATE_DEVICE, label: "Rotate", shortcut: "Alt+R" },
];

function formatBitrateMbps(bps: number): string {
  if (bps <= 0) return "—";
  return `${(bps / 1_000_000).toFixed(1)} Mbps`;
}

function resolveExpectedBackendLabel(device: DeviceProfile): string {
  const details = device.last_capabilities?.features.screen_stream.details;
  const backend = typeof details?.backend === "string" ? details.backend : null;
  if (backend === "shizuku_scrcpy" || device.last_capabilities?.shizuku_active) {
    return "Shizuku (scrcpy)";
  }
  return "Fallback (MediaProjection)";
}

export function ScreenMirrorPanel({
  device,
  activeDeviceId,
  activeSession,
  isRunning,
  busy,
  turnScreenOff,
  telemetry,
  receivedClipboard,
  statusMessage,
  error,
  onStartMirror,
  onStopMirror,
  onGlobalAction,
  onPushClipboard,
  onRequestKeyframe,
  onToggleScreenOff,
  onClearError,
}: ScreenMirrorPanelProps) {
  const [manualClipboard, setManualClipboard] = useState("");
  const [clipboardFeedback, setClipboardFeedback] = useState<string | null>(null);
  const [launchScreenOff, setLaunchScreenOff] = useState(false);

  const isThisDeviceMirroring = isRunning && activeDeviceId === device.device_id;
  const isDeviceConnected = device.connection_state === "connected";
  const screenCapability = device.last_capabilities?.features.screen_stream ?? null;
  const backendLabel =
    telemetry?.backend_mode ??
    (activeSession?.backend === "shizuku_scrcpy"
      ? "Shizuku (scrcpy)"
      : activeSession?.backend === "media_projection"
        ? "Fallback (MediaProjection)"
        : resolveExpectedBackendLabel(device));

  const handleDesktopClipboardPush = async (pasteImmediately: boolean) => {
    setClipboardFeedback(null);
    const trimmedManual = manualClipboard.trim();
    if (trimmedManual.length > 0) {
      onPushClipboard(trimmedManual, pasteImmediately);
      return;
    }
    try {
      if (typeof navigator !== "undefined" && navigator.clipboard?.readText) {
        const clip = await navigator.clipboard.readText();
        if (clip.length > 0) {
          onPushClipboard(clip, pasteImmediately);
          return;
        }
      }
      setClipboardFeedback(
        "Desktop clipboard is empty or unavailable — type/paste text in the box below.",
      );
    } catch {
      setClipboardFeedback(
        "Clipboard read permission denied by WebView — paste text in the box below.",
      );
    }
  };

  const handleCopyReceivedClipboard = async () => {
    if (!receivedClipboard) return;
    try {
      if (typeof navigator !== "undefined" && navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(receivedClipboard.text);
        setClipboardFeedback("Copied Android clipboard text to desktop clipboard.");
      }
    } catch {
      setClipboardFeedback("Unable to write desktop clipboard automatically.");
    }
  };

  return (
    <div className="space-y-5 max-w-6xl">
      {/* Header & Launch Controls */}
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 flex flex-wrap items-center justify-between gap-4">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-base font-semibold text-white">
              Native Screen Mirror — {device.device_name}
            </h2>
            <span className="inline-flex items-center rounded-full border border-sky-500/40 bg-sky-500/10 px-2.5 py-0.5 text-[11px] font-medium text-sky-200">
              {backendLabel}
            </span>
            {telemetry?.flag_secure && (
              <span className="inline-flex items-center rounded-full border border-amber-500/50 bg-amber-500/15 px-2.5 py-0.5 text-[11px] font-semibold text-amber-200">
                FLAG_SECURE
              </span>
            )}
            {isThisDeviceMirroring && turnScreenOff && (
              <span className="inline-flex items-center rounded-full border border-indigo-500/50 bg-indigo-500/15 px-2.5 py-0.5 text-[11px] font-semibold text-indigo-200">
                Screen Off
              </span>
            )}
          </div>
          <p className="text-xs text-slate-400">
            Dedicated Rust <code>ffmpeg-next</code> + <code>wgpu</code> NV12 native
            window over SPKI-pinned TLS 1.3 <code>SBSP/1</code> (:8444).
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-3">
          {!isThisDeviceMirroring && (
            <label className="inline-flex items-center gap-2 text-xs text-slate-300 select-none">
              <input
                type="checkbox"
                checked={launchScreenOff}
                onChange={(e) => setLaunchScreenOff(e.target.checked)}
                className="rounded border-synkro-border bg-synkro-bg text-sky-500 focus:ring-sky-500"
              />
              Turn phone screen off on launch
            </label>
          )}

          {isThisDeviceMirroring ? (
            <button
              type="button"
              disabled={busy}
              onClick={onStopMirror}
              className="rounded-lg border border-rose-500/50 bg-rose-500/15 px-4 py-2 text-xs font-semibold text-rose-200 hover:bg-rose-500/25 disabled:opacity-50"
            >
              Stop Mirror
            </button>
          ) : (
            <button
              type="button"
              disabled={busy || !isDeviceConnected}
              onClick={() =>
                onStartMirror(device.device_id, {
                  preferred_backend: "auto",
                  codec: "h264",
                  max_dimension: 1920,
                  max_fps: 60,
                  bitrate_bps: 8_000_000,
                  turn_screen_off: launchScreenOff,
                  input_enabled: true,
                  replace_existing: true,
                })
              }
              title={
                isDeviceConnected
                  ? "Launch native GPU mirror window"
                  : "Connect WSS to this device before launching native mirror"
              }
              className="rounded-lg border border-emerald-500/50 bg-emerald-500/20 px-4 py-2 text-xs font-semibold text-emerald-100 hover:bg-emerald-500/30 disabled:opacity-50"
            >
              {busy ? "Launching..." : "Launch Native Mirror"}
            </button>
          )}
        </div>
      </section>

      {!isDeviceConnected && (
        <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 px-4 py-3 text-xs text-amber-200">
          Device is currently <strong>{device.connection_state}</strong>. Click{" "}
          <strong>Connect WSS</strong> in the sidebar before starting a screen
          mirror session.
        </div>
      )}

      {screenCapability && screenCapability.status !== "available" && (
        <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 px-4 py-3 text-xs text-amber-200 space-y-1">
          <div className="font-semibold">
            Screen stream capability: {screenCapability.status}
          </div>
          {screenCapability.remediation && (
            <div>{screenCapability.remediation}</div>
          )}
        </div>
      )}

      {error && (
        <div
          role="alert"
          className="rounded-lg border border-rose-500/50 bg-rose-500/10 px-4 py-3 text-xs text-rose-200 flex items-center justify-between gap-3"
        >
          <span>{error}</span>
          <button
            type="button"
            onClick={onClearError}
            className="text-[11px] underline opacity-80 hover:opacity-100"
          >
            Dismiss
          </button>
        </div>
      )}

      {statusMessage && (
        <div className="rounded-lg border border-synkro-border bg-synkro-bg/70 px-4 py-2.5 text-xs text-slate-300">
          {statusMessage}
        </div>
      )}

      {/* Live HUD Telemetry Strip */}
      <section
        aria-label="Mirror HUD Telemetry"
        className="rounded-xl border border-synkro-border bg-synkro-surface p-4"
      >
        <h3 className="text-xs font-semibold uppercase tracking-wider text-slate-400 mb-3">
          Live Stream HUD Telemetry
        </h3>
        <div className="grid grid-cols-2 sm:grid-cols-4 lg:grid-cols-7 gap-3">
          <TelemetryCard
            label="FPS"
            value={telemetry ? `${telemetry.fps.toFixed(1)}` : "—"}
          />
          <TelemetryCard
            label="RTT"
            value={
              telemetry?.rtt_ms !== null && telemetry?.rtt_ms !== undefined
                ? `${telemetry.rtt_ms} ms`
                : "—"
            }
          />
          <TelemetryCard
            label="Decoder"
            value={telemetry?.decoder_backend ?? "—"}
            highlight={telemetry?.decoder_backend.startsWith("HW:") ?? false}
          />
          <TelemetryCard
            label="Resolution"
            value={
              telemetry
                ? `${telemetry.width}×${telemetry.height} (${telemetry.rotation_deg}°)`
                : activeSession
                  ? `${activeSession.width}×${activeSession.height}`
                  : "—"
            }
          />
          <TelemetryCard
            label="Bitrate"
            value={formatBitrateMbps(
              telemetry?.bitrate_bps ?? activeSession?.bitrate_bps ?? 0,
            )}
          />
          <TelemetryCard
            label="Dropped"
            value={telemetry ? String(telemetry.dropped_frames) : "—"}
          />
          <TelemetryCard
            label="Display"
            value={
              !isThisDeviceMirroring
                ? "Idle"
                : turnScreenOff || (telemetry && !telemetry.screen_on)
                  ? "Screen Off"
                  : "Screen On"
            }
          />
        </div>
      </section>

      {/* Android Navigation & Power Toolbar */}
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-4 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <h3 className="text-xs font-semibold uppercase tracking-wider text-slate-400">
            Android Navigation &amp; Session Controls
          </h3>
          <span className="text-[11px] text-slate-500">
            Shortcuts also work directly inside the native mirror window
          </span>
        </div>

        <div className="flex flex-wrap gap-2">
          {NAV_ACTIONS.map((action) => (
            <button
              key={action.id}
              type="button"
              disabled={!isThisDeviceMirroring}
              title={action.shortcut}
              onClick={() => onGlobalAction(action.id)}
              className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs font-medium text-slate-200 hover:border-sky-500/50 hover:text-white disabled:opacity-40"
            >
              {action.label}
            </button>
          ))}

          <button
            type="button"
            disabled={!isThisDeviceMirroring}
            onClick={onRequestKeyframe}
            className="rounded-lg border border-sky-500/40 bg-sky-500/10 px-3 py-1.5 text-xs font-medium text-sky-200 hover:bg-sky-500/20 disabled:opacity-40"
          >
            Force Keyframe
          </button>

          <button
            type="button"
            disabled={!isThisDeviceMirroring || busy}
            onClick={onToggleScreenOff}
            title="Live PATCH turn_screen_off (Alt+O in mirror window)"
            className={`rounded-lg border px-3 py-1.5 text-xs font-semibold disabled:opacity-40 ${
              turnScreenOff
                ? "border-indigo-500/60 bg-indigo-500/20 text-indigo-100 hover:bg-indigo-500/30"
                : "border-synkro-border bg-synkro-bg text-slate-200 hover:border-indigo-500/50"
            }`}
          >
            {turnScreenOff ? "Screen Off: ON" : "Screen Off: OFF"}
          </button>
        </div>
      </section>

      {/* Clipboard Sync Bar */}
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-4 space-y-3">
        <h3 className="text-xs font-semibold uppercase tracking-wider text-slate-400">
          Bi-Directional Clipboard Sync
        </h3>

        <div className="flex flex-col sm:flex-row gap-2">
          <input
            type="text"
            value={manualClipboard}
            onChange={(e) => setManualClipboard(e.target.value)}
            placeholder="Optional text to push (leave empty to read desktop clipboard)"
            disabled={!isThisDeviceMirroring}
            className="flex-1 rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs text-slate-100 placeholder:text-slate-500 focus:border-sky-500 focus:outline-none disabled:opacity-50"
          />
          <button
            type="button"
            disabled={!isThisDeviceMirroring}
            onClick={() => void handleDesktopClipboardPush(false)}
            className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs font-medium text-slate-200 hover:border-sky-500/50 disabled:opacity-40"
          >
            Push Desktop Clipboard
          </button>
          <button
            type="button"
            disabled={!isThisDeviceMirroring}
            onClick={() => void handleDesktopClipboardPush(true)}
            className="rounded-lg border border-sky-500/40 bg-sky-500/15 px-3 py-1.5 text-xs font-medium text-sky-200 hover:bg-sky-500/25 disabled:opacity-40"
          >
            Push &amp; Paste
          </button>
        </div>

        {clipboardFeedback && (
          <div className="text-[11px] text-slate-400">{clipboardFeedback}</div>
        )}

        <div className="rounded-lg border border-synkro-border bg-synkro-bg/70 p-3 flex flex-wrap items-center justify-between gap-3">
          <div className="min-w-0 flex-1">
            <div className="text-[10px] font-semibold uppercase tracking-wider text-slate-500">
              Latest Android Clipboard
              {receivedClipboard ? ` (seq #${receivedClipboard.sequence})` : ""}
            </div>
            <div className="mt-1 truncate text-xs font-mono text-slate-200">
              {receivedClipboard ? receivedClipboard.text : "No clipboard text received yet."}
            </div>
          </div>
          <button
            type="button"
            disabled={!receivedClipboard}
            onClick={() => void handleCopyReceivedClipboard()}
            className="rounded-md border border-synkro-border bg-synkro-surface px-2.5 py-1 text-xs font-medium text-slate-200 hover:border-sky-500/50 disabled:opacity-40"
          >
            Copy
          </button>
        </div>
      </section>
    </div>
  );
}

function TelemetryCard({
  label,
  value,
  highlight = false,
}: {
  label: string;
  value: string;
  highlight?: boolean;
}) {
  return (
    <div className="rounded-lg border border-synkro-border bg-synkro-bg/70 px-3 py-2">
      <div className="text-[10px] font-medium uppercase tracking-wider text-slate-500">
        {label}
      </div>
      <div
        className={`mt-0.5 truncate text-xs font-mono font-semibold ${
          highlight ? "text-emerald-300" : "text-slate-100"
        }`}
      >
        {value}
      </div>
    </div>
  );
}
