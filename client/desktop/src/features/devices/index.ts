/**
 * Feature module: Devices (Device switcher, pairing wizard, capability banner, transport health badge).
 * Implemented in Task C-05.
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

export { CapabilityBanner } from "./CapabilityBanner.tsx";
export { ConnectionBadge } from "./ConnectionBadge.tsx";
export { DeviceSwitcher } from "./DeviceSwitcher.tsx";
export { PairingWizard } from "./PairingWizard.tsx";
export {
  isValidPairingCode,
  isValidPort,
  isValidSpkiPin,
  parsePairingUri,
  type ParsedPairingUri,
  type PairingUriParseResult,
} from "./pairingUri.ts";
export {
  classifyPairingError,
  createDevicesStore,
  useDevicesStore,
  type DeviceAlert,
  type DeviceAlertCode,
  type DevicesStoreState,
  type PairingErrorInfo,
  type PairingStage,
} from "./store.ts";
