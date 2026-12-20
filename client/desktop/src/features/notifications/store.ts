import { create, type StoreApi, type UseBoundStore } from "zustand";
import type {
  NotificationItem,
  NotificationRemovedEvent,
} from "../../contracts/v1.ts";
import {
  getDesktopTransport,
  type DesktopTransport,
  type DeviceEventEnvelope,
} from "../../lib/tauri.ts";

export interface NotificationActionFeedback {
  kind: "success" | "error";
  message: string;
}

export interface NotificationsStoreState {
  itemsByDevice: Record<string, NotificationItem[]>;
  iconsByDevice: Record<string, Record<string, string | null>>;
  loadedDevices: Record<string, boolean>;
  loadingByDevice: Record<string, boolean>;
  errorByDevice: Record<string, string | null>;
  busyKeys: Record<string, boolean>;
  actionFeedback: Record<string, NotificationActionFeedback>;
  includeOngoing: boolean;
  searchQuery: string;
  appFilter: string;
  desktopToastEnabled: boolean;
  desktopToastNote: string | null;

  loadNotifications: (
    deviceId: string,
    includeOngoing?: boolean,
  ) => Promise<void>;
  ensureIcons: (deviceId: string, packageNames: string[]) => Promise<void>;
  dismissNotification: (deviceId: string, key: string) => Promise<void>;
  dismissAll: (deviceId: string) => Promise<void>;
  invokeAction: (
    deviceId: string,
    key: string,
    actionId: string,
    replyText?: string | null,
  ) => Promise<boolean>;
  setIncludeOngoing: (deviceId: string | null, includeOngoing: boolean) => void;
  setSearchQuery: (query: string) => void;
  setAppFilter: (packageName: string) => void;
  setDesktopToastEnabled: (enabled: boolean) => Promise<void>;
  clearFeedback: (key: string) => void;
  handleDeviceEvent: (envelope: DeviceEventEnvelope) => void;
}

export type NotificationsStore = UseBoundStore<
  StoreApi<NotificationsStoreState>
>;

function errorMessage(err: unknown): string {
  if (err instanceof Error) return err.message;
  return String(err);
}

export function sortNotificationsNewestFirst(
  items: NotificationItem[],
): NotificationItem[] {
  return [...items].sort((a, b) => {
    const tb = Date.parse(b.posted_at);
    const ta = Date.parse(a.posted_at);
    if (!Number.isNaN(tb) && !Number.isNaN(ta) && tb !== ta) {
      return tb - ta;
    }
    return b.posted_at.localeCompare(a.posted_at);
  });
}

export function upsertNotification(
  items: NotificationItem[],
  incoming: NotificationItem,
): NotificationItem[] {
  const filtered = items.filter((item) => item.key !== incoming.key);
  return sortNotificationsNewestFirst([incoming, ...filtered]);
}

export function filterNotifications(
  items: NotificationItem[],
  searchQuery: string,
  appFilter: string,
  includeOngoing: boolean,
): NotificationItem[] {
  const normalizedQuery = searchQuery.trim().toLowerCase();
  return items.filter((item) => {
    if (!includeOngoing && item.is_ongoing) {
      return false;
    }
    if (appFilter && item.package_name !== appFilter) {
      return false;
    }
    if (!normalizedQuery) {
      return true;
    }
    const haystack = [
      item.app_name,
      item.package_name,
      item.title ?? "",
      item.text ?? "",
      item.big_text ?? "",
      item.sub_text ?? "",
    ]
      .join(" ")
      .toLowerCase();
    return haystack.includes(normalizedQuery);
  });
}

function isNotificationItemPayload(value: unknown): value is NotificationItem {
  if (typeof value !== "object" || value === null) return false;
  const v = value as Record<string, unknown>;
  return (
    typeof v.key === "string" &&
    typeof v.package_name === "string" &&
    typeof v.app_name === "string" &&
    typeof v.posted_at === "string" &&
    typeof v.is_clearable === "boolean" &&
    typeof v.is_ongoing === "boolean" &&
    Array.isArray(v.actions)
  );
}

function isNotificationRemovedPayload(
  value: unknown,
): value is NotificationRemovedEvent {
  if (typeof value !== "object" || value === null) return false;
  const v = value as Record<string, unknown>;
  return typeof v.key === "string" && typeof v.reason === "string";
}

