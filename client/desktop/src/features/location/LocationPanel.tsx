import { useEffect, useState } from "react";
import type {
  LocationAccuracyMode,
  LocationConfig,
  LocationFix,
  LocationIntervalSeconds,
  LocationStateEvent,
  UpdateLocationConfigRequest,
} from "../../contracts/v1.ts";
import type { DeviceProfile } from "../../lib/tauri.ts";
import { LocationMapCanvas } from "./LocationMapCanvas.tsx";
import {
  ALLOWED_LOCATION_INTERVALS,
  formatLocationStateReason,
  type LocationFeedback,
} from "./store.ts";

export interface LocationPanelProps {
  device: DeviceProfile;
  latestFix: LocationFix | null;
  history: LocationFix[];
  historyHasMore: boolean;
  config: LocationConfig | null;
  stateNotice: LocationStateEvent | null;
  loading: boolean;
  fetchingCurrent: boolean;
  savingConfig: boolean;
  error: string | null;
  feedback: LocationFeedback | null;
  onRefreshAll: () => void;
  onFetchCurrent: (accuracy: LocationAccuracyMode) => Promise<LocationFix | null>;
  onSaveConfig: (request: UpdateLocationConfigRequest) => Promise<boolean>;
  onLoadMoreHistory: () => void;
  onClearFeedback: () => void;
}

function formatIntervalLabel(seconds: number): string {
  switch (seconds) {
    case 60:
      return "1 minute";
    case 300:
      return "5 minutes";
    case 900:
      return "15 minutes";
    case 3600:
      return "1 hour";
    default:
      return `${seconds}s`;
  }
}

function formatTimestamp(iso: string): string {
  const ts = Date.parse(iso);
  if (Number.isNaN(ts)) return iso;
  try {
    return new Date(ts).toLocaleString();
  } catch {
    return iso;
  }
}

