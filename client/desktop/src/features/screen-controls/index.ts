/**
 * Feature module: Native Screen Mirror Controls (Tasks C-08 & C-09).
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

export { ScreenMirrorPanel, type ScreenMirrorPanelProps } from "./ScreenMirrorPanel.tsx";
export {
  SBSP_GLOBAL_ACTIONS,
  createScreenMirrorStore,
  useScreenMirrorStore,
  type ReceivedClipboardItem,
  type SbspGlobalActionId,
  type ScreenMirrorStoreState,
} from "./store.ts";
