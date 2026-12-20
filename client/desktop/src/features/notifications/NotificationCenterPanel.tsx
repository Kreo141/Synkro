import { useEffect, useMemo, useState } from "react";
import type {
  FeatureCapabilitiesMap,
  NotificationItem,
} from "../../contracts/v1.ts";
import type { DeviceProfile } from "../../lib/tauri.ts";
import {
  filterNotifications,
  type NotificationActionFeedback,
} from "./store.ts";

export interface NotificationCenterPanelProps {
  device: DeviceProfile;
  items: NotificationItem[];
  icons: Record<string, string | null>;
  loading: boolean;
  error: string | null;
  busyKeys: Record<string, boolean>;
  actionFeedback: Record<string, NotificationActionFeedback>;
  includeOngoing: boolean;
  searchQuery: string;
  appFilter: string;
  desktopToastEnabled: boolean;
  desktopToastNote: string | null;
  onRefresh: () => void;
  onDismiss: (key: string) => void;
  onDismissAll: () => void;
  onInvokeAction: (
    key: string,
    actionId: string,
    replyText?: string | null,
  ) => Promise<boolean>;
  onIncludeOngoingChange: (includeOngoing: boolean) => void;
  onSearchQueryChange: (query: string) => void;
  onAppFilterChange: (packageName: string) => void;
  onDesktopToastChange: (enabled: boolean) => void;
  onClearFeedback: (key: string) => void;
}

function formatTimestamp(iso: string): string {
  const parsed = Date.parse(iso);
  if (Number.isNaN(parsed)) return iso;
  try {
    return new Date(parsed).toLocaleTimeString([], {
      hour: "2-digit",
      minute: "2-digit",
    });
  } catch {
    return iso;
  }
}

function appMonogram(appName: string): string {
  const trimmed = appName.trim();
  if (!trimmed) return "?";
  return trimmed.slice(0, 1).toUpperCase();
}

function renderCapabilityBanner(
  capability: FeatureCapabilitiesMap["notifications"] | undefined,
): React.ReactNode {
  if (!capability || (capability.status === "available" && !capability.degraded)) {
    return null;
  }

  const isBlocked =
    capability.status === "permission_required" ||
    capability.status === "disabled_by_owner" ||
    capability.status === "privilege_required" ||
    capability.status === "unsupported_on_os";

  return (
    <div
      role="alert"
      className={`rounded-xl border p-4 text-xs space-y-1.5 ${
        isBlocked
          ? "border-amber-500/40 bg-amber-500/10 text-amber-200"
          : "border-sky-500/40 bg-sky-500/10 text-sky-200"
      }`}
    >
      <div className="flex flex-wrap items-center gap-2">
        <span className="font-semibold uppercase tracking-wide text-[11px]">
          Notifications Capability: {capability.status.replaceAll("_", " ")}
        </span>
        {capability.degraded && (
          <span className="rounded-full border border-amber-400/40 bg-amber-500/15 px-2 py-0.5 text-[10px] font-mono">
            degraded
          </span>
        )}
      </div>
      {capability.remediation ? (
        <p className="text-slate-200 leading-relaxed">{capability.remediation}</p>
      ) : (
        <p className="text-slate-300">
          {capability.status === "permission_required"
            ? "Grant Notification Access to Synkro on your Android device (and enable 'Allow restricted settings' on Android 13-15 sideloaded builds if locked)."
            : capability.status === "disabled_by_owner"
              ? "Notifications mirroring is currently disabled by the device owner in Synkro Android settings."
              : "Notification mirroring is currently limited on this Android device."}
        </p>
      )}
    </div>
  );
}

