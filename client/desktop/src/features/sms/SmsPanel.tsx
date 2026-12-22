import { useEffect, useMemo, useState } from "react";
import type {
  SmsConversation,
  SmsMessage,
  SmsSubscription,
} from "../../contracts/v1.ts";
import type { DeviceProfile } from "../../lib/tauri.ts";
import {
  estimateSmsParts,
  filterConversations,
  type SmsSendFeedback,
} from "./store.ts";

export interface SmsPanelProps {
  device: DeviceProfile;
  conversations: SmsConversation[];
  conversationsHasMore: boolean;
  selectedThreadId: string | null;
  messages: SmsMessage[];
  messagesHasMore: boolean;
  subscriptions: SmsSubscription[];
  searchQuery: string;
  loadingConversations: boolean;
  loadingMessages: boolean;
  sending: boolean;
  error: string | null;
  sendFeedback: SmsSendFeedback | null;
  onRefresh: () => void;
  onLoadMoreConversations: () => void;
  onSelectThread: (threadId: string) => void;
  onLoadMoreMessages: (threadId: string) => void;
  onSendMessage: (
    recipient: string,
    body: string,
    subscriptionId: number | null,
    threadId: string | null,
  ) => Promise<boolean>;
  onSearchChange: (q: string) => void;
  onClearFeedback: () => void;
}

function deliveryStatusBadge(status: string): {
  label: string;
  className: string;
} {
  switch (status) {
    case "delivered":
      return {
        label: "✓✓ Delivered",
        className: "text-emerald-300",
      };
    case "sent":
      return {
        label: "✓ Sent",
        className: "text-sky-300",
      };
    case "sending":
      return {
        label: "⋯ Sending",
        className: "text-amber-300",
      };
    case "queued":
      return {
        label: "◷ Queued",
        className: "text-slate-300",
      };
    case "failed":
      return {
        label: "✕ Failed",
        className: "text-rose-300",
      };
    default:
      return {
        label: status,
        className: "text-slate-400",
      };
  }
}

function formatSmsTime(iso: string): string {
  const ts = Date.parse(iso);
  if (Number.isNaN(ts)) return iso;
  try {
    return new Date(ts).toLocaleString([], {
      month: "short",
      day: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    });
  } catch {
    return iso;
  }
}

