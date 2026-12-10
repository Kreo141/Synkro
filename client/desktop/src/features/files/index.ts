/**
 * Feature module: Files (Storage root switcher, file explorer, resumable transfer drawer).
 * Scheduled for implementation in Task C-16.
 */
import type { FileEntry, StorageRoot } from "../../contracts/v1.ts";

export interface FilesFeatureState {
  roots: StorageRoot[];
  currentPath: string;
  entries: FileEntry[];
}

export const FILES_FEATURE_ID = "files" as const;
