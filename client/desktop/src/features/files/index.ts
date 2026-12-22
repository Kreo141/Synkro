export const FILES_FEATURE_ID = "files" as const;

export { FileExplorerPanel, type FileExplorerPanelProps } from "./FileExplorerPanel.tsx";
export {
  joinRemotePath,
  normalizeRemotePath,
  parentRemotePath,
  useFilesStore,
  type FileSortMode,
  type FilesState,
} from "./store.ts";