export function SmsPanel({
  device,
  conversations,
  conversationsHasMore,
  selectedThreadId,
  messages,
  messagesHasMore,
  subscriptions,
  searchQuery,
  loadingConversations,
  loadingMessages,
  sending,
  error,
  sendFeedback,
  onRefresh,
  onLoadMoreConversations,
  onSelectThread,
  onLoadMoreMessages,
  onSendMessage,
  onSearchChange,
  onClearFeedback,
}: SmsPanelProps) {
  const [composeNewMode, setComposeNewMode] = useState(false);
  const [newRecipient, setNewRecipient] = useState("");
  const [draftBody, setDraftBody] = useState("");
  const defaultSubId = useMemo(
    () =>
      subscriptions.find((s) => s.is_default)?.subscription_id ??
      subscriptions[0]?.subscription_id ??
      null,
    [subscriptions],
  );
  const [selectedSubId, setSelectedSubId] = useState<number | null>(
    defaultSubId,
  );

  useEffect(() => {
    if (selectedSubId === null && defaultSubId !== null) {
      setSelectedSubId(defaultSubId);
    }
  }, [defaultSubId, selectedSubId]);

  const smsCapability = device.last_capabilities?.features.sms ?? null;
  const canSend =
    smsCapability?.details &&
    typeof smsCapability.details.can_send === "boolean"
      ? smsCapability.details.can_send
      : true;
  const canDelete =
    smsCapability?.details &&
    typeof smsCapability.details.can_delete === "boolean"
      ? smsCapability.details.can_delete
      : false;
  const canMarkRead =
    smsCapability?.details &&
    typeof smsCapability.details.can_mark_read === "boolean"
      ? smsCapability.details.can_mark_read
      : false;

  const filteredConversations = useMemo(
    () => filterConversations(conversations, searchQuery),
    [conversations, searchQuery],
  );

  const activeConversation = useMemo(
    () =>
      conversations.find((c) => c.thread_id === selectedThreadId) ?? null,
    [conversations, selectedThreadId],
  );

  const orderedMessages = useMemo(
    () => [...messages].reverse(),
    [messages],
  );

  const partsCount = estimateSmsParts(draftBody);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const targetRecipient = composeNewMode
      ? newRecipient.trim()
      : (activeConversation?.addresses[0] ?? "");
    const targetThreadId = composeNewMode ? null : selectedThreadId;
    if (!targetRecipient || !draftBody.trim()) return;
    const ok = await onSendMessage(
      targetRecipient,
      draftBody,
      selectedSubId,
      targetThreadId,
    );
    if (ok) {
      setDraftBody("");
      if (composeNewMode) {
        setNewRecipient("");
        setComposeNewMode(false);
      }
    }
  };

  return (
    <section className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-slate-800 bg-slate-900/70 p-4">
        <div>
          <h2 className="text-lg font-semibold text-slate-100">SMS Inbox</h2>
          <p className="text-xs text-slate-400">
            Read & send SMS via Android without replacing your Default SMS App ·{" "}
            {device.device_name}
          </p>
        </div>
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() => {
              setComposeNewMode((prev) => !prev);
              onClearFeedback();
            }}
            className="rounded-lg border border-sky-500/40 bg-sky-500/15 px-3 py-1.5 text-xs font-medium text-sky-200 hover:bg-sky-500/25"
          >
            {composeNewMode ? "Cancel New SMS" : "+ New Message"}
          </button>
          <button
            type="button"
            onClick={onRefresh}
            disabled={loadingConversations}
            className="rounded-lg border border-slate-700 bg-slate-800 px-3 py-1.5 text-xs font-medium text-slate-200 hover:bg-slate-700 disabled:opacity-50"
          >
            {loadingConversations ? "Refreshing…" : "Refresh Inbox"}
          </button>
        </div>
      </div>

      {/* OS Read-Only / Default SMS Role Boundary Notice */}
      {(!canDelete || !canMarkRead) && (
        <div className="rounded-lg border border-slate-700/80 bg-slate-900/60 px-3.5 py-2.5 text-xs text-slate-300">
          <span className="font-semibold text-amber-300">
            Read-Only OS Boundary:
          </span>{" "}
          Deleting SMS messages and marking threads as read are unavailable
          because Synkro intentionally does not claim Android&apos;s Default SMS
          App role.
        </div>
      )}

      {/* Capability / Permission Remediation Banner */}
      {smsCapability &&
        smsCapability.status !== "available" &&
        smsCapability.remediation && (
          <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-xs text-amber-200">
            <div className="font-semibold uppercase tracking-wide">
              SMS Status: {smsCapability.status.replace(/_/g, " ")}
            </div>
            <p className="mt-1">{smsCapability.remediation}</p>
          </div>
        )}

      {error && (
        <div className="rounded-lg border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-200">
          {error}
        </div>
      )}

      <div className="grid gap-4 lg:grid-cols-12">
        {/* Left: Virtualized-style bounded scrollable Conversation List */}
        <div className="flex flex-col rounded-xl border border-slate-800 bg-slate-900/60 lg:col-span-4">
          <div className="border-b border-slate-800 p-3">
            <input
              type="search"
              value={searchQuery}
              onChange={(e) => onSearchChange(e.target.value)}
              placeholder="Search contacts, numbers, or snippets…"
              className="w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-1.5 text-xs text-slate-100 placeholder:text-slate-500 focus:border-sky-500 focus:outline-none"
            />
          </div>

          <div className="max-h-[520px] flex-1 divide-y divide-slate-800/80 overflow-y-auto">
            {filteredConversations.length === 0 ? (
              <div className="p-6 text-center text-xs text-slate-500">
                {loadingConversations
                  ? "Loading SMS threads…"
                  : "No matching SMS conversations."}
              </div>
            ) : (
              filteredConversations.map((conv) => {
                const isSelected =
                  !composeNewMode && conv.thread_id === selectedThreadId;
                const displayName =
                  conv.contact_name ?? conv.addresses[0] ?? `Thread ${conv.thread_id}`;
                return (
                  <button
                    key={conv.thread_id}
                    type="button"
                    onClick={() => {
                      setComposeNewMode(false);
                      onSelectThread(conv.thread_id);
                    }}
                    className={`w-full px-3.5 py-3 text-left transition ${
                      isSelected
                        ? "bg-sky-500/15 border-l-2 border-l-sky-400"
                        : "hover:bg-slate-800/60"
                    }`}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="truncate text-sm font-medium text-slate-100">
                        {displayName}
                      </span>
                      {conv.unread_count > 0 && (
                        <span className="rounded-full bg-sky-500/25 px-2 py-0.5 text-[10px] font-semibold text-sky-200">
                          {conv.unread_count} unread
                        </span>
                      )}
                    </div>
                    <p className="mt-1 truncate text-xs text-slate-400">
                      {conv.snippet || "(empty message)"}
                    </p>
                    <div className="mt-1 flex items-center justify-between text-[10px] text-slate-500">
                      <span>{conv.addresses[0] ?? ""}</span>
                      <span>{formatSmsTime(conv.last_message_at)}</span>
                    </div>
                  </button>
                );
              })
            )}
          </div>

          {conversationsHasMore && (
            <div className="border-t border-slate-800 p-2.5 text-center">
              <button
                type="button"
                onClick={onLoadMoreConversations}
                className="text-xs font-medium text-sky-300 hover:text-sky-200"
              >
                Load more threads
              </button>
            </div>
          )}
        </div>

        {/* Right: Active Conversation Thread + Composer */}
        <div className="flex flex-col rounded-xl border border-slate-800 bg-slate-900/60 lg:col-span-8">
          <div className="flex flex-wrap items-center justify-between gap-2 border-b border-slate-800 px-4 py-3">
            {composeNewMode ? (
              <div className="flex w-full items-center gap-2">
                <label className="text-xs font-medium text-slate-400">To:</label>
                <input
                  type="tel"
                  value={newRecipient}
                  onChange={(e) => setNewRecipient(e.target.value)}
                  placeholder="+15550109988"
                  className="flex-1 rounded-md border border-slate-700 bg-slate-950 px-2.5 py-1 text-xs text-slate-100 placeholder:text-slate-500 focus:border-sky-500 focus:outline-none"
                />
              </div>
            ) : activeConversation ? (
              <div>
                <h3 className="text-sm font-semibold text-slate-100">
                  {activeConversation.contact_name ??
                    activeConversation.addresses[0] ??
                    `Thread ${activeConversation.thread_id}`}
                </h3>
                <p className="text-[11px] text-slate-400">
                  {activeConversation.addresses.join(", ")} ·{" "}
                  {activeConversation.message_count} messages
                </p>
              </div>
            ) : (
              <p className="text-xs text-slate-400">
                Select a conversation or start a new message.
              </p>
            )}

            {subscriptions.length > 0 && (
              <label className="flex items-center gap-2 text-xs text-slate-300">
                <span className="text-slate-400">SIM:</span>
                <select
                  aria-label="SIM Subscription"
                  value={selectedSubId ?? ""}
                  onChange={(e) =>
                    setSelectedSubId(
                      e.target.value ? Number(e.target.value) : null,
                    )
                  }
                  style={{ colorScheme: "dark" }}
                  className="rounded-md border border-slate-700 bg-slate-950 px-2 py-1 text-xs text-slate-100"
                >
                  {subscriptions.map((sub) => (
                    <option
                      key={sub.subscription_id}
                      value={sub.subscription_id}
                      className="bg-slate-900 text-slate-100"
                    >
                      SIM {sub.slot_index + 1}: {sub.display_name}
                      {sub.carrier_name ? ` (${sub.carrier_name})` : ""}
                      {sub.is_default ? " [Default]" : ""}
                    </option>
                  ))}
                </select>
              </label>
            )}
          </div>

          {/* Messages Viewport */}
          <div className="max-h-[380px] min-h-[260px] flex-1 space-y-2.5 overflow-y-auto p-4">
            {!composeNewMode && messagesHasMore && selectedThreadId && (
              <div className="text-center">
                <button
                  type="button"
                  onClick={() => onLoadMoreMessages(selectedThreadId)}
                  className="rounded border border-slate-700 bg-slate-800/80 px-3 py-1 text-[11px] text-slate-300 hover:bg-slate-700"
                >
                  Load older messages
                </button>
              </div>
            )}

            {composeNewMode ? (
              <div className="flex h-full items-center justify-center text-xs text-slate-500">
                Enter a recipient number above and compose your SMS below.
              </div>
            ) : loadingMessages ? (
              <div className="py-10 text-center text-xs text-slate-500">
                Loading thread messages…
              </div>
            ) : orderedMessages.length === 0 ? (
              <div className="py-10 text-center text-xs text-slate-500">
                No messages loaded for this thread.
              </div>
            ) : (
              orderedMessages.map((msg) => {
                const isOutbound = msg.direction === "outbound";
                const statusBadge = deliveryStatusBadge(msg.status);
                return (
                  <div
                    key={msg.message_id}
                    className={`flex ${isOutbound ? "justify-end" : "justify-start"}`}
                  >
                    <div
                      className={`max-w-[78%] rounded-xl px-3.5 py-2 text-xs ${
                        isOutbound
                          ? "border border-sky-500/30 bg-sky-500/15 text-slate-100"
                          : "border border-slate-700/70 bg-slate-800/80 text-slate-100"
                      }`}
                    >
                      <p className="whitespace-pre-wrap break-words leading-relaxed">
                        {msg.body}
                      </p>
                      <div className="mt-1 flex items-center justify-end gap-2 text-[10px] text-slate-400">
                        <span>{formatSmsTime(msg.timestamp)}</span>
                        {isOutbound && (
                          <span className={statusBadge.className}>
                            {statusBadge.label}
                          </span>
                        )}
                      </div>
                    </div>
                  </div>
                );
              })
            )}
          </div>

          {/* Composer */}
          <form
            onSubmit={handleSubmit}
            className="border-t border-slate-800 bg-slate-950/60 p-3"
          >
            {sendFeedback && (
              <div
                className={`mb-2 flex items-center justify-between rounded-md px-2.5 py-1.5 text-xs ${
                  sendFeedback.kind === "success"
                    ? "border border-emerald-500/40 bg-emerald-500/10 text-emerald-200"
                    : "border border-rose-500/40 bg-rose-500/10 text-rose-200"
                }`}
              >
                <span>{sendFeedback.message}</span>
                <button
                  type="button"
                  onClick={onClearFeedback}
                  className="ml-2 text-[11px] underline"
                >
                  Dismiss
                </button>
              </div>
            )}

            <div className="flex gap-2">
              <textarea
                rows={2}
                value={draftBody}
                onChange={(e) => setDraftBody(e.target.value)}
                disabled={
                  !canSend || sending || (!composeNewMode && !activeConversation)
                }
                placeholder={
                  canSend
                    ? "Type an SMS message…"
                    : "SMS sending is disabled or missing SEND_SMS permission."
                }
                className="flex-1 resize-none rounded-lg border border-slate-700 bg-slate-900 px-3 py-2 text-xs text-slate-100 placeholder:text-slate-500 focus:border-sky-500 focus:outline-none disabled:opacity-50"
              />
              <button
                type="submit"
                disabled={
                  !canSend ||
                  sending ||
                  !draftBody.trim() ||
                  (composeNewMode ? newRecipient.trim().length < 2 : !activeConversation)
                }
                className="self-end rounded-lg bg-sky-600 px-4 py-2 text-xs font-semibold text-white hover:bg-sky-500 disabled:opacity-40"
              >
                {sending ? "Sending…" : "Send"}
              </button>
            </div>
            <div className="mt-1.5 flex items-center justify-between text-[10px] text-slate-500">
              <span>
                {draftBody.length} chars · {partsCount} SMS segment
                {partsCount === 1 ? "" : "s"}
              </span>
              <span>Idempotent delivery via UUIDv4 client_message_id</span>
            </div>
          </form>
        </div>
      </div>
    </section>
  );
}