function emitDesktopToastIfAllowed(item: NotificationItem): void {
  if (typeof globalThis === "undefined" || !("Notification" in globalThis)) {
    return;
  }
  try {
    const WebNotification = globalThis.Notification;
    if (!WebNotification || WebNotification.permission !== "granted") {
      return;
    }
    const title = item.title ? `${item.app_name}: ${item.title}` : item.app_name;
    const body = item.is_redacted_sensitive
      ? "Sensitive notification content hidden on Android 15+."
      : (item.big_text ?? item.text ?? "");
    new WebNotification(title, { body, tag: item.key });
  } catch {
    // WebView/headless environments may construct-fail; ignore gracefully.
  }
}

export function createNotificationsStore(
  transportProvider: () => DesktopTransport = getDesktopTransport,
): NotificationsStore {
  return create<NotificationsStoreState>((set, get) => ({
    itemsByDevice: {},
    iconsByDevice: {},
    loadedDevices: {},
    loadingByDevice: {},
    errorByDevice: {},
    busyKeys: {},
    actionFeedback: {},
    includeOngoing: true,
    searchQuery: "",
    appFilter: "",
    desktopToastEnabled: false,
    desktopToastNote: null,

    async loadNotifications(deviceId, includeOngoingOverride) {
      const includeOngoing = includeOngoingOverride ?? get().includeOngoing;
      set((state) => ({
        loadingByDevice: { ...state.loadingByDevice, [deviceId]: true },
        errorByDevice: { ...state.errorByDevice, [deviceId]: null },
      }));
      try {
        const resp = await transportProvider().listNotifications(
          deviceId,
          includeOngoing,
        );
        const sorted = sortNotificationsNewestFirst(resp.items);
        set((state) => ({
          itemsByDevice: { ...state.itemsByDevice, [deviceId]: sorted },
          loadedDevices: { ...state.loadedDevices, [deviceId]: true },
          loadingByDevice: { ...state.loadingByDevice, [deviceId]: false },
        }));
        const uniquePackages = Array.from(
          new Set(sorted.map((item) => item.package_name)),
        );
        void get().ensureIcons(deviceId, uniquePackages);
      } catch (err) {
        set((state) => ({
          loadingByDevice: { ...state.loadingByDevice, [deviceId]: false },
          errorByDevice: {
            ...state.errorByDevice,
            [deviceId]: errorMessage(err),
          },
        }));
      }
    },

    async ensureIcons(deviceId, packageNames) {
      const existing = get().iconsByDevice[deviceId] ?? {};
      const missing = packageNames.filter(
        (pkg) => pkg.length > 0 && !(pkg in existing),
      );
      if (missing.length === 0) return;

      const transport = transportProvider();
      await Promise.all(
        missing.map(async (pkg) => {
          try {
            const dataUrl = await transport.fetchNotificationIcon(deviceId, pkg);
            set((state) => ({
              iconsByDevice: {
                ...state.iconsByDevice,
                [deviceId]: {
                  ...(state.iconsByDevice[deviceId] ?? {}),
                  [pkg]: dataUrl,
                },
              },
            }));
          } catch {
            // Cache null so fallback monogram renders without repeated 404 fetches.
            set((state) => ({
              iconsByDevice: {
                ...state.iconsByDevice,
                [deviceId]: {
                  ...(state.iconsByDevice[deviceId] ?? {}),
                  [pkg]: null,
                },
              },
            }));
          }
        }),
      );
    },

    async dismissNotification(deviceId, key) {
      set((state) => ({
        busyKeys: { ...state.busyKeys, [key]: true },
        errorByDevice: { ...state.errorByDevice, [deviceId]: null },
      }));
      try {
        await transportProvider().dismissNotification(deviceId, key);
        set((state) => {
          const current = state.itemsByDevice[deviceId] ?? [];
          const nextBusy = { ...state.busyKeys };
          delete nextBusy[key];
          return {
            itemsByDevice: {
              ...state.itemsByDevice,
              [deviceId]: current.filter((item) => item.key !== key),
            },
            busyKeys: nextBusy,
          };
        });
      } catch (err) {
        set((state) => {
          const nextBusy = { ...state.busyKeys };
          delete nextBusy[key];
          return {
            busyKeys: nextBusy,
            actionFeedback: {
              ...state.actionFeedback,
              [key]: { kind: "error", message: errorMessage(err) },
            },
          };
        });
      }
    },

    async dismissAll(deviceId) {
      const busyKey = `${deviceId}:dismiss_all`;
      set((state) => ({
        busyKeys: { ...state.busyKeys, [busyKey]: true },
        errorByDevice: { ...state.errorByDevice, [deviceId]: null },
      }));
      try {
        await transportProvider().dismissAllNotifications(deviceId);
        set((state) => {
          const current = state.itemsByDevice[deviceId] ?? [];
          const nextBusy = { ...state.busyKeys };
          delete nextBusy[busyKey];
          return {
            itemsByDevice: {
              ...state.itemsByDevice,
              [deviceId]: current.filter((item) => !item.is_clearable),
            },
            busyKeys: nextBusy,
          };
        });
      } catch (err) {
        set((state) => {
          const nextBusy = { ...state.busyKeys };
          delete nextBusy[busyKey];
          return {
            busyKeys: nextBusy,
            errorByDevice: {
              ...state.errorByDevice,
              [deviceId]: errorMessage(err),
            },
          };
        });
      }
    },

    async invokeAction(deviceId, key, actionId, replyText = null) {
      set((state) => ({
        busyKeys: { ...state.busyKeys, [key]: true },
      }));
      try {
        await transportProvider().invokeNotificationAction(
          deviceId,
          key,
          actionId,
          replyText,
        );
        set((state) => {
          const nextBusy = { ...state.busyKeys };
          delete nextBusy[key];
          return {
            busyKeys: nextBusy,
            actionFeedback: {
              ...state.actionFeedback,
              [key]: {
                kind: "success",
                message:
                  replyText !== null
                    ? "Reply sent to Android device."
                    : "Action executed.",
              },
            },
          };
        });
        return true;
      } catch (err) {
        set((state) => {
          const nextBusy = { ...state.busyKeys };
          delete nextBusy[key];
          return {
            busyKeys: nextBusy,
            actionFeedback: {
              ...state.actionFeedback,
              [key]: { kind: "error", message: errorMessage(err) },
            },
          };
        });
        return false;
      }
    },

    setIncludeOngoing(deviceId, includeOngoing) {
      set({ includeOngoing });
      if (deviceId) {
        void get().loadNotifications(deviceId, includeOngoing);
      }
    },

    setSearchQuery(query) {
      set({ searchQuery: query });
    },

    setAppFilter(packageName) {
      set({ appFilter: packageName });
    },

    async setDesktopToastEnabled(enabled) {
      if (!enabled) {
        set({ desktopToastEnabled: false, desktopToastNote: null });
        return;
      }
      if (
        typeof globalThis === "undefined" ||
        !("Notification" in globalThis) ||
        !globalThis.Notification
      ) {
        set({
          desktopToastEnabled: false,
          desktopToastNote:
            "Desktop Web Notification API is unavailable in this runtime.",
        });
        return;
      }
      try {
        let permission = globalThis.Notification.permission;
        if (
          permission === "default" &&
          typeof globalThis.Notification.requestPermission === "function"
        ) {
          permission = await globalThis.Notification.requestPermission();
        }
        if (permission === "granted") {
          set({
            desktopToastEnabled: true,
            desktopToastNote: "Desktop toast forwarding enabled.",
          });
        } else {
          set({
            desktopToastEnabled: false,
            desktopToastNote: `Desktop notification permission is ${permission}.`,
          });
        }
      } catch {
        set({
          desktopToastEnabled: false,
          desktopToastNote:
            "Could not request desktop notification permission in this WebView.",
        });
      }
    },

    clearFeedback(key) {
      set((state) => {
        const next = { ...state.actionFeedback };
        delete next[key];
        return { actionFeedback: next };
      });
    },

    handleDeviceEvent(envelope) {
      const { device_id: deviceId, event } = envelope;

      if (event.kind === "sync_required") {
        if (event.payload.domains.includes("notifications")) {
          void get().loadNotifications(deviceId);
        }
        return;
      }

      if (event.kind === "connected") {
        if (get().loadedDevices[deviceId]) {
          void get().loadNotifications(deviceId);
        }
        return;
      }

      if (event.kind !== "domain_event") {
        return;
      }

      const { type, payload } = event.envelope;
      if (type === "notification.posted" || type === "notification.updated") {
        if (!isNotificationItemPayload(payload)) return;
        set((state) => ({
          itemsByDevice: {
            ...state.itemsByDevice,
            [deviceId]: upsertNotification(
              state.itemsByDevice[deviceId] ?? [],
              payload,
            ),
          },
          loadedDevices: { ...state.loadedDevices, [deviceId]: true },
        }));
        void get().ensureIcons(deviceId, [payload.package_name]);
        if (type === "notification.posted" && get().desktopToastEnabled) {
          emitDesktopToastIfAllowed(payload);
        }
        return;
      }

      if (type === "notification.removed") {
        if (!isNotificationRemovedPayload(payload)) return;
        set((state) => ({
          itemsByDevice: {
            ...state.itemsByDevice,
            [deviceId]: (state.itemsByDevice[deviceId] ?? []).filter(
              (item) => item.key !== payload.key,
            ),
          },
        }));
      }
    },
  }));
}

export const useNotificationsStore = createNotificationsStore();
