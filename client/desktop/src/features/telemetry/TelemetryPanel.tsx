import { useEffect, useState } from "react";
import type {
  BatteryConfig,
  BatteryStatus,
  ConnectivityStatus,
  RadioToggleRequest,
  RadioType,
} from "../../contracts/v1.ts";
import type { DeviceProfile } from "../../lib/tauri.ts";
import {
  validateBatteryConfig,
  type ClassifiedRadioError,
  type TelemetryAlertItem,
  type TelemetryFeedback,
} from "./store.ts";

export interface TelemetryPanelProps {
  device: DeviceProfile;
  battery: BatteryStatus | null;
  batteryConfig: BatteryConfig | null;
  connectivity: ConnectivityStatus | null;
  alerts: TelemetryAlertItem[];
  loading: boolean;
  savingConfig: boolean;
  togglingRadio: RadioType | null;
  error: string | null;
  configFeedback: TelemetryFeedback | null;
  radioError: ClassifiedRadioError | null;
  onRefresh: () => void;
  onSaveBatteryConfig: (config: BatteryConfig) => Promise<boolean>;
  onToggleRadio: (request: RadioToggleRequest) => Promise<boolean>;
  onDismissAlert: (alertId: string) => void;
  onClearConfigFeedback: () => void;
  onClearRadioError: () => void;
}

const DEFAULT_CONFIG_DRAFT: BatteryConfig = {
  low_threshold_percent: 20,
  critical_threshold_percent: 10,
  high_temp_celsius: 42,
  local_notification_enabled: true,
  synkro_power_save: {
    enabled: true,
    cap_stream_fps: 15,
    cap_stream_max_dimension: 720,
    pause_periodic_location: true,
  },
};

function batteryChargeLabel(battery: BatteryStatus): string {
  if (battery.is_charging && battery.level_percent >= 100) return "Full";
  if (battery.is_charging) return "Charging";
  return "Discharging";
}

function batteryGaugeBarClass(battery: BatteryStatus): string {
  if (battery.is_charging) return "bg-sky-400";
  if (battery.level_percent <= 15) return "bg-rose-500";
  if (battery.level_percent <= 30) return "bg-amber-400";
  return "bg-emerald-400";
}

function thermalBadgeClass(health: string): string {
  switch (health) {
    case "good":
      return "border-emerald-500/40 bg-emerald-500/10 text-emerald-300";
    case "overheat":
    case "over_voltage":
    case "dead":
      return "border-rose-500/40 bg-rose-500/15 text-rose-200";
    case "cold":
      return "border-sky-500/40 bg-sky-500/15 text-sky-200";
    default:
      return "border-slate-600/60 bg-slate-800 text-slate-300";
  }
}

function alertBadgeClass(alertType: string): string {
  switch (alertType) {
    case "critical":
    case "high_temperature":
      return "border-rose-500/40 bg-rose-500/15 text-rose-200";
    case "low":
      return "border-amber-500/40 bg-amber-500/15 text-amber-200";
    case "recovered":
      return "border-emerald-500/40 bg-emerald-500/15 text-emerald-200";
    default:
      return "border-slate-600/60 bg-slate-800 text-slate-200";
  }
}

function formatTime(iso: string): string {
  const parsed = Date.parse(iso);
  if (Number.isNaN(parsed)) return iso;
  try {
    return new Date(parsed).toLocaleTimeString([], {
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
    });
  } catch {
    return iso;
  }
}

