import { create } from "zustand";
import type {
  SendSmsRequest,
  SmsConversation,
  SmsMessage,
  SmsMessageStatus,
  SmsStatusEvent,
  SmsSubscription,
} from "../../contracts/v1.ts";
import {
  getDesktopTransport,
  type DesktopTransport,
  type DeviceEventEnvelope,
} from "../../lib/tauri.ts";

export interface SmsSendFeedback {
  kind: "success" | "error";
  message: string;
}

export interface SmsStoreState {
  conversationsByDevice: Record<string, SmsConversation[]>;
  conversationsCursorByDevice: Record<string, string | null>;
  conversationsHasMoreByDevice: Record<string, boolean>;
  messagesByDeviceThread: Record<string, Record<string, SmsMessage[]>>;
  messagesCursorByDeviceThread: Record<string, Record<string, string | null>>;
  messagesHasMoreByDeviceThread: Record<string, Record<string, boolean>>;
  subscriptionsByDevice: Record<string, SmsSubscription[]>;
  selectedThreadByDevice: Record<string, string | null>;
  searchQuery: string;
  loadingConversationsByDevice: Record<string, boolean>;
  loadingMessagesByDevice: Record<string, boolean>;
  sendingByDevice: Record<string, boolean>;
  errorByDevice: Record<string, string | null>;
  sendFeedbackByDevice: Record<string, SmsSendFeedback | null>;

  loadInbox: (deviceId: string) => Promise<void>;
  loadMoreConversations: (deviceId: string) => Promise<void>;
  selectThread: (deviceId: string, threadId: string) => Promise<void>;
  loadMoreMessages: (deviceId: string, threadId: string) => Promise<void>;
  sendMessage: (
    deviceId: string,
    recipient: string,
    body: string,
    subscriptionId?: number | null,
    threadId?: string | null,
  ) => Promise<boolean>;
  setSearchQuery: (query: string) => void;
  clearFeedback: (deviceId: string) => void;
  handleDeviceEvent: (envelope: DeviceEventEnvelope) => void;
}

function generateClientMessageId(): string {
  if (
    typeof globalThis.crypto !== "undefined" &&
    typeof globalThis.crypto.randomUUID === "function"
  ) {
    return globalThis.crypto.randomUUID();
  }
  const hex = () =>
    Math.floor((1 + Math.random()) * 0x10000)
      .toString(16)
      .slice(1);
  return `${hex()}${hex()}-${hex()}-4${hex().slice(1)}-a${hex().slice(1)}-${hex()}${hex()}${hex()}`;
}

export function estimateSmsParts(body: string): number {
  if (!body) return 0;
  const isAsciiGsm = /^[\x20-\x7E\r\n]*$/.test(body);
  if (isAsciiGsm) {
    return body.length <= 160 ? 1 : Math.ceil(body.length / 153);
  }
  return body.length <= 70 ? 1 : Math.ceil(body.length / 67);
}

export function filterConversations(
  conversations: readonly SmsConversation[],
  query: string,
): SmsConversation[] {
  const q = query.trim().toLowerCase();
  if (!q) return [...conversations];
  return conversations.filter((conv) => {
    const contact = (conv.contact_name ?? "").toLowerCase();
    const snippet = conv.snippet.toLowerCase();
    const addrs = conv.addresses.join(" ").toLowerCase();
    return contact.includes(q) || snippet.includes(q) || addrs.includes(q);
  });
}

function asSmsMessage(payload: Record<string, unknown>): SmsMessage | null {
  if (
    typeof payload.message_id !== "string" ||
    typeof payload.thread_id !== "string" ||
    typeof payload.body !== "string" ||
    typeof payload.address !== "string"
  ) {
    return null;
  }
  return payload as unknown as SmsMessage;
}

function asSmsStatusEvent(
  payload: Record<string, unknown>,
): SmsStatusEvent | null {
  if (
    typeof payload.message_id !== "string" ||
    typeof payload.status !== "string"
  ) {
    return null;
  }
  return payload as unknown as SmsStatusEvent;
}

