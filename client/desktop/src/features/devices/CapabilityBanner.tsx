import type {
  CapabilitiesSnapshot,
  CapabilityEntry,
  FeatureCapabilitiesMap,
} from "../../contracts/v1.ts";

export interface CapabilityBannerProps {
  capabilities: CapabilitiesSnapshot | null;
  onRefresh?: () => void;
  refreshing?: boolean;
}

type FeatureKey = keyof FeatureCapabilitiesMap;

const FEATURE_META: ReadonlyArray<{
  key: FeatureKey;
  label: string;
  milestone: string;
}> = [
  { key: "screen_stream", label: "Screen Stream", milestone: "M2" },
  { key: "screen_input", label: "Screen Input", milestone: "M2" },
  { key: "notifications", label: "Notifications", milestone: "M3" },
  { key: "sms", label: "SMS", milestone: "M4" },
  { key: "commands", label: "Remote Console", milestone: "M5" },
  { key: "location", label: "Location", milestone: "M4" },
  { key: "files", label: "Files", milestone: "M5" },
  { key: "connectivity", label: "Connectivity", milestone: "M3" },
  { key: "battery", label: "Battery", milestone: "M3" },
];

function getStatusPill(entry: CapabilityEntry): {
  label: string;
  className: string;
} {
  if (entry.status === "available" && entry.degraded) {
    return {
      label: "degraded",
      className: "border-amber-500/40 bg-amber-500/15 text-amber-300",
    };
  }
  switch (entry.status) {
    case "available":
      return {
        label: "available",
        className: "border-emerald-500/40 bg-emerald-500/15 text-emerald-300",
      };
    case "permission_required":
      return {
        label: "permission_required",
        className: "border-amber-500/40 bg-amber-500/15 text-amber-300",
      };
    case "privilege_required":
      return {
        label: "privilege_required",
        className: "border-orange-500/40 bg-orange-500/15 text-orange-300",
      };
    case "disabled_by_owner":
      return {
        label: "disabled_by_owner",
        className: "border-slate-500/50 bg-slate-700/40 text-slate-300",
      };
    case "unsupported_on_os":
      return {
        label: "unsupported_on_os",
        className: "border-rose-500/40 bg-rose-500/15 text-rose-300",
      };
    default:
      return {
        label: entry.status || "unknown",
        className: "border-slate-500/50 bg-slate-700/40 text-slate-300",
      };
  }
}

function summarizeDetails(key: FeatureKey, details: Record<string, unknown>): string[] {
  const tags: string[] = [];
  if (key === "screen_stream") {
    if (typeof details["backend"] === "string") {
      tags.push(`Backend: ${details["backend"]}`);
    }
    if (Array.isArray(details["supported_codecs"])) {
      tags.push(`Codecs: ${details["supported_codecs"].join(", ")}`);
    }
  } else if (key === "screen_input") {
    if (details["can_inject_keycodes"] === false) {
      tags.push("Keycodes unavailable (Fallback)");
    } else if (details["can_inject_keycodes"] === true) {
      tags.push("Full touch + keycodes");
    }
  } else if (key === "sms") {
    if (details["can_delete"] === false || details["can_mark_read"] === false) {
      tags.push("Read/Send only (OS blocks delete/mark-read)");
    }
  } else if (key === "files") {
    if (typeof details["access_mode"] === "string") {
      tags.push(`Access: ${details["access_mode"]}`);
    }
    if (
      Array.isArray(details["restricted_paths"]) &&
      details["restricted_paths"].length > 0
    ) {
      tags.push(`OS restricted: ${details["restricted_paths"].join(", ")}`);
    }
  } else if (key === "commands") {
    const tiers: string[] = [];
    if (details["readonly_enabled"] === true) tiers.push("readonly");
    if (details["mutating_enabled"] === true) tiers.push("mutating");
    if (details["arbitrary_shell_enabled"] === true) tiers.push("shell");
    tags.push(`Policy: ${tiers.length > 0 ? tiers.join(", ") : "locked"}`);
  } else if (key === "location") {
    if (typeof details["engine"] === "string") {
      tags.push(`Engine: ${details["engine"]}`);
    }
    if (typeof details["background_granted"] === "boolean") {
      tags.push(
        details["background_granted"] ? "Background OK" : "Foreground only",
      );
    }
  } else if (key === "connectivity") {
    if (details["radio_toggle_enabled"] === false) {
      tags.push("Radio toggle disabled by owner");
    } else if (details["radio_toggle_enabled"] === true) {
      tags.push("Radio toggle enabled");
    }
  } else if (key === "notifications") {
    if (details["can_reply"] === true) {
      tags.push("Inline reply enabled");
    }
  } else if (key === "battery") {
    if (details["alerts_supported"] === true) {
      tags.push("Thermal & low-battery alerts");
    }
  }
  return tags;
}

