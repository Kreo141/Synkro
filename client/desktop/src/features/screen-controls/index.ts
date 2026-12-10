/**
 * Feature module: Screen Controls (Launch/configure native mirror window, codec/FPS/bitrate presets).
 * Scheduled for implementation in Tasks C-08 through C-10.
 */
import type {
  CreateStreamSessionRequest,
  StreamSessionResponse,
} from "../../contracts/v1.ts";

export interface ScreenMirrorPreset {
  id: string;
  label: string;
  request: CreateStreamSessionRequest;
}

export interface ScreenControlState {
  activeSession: StreamSessionResponse | null;
}

export const SCREEN_CONTROLS_FEATURE_ID = "screen-controls" as const;