export function createSmsStore(
  transportProvider: () => DesktopTransport = getDesktopTransport,
) {
  return create<SmsStoreState>((set, get) => ({
    conversationsByDevice: {},
    conversationsCursorByDevice: {},
    conversationsHasMoreByDevice: {},
    messagesByDeviceThread: {},
    messagesCursorByDeviceThread: {},
    messagesHasMoreByDeviceThread: {},
    subscriptionsByDevice: {},
    selectedThreadByDevice: {},
    searchQuery: "",
    loadingConversationsByDevice: {},
    loadingMessagesByDevice: {},
    sendingByDevice: {},
    errorByDevice: {},
    sendFeedbackByDevice: {},

    loadInbox: async (deviceId: string) => {
      set((state) => ({
        loadingConversationsByDevice: {
          ...state.loadingConversationsByDevice,
          [deviceId]: true,
        },
        errorByDevice: { ...state.errorByDevice, [deviceId]: null },
      }));

      try {
        const transport = transportProvider();
        const [convRes, subsRes] = await Promise.all([
          transport.listSmsConversations(deviceId, 50, null),
          transport.listSmsSubscriptions(deviceId).catch(() => ({ items: [] })),
        ]);
        const currentSelected = get().selectedThreadByDevice[deviceId] ?? null;
        const nextSelected =
          currentSelected &&
          convRes.items.some((c) => c.thread_id === currentSelected)
            ? currentSelected
            : (convRes.items[0]?.thread_id ?? null);

        set((state) => ({
          conversationsByDevice: {
            ...state.conversationsByDevice,
            [deviceId]: convRes.items,
          },
          conversationsCursorByDevice: {
            ...state.conversationsCursorByDevice,
            [deviceId]: convRes.next_cursor ?? null,
          },
          conversationsHasMoreByDevice: {
            ...state.conversationsHasMoreByDevice,
            [deviceId]: convRes.has_more,
          },
          subscriptionsByDevice: {
            ...state.subscriptionsByDevice,
            [deviceId]: subsRes.items,
          },
          selectedThreadByDevice: {
            ...state.selectedThreadByDevice,
            [deviceId]: nextSelected,
          },
          loadingConversationsByDevice: {
            ...state.loadingConversationsByDevice,
            [deviceId]: false,
          },
        }));

        if (nextSelected) {
          await get().selectThread(deviceId, nextSelected);
        }
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        set((state) => ({
          loadingConversationsByDevice: {
            ...state.loadingConversationsByDevice,
            [deviceId]: false,
          },
          errorByDevice: { ...state.errorByDevice, [deviceId]: message },
        }));
      }
    },

    loadMoreConversations: async (deviceId: string) => {
      const cursor = get().conversationsCursorByDevice[deviceId];
      if (!cursor || !get().conversationsHasMoreByDevice[deviceId]) return;
      try {
        const res = await transportProvider().listSmsConversations(
          deviceId,
          50,
          cursor,
        );
        set((state) => {
          const existing = state.conversationsByDevice[deviceId] ?? [];
          const seen = new Set(existing.map((c) => c.thread_id));
          const merged = [
            ...existing,
            ...res.items.filter((c) => !seen.has(c.thread_id)),
          ];
          return {
            conversationsByDevice: {
              ...state.conversationsByDevice,
              [deviceId]: merged,
            },
            conversationsCursorByDevice: {
              ...state.conversationsCursorByDevice,
              [deviceId]: res.next_cursor ?? null,
            },
            conversationsHasMoreByDevice: {
              ...state.conversationsHasMoreByDevice,
              [deviceId]: res.has_more,
            },
          };
        });
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        set((state) => ({
          errorByDevice: { ...state.errorByDevice, [deviceId]: message },
        }));
      }
    },

    selectThread: async (deviceId: string, threadId: string) => {
      set((state) => ({
        selectedThreadByDevice: {
          ...state.selectedThreadByDevice,
          [deviceId]: threadId,
        },
        loadingMessagesByDevice: {
          ...state.loadingMessagesByDevice,
          [deviceId]: true,
        },
        errorByDevice: { ...state.errorByDevice, [deviceId]: null },
      }));

      try {
        const res = await transportProvider().listSmsMessages(
          deviceId,
          threadId,
          50,
          null,
        );
        set((state) => ({
          messagesByDeviceThread: {
            ...state.messagesByDeviceThread,
            [deviceId]: {
              ...(state.messagesByDeviceThread[deviceId] ?? {}),
              [threadId]: res.items,
            },
          },
          messagesCursorByDeviceThread: {
            ...state.messagesCursorByDeviceThread,
            [deviceId]: {
              ...(state.messagesCursorByDeviceThread[deviceId] ?? {}),
              [threadId]: res.next_cursor ?? null,
            },
          },
          messagesHasMoreByDeviceThread: {
            ...state.messagesHasMoreByDeviceThread,
            [deviceId]: {
              ...(state.messagesHasMoreByDeviceThread[deviceId] ?? {}),
              [threadId]: res.has_more,
            },
          },
          loadingMessagesByDevice: {
            ...state.loadingMessagesByDevice,
            [deviceId]: false,
          },
        }));
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        set((state) => ({
          loadingMessagesByDevice: {
            ...state.loadingMessagesByDevice,
            [deviceId]: false,
          },
          errorByDevice: { ...state.errorByDevice, [deviceId]: message },
        }));
      }
    },

    loadMoreMessages: async (deviceId: string, threadId: string) => {
      const cursor = get().messagesCursorByDeviceThread[deviceId]?.[threadId];
      const hasMore = get().messagesHasMoreByDeviceThread[deviceId]?.[threadId];
      if (!cursor || !hasMore) return;
      try {
        const res = await transportProvider().listSmsMessages(
          deviceId,
          threadId,
          50,
          cursor,
        );
        set((state) => {
          const existing =
            state.messagesByDeviceThread[deviceId]?.[threadId] ?? [];
          const seen = new Set(existing.map((m) => m.message_id));
          const merged = [
            ...existing,
            ...res.items.filter((m) => !seen.has(m.message_id)),
          ];
          return {
            messagesByDeviceThread: {
              ...state.messagesByDeviceThread,
              [deviceId]: {
                ...(state.messagesByDeviceThread[deviceId] ?? {}),
                [threadId]: merged,
              },
            },
            messagesCursorByDeviceThread: {
              ...state.messagesCursorByDeviceThread,
              [deviceId]: {
                ...(state.messagesCursorByDeviceThread[deviceId] ?? {}),
                [threadId]: res.next_cursor ?? null,
              },
            },
            messagesHasMoreByDeviceThread: {
              ...state.messagesHasMoreByDeviceThread,
              [deviceId]: {
                ...(state.messagesHasMoreByDeviceThread[deviceId] ?? {}),
                [threadId]: res.has_more,
              },
            },
          };
        });
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        set((state) => ({
          errorByDevice: { ...state.errorByDevice, [deviceId]: message },
        }));
      }
    },

    sendMessage: async (
      deviceId: string,
      recipient: string,
      body: string,
      subscriptionId?: number | null,
      threadId?: string | null,
    ) => {
      const trimmedRecipient = recipient.trim();
      const trimmedBody = body.trim();
      if (trimmedRecipient.length < 2 || trimmedBody.length === 0) {
        set((state) => ({
          sendFeedbackByDevice: {
            ...state.sendFeedbackByDevice,
            [deviceId]: {
              kind: "error",
              message: "Recipient and message body are required.",
            },
          },
        }));
        return false;
      }

      const clientMessageId = generateClientMessageId();
      const req: SendSmsRequest = {
        client_message_id: clientMessageId,
        recipient: trimmedRecipient,
        body: trimmedBody,
        subscription_id: subscriptionId ?? null,
      };

      set((state) => ({
        sendingByDevice: { ...state.sendingByDevice, [deviceId]: true },
        sendFeedbackByDevice: { ...state.sendFeedbackByDevice, [deviceId]: null },
      }));

      try {
        const resp = await transportProvider().sendSms(deviceId, req);
        const targetThread = threadId ?? trimmedRecipient;
        const sentMessage: SmsMessage = {
          message_id: resp.message_id,
          client_message_id: resp.client_message_id,
          thread_id: targetThread,
          direction: "outbound",
          address: trimmedRecipient,
          contact_name: null,
          body: trimmedBody,
          status: resp.status,
          read: true,
          subscription_id: subscriptionId ?? null,
          timestamp: resp.accepted_at,
        };

        set((state) => {
          const threadMsgs =
            state.messagesByDeviceThread[deviceId]?.[targetThread] ?? [];
          const deduped = [
            sentMessage,
            ...threadMsgs.filter((m) => m.message_id !== sentMessage.message_id),
          ];
          const existingConvs = state.conversationsByDevice[deviceId] ?? [];
          const hasConv = existingConvs.some((c) => c.thread_id === targetThread);
          const nextConvs = hasConv
            ? existingConvs.map((c) =>
                c.thread_id === targetThread
                  ? {
                      ...c,
                      snippet: trimmedBody.slice(0, 160),
                      message_count: c.message_count + 1,
                      last_message_at: resp.accepted_at,
                    }
                  : c,
              )
            : [
                {
                  thread_id: targetThread,
                  addresses: [trimmedRecipient],
                  contact_name: null,
                  snippet: trimmedBody.slice(0, 160),
                  unread_count: 0,
                  message_count: 1,
                  last_message_at: resp.accepted_at,
                },
                ...existingConvs,
              ];

          return {
            conversationsByDevice: {
              ...state.conversationsByDevice,
              [deviceId]: nextConvs,
            },
            messagesByDeviceThread: {
              ...state.messagesByDeviceThread,
              [deviceId]: {
                ...(state.messagesByDeviceThread[deviceId] ?? {}),
                [targetThread]: deduped,
              },
            },
            selectedThreadByDevice: {
              ...state.selectedThreadByDevice,
              [deviceId]: targetThread,
            },
            sendingByDevice: { ...state.sendingByDevice, [deviceId]: false },
            sendFeedbackByDevice: {
              ...state.sendFeedbackByDevice,
              [deviceId]: {
                kind: "success",
                message: `Queued (${resp.parts_count} part${resp.parts_count === 1 ? "" : "s"}). Awaiting carrier status.`,
              },
            },
          };
        });
        return true;
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        set((state) => ({
          sendingByDevice: { ...state.sendingByDevice, [deviceId]: false },
          sendFeedbackByDevice: {
            ...state.sendFeedbackByDevice,
            [deviceId]: { kind: "error", message },
          },
        }));
        return false;
      }
    },

    setSearchQuery: (query: string) => set({ searchQuery: query }),

    clearFeedback: (deviceId: string) =>
      set((state) => ({
        sendFeedbackByDevice: { ...state.sendFeedbackByDevice, [deviceId]: null },
      })),

    handleDeviceEvent: (envelope: DeviceEventEnvelope) => {
      const { device_id, event } = envelope;
      if (event.kind === "sync_required") {
        if (event.payload.domains.includes("sms")) {
          void get().loadInbox(device_id);
        }
        return;
      }
      if (event.kind !== "domain_event") return;

      const { type: eventType, payload } = event.envelope;
      if (eventType === "sms.received") {
        const msg = asSmsMessage(payload);
        if (!msg) return;
        set((state) => {
          const existingThreadMsgs =
            state.messagesByDeviceThread[device_id]?.[msg.thread_id] ?? [];
          const nextThreadMsgs = [
            msg,
            ...existingThreadMsgs.filter((m) => m.message_id !== msg.message_id),
          ];
          const existingConvs = state.conversationsByDevice[device_id] ?? [];
          const matching = existingConvs.find(
            (c) => c.thread_id === msg.thread_id,
          );
          const updatedConv: SmsConversation = matching
            ? {
                ...matching,
                snippet: msg.body.slice(0, 160),
                unread_count: matching.unread_count + 1,
                message_count: matching.message_count + 1,
                last_message_at: msg.timestamp,
              }
            : {
                thread_id: msg.thread_id,
                addresses: [msg.address],
                contact_name: msg.contact_name ?? null,
                snippet: msg.body.slice(0, 160),
                unread_count: 1,
                message_count: 1,
                last_message_at: msg.timestamp,
              };
          const nextConvs = [
            updatedConv,
            ...existingConvs.filter((c) => c.thread_id !== msg.thread_id),
          ];

          return {
            conversationsByDevice: {
              ...state.conversationsByDevice,
              [device_id]: nextConvs,
            },
            messagesByDeviceThread: {
              ...state.messagesByDeviceThread,
              [device_id]: {
                ...(state.messagesByDeviceThread[device_id] ?? {}),
                [msg.thread_id]: nextThreadMsgs,
              },
            },
          };
        });
        return;
      }

      if (eventType === "sms.status_updated") {
        const statusEvt = asSmsStatusEvent(payload);
        if (!statusEvt) return;
        set((state) => {
          const byThread = state.messagesByDeviceThread[device_id];
          if (!byThread) return state;
          const nextByThread: Record<string, SmsMessage[]> = {};
          let changed = false;
          for (const [tid, msgs] of Object.entries(byThread)) {
            nextByThread[tid] = msgs.map((m) => {
              const matchesId = m.message_id === statusEvt.message_id;
              const matchesClient =
                Boolean(statusEvt.client_message_id) &&
                m.client_message_id === statusEvt.client_message_id;
              if (matchesId || matchesClient) {
                changed = true;
                return {
                  ...m,
                  status: statusEvt.status as SmsMessageStatus,
                };
              }
              return m;
            });
          }
          if (!changed) return state;
          return {
            messagesByDeviceThread: {
              ...state.messagesByDeviceThread,
              [device_id]: nextByThread,
            },
          };
        });
      }
    },
  }));
}

export const useSmsStore = createSmsStore();
