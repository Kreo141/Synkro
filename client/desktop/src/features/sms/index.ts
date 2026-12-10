/**
 * Feature module: SMS (Virtualized inbox, chat thread, dual-SIM send & delivery status).
 * Scheduled for implementation in Task C-13.
 */
import type { SmsConversation, SmsSubscription } from "../../contracts/v1.ts";

export interface SmsFeatureState {
  conversations: SmsConversation[];
  subscriptions: SmsSubscription[];
}

export const SMS_FEATURE_ID = "sms" as const;