export function CapabilityBanner({
  capabilities,
  onRefresh,
  refreshing = false,
}: CapabilityBannerProps) {
  if (!capabilities) {
    return (
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5">
        <div className="flex items-center justify-between gap-4">
          <div>
            <h2 className="text-sm font-semibold text-white">
              Device Capabilities
            </h2>
            <p className="mt-1 text-xs text-slate-400">
              No capabilities snapshot loaded yet. Refresh after connecting to inspect live Android permissions and Shizuku status.
            </p>
          </div>
          {onRefresh && (
            <button
              type="button"
              onClick={onRefresh}
              disabled={refreshing}
              className="rounded-lg border border-sky-500/40 bg-sky-500/15 px-3 py-1.5 text-xs font-medium text-sky-200 hover:bg-sky-500/25 disabled:opacity-50"
            >
              {refreshing ? "Refreshing..." : "Fetch Capabilities"}
            </button>
          )}
        </div>
      </section>
    );
  }

  const degradedOrBlocked = FEATURE_META.filter(({ key }) => {
    const entry = capabilities.features[key];
    return entry.status !== "available" || entry.degraded;
  });

  return (
    <section
      data-testid="capability-banner"
      className="rounded-xl border border-synkro-border bg-synkro-surface p-5 space-y-4"
    >
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-sm font-semibold text-white">
            Runtime Feature Capabilities
          </h2>
          <p className="mt-0.5 text-xs text-slate-400">
            Updated {capabilities.updated_at} ·{" "}
            {degradedOrBlocked.length === 0
              ? "All 9 Android subsystems fully available"
              : `${degradedOrBlocked.length} feature(s) degraded or requiring action`}
          </p>
        </div>

        <div className="flex items-center gap-2">
          <span
            className={`inline-flex items-center rounded-full border px-2.5 py-1 text-xs font-medium ${
              capabilities.shizuku_active && capabilities.shizuku_authorized
                ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-300"
                : "border-amber-500/40 bg-amber-500/10 text-amber-300"
            }`}
          >
            Shizuku:{" "}
            {capabilities.shizuku_active && capabilities.shizuku_authorized
              ? "Active & Authorized"
              : capabilities.shizuku_active
                ? "Active (Not Authorized)"
                : "Inactive"}
          </span>

          {onRefresh && (
            <button
              type="button"
              onClick={onRefresh}
              disabled={refreshing}
              className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1 text-xs font-medium text-slate-200 hover:border-sky-500/40 disabled:opacity-50"
            >
              {refreshing ? "Refreshing..." : "Refresh"}
            </button>
          )}
        </div>
      </div>

      <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-3">
        {FEATURE_META.map(({ key, label, milestone }) => {
          const entry = capabilities.features[key];
          const pill = getStatusPill(entry);
          const detailTags = summarizeDetails(key, entry.details);
          const needsAttention = entry.status !== "available" || entry.degraded;

          return (
            <article
              key={key}
              data-feature={key}
              className={`rounded-lg border p-3.5 space-y-2 ${
                needsAttention
                  ? "border-amber-500/40 bg-amber-950/15"
                  : "border-synkro-border bg-synkro-bg/70"
              }`}
            >
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <span className="text-sm font-medium text-slate-100">
                    {label}
                  </span>
                  <span className="text-[10px] font-mono text-slate-500">
                    {milestone}
                  </span>
                </div>
                <span
                  className={`inline-flex items-center rounded-full border px-2 py-0.5 text-[11px] font-medium ${pill.className}`}
                >
                  {pill.label}
                </span>
              </div>

              {detailTags.length > 0 && (
                <ul className="space-y-1 text-xs text-slate-300">
                  {detailTags.map((tag) => (
                    <li key={tag} className="truncate" title={tag}>
                      {tag}
                    </li>
                  ))}
                </ul>
              )}

              {entry.remediation && (
                <div
                  role="status"
                  className="rounded-md border border-amber-500/30 bg-amber-500/10 px-2.5 py-2 text-xs text-amber-200"
                >
                  <span className="font-semibold">Remediation: </span>
                  {entry.remediation}
                </div>
              )}
            </article>
          );
        })}
      </div>
    </section>
  );
}
