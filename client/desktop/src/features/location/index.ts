/**
 * Feature module: Location (MapLibre GL + OpenStreetMap viewer, breadcrumb trail, interval controls).
 * Scheduled for implementation in Task C-14.
 */
import type { LocationConfig, LocationFix } from "../../contracts/v1.ts";

export interface LocationFeatureState {
  config: LocationConfig | null;
  latestFix: LocationFix | null;
}

export const LOCATION_FEATURE_ID = "location" as const;
