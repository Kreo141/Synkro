/**
 * Feature module: Notifications (Live notification center, dismiss, RemoteInput inline reply).
 * Scheduled for implementation in Task C-11.
 */
import type { NotificationItem } from "../../contracts/v1.ts";

export interface NotificationsState {
  items: NotificationItem[];
}

export const NOTIFICATIONS_FEATURE_ID = "notifications" as const;
