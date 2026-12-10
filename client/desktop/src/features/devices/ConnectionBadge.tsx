import type { CapabilitiesSnapshot, DeviceStatus } from "../../contracts/v1.ts";
import type { DeviceConnectionState } from "../../lib/tauri.ts";

export interface ConnectionBadgeProps {
  connectionState: DeviceConnectionState;
  rttMs: number | null;
  status: DeviceStatus | null;
  capabilities: CapabilitiesSnapshot | null;
}

const STATE_STYLES: Record<
  DeviceConnectionState,
  { label: string; dotClass: string; badgeClass: string }
> = {
  connected: {
    label: "Connected",
    dotClass: "bg-emerald-400",
    badgeClass: "border-emerald-500/40 bg-emerald-500/10 text-emerald-300",
  },
  connecting: {
    label: "Connecting",
    dotClass: "bg-sky-400 animate-pulse",
    badgeClass: "border-sky-500/40 bg-sky-500/10 text-sky-300",
  },
  reconnecting: {
    label: "Reconnecting",
    dotClass: "bg-amber-400 animate-pulse",
    badgeClass: "border-amber-500/40 bg-amber-500/10 text-amber-300",
  },
  disconnected: {
    label: "Disconnected",
    dotClass: "bg-slate-400",
    badgeClass: "border-slate-600/60 bg-slate-800/70 text-slate-300",
  },
  revoked: {
    label: "Revoked",
    dotClass: "bg-rose-500",
    badgeClass: "border-rose-500/50 bg-rose-500/15 text-rose-300",
  },
  owner_stopped: {
    label: "Owner Stopped",
    dotClass: "bg-amber-500",
    badgeClass: "border-amber-500/50 bg-amber-500/15 text-amber-300",
  },
};

export function ConnectionBadge({
  connectionState,
  rttMs,
  status,
  capabilities,
}: ConnectionBadgeProps) {
  const style = STATE_STYLES[connectionState];

  return (
    <div className="flex flex-wrap items-center gap-2 text-xs">
      <span
        data-testid="connection-state-badge"
        className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 font-medium ${style.badgeClass}`}
      >
        <span className={`h-2 w-2 rounded-full ${style.dotClass}`} />
        {style.label}
      </span>

      {rttMs !== null && (
        <span
          data-testid="connection-rtt-badge"
          className="inline-flex items-center rounded-full border border-synkro-border bg-synkro-bg px-2.5 py-1 font-mono text-slate-300"
        >
          RTT {rttMs} ms
        </span>
      )}

      {capabilities && (
        <span
          data-testid="shizuku-status-badge"
          className={`inline-flex items-center rounded-full border px-2.5 py-1 font-medium ${
            capabilities.shizuku_active && capabilities.shizuku_authorized
              ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-300"
              : "border-amber-500/40 bg-amber-500/10 text-amber-300"
          }`}
        >
          {capabilities.shizuku_active && capabilities.shizuku_authorized
            ? "Shizuku Active"
            : capabilities.shizuku_active
              ? "Shizuku Unauthorized"
              : "Shizuku Inactive (Fallback)"}
        </span>
      )}

      {status && (
        <span
          data-testid="device-metrics-summary"
          className="inline-flex items-center rounded-full border border-synkro-border bg-synkro-bg px-2.5 py-1 text-slate-300"
        >
          {status.manufacturer} {status.model} · Android {status.android_release} (API{" "}
          {status.api_level}) · {status.display.width_px}×{status.display.height_px} @{" "}
          {Math.round(status.display.refresh_rate_hz)}Hz · {status.display.rotation_deg}°
        </span>
      )}
    </div>
  );
}