export function NotificationCenterPanel({
  device,
  items,
  icons,
  loading,
  error,
  busyKeys,
  actionFeedback,
  includeOngoing,
  searchQuery,
  appFilter,
  desktopToastEnabled,
  desktopToastNote,
  onRefresh,
  onDismiss,
  onDismissAll,
  onInvokeAction,
  onIncludeOngoingChange,
  onSearchQueryChange,
  onAppFilterChange,
  onDesktopToastChange,
  onClearFeedback,
}: NotificationCenterPanelProps) {
  const [replyDrafts, setReplyDrafts] = useState<Record<string, string>>({});

  useEffect(() => {
    onRefresh();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [device.device_id]);

  const notificationCapability = device.last_capabilities?.features.notifications;
  const isCapabilityBlocked =
    notificationCapability?.status === "permission_required" ||
    notificationCapability?.status === "disabled_by_owner" ||
    notificationCapability?.status === "unsupported_on_os";

  const appOptions = useMemo(() => {
    const map = new Map<string, string>();
    for (const item of items) {
      if (!map.has(item.package_name)) {
        map.set(item.package_name, item.app_name);
      }
    }
    return Array.from(map.entries()).sort((a, b) => a[1].localeCompare(b[1]));
  }, [items]);

  const visibleItems = useMemo(
    () => filterNotifications(items, searchQuery, appFilter, includeOngoing),
    [items, searchQuery, appFilter, includeOngoing],
  );

  const clearableCount = items.filter((item) => item.is_clearable).length;
  const dismissAllBusy = Boolean(busyKeys[`${device.device_id}:dismiss_all`]);

  async function handleReplySubmit(
    e: React.FormEvent,
    key: string,
    actionId: string,
  ) {
    e.preventDefault();
    const draftKey = `${key}:${actionId}`;
    const text = (replyDrafts[draftKey] ?? "").trim();
    if (!text) return;
    const ok = await onInvokeAction(key, actionId, text);
    if (ok) {
      setReplyDrafts((prev) => ({ ...prev, [draftKey]: "" }));
    }
  }

  return (
    <div className="space-y-5 max-w-5xl">
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <div className="flex items-center gap-2.5">
              <h2 className="text-base font-semibold text-white">
                Notification Center
              </h2>
              <span className="rounded-full border border-synkro-border bg-synkro-bg px-2.5 py-0.5 text-[11px] font-mono text-sky-300">
                {items.length} active
              </span>
            </div>
            <p className="mt-0.5 text-xs text-slate-400">
              Live Android notifications for {device.device_name} via REST &amp;
              WSS real-time sync.
            </p>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <button
              type="button"
              onClick={onRefresh}
              disabled={loading}
              className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs font-medium text-slate-200 hover:border-sky-500/50 disabled:opacity-50"
            >
              {loading ? "Syncing…" : "Refresh"}
            </button>
            <button
              type="button"
              onClick={onDismissAll}
              disabled={clearableCount === 0 || dismissAllBusy || isCapabilityBlocked}
              className="rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-1.5 text-xs font-medium text-rose-200 hover:bg-rose-500/20 disabled:opacity-40"
            >
              {dismissAllBusy
                ? "Dismissing…"
                : `Dismiss All (${clearableCount})`}
            </button>
          </div>
        </div>

        {renderCapabilityBanner(notificationCapability)}

        {error && (
          <div
            role="alert"
            className="rounded-lg border border-rose-500/40 bg-rose-500/10 px-3.5 py-2.5 text-xs text-rose-200"
          >
            {error}
          </div>
        )}

        <div className="grid grid-cols-1 md:grid-cols-12 gap-3 pt-1">
          <div className="md:col-span-5">
            <label className="sr-only" htmlFor="notif-search">
              Search notifications
            </label>
            <input
              id="notif-search"
              type="search"
              value={searchQuery}
              onChange={(e) => onSearchQueryChange(e.target.value)}
              placeholder="Search app, title, or message text…"
              className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs text-slate-100 placeholder:text-slate-500 focus:border-sky-500 focus:outline-none"
            />
          </div>

          <div className="md:col-span-3">
            <label className="sr-only" htmlFor="notif-app-filter">
              Filter by app
            </label>
            <select
              id="notif-app-filter"
              value={appFilter}
              onChange={(e) => onAppFilterChange(e.target.value)}
              style={{ colorScheme: "dark" }}
              className="w-full rounded-lg border border-synkro-border bg-slate-900 px-3 py-1.5 text-xs text-slate-100 [color-scheme:dark] focus:border-sky-500 focus:outline-none"
            >
              <option value="" className="bg-slate-900 text-slate-100">
                All apps ({appOptions.length})
              </option>
              {appOptions.map(([pkg, name]) => (
                <option
                  key={pkg}
                  value={pkg}
                  className="bg-slate-900 text-slate-100"
                >
                  {name}
                </option>
              ))}
            </select>
          </div>

          <div className="md:col-span-4 flex flex-wrap items-center justify-end gap-4 text-xs text-slate-300">
            <label className="inline-flex items-center gap-2 cursor-pointer select-none">
              <input
                type="checkbox"
                checked={includeOngoing}
                onChange={(e) => onIncludeOngoingChange(e.target.checked)}
                className="rounded border-synkro-border bg-synkro-bg text-sky-500"
              />
              <span>Show ongoing</span>
            </label>

            <label
              className="inline-flex items-center gap-2 cursor-pointer select-none"
              title="Opt-in: mirror incoming notifications to desktop OS toasts when supported"
            >
              <input
                type="checkbox"
                checked={desktopToastEnabled}
                onChange={(e) => onDesktopToastChange(e.target.checked)}
                className="rounded border-synkro-border bg-synkro-bg text-sky-500"
              />
              <span>Desktop toasts</span>
            </label>
          </div>
        </div>

        {desktopToastNote && (
          <p className="text-[11px] text-slate-400">{desktopToastNote}</p>
        )}
      </section>

      {visibleItems.length === 0 ? (
        <section className="rounded-xl border border-synkro-border bg-synkro-surface p-8 text-center space-y-2">
          <p className="text-sm font-medium text-slate-200">
            {items.length === 0
              ? "No active notifications"
              : "No notifications match your current filter"}
          </p>
          <p className="text-xs text-slate-400">
            {items.length === 0
              ? "New Android notifications will appear here automatically over WebSocket."
              : "Clear the search box or app filter to view all active notifications."}
          </p>
        </section>
      ) : (
        <ul className="space-y-3">
          {visibleItems.map((item) => {
            const iconUrl = icons[item.package_name];
            const isBusy = Boolean(busyKeys[item.key]);
            const feedback = actionFeedback[item.key];
            const replyActions = item.actions.filter((a) => a.supports_reply);
            const buttonActions = item.actions.filter((a) => !a.supports_reply);
            const bodyText = item.big_text ?? item.text;

            return (
              <li
                key={item.key}
                className="rounded-xl border border-synkro-border bg-synkro-surface p-4 space-y-3"
              >
                <div className="flex items-start justify-between gap-3">
                  <div className="flex items-start gap-3 min-w-0">
                    {iconUrl ? (
                      <img
                        src={iconUrl}
                        alt={item.app_name}
                        className="h-9 w-9 rounded-lg border border-synkro-border bg-synkro-bg object-contain shrink-0"
                      />
                    ) : (
                      <div
                        aria-hidden="true"
                        className="h-9 w-9 rounded-lg border border-synkro-border bg-sky-500/15 text-sky-300 flex items-center justify-center text-sm font-semibold shrink-0"
                      >
                        {appMonogram(item.app_name)}
                      </div>
                    )}

                    <div className="min-w-0 space-y-1">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="text-xs font-semibold text-white">
                          {item.app_name}
                        </span>
                        <span className="text-[11px] font-mono text-slate-500">
                          {formatTimestamp(item.posted_at)}
                        </span>
                        {item.is_ongoing && (
                          <span className="rounded-full border border-sky-500/30 bg-sky-500/10 px-2 py-0.5 text-[10px] font-medium text-sky-300">
                            Ongoing
                          </span>
                        )}
                        {!item.is_clearable && (
                          <span className="rounded-full border border-slate-600/60 bg-slate-800 px-2 py-0.5 text-[10px] font-medium text-slate-300">
                            Pinned
                          </span>
                        )}
                        {item.is_redacted_sensitive && (
                          <span className="rounded-full border border-amber-500/40 bg-amber-500/15 px-2 py-0.5 text-[10px] font-medium text-amber-300">
                            Sensitive · Redacted (Android 15+)
                          </span>
                        )}
                      </div>

                      {item.title && (
                        <p className="text-sm font-medium text-slate-100 break-words">
                          {item.title}
                        </p>
                      )}
                      {item.sub_text && (
                        <p className="text-[11px] text-slate-400">
                          {item.sub_text}
                        </p>
                      )}
                      {bodyText ? (
                        <p className="text-xs text-slate-300 whitespace-pre-wrap break-words leading-relaxed">
                          {bodyText}
                        </p>
                      ) : item.is_redacted_sensitive ? (
                        <p className="text-xs italic text-amber-300/90">
                          Sensitive OTP or private content redacted by Android
                          15+ RECEIVE_SENSITIVE_NOTIFICATIONS policy.
                        </p>
                      ) : null}
                    </div>
                  </div>

                  <button
                    type="button"
                    onClick={() => onDismiss(item.key)}
                    disabled={!item.is_clearable || isBusy}
                    title={
                      item.is_clearable
                        ? "Dismiss notification on Android"
                        : "Ongoing/pinned notification cannot be dismissed"
                    }
                    className="rounded-lg border border-synkro-border bg-synkro-bg px-2.5 py-1 text-[11px] font-medium text-slate-300 hover:border-rose-500/50 hover:text-rose-200 disabled:opacity-40 shrink-0"
                  >
                    Dismiss
                  </button>
                </div>

                {buttonActions.length > 0 && (
                  <div className="flex flex-wrap items-center gap-2 pl-12">
                    {buttonActions.map((action) => (
                      <button
                        key={action.action_id}
                        type="button"
                        disabled={isBusy}
                        onClick={() => {
                          void onInvokeAction(item.key, action.action_id, null);
                        }}
                        className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1 text-xs font-medium text-slate-200 hover:border-sky-500/50 hover:text-sky-200 disabled:opacity-40"
                      >
                        {action.title}
                      </button>
                    ))}
                  </div>
                )}

                {replyActions.length > 0 && (
                  <div className="space-y-2 pl-12">
                    {replyActions.map((action) => {
                      const draftKey = `${item.key}:${action.action_id}`;
                      const draftValue = replyDrafts[draftKey] ?? "";
                      return (
                        <form
                          key={action.action_id}
                          onSubmit={(e) => {
                            void handleReplySubmit(e, item.key, action.action_id);
                          }}
                          className="flex items-center gap-2"
                        >
                          <input
                            type="text"
                            value={draftValue}
                            onChange={(e) =>
                              setReplyDrafts((prev) => ({
                                ...prev,
                                [draftKey]: e.target.value,
                              }))
                            }
                            maxLength={4096}
                            disabled={isBusy}
                            placeholder={
                              action.reply_placeholder ?? `${action.title}…`
                            }
                            aria-label={`${action.title} to ${item.app_name}`}
                            className="flex-1 rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs text-slate-100 placeholder:text-slate-500 focus:border-sky-500 focus:outline-none disabled:opacity-50"
                          />
                          <button
                            type="submit"
                            disabled={isBusy || draftValue.trim().length === 0}
                            className="rounded-lg bg-sky-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-sky-500 disabled:opacity-40"
                          >
                            {isBusy ? "Sending…" : action.title}
                          </button>
                        </form>
                      );
                    })}
                  </div>
                )}

                {feedback && (
                  <div
                    className={`ml-12 flex items-center justify-between gap-2 rounded-lg border px-3 py-1.5 text-xs ${
                      feedback.kind === "success"
                        ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-200"
                        : "border-rose-500/40 bg-rose-500/10 text-rose-200"
                    }`}
                  >
                    <span>{feedback.message}</span>
                    <button
                      type="button"
                      onClick={() => onClearFeedback(item.key)}
                      className="text-[11px] opacity-80 hover:opacity-100"
                    >
                      Dismiss
                    </button>
                  </div>
                )}
              </li>
            );
          })}
        </ul>
      )}
    </div>
  );
}
