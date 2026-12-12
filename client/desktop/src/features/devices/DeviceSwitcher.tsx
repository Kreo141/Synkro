import type { DeviceProfile } from "../../lib/tauri.ts";
import type { DeviceAlert } from "./store.ts";

export interface DeviceSwitcherProps {
  profiles: DeviceProfile[];
  selectedDeviceId: string | null;
  busyDeviceIds: Record<string, boolean>;
  alerts: DeviceAlert[];
  onSelectDevice: (deviceId: string) => void;
  onOpenPairing: () => void;
  onConnect: (deviceId: string) => void;
  onDisconnect: (deviceId: string) => void;
  onRefreshSnapshot: (deviceId: string) => void;
  onRevoke: (deviceId: string) => void;
  onRemoveLocalProfile: (deviceId: string) => void;
  onDismissAlert: (alertId: string) => void;
}

export function DeviceSwitcher({
  profiles,
  selectedDeviceId,
  busyDeviceIds,
  alerts,
  onSelectDevice,
  onOpenPairing,
  onConnect,
  onDisconnect,
  onRefreshSnapshot,
  onRevoke,
  onRemoveLocalProfile,
  onDismissAlert,
}: DeviceSwitcherProps) {
  const active =
    profiles.find((p) => p.device_id === selectedDeviceId) ?? null;
  const activeBusy = active ? Boolean(busyDeviceIds[active.device_id]) : false;

  return (
    <div className="space-y-4">
      <div className="flex items-center justify-between gap-2">
        <h2 className="text-xs font-semibold uppercase tracking-wider text-slate-400">
          Paired Devices ({profiles.length})
        </h2>
        <button
          type="button"
          onClick={onOpenPairing}
          className="rounded-md border border-sky-500/40 bg-sky-500/15 px-2.5 py-1 text-xs font-medium text-sky-200 hover:bg-sky-500/25"
        >
          + Pair
        </button>
      </div>

      {profiles.length === 0 ? (
        <div className="rounded-lg border border-dashed border-synkro-border p-3 text-xs text-slate-400">
          No Android devices paired yet. Click <strong>+ Pair</strong> to scan
          or paste a QR code.
        </div>
      ) : (
        <ul className="space-y-1.5">
          {profiles.map((profile) => {
            const isSelected = profile.device_id === selectedDeviceId;
            return (
              <li key={profile.device_id}>
                <button
                  type="button"
                  onClick={() => onSelectDevice(profile.device_id)}
                  className={`w-full rounded-lg border px-3 py-2 text-left transition ${
                    isSelected
                      ? "border-sky-500/60 bg-sky-500/10"
                      : "border-synkro-border bg-synkro-bg/60 hover:border-slate-600"
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <span className="truncate text-xs font-semibold text-white">
                      {profile.device_name}
                    </span>
                    <span className="text-[10px] font-mono text-slate-400">
                      {profile.last_rtt_ms !== null
                        ? `${profile.last_rtt_ms}ms`
                        : profile.connection_state}
                    </span>
                  </div>
                  <div className="mt-0.5 truncate text-[11px] font-mono text-slate-400">
                    {profile.tailscale_host}
                  </div>
                </button>
              </li>
            );
          })}
        </ul>
      )}

      {active && (
        <div className="rounded-lg border border-synkro-border bg-synkro-bg/70 p-3 space-y-2">
          <div className="text-[11px] font-medium text-slate-400">
            Session Actions
          </div>
          <div className="grid grid-cols-2 gap-2">
            {active.connection_state === "connected" ||
            active.connection_state === "connecting" ||
            active.connection_state === "reconnecting" ? (
              <button
                type="button"
                disabled={activeBusy}
                onClick={() => onDisconnect(active.device_id)}
                className="rounded-md border border-amber-500/40 bg-amber-500/10 px-2.5 py-1.5 text-xs font-medium text-amber-200 hover:bg-amber-500/20 disabled:opacity-50"
              >
                Disconnect
              </button>
            ) : (
              <button
                type="button"
                disabled={activeBusy || active.connection_state === "revoked"}
                onClick={() => onConnect(active.device_id)}
                className="rounded-md border border-emerald-500/40 bg-emerald-500/15 px-2.5 py-1.5 text-xs font-medium text-emerald-200 hover:bg-emerald-500/25 disabled:opacity-50"
              >
                Connect WSS
              </button>
            )}

            <button
              type="button"
              disabled={activeBusy || active.connection_state === "revoked"}
              onClick={() => onRefreshSnapshot(active.device_id)}
              className="rounded-md border border-synkro-border bg-synkro-surface px-2.5 py-1.5 text-xs font-medium text-slate-200 hover:border-sky-500/50 disabled:opacity-50"
            >
              Refresh
            </button>
          </div>

          <button
            type="button"
            disabled={activeBusy}
            onClick={() => onRevoke(active.device_id)}
            className="w-full rounded-md border border-rose-500/40 bg-rose-500/10 px-2.5 py-1.5 text-xs font-medium text-rose-300 hover:bg-rose-500/20 disabled:opacity-50"
          >
            Self-Revoke & Unpair
          </button>

          <button
            type="button"
            disabled={activeBusy}
            onClick={() => onRemoveLocalProfile(active.device_id)}
            title="Remove this profile and local keychain credentials without contacting the Android server (useful for stale pre-reinstall duplicates)."
            className="w-full rounded-md border border-synkro-border bg-synkro-surface/60 px-2.5 py-1.5 text-[11px] font-medium text-slate-400 hover:border-slate-500 hover:text-slate-200 disabled:opacity-50"
          >
            Remove Local Profile
          </button>
        </div>
      )}

      {alerts.length > 0 && (
        <div className="space-y-2">
          {alerts.map((alert) => (
            <div
              key={alert.id}
              role="alert"
              data-alert-code={alert.code}
              className={`rounded-lg border p-2.5 text-xs space-y-1 ${
                alert.severity === "danger"
                  ? "border-rose-500/50 bg-rose-500/10 text-rose-200"
                  : "border-amber-500/50 bg-amber-500/10 text-amber-200"
              }`}
            >
              <div className="flex items-start justify-between gap-2">
                <span className="font-semibold">{alert.title}</span>
                <button
                  type="button"
                  onClick={() => onDismissAlert(alert.id)}
                  className="text-[10px] opacity-75 hover:opacity-100"
                >
                  Dismiss
                </button>
              </div>
              <p className="text-[11px] opacity-90">{alert.message}</p>
              {alert.remediation && (
                <p className="text-[11px] font-medium">{alert.remediation}</p>
              )}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
