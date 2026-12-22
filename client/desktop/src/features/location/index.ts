export const LOCATION_FEATURE_ID = "location" as const;

export {
  LocationMapCanvas,
  type LocationMapCanvasProps,
} from "./LocationMapCanvas.tsx";
export { LocationPanel, type LocationPanelProps } from "./LocationPanel.tsx";
export {
  ALLOWED_LOCATION_INTERVALS,
  buildAccuracyCircleCoordinates,
  createLocationStore,
  formatLocationStateReason,
  useLocationStore,
  type LocationFeedback,
  type LocationStoreState,
} from "./store.ts";