export function LocationPanel({
  device,
  latestFix,
  history,
  historyHasMore,
  config,
  stateNotice,
  loading,
  fetchingCurrent,
  savingConfig,
  error,
  feedback,
  onRefreshAll,
  onFetchCurrent,
  onSaveConfig,
  onLoadMoreHistory,
  onClearFeedback,
}: LocationPanelProps) {
  const [onDemandAccuracy, setOnDemandAccuracy] =
    useState<LocationAccuracyMode>("high_accuracy");
  const [enabledDraft, setEnabledDraft] = useState<boolean>(
    config?.enabled ?? false,
  );
  const [intervalDraft, setIntervalDraft] = useState<LocationIntervalSeconds>(
    config?.interval_seconds ?? 300,
  );
  const [accuracyDraft, setAccuracyDraft] = useState<LocationAccuracyMode>(
    config?.accuracy === "high_accuracy" ? "high_accuracy" : "balanced",
  );

  useEffect(() => {
    if (!config) return;
    setEnabledDraft(config.enabled);
    setIntervalDraft(config.interval_seconds);
    setAccuracyDraft(
      config.accuracy === "high_accuracy" ? "high_accuracy" : "balanced",
    );
  }, [config]);

  const locationCap = device.last_capabilities?.features.location ?? null;

  const handleSaveConfig = async (e: React.FormEvent) => {
    e.preventDefault();
    await onSaveConfig({
      enabled: enabledDraft,
      interval_seconds: intervalDraft,
      accuracy: accuracyDraft,
    });
  };

  return (
    <section className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-slate-800 bg-slate-900/70 p-4">
        <div>
          <h2 className="text-lg font-semibold text-slate-100">
            Location Monitoring
          </h2>
          <p className="text-xs text-slate-400">
            Transparent on-demand & periodic GPS/network tracking · MapLibre GL +
            OpenStreetMap · {device.device_name}
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <select
            aria-label="On-demand accuracy"
            value={onDemandAccuracy}
            onChange={(e) =>
              setOnDemandAccuracy(e.target.value as LocationAccuracyMode)
            }
            style={{ colorScheme: "dark" }}
            className="rounded-lg border border-slate-700 bg-slate-950 px-2.5 py-1.5 text-xs text-slate-100"
          >
            <option value="high_accuracy" className="bg-slate-900 text-slate-100">
              High Accuracy (GPS)
            </option>
            <option value="balanced" className="bg-slate-900 text-slate-100">
              Balanced (Network)
            </option>
          </select>
          <button
            type="button"
            onClick={() => void onFetchCurrent(onDemandAccuracy)}
            disabled={fetchingCurrent}
            className="rounded-lg bg-sky-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-sky-500 disabled:opacity-50"
          >
            {fetchingCurrent ? "Locating…" : "Refresh Fix Now"}
          </button>
          <button
            type="button"
            onClick={onRefreshAll}
            disabled={loading}
            className="rounded-lg border border-slate-700 bg-slate-800 px-3 py-1.5 text-xs font-medium text-slate-200 hover:bg-slate-700 disabled:opacity-50"
          >
            {loading ? "Syncing…" : "Reload History"}
          </button>
        </div>
      </div>

      {/* Capability / Permission Banner */}
      {locationCap &&
        (locationCap.status !== "available" || locationCap.degraded) &&
        locationCap.remediation && (
          <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-xs text-amber-200">
            <div className="font-semibold uppercase tracking-wide">
              Location Capability: {locationCap.status.replace(/_/g, " ")}
              {locationCap.degraded ? " (degraded)" : ""}
            </div>
            <p className="mt-1">{locationCap.remediation}</p>
          </div>
        )}

      {/* Live State Change / Owner Pause / Battery Saver Notice */}
      {(stateNotice || config?.paused_by_owner) && (
        <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-200">
          <span className="font-semibold">Device Notice: </span>
          {stateNotice
            ? formatLocationStateReason(stateNotice.reason)
            : "Periodic location tracking was paused by the device owner from Android."}
        </div>
      )}

      {error && (
        <div className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-200">
          {error}
        </div>
      )}

      {feedback && (
        <div
          className={`flex items-center justify-between rounded-lg border p-3 text-xs ${
            feedback.kind === "success"
              ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-200"
              : "border-rose-500/40 bg-rose-500/10 text-rose-200"
          }`}
        >
          <span>{feedback.message}</span>
          <button
            type="button"
            onClick={onClearFeedback}
            className="ml-2 underline"
          >
            Dismiss
          </button>
        </div>
      )}

      {/* MapLibre GL Map */}
      <LocationMapCanvas latestFix={latestFix} history={history} />

      <div className="grid gap-4 lg:grid-cols-12">
        {/* Left: Latest Fix Telemetry + Periodic Interval Controls */}
        <div className="space-y-4 lg:col-span-5">
          <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-4">
            <h3 className="text-sm font-semibold text-slate-100">Latest Fix</h3>
            {latestFix ? (
              <dl className="mt-3 grid grid-cols-2 gap-2.5 text-xs">
                <div>
                  <dt className="text-slate-400">Coordinates</dt>
                  <dd className="font-mono text-slate-100">
                    {latestFix.latitude.toFixed(5)},{" "}
                    {latestFix.longitude.toFixed(5)}
                  </dd>
                </div>
                <div>
                  <dt className="text-slate-400">Accuracy</dt>
                  <dd className="text-slate-100">
                    ±{latestFix.accuracy_meters.toFixed(1)} m
                  </dd>
                </div>
                <div>
                  <dt className="text-slate-400">Provider</dt>
                  <dd className="uppercase text-sky-300">
                    {latestFix.provider}
                    {latestFix.is_mock ? " (mock)" : ""}
                  </dd>
                </div>
                <div>
                  <dt className="text-slate-400">Speed / Altitude</dt>
                  <dd className="text-slate-100">
                    {latestFix.speed_mps != null
                      ? `${(latestFix.speed_mps * 3.6).toFixed(1)} km/h`
                      : "—"}
                    {" · "}
                    {latestFix.altitude_meters != null
                      ? `${latestFix.altitude_meters.toFixed(0)} m`
                      : "—"}
                  </dd>
                </div>
                <div className="col-span-2">
                  <dt className="text-slate-400">Acquired At</dt>
                  <dd className="text-slate-200">
                    {formatTimestamp(latestFix.acquired_at)}
                  </dd>
                </div>
              </dl>
            ) : (
              <p className="mt-2 text-xs text-slate-500">
                No location fix available yet.
              </p>
            )}
          </div>

          <form
            onSubmit={handleSaveConfig}
            className="space-y-3 rounded-xl border border-slate-800 bg-slate-900/60 p-4"
          >
            <div className="flex items-center justify-between">
              <h3 className="text-sm font-semibold text-slate-100">
                Periodic Tracking
              </h3>
              {config && (
                <span className="rounded border border-slate-700 bg-slate-800 px-2 py-0.5 text-[10px] font-mono text-slate-300">
                  {config.active_engine}
                </span>
              )}
            </div>
            <p className="text-[11px] text-slate-400">
              Enabling periodic tracking displays a persistent Android location
              notification with a one-tap &ldquo;Pause Location&rdquo; button.
            </p>

            <label className="flex items-center justify-between rounded-lg border border-slate-800 bg-slate-950/70 px-3 py-2 text-xs text-slate-200">
              <span>Enable Periodic Background Updates</span>
              <input
                type="checkbox"
                checked={enabledDraft}
                onChange={(e) => setEnabledDraft(e.target.checked)}
                className="h-4 w-4 accent-sky-500"
              />
            </label>

            <div className="grid grid-cols-2 gap-3">
              <label className="space-y-1 text-xs">
                <span className="text-slate-400">Update Interval</span>
                <select
                  value={intervalDraft}
                  onChange={(e) =>
                    setIntervalDraft(
                      Number(e.target.value) as LocationIntervalSeconds,
                    )
                  }
                  style={{ colorScheme: "dark" }}
                  className="w-full rounded-lg border border-slate-700 bg-slate-950 px-2.5 py-1.5 text-xs text-slate-100"
                >
                  {ALLOWED_LOCATION_INTERVALS.map((sec) => (
                    <option
                      key={sec}
                      value={sec}
                      className="bg-slate-900 text-slate-100"
                    >
                      Every {formatIntervalLabel(sec)}
                    </option>
                  ))}
                </select>
              </label>

              <label className="space-y-1 text-xs">
                <span className="text-slate-400">Accuracy Profile</span>
                <select
                  value={accuracyDraft}
                  onChange={(e) =>
                    setAccuracyDraft(e.target.value as LocationAccuracyMode)
                  }
                  style={{ colorScheme: "dark" }}
                  className="w-full rounded-lg border border-slate-700 bg-slate-950 px-2.5 py-1.5 text-xs text-slate-100"
                >
                  <option value="balanced" className="bg-slate-900 text-slate-100">
                    Balanced
                  </option>
                  <option
                    value="high_accuracy"
                    className="bg-slate-900 text-slate-100"
                  >
                    High Accuracy
                  </option>
                </select>
              </label>
            </div>

            <button
              type="submit"
              disabled={savingConfig}
              className="w-full rounded-lg bg-emerald-600 px-3 py-2 text-xs font-semibold text-white hover:bg-emerald-500 disabled:opacity-50"
            >
              {savingConfig ? "Applying…" : "Save Periodic Config"}
            </button>
          </form>
        </div>

        {/* Right: Breadcrumb History Trail Table */}
        <div className="flex flex-col rounded-xl border border-slate-800 bg-slate-900/60 p-4 lg:col-span-7">
          <div className="flex items-center justify-between">
            <h3 className="text-sm font-semibold text-slate-100">
              Breadcrumb History ({history.length} fixes)
            </h3>
            {historyHasMore && (
              <button
                type="button"
                onClick={onLoadMoreHistory}
                className="text-xs font-medium text-sky-300 hover:text-sky-200"
              >
                Load older fixes
              </button>
            )}
          </div>

          <div className="mt-3 max-h-[340px] flex-1 overflow-y-auto">
            {history.length === 0 ? (
              <p className="py-8 text-center text-xs text-slate-500">
                No historical fixes recorded yet.
              </p>
            ) : (
              <table className="w-full text-left text-xs">
                <thead className="border-b border-slate-800 text-[10px] uppercase text-slate-400">
                  <tr>
                    <th className="py-2 pr-2">Time</th>
                    <th className="py-2 pr-2">Coordinates</th>
                    <th className="py-2 pr-2">Accuracy</th>
                    <th className="py-2">Provider</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-800/70">
                  {history.map((fix, idx) => (
                    <tr key={`${fix.acquired_at}-${idx}`} className="text-slate-200">
                      <td className="py-2 pr-2 text-[11px] text-slate-400">
                        {formatTimestamp(fix.acquired_at)}
                      </td>
                      <td className="py-2 pr-2 font-mono text-[11px]">
                        {fix.latitude.toFixed(5)}, {fix.longitude.toFixed(5)}
                      </td>
                      <td className="py-2 pr-2">
                        ±{fix.accuracy_meters.toFixed(1)} m
                      </td>
                      <td className="py-2 uppercase text-sky-300">
                        {fix.provider}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </div>
        </div>
      </div>
    </section>
  );
}
