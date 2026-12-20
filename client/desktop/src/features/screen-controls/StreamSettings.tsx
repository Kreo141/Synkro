import type { StreamBackendPreference } from "../../contracts/v1.ts";
import type { StreamQuality } from "./store.ts";

const field =
  "mt-2 w-full rounded-lg border border-synkro-border bg-synkro-bg px-2.5 py-2 text-xs text-slate-100 focus:border-sky-500";
const resolutions = [
  [854, "480p · 854 px"],
  [1280, "720p · 1280 px"],
  [1920, "1080p · 1920 px"],
  [4096, "Native · up to 4096 px"],
] as const;

interface Props {
  quality: StreamQuality;
  backend: StreamBackendPreference;
  onQuality: (next: StreamQuality) => void;
  onBackend: (next: StreamBackendPreference) => void;
  active: boolean;
  disabled: boolean;
  codecChange: boolean;
  fallback: boolean;
  hevc: boolean;
  onApply: () => void;
}

export function StreamSettings({
  quality,
  backend,
  onQuality,
  onBackend,
  active,
  disabled,
  codecChange,
  fallback,
  hevc,
  onApply,
}: Props) {
  return (
    <details className="rounded-xl border border-synkro-border bg-synkro-surface p-4">
      <summary className="cursor-pointer text-xs font-semibold text-slate-200">
        Stream settings
        <span className="ml-3 font-normal text-slate-400">
          {resolutions.find(([size]) => size === quality.max_dimension)?.[1] ??
            `${quality.max_dimension} px`}
          {" · "}
          {quality.max_fps} FPS · {quality.bitrate_bps / 1_000_000} Mbps ·{" "}
          {quality.codec.toUpperCase()}
        </span>
      </summary>
      <fieldset
        disabled={disabled}
        className="mt-4 grid gap-4 text-xs text-slate-300 sm:grid-cols-2 lg:grid-cols-4"
      >
        {!active && (
          <label>
            Capture mode
            <select
              className={field}
              value={backend}
              onChange={(e) =>
                onBackend(e.target.value as StreamBackendPreference)
              }
            >
              <option value="auto">Auto · prefer Shizuku</option>
              <option value="shizuku_scrcpy">Shizuku (scrcpy)</option>
              <option value="media_projection">MediaProjection</option>
            </select>
          </label>
        )}
        <label>
          Resolution · longest edge
          <select
            className={field}
            value={quality.max_dimension}
            onChange={(e) =>
              onQuality({ ...quality, max_dimension: Number(e.target.value) })
            }
          >
            {resolutions.map(([size, label]) => (
              <option key={size} value={size}>
                {label}
              </option>
            ))}
          </select>
        </label>
        <label>
          Frame rate
          <select
            className={field}
            value={quality.max_fps}
            onChange={(e) =>
              onQuality({ ...quality, max_fps: Number(e.target.value) })
            }
          >
            {[15, 30, 60].map((fps) => (
              <option key={fps} value={fps}>
                {fps} FPS
              </option>
            ))}
          </select>
        </label>
        <label>
          Codec
          <select
            className={field}
            value={quality.codec}
            onChange={(e) =>
              onQuality({
                ...quality,
                codec: e.target.value === "h265" ? "h265" : "h264",
              })
            }
          >
            <option value="h264">H.264 · AVC</option>
            <option value="h265" disabled={!hevc}>
              H.265 · HEVC{hevc ? "" : " unavailable"}
            </option>
          </select>
        </label>
        <label className="sm:col-span-2">
          Bitrate · {quality.bitrate_bps / 1_000_000} Mbps
          <input
            type="range"
            className="mt-3 w-full accent-sky-400"
            min={500000}
            max={16000000}
            step={500000}
            value={quality.bitrate_bps}
            onChange={(e) =>
              onQuality({ ...quality, bitrate_bps: Number(e.target.value) })
            }
          />
          <span className="flex justify-between text-[11px] text-slate-500">
            <span>500 kbps</span>
            <span>16 Mbps</span>
          </span>
        </label>
        <div className="col-span-full flex flex-wrap items-center justify-between gap-3">
          <p className="text-slate-400">
            {codecChange
              ? `Changing codec starts a new session.${fallback ? " Approve sharing on Android again." : ""}`
              : active
                ? "Apply changes while mirroring."
                : "These settings apply when you launch the mirror."}
          </p>
          {active && (
            <button
              type="button"
              disabled={quality.codec === "h265" && !hevc}
              onClick={onApply}
              className="rounded-lg border border-sky-500/40 bg-sky-500/15 px-4 py-2 font-semibold text-sky-200 hover:bg-sky-500/25 disabled:opacity-40"
            >
              {codecChange ? "Restart with new codec" : "Apply settings"}
            </button>
          )}
        </div>
      </fieldset>
    </details>
  );
}
