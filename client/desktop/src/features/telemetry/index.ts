/**
 * Feature module: Telemetry (Battery gauge, thermal/low-battery alerts, connectivity panel).
 * Scheduled for implementation in Task C-12.
 */
import type {
  BatteryConfig,
  BatteryStatus,
  ConnectivityStatus,
} from "../../contracts/v1.ts";

export interface TelemetryFeatureState {
  battery: BatteryStatus | null;
  batteryConfig: BatteryConfig | null;
  connectivity: ConnectivityStatus | null;
}

export const TELEMETRY_FEATURE_ID = "telemetry" as const;
