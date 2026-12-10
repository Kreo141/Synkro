/**
 * Feature module: Devices (Device switcher, pairing wizard, transport health badge).
 * Scheduled for implementation in Task C-05.
 */
import type { CapabilitiesSnapshot, DeviceStatus } from "../../contracts/v1.ts";

export interface DeviceProfileSummary {
  deviceId: string;
  deviceName: string;
  host: string;
  spkiSha256: string;
  status?: DeviceStatus;
  capabilities?: CapabilitiesSnapshot;
}

export const DEVICES_FEATURE_ID = "devices" as const;
