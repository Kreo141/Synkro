/**
 * Feature module: Notifications (Live notification center, dismiss, RemoteInput inline reply).
 * Implemented in Task C-11.
 */
export const NOTIFICATIONS_FEATURE_ID = "notifications" as const;

export {
  NotificationCenterPanel,
  type NotificationCenterPanelProps,
} from "./NotificationCenterPanel.tsx";
export {
  createNotificationsStore,
  filterNotifications,
  sortNotificationsNewestFirst,
  upsertNotification,
  useNotificationsStore,
  type NotificationActionFeedback,
  type NotificationsStore,
  type NotificationsStoreState,
} from "./store.ts";
