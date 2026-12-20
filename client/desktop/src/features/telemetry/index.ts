/**
 * Feature module: Telemetry (Battery gauge, thermal/low-battery alerts, connectivity panel).
 * Implemented in Task C-12.
 */
export const TELEMETRY_FEATURE_ID = "telemetry" as const;

export {
  TelemetryPanel,
  type TelemetryPanelProps,
} from "./TelemetryPanel.tsx";
export {
  classifyRadioError,
  createTelemetryStore,
  useTelemetryStore,
  validateBatteryConfig,
  type ClassifiedRadioError,
  type TelemetryAlertItem,
  type TelemetryFeedback,
  type TelemetryStore,
  type TelemetryStoreState,
} from "./store.ts";