export function TelemetryPanel({
  device,
  battery,
  batteryConfig,
  connectivity,
  alerts,
  loading,
  savingConfig,
  togglingRadio,
  error,
  configFeedback,
  radioError,
  onRefresh,
  onSaveBatteryConfig,
  onToggleRadio,
  onDismissAlert,
  onClearConfigFeedback,
  onClearRadioError,
}: TelemetryPanelProps) {
  const [draft, setDraft] = useState<BatteryConfig>(
    batteryConfig ?? DEFAULT_CONFIG_DRAFT,
  );
  const [confirmDisableRadio, setConfirmDisableRadio] =
    useState<RadioType | null>(null);

  useEffect(() => {
    onRefresh();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [device.device_id]);

  useEffect(() => {
    if (batteryConfig) {
      setDraft(batteryConfig);
    }
  }, [batteryConfig]);

  const connectivityCap = device.last_capabilities?.features.connectivity;
  const radioCapBlocked =
    connectivityCap?.status === "disabled_by_owner" ||
    connectivityCap?.status === "privilege_required" ||
    connectivityCap?.status === "unsupported_on_os";

  const localValidationError = validateBatteryConfig(draft);

  async function handleSaveConfig(e: React.FormEvent) {
    e.preventDefault();
    await onSaveBatteryConfig(draft);
  }

  async function handleRadioAction(
    radio: RadioType,
    enabled: boolean,
    force = false,
  ) {
    if (!enabled && !force && confirmDisableRadio !== radio) {
      setConfirmDisableRadio(radio);
      return;
    }
    setConfirmDisableRadio(null);
    await onToggleRadio({ radio, enabled, force });
  }

  return (
    <div className="space-y-5 max-w-6xl">
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-base font-semibold text-white">
            Battery &amp; Connectivity Telemetry
          </h2>
          <p className="mt-0.5 text-xs text-slate-400">
            Live power protection, thermal monitoring, and Tailscale/radio
            diagnostics for {device.device_name}.
          </p>
        </div>

        <button
          type="button"
          onClick={onRefresh}
          disabled={loading}
          className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs font-medium text-slate-200 hover:border-sky-500/50 disabled:opacity-50"
        >
          {loading ? "Refreshing…" : "Refresh Telemetry"}
        </button>
      </section>

      {error && (
        <div
          role="alert"
          className="rounded-xl border border-rose-500/40 bg-rose-500/10 px-4 py-3 text-xs text-rose-200"
        >
          {error}
        </div>
      )}

      <div className="grid grid-cols-1 xl:grid-cols-2 gap-5 items-start">
        {/* Battery Card */}
        <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 space-y-5">
          <div className="flex items-center justify-between gap-2">
            <h3 className="text-sm font-semibold text-white">
              Battery &amp; Thermal Protection
            </h3>
            {battery && (
              <span className="text-[11px] font-mono text-slate-500">
                Updated {formatTime(battery.updated_at)}
              </span>
            )}
          </div>

          {battery ? (
            <div className="space-y-4">
              <div className="rounded-lg border border-synkro-border bg-synkro-bg p-4 space-y-3">
                <div className="flex items-baseline justify-between gap-3">
                  <div className="flex items-baseline gap-2.5">
                    <span className="text-3xl font-bold tracking-tight text-white">
                      {battery.level_percent}%
                    </span>
                    <span className="text-xs font-medium text-slate-300">
                      {batteryChargeLabel(battery)}
                    </span>
                    {battery.plug_source !== "none" && (
                      <span className="rounded-full border border-sky-500/30 bg-sky-500/10 px-2 py-0.5 text-[10px] font-mono uppercase text-sky-300">
                        {battery.plug_source}
                      </span>
                    )}
                  </div>

                  <div className="flex flex-wrap items-center gap-1.5">
                    <span
                      className={`rounded-full border px-2 py-0.5 text-[10px] font-medium uppercase ${thermalBadgeClass(
                        battery.health,
                      )}`}
                    >
                      Thermal: {battery.health.replaceAll("_", " ")}
                    </span>
                    {battery.power_save_mode && (
                      <span className="rounded-full border border-amber-500/40 bg-amber-500/15 px-2 py-0.5 text-[10px] font-medium text-amber-200">
                        Power Save Active
                      </span>
                    )}
                  </div>
                </div>

                <div
                  className="h-2.5 w-full rounded-full bg-slate-800 overflow-hidden"
                  role="progressbar"
                  aria-valuenow={battery.level_percent}
                  aria-valuemin={0}
                  aria-valuemax={100}
                  aria-label="Battery level"
                >
                  <div
                    className={`h-full transition-all ${batteryGaugeBarClass(
                      battery,
                    )}`}
                    style={{
                      width: `${Math.max(0, Math.min(100, battery.level_percent))}%`,
                    }}
                  />
                </div>

                <div className="grid grid-cols-3 gap-2 pt-1 text-xs">
                  <div className="rounded-md border border-synkro-border bg-synkro-surface/60 px-2.5 py-2">
                    <div className="text-[10px] uppercase tracking-wider text-slate-500">
                      Temperature
                    </div>
                    <div className="mt-0.5 font-mono text-slate-100">
                      {battery.temperature_c.toFixed(1)} °C
                    </div>
                  </div>
                  <div className="rounded-md border border-synkro-border bg-synkro-surface/60 px-2.5 py-2">
                    <div className="text-[10px] uppercase tracking-wider text-slate-500">
                      Voltage
                    </div>
                    <div className="mt-0.5 font-mono text-slate-100">
                      {(battery.voltage_mv / 1000).toFixed(2)} V
                    </div>
                  </div>
                  <div className="rounded-md border border-synkro-border bg-synkro-surface/60 px-2.5 py-2">
                    <div className="text-[10px] uppercase tracking-wider text-slate-500">
                      OS Power Save
                    </div>
                    <div className="mt-0.5 font-mono text-slate-100">
                      {battery.power_save_mode ? "ON" : "OFF"}
                    </div>
                  </div>
                </div>
              </div>
            </div>
          ) : (
            <div className="rounded-lg border border-synkro-border bg-synkro-bg p-4 text-xs text-slate-400">
              No battery snapshot received yet. Click Refresh Telemetry or wait
              for a live <code>battery.changed</code> event.
            </div>
          )}

          {/* Dismissible Battery/Thermal Alerts */}
          {alerts.length > 0 && (
            <div className="space-y-2">
              <h4 className="text-xs font-semibold uppercase tracking-wider text-slate-400">
                Recent Battery &amp; Thermal Alerts ({alerts.length})
              </h4>
              <ul className="space-y-2">
                {alerts.map((alert) => (
                  <li
                    key={alert.id}
                    className={`rounded-lg border px-3 py-2 text-xs flex items-center justify-between gap-2 ${alertBadgeClass(
                      alert.alert_type,
                    )}`}
                  >
                    <div className="space-y-0.5">
                      <div className="font-semibold uppercase tracking-wide text-[11px]">
                        {alert.alert_type.replaceAll("_", " ")} ·{" "}
                        {alert.level_percent}% · {alert.temperature_c.toFixed(1)}
                        °C
                      </div>
                      <div className="text-[11px] opacity-85">
                        {formatTime(alert.triggered_at)}
                        {alert.power_save_applied
                          ? " · Synkro power-save policy applied"
                          : ""}
                      </div>
                    </div>
                    <button
                      type="button"
                      onClick={() => onDismissAlert(alert.id)}
                      className="rounded border border-current/30 px-2 py-0.5 text-[11px] hover:bg-black/20 shrink-0"
                    >
                      Dismiss
                    </button>
                  </li>
                ))}
              </ul>
            </div>
          )}

          {/* Protection & Power-Saver Config Form */}
          <form
            onSubmit={(e) => {
              void handleSaveConfig(e);
            }}
            className="space-y-4 border-t border-synkro-border pt-4"
          >
            <div className="flex items-center justify-between">
              <h4 className="text-xs font-semibold uppercase tracking-wider text-slate-400">
                Protection &amp; Power-Saver Config
              </h4>
              <button
                type="submit"
                disabled={savingConfig || Boolean(localValidationError)}
                className="rounded-lg bg-sky-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-sky-500 disabled:opacity-40"
              >
                {savingConfig ? "Saving…" : "Save Config"}
              </button>
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-3 gap-3 text-xs">
              <label className="space-y-1">
                <span className="text-slate-400">Low Threshold (%)</span>
                <input
                  type="number"
                  min={5}
                  max={50}
                  value={draft.low_threshold_percent}
                  onChange={(e) =>
                    setDraft((d) => ({
                      ...d,
                      low_threshold_percent: Number(e.target.value),
                    }))
                  }
                  className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-2.5 py-1.5 text-slate-100"
                />
              </label>

              <label className="space-y-1">
                <span className="text-slate-400">Critical Threshold (%)</span>
                <input
                  type="number"
                  min={1}
                  max={30}
                  value={draft.critical_threshold_percent}
                  onChange={(e) =>
                    setDraft((d) => ({
                      ...d,
                      critical_threshold_percent: Number(e.target.value),
                    }))
                  }
                  className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-2.5 py-1.5 text-slate-100"
                />
              </label>

              <label className="space-y-1">
                <span className="text-slate-400">High Temp (°C)</span>
                <input
                  type="number"
                  step="0.5"
                  min={35}
                  max={60}
                  value={draft.high_temp_celsius}
                  onChange={(e) =>
                    setDraft((d) => ({
                      ...d,
                      high_temp_celsius: Number(e.target.value),
                    }))
                  }
                  className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-2.5 py-1.5 text-slate-100"
                />
              </label>
            </div>

            <div className="rounded-lg border border-synkro-border bg-synkro-bg p-3.5 space-y-3 text-xs">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <label className="inline-flex items-center gap-2 text-slate-200 cursor-pointer">
                  <input
                    type="checkbox"
                    checked={draft.local_notification_enabled}
                    onChange={(e) =>
                      setDraft((d) => ({
                        ...d,
                        local_notification_enabled: e.target.checked,
                      }))
                    }
                    className="rounded border-synkro-border bg-synkro-surface text-sky-500"
                  />
                  <span>Android local alert notification</span>
                </label>

                <label className="inline-flex items-center gap-2 text-slate-200 cursor-pointer">
                  <input
                    type="checkbox"
                    checked={draft.synkro_power_save.enabled}
                    onChange={(e) =>
                      setDraft((d) => ({
                        ...d,
                        synkro_power_save: {
                          ...d.synkro_power_save,
                          enabled: e.target.checked,
                        },
                      }))
                    }
                    className="rounded border-synkro-border bg-synkro-surface text-sky-500"
                  />
                  <span>Enable Synkro Power-Save Policy</span>
                </label>
              </div>

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <label className="space-y-1">
                  <span className="text-slate-400">Cap Stream FPS (5–60)</span>
                  <input
                    type="number"
                    min={5}
                    max={60}
                    value={draft.synkro_power_save.cap_stream_fps}
                    onChange={(e) =>
                      setDraft((d) => ({
                        ...d,
                        synkro_power_save: {
                          ...d.synkro_power_save,
                          cap_stream_fps: Number(e.target.value),
                        },
                      }))
                    }
                    className="w-full rounded-lg border border-synkro-border bg-synkro-surface px-2.5 py-1.5 text-slate-100"
                  />
                </label>

                <label className="space-y-1">
                  <span className="text-slate-400">
                    Cap Stream Max Dimension (480–1920 px)
                  </span>
                  <input
                    type="number"
                    min={480}
                    max={1920}
                    step={16}
                    value={draft.synkro_power_save.cap_stream_max_dimension}
                    onChange={(e) =>
                      setDraft((d) => ({
                        ...d,
                        synkro_power_save: {
                          ...d.synkro_power_save,
                          cap_stream_max_dimension: Number(e.target.value),
                        },
                      }))
                    }
                    className="w-full rounded-lg border border-synkro-border bg-synkro-surface px-2.5 py-1.5 text-slate-100"
                  />
                </label>
              </div>

              <label className="inline-flex items-center gap-2 text-slate-300 cursor-pointer">
                <input
                  type="checkbox"
                  checked={draft.synkro_power_save.pause_periodic_location}
                  onChange={(e) =>
                    setDraft((d) => ({
                      ...d,
                      synkro_power_save: {
                        ...d.synkro_power_save,
                        pause_periodic_location: e.target.checked,
                      },
                    }))
                  }
                  className="rounded border-synkro-border bg-synkro-surface text-sky-500"
                />
                <span>Pause periodic GPS location fixes in power-save</span>
              </label>
            </div>

            {localValidationError && (
              <p role="alert" className="text-xs text-amber-300">
                {localValidationError}
              </p>
            )}

            {configFeedback && (
              <div
                className={`flex items-center justify-between gap-2 rounded-lg border px-3 py-2 text-xs ${
                  configFeedback.kind === "success"
                    ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-200"
                    : "border-rose-500/40 bg-rose-500/10 text-rose-200"
                }`}
              >
                <span>{configFeedback.message}</span>
                <button
                  type="button"
                  onClick={onClearConfigFeedback}
                  className="text-[11px] opacity-80 hover:opacity-100"
                >
                  Dismiss
                </button>
              </div>
            )}
          </form>
        </section>

        {/* Connectivity Card */}
        <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 space-y-5">
          <div className="flex items-center justify-between gap-2">
            <h3 className="text-sm font-semibold text-white">
              Connectivity &amp; Guarded Radio Controls
            </h3>
            {connectivity && (
              <span className="text-[11px] font-mono text-slate-500">
                Updated {formatTime(connectivity.updated_at)}
              </span>
            )}
          </div>

          {connectivity ? (
            <div className="space-y-4">
              <div className="flex flex-wrap items-center gap-2 text-xs">
                <span
                  className={`rounded-full border px-2.5 py-0.5 font-medium ${
                    connectivity.online
                      ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-300"
                      : "border-rose-500/40 bg-rose-500/15 text-rose-200"
                  }`}
                >
                  {connectivity.online ? "Internet Validated" : "Offline"}
                </span>
                <span className="rounded-full border border-sky-500/40 bg-sky-500/10 px-2.5 py-0.5 font-mono uppercase text-sky-300">
                  Active: {connectivity.active_transport}
                </span>
                <span
                  className={`rounded-full border px-2.5 py-0.5 font-medium ${
                    connectivity.battery_optimization_exempt
                      ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-300"
                      : "border-amber-500/40 bg-amber-500/15 text-amber-200"
                  }`}
                >
                  {connectivity.battery_optimization_exempt
                    ? "Doze Exempt"
                    : "Battery Optimized (May Sleep)"}
                </span>
              </div>

              <div className="grid grid-cols-1 sm:grid-cols-3 gap-3 text-xs">
                {/* Tailscale */}
                <div className="rounded-lg border border-synkro-border bg-synkro-bg p-3.5 space-y-1.5">
                  <div className="flex items-center justify-between">
                    <span className="font-semibold text-white">Tailscale</span>
                    <span
                      className={`h-2 w-2 rounded-full ${
                        connectivity.tailscale.vpn_active
                          ? "bg-emerald-400"
                          : "bg-slate-600"
                      }`}
                    />
                  </div>
                  <div className="font-mono text-slate-300 break-all">
                    {connectivity.tailscale.tailscale_ip ?? "Inactive"}
                  </div>
                  <div className="text-[11px] text-slate-500">
                    Interface: {connectivity.tailscale.interface_name ?? "—"}
                  </div>
                </div>

                {/* Wi-Fi */}
                <div className="rounded-lg border border-synkro-border bg-synkro-bg p-3.5 space-y-1.5">
                  <div className="flex items-center justify-between">
                    <span className="font-semibold text-white">Wi-Fi</span>
                    <span
                      className={`h-2 w-2 rounded-full ${
                        connectivity.wifi.connected
                          ? "bg-emerald-400"
                          : "bg-slate-600"
                      }`}
                    />
                  </div>
                  <div className="text-slate-200 truncate">
                    {connectivity.wifi.connected
                      ? (connectivity.wifi.ssid ?? "Connected")
                      : "Disconnected"}
                  </div>
                  <div className="text-[11px] font-mono text-slate-400">
                    {connectivity.wifi.rssi_dbm !== null &&
                    connectivity.wifi.rssi_dbm !== undefined
                      ? `${connectivity.wifi.rssi_dbm} dBm`
                      : "—"}
                    {connectivity.wifi.link_speed_mbps
                      ? ` · ${connectivity.wifi.link_speed_mbps} Mbps`
                      : ""}
                  </div>
                  {connectivity.wifi.local_ip && (
                    <div className="text-[11px] font-mono text-slate-500">
                      {connectivity.wifi.local_ip}
                    </div>
                  )}
                </div>

                {/* Cellular */}
                <div className="rounded-lg border border-synkro-border bg-synkro-bg p-3.5 space-y-1.5">
                  <div className="flex items-center justify-between">
                    <span className="font-semibold text-white">Cellular</span>
                    <span
                      className={`h-2 w-2 rounded-full ${
                        connectivity.cellular.connected
                          ? "bg-emerald-400"
                          : "bg-slate-600"
                      }`}
                    />
                  </div>
                  <div className="text-slate-200 truncate">
                    {connectivity.cellular.connected
                      ? (connectivity.cellular.carrier_name ?? "Connected")
                      : "Disconnected"}
                  </div>
                  <div className="text-[11px] font-mono uppercase text-slate-400">
                    {connectivity.cellular.network_type ?? "—"}
                    {connectivity.cellular.is_metered ? " · Metered" : ""}
                  </div>
                </div>
              </div>
            </div>
          ) : (
            <div className="rounded-lg border border-synkro-border bg-synkro-bg p-4 text-xs text-slate-400">
              No connectivity snapshot received yet. Click Refresh Telemetry or
              wait for a live <code>connectivity.changed</code> event.
            </div>
          )}

          {/* Guarded Radio Toggle Section */}
          <div className="border-t border-synkro-border pt-4 space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <h4 className="text-xs font-semibold uppercase tracking-wider text-slate-400">
                Guarded Radio Toggle (Privileged)
              </h4>
              {connectivityCap && (
                <span className="rounded-full border border-synkro-border bg-synkro-bg px-2.5 py-0.5 text-[10px] font-mono text-slate-300">
                  {connectivityCap.status}
                </span>
              )}
            </div>

            <div className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-200 leading-relaxed">
              <strong>Safety Warning:</strong> Disabling the active network
              radio can sever Tailscale remote access until re-enabled locally
              on the Android device.
            </div>

            {connectivityCap && connectivityCap.status !== "available" && (
              <div className="rounded-lg border border-synkro-border bg-synkro-bg px-3.5 py-2.5 text-xs text-slate-300">
                {connectivityCap.remediation ??
                  "Privileged radio toggles require Shizuku and explicit owner opt-in on Android."}
              </div>
            )}

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              {/* Wi-Fi Control */}
              <div className="rounded-lg border border-synkro-border bg-synkro-bg p-3.5 space-y-2.5">
                <div className="flex items-center justify-between text-xs">
                  <span className="font-medium text-white">Wi-Fi Radio</span>
                  <span className="font-mono text-slate-400">
                    {connectivity?.wifi.connected ? "Connected" : "Off / Idle"}
                  </span>
                </div>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    disabled={togglingRadio !== null || radioCapBlocked}
                    onClick={() => {
                      void handleRadioAction("wifi", true);
                    }}
                    className="flex-1 rounded-lg border border-emerald-500/40 bg-emerald-500/10 px-2.5 py-1.5 text-xs font-medium text-emerald-200 hover:bg-emerald-500/20 disabled:opacity-40"
                  >
                    {togglingRadio === "wifi" ? "Working…" : "Enable Wi-Fi"}
                  </button>
                  <button
                    type="button"
                    disabled={togglingRadio !== null || radioCapBlocked}
                    onClick={() => {
                      void handleRadioAction("wifi", false);
                    }}
                    className="flex-1 rounded-lg border border-rose-500/40 bg-rose-500/10 px-2.5 py-1.5 text-xs font-medium text-rose-200 hover:bg-rose-500/20 disabled:opacity-40"
                  >
                    Disable Wi-Fi
                  </button>
                </div>
              </div>

              {/* Mobile Data Control */}
              <div className="rounded-lg border border-synkro-border bg-synkro-bg p-3.5 space-y-2.5">
                <div className="flex items-center justify-between text-xs">
                  <span className="font-medium text-white">Mobile Data</span>
                  <span className="font-mono text-slate-400">
                    {connectivity?.cellular.connected
                      ? "Connected"
                      : "Off / Idle"}
                  </span>
                </div>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    disabled={togglingRadio !== null || radioCapBlocked}
                    onClick={() => {
                      void handleRadioAction("mobile_data", true);
                    }}
                    className="flex-1 rounded-lg border border-emerald-500/40 bg-emerald-500/10 px-2.5 py-1.5 text-xs font-medium text-emerald-200 hover:bg-emerald-500/20 disabled:opacity-40"
                  >
                    {togglingRadio === "mobile_data"
                      ? "Working…"
                      : "Enable Data"}
                  </button>
                  <button
                    type="button"
                    disabled={togglingRadio !== null || radioCapBlocked}
                    onClick={() => {
                      void handleRadioAction("mobile_data", false);
                    }}
                    className="flex-1 rounded-lg border border-rose-500/40 bg-rose-500/10 px-2.5 py-1.5 text-xs font-medium text-rose-200 hover:bg-rose-500/20 disabled:opacity-40"
                  >
                    Disable Data
                  </button>
                </div>
              </div>
            </div>

            {confirmDisableRadio && (
              <div
                role="alertdialog"
                className="rounded-lg border border-rose-500/50 bg-rose-500/15 p-3.5 text-xs text-rose-100 space-y-2.5"
              >
                <p>
                  Confirm disabling{" "}
                  <strong>
                    {confirmDisableRadio === "wifi" ? "Wi-Fi" : "Mobile Data"}
                  </strong>
                  ? If this is the sole active transport, the server will block
                  the request unless explicitly forced.
                </p>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    onClick={() => {
                      void handleRadioAction(confirmDisableRadio, false);
                    }}
                    className="rounded-lg bg-rose-600 px-3 py-1 text-xs font-medium text-white hover:bg-rose-500"
                  >
                    Confirm Disable
                  </button>
                  <button
                    type="button"
                    onClick={() => setConfirmDisableRadio(null)}
                    className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1 text-xs text-slate-200"
                  >
                    Cancel
                  </button>
                </div>
              </div>
            )}

            {radioError && (
              <div
                role="alert"
                className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3.5 text-xs text-rose-200 space-y-2"
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="font-semibold">
                    {radioError.title} ({radioError.code})
                  </span>
                  <button
                    type="button"
                    onClick={onClearRadioError}
                    className="text-[11px] opacity-80 hover:opacity-100"
                  >
                    Dismiss
                  </button>
                </div>
                <p className="text-rose-100/90 leading-relaxed">
                  {radioError.message}
                </p>
                {radioError.canForce && (
                  <button
                    type="button"
                    onClick={() => {
                      void handleRadioAction(
                        radioError.radio,
                        radioError.enabled,
                        true,
                      );
                    }}
                    className="rounded-lg border border-rose-400/50 bg-rose-600/80 px-3 py-1 text-xs font-medium text-white hover:bg-rose-500"
                  >
                    Force Disable Anyway (force=true)
                  </button>
                )}
              </div>
            )}
          </div>
        </section>
      </div>
    </div>
  );
}
