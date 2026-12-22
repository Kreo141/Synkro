import fs from "node:fs";
import path from "node:path";
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import type {
  SendSmsResponse,
  SmsConversationListResponse,
  SmsMessage,
  SmsStatusEvent,
  SmsSubscription,
} from "../../contracts/v1.ts";
import { createStubDesktopTransport, type DeviceProfile } from "../../lib/tauri.ts";
import { SmsPanel } from "./SmsPanel.tsx";
import { createSmsStore, estimateSmsParts, filterConversations } from "./store.ts";

const VALID_FIXTURES_DIR = path.resolve(
  __dirname,
  "../../../../../shared/fixtures/json/valid",
);

function loadValidFixture<T>(filename: string): T {
  return JSON.parse(
    fs.readFileSync(path.join(VALID_FIXTURES_DIR, filename), "utf8"),
  ) as T;
}

const SAMPLE_DEVICE: DeviceProfile = {
  device_id: "dev_pixel9",
  device_name: "Pixel 9 Pro",
  client_id: "cli_desktop",
  tailscale_host: "pixel9.tailnet.ts.net",
  optional_lan_ip: null,
  spki_sha256_pin: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU",
  connection_state: "connected",
  last_rtt_ms: 14,
  last_seen_seq: 100,
  last_status: null,
  last_capabilities: null,
};

const SAMPLE_SUBS: SmsSubscription[] = [
  {
    subscription_id: 1,
    slot_index: 0,
    display_name: "Personal",
    carrier_name: "T-Mobile",
    phone_number: "+15550001111",
    is_default: true,
  },
  {
    subscription_id: 2,
    slot_index: 1,
    display_name: "Work",
    carrier_name: "AT&T",
    phone_number: "+15550002222",
    is_default: false,
  },
];

describe("SMS Inbox store & conversation view (Task C-13)", () => {
  it("loads golden conversation fixture, sends SMS idempotently, and applies live WSS events", async () => {
    const convsFixture = loadValidFixture<SmsConversationListResponse>(
      "sms-conversations.json",
    );
    const statusEvt = loadValidFixture<SmsStatusEvent>("sms-status-event.json");
    let capturedClientMsgId = "";

    const transport = createStubDesktopTransport({
      listSmsConversations: async () => convsFixture,
      listSmsSubscriptions: async () => ({ items: SAMPLE_SUBS }),
      listSmsMessages: async (_dev, threadId) => ({
        items: [
          {
            message_id: "m_1",
            thread_id: threadId,
            direction: "inbound",
            address: "+15550109988",
            contact_name: "Alex Chen",
            body: "On my way!",
            status: "received",
            read: false,
            subscription_id: 1,
            timestamp: "2026-12-10T10:15:00.000Z",
          },
        ],
        next_cursor: null,
        has_more: false,
      }),
      sendSms: async (_dev, req): Promise<SendSmsResponse> => {
        capturedClientMsgId = req.client_message_id;
        return {
          message_id: statusEvt.message_id,
          client_message_id: req.client_message_id,
          status: "queued",
          parts_count: estimateSmsParts(req.body),
          accepted_at: "2026-12-10T10:20:00.000Z",
        };
      },
    });

    const store = createSmsStore(() => transport);
    await store.getState().loadInbox(SAMPLE_DEVICE.device_id);

    expect(store.getState().conversationsByDevice[SAMPLE_DEVICE.device_id]).toHaveLength(1);
    expect(store.getState().selectedThreadByDevice[SAMPLE_DEVICE.device_id]).toBe("17");
    expect(store.getState().subscriptionsByDevice[SAMPLE_DEVICE.device_id]).toHaveLength(2);

    // Send outbound SMS on SIM 2
    const ok = await store
      .getState()
      .sendMessage(SAMPLE_DEVICE.device_id, "+15550109988", "See you soon!", 2, "17");
    expect(ok).toBe(true);
    expect(capturedClientMsgId).toMatch(/^[0-9a-f-]{36}$/i);

    // Apply live sms.status_updated -> delivered
    store.getState().handleDeviceEvent({
      device_id: SAMPLE_DEVICE.device_id,
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_1",
          type: "sms.status_updated",
          seq: 101,
          timestamp: "2026-12-10T10:20:05.000Z",
          payload: {
            ...statusEvt,
            client_message_id: capturedClientMsgId,
          } as unknown as Record<string, unknown>,
        },
      },
    });

    const threadMsgs =
      store.getState().messagesByDeviceThread[SAMPLE_DEVICE.device_id]?.["17"] ?? [];
    expect(threadMsgs[0]?.status).toBe("delivered");

    // Apply live sms.received
    const incoming: SmsMessage = {
      message_id: "m_in_2",
      thread_id: "17",
      direction: "inbound",
      address: "+15550109988",
      contact_name: "Alex Chen",
      body: "Arrived downstairs!",
      status: "received",
      read: false,
      subscription_id: 1,
      timestamp: "2026-12-10T10:22:00.000Z",
    };
    store.getState().handleDeviceEvent({
      device_id: SAMPLE_DEVICE.device_id,
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_2",
          type: "sms.received",
          seq: 102,
          timestamp: "2026-12-10T10:22:00.000Z",
          payload: incoming as unknown as Record<string, unknown>,
        },
      },
    });

    expect(
      store.getState().conversationsByDevice[SAMPLE_DEVICE.device_id]?.[0]?.snippet,
    ).toBe("Arrived downstairs!");
  });

  it("filters conversations and estimates GSM vs Unicode multipart segments", () => {
    const convs = loadValidFixture<SmsConversationListResponse>(
      "sms-conversations.json",
    ).items;
    expect(filterConversations(convs, "alex")).toHaveLength(1);
    expect(filterConversations(convs, "unknown")).toHaveLength(0);
    expect(estimateSmsParts("Hello")).toBe(1);
    expect(estimateSmsParts("a".repeat(161))).toBe(2);
    expect(estimateSmsParts("😀".repeat(40))).toBe(2);
  });

  it("renders SmsPanel via SSR with dual-SIM selector, delivery badge, and read-only OS notice", () => {
    const convs = loadValidFixture<SmsConversationListResponse>(
      "sms-conversations.json",
    ).items;
    const html = renderToStaticMarkup(
      React.createElement(SmsPanel, {
        device: SAMPLE_DEVICE,
        conversations: convs,
        conversationsHasMore: true,
        selectedThreadId: "17",
        messages: [
          {
            message_id: "m_out",
            thread_id: "17",
            direction: "outbound",
            address: "+15550109988",
            body: "Be right there!",
            status: "delivered",
            read: true,
            subscription_id: 1,
            timestamp: "2026-12-10T10:16:00.000Z",
          },
        ],
        messagesHasMore: false,
        subscriptions: SAMPLE_SUBS,
        searchQuery: "",
        loadingConversations: false,
        loadingMessages: false,
        sending: false,
        error: null,
        sendFeedback: null,
        onRefresh: () => {},
        onLoadMoreConversations: () => {},
        onSelectThread: () => {},
        onLoadMoreMessages: () => {},
        onSendMessage: async () => true,
        onSearchChange: () => {},
        onClearFeedback: () => {},
      }),
    );

    expect(html).toContain("Alex Chen");
    expect(html).toContain("Read-Only OS Boundary");
    expect(html).toContain("Default SMS App role");
    expect(html).toContain("✓✓ Delivered");
    expect(html).toContain("SIM 1: Personal (T-Mobile)");
    expect(html).toContain("SIM 2: Work (AT&amp;T)");
  });
});
