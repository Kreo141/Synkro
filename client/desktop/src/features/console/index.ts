/**
 * Feature module: Remote Console (xterm.js streaming output viewer + structured command presets).
 * Scheduled for implementation in Task C-17.
 */
import type {
  CommandCatalogResponse,
  CommandJob,
} from "../../contracts/v1.ts";

export interface ConsoleFeatureState {
  catalog: CommandCatalogResponse | null;
  activeJob: CommandJob | null;
}

export const CONSOLE_FEATURE_ID = "console" as const;
