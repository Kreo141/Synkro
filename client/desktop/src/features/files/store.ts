/**
 * Milestone 5 — Remote File Explorer & Resumable Transfer Queue Zustand store (Tasks C-15, C-16).
 */
import { create } from "zustand";
import type {
  FileEntry,
  StorageRoot,
} from "../../contracts/v1.ts";
import {
  getDesktopTransport,
  type TransferItem,
} from "../../lib/tauri.ts";

export type FileSortMode = "name" | "modified" | "size";

export interface FilesState {
  rootsByDevice: Record<string, StorageRoot[]>;
  activeRootByDevice: Record<string, string>;
  currentPathByDevice: Record<string, string>;
  entriesByDevice: Record<string, FileEntry[]>;
  nextCursorByDevice: Record<string, string | null>;
  hasMoreByDevice: Record<string, boolean>;
  sortMode: FileSortMode;
  transfersById: Record<string, TransferItem>;
  sha256ByPath: Record<string, string>;
  loadingByDevice: Record<string, boolean>;
  busyActionByDevice: Record<string, boolean>;
  errorByDevice: Record<string, string | null>;
  feedbackByDevice: Record<string, string | null>;

  loadRootsAndBrowse: (deviceId: string) => Promise<void>;
  selectRoot: (deviceId: string, rootId: string) => Promise<void>;
  browsePath: (
    deviceId: string,
    rootId: string,
    remotePath: string,
    sort?: FileSortMode,
  ) => Promise<void>;
  loadMoreEntries: (deviceId: string) => Promise<void>;
  setSortMode: (deviceId: string, sort: FileSortMode) => Promise<void>;
  createFolder: (deviceId: string, folderName: string) => Promise<void>;
  renameOrMove: (
    deviceId: string,
    sourcePath: string,
    destinationPath: string,
    overwrite?: boolean,
  ) => Promise<void>;
  deleteEntry: (
    deviceId: string,
    remotePath: string,
    recursive?: boolean,
  ) => Promise<void>;
  computeChecksum: (deviceId: string, remotePath: string) => Promise<string | null>;
  startUpload: (
    deviceId: string,
    localPath: string,
    remotePath: string,
    overwrite?: boolean,
  ) => Promise<TransferItem | null>;
  startDownload: (
    deviceId: string,
    remotePath: string,
    localPath: string,
  ) => Promise<TransferItem | null>;
  refreshTransfers: (deviceId: string) => Promise<void>;
  pauseTransfer: (transferId: string) => Promise<void>;
  resumeTransfer: (transferId: string) => Promise<void>;
  cancelTransfer: (transferId: string) => Promise<void>;
  handleTransferEvent: (item: TransferItem) => void;
  clearFeedback: (deviceId: string) => void;
  reset: () => void;
}

export function normalizeRemotePath(path: string): string {
  const cleaned = path.replace(/\\/g, "/").replace(/\/+/g, "/").trim();
  if (!cleaned || cleaned === "/") return "/";
  const withLeading = cleaned.startsWith("/") ? cleaned : `/${cleaned}`;
  return withLeading.length > 1 && withLeading.endsWith("/")
    ? withLeading.slice(0, -1)
    : withLeading;
}

export function joinRemotePath(baseDir: string, name: string): string {
  const base = normalizeRemotePath(baseDir);
  const child = name.replace(/^\/+/, "").replace(/\/+$/, "");
  if (!child) return base;
  return base === "/" ? `/${child}` : `${base}/${child}`;
}

export function parentRemotePath(path: string): string {
  const norm = normalizeRemotePath(path);
  if (norm === "/") return "/";
  const idx = norm.lastIndexOf("/");
  return idx <= 0 ? "/" : norm.slice(0, idx);
}

const initialState = {
  rootsByDevice: {} as Record<string, StorageRoot[]>,
  activeRootByDevice: {} as Record<string, string>,
  currentPathByDevice: {} as Record<string, string>,
  entriesByDevice: {} as Record<string, FileEntry[]>,
  nextCursorByDevice: {} as Record<string, string | null>,
  hasMoreByDevice: {} as Record<string, boolean>,
  sortMode: "name" as FileSortMode,
  transfersById: {} as Record<string, TransferItem>,
  sha256ByPath: {} as Record<string, string>,
  loadingByDevice: {} as Record<string, boolean>,
  busyActionByDevice: {} as Record<string, boolean>,
  errorByDevice: {} as Record<string, string | null>,
  feedbackByDevice: {} as Record<string, string | null>,
};

export const useFilesStore = create<FilesState>((set, get) => ({
  ...initialState,

  loadRootsAndBrowse: async (deviceId) => {
    const transport = getDesktopTransport();
    set((s) => ({
      loadingByDevice: { ...s.loadingByDevice, [deviceId]: true },
      errorByDevice: { ...s.errorByDevice, [deviceId]: null },
    }));
    try {
      const [rootsResp, transfers] = await Promise.all([
        transport.listStorageRoots(deviceId),
        transport.listFileTransfers(deviceId),
      ]);
      const roots = rootsResp.items;
      const existingRoot = get().activeRootByDevice[deviceId];
      const chosenRoot =
        roots.find((r) => r.root_id === existingRoot)?.root_id ??
        roots[0]?.root_id ??
        "";
      const currentPath = get().currentPathByDevice[deviceId] ?? "/";

      set((s) => {
        const nextTransfers = { ...s.transfersById };
        for (const item of transfers) {
          nextTransfers[item.transfer_id] = item;
        }
        return {
          rootsByDevice: { ...s.rootsByDevice, [deviceId]: roots },
          activeRootByDevice: chosenRoot
            ? { ...s.activeRootByDevice, [deviceId]: chosenRoot }
            : s.activeRootByDevice,
          transfersById: nextTransfers,
        };
      });

      if (chosenRoot) {
        await get().browsePath(deviceId, chosenRoot, currentPath);
      } else {
        set((s) => ({
          loadingByDevice: { ...s.loadingByDevice, [deviceId]: false },
        }));
      }
    } catch (err) {
      set((s) => ({
        loadingByDevice: { ...s.loadingByDevice, [deviceId]: false },
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
    }
  },

  selectRoot: async (deviceId, rootId) => {
    set((s) => ({
      activeRootByDevice: { ...s.activeRootByDevice, [deviceId]: rootId },
      currentPathByDevice: { ...s.currentPathByDevice, [deviceId]: "/" },
    }));
    await get().browsePath(deviceId, rootId, "/");
  },

  browsePath: async (deviceId, rootId, remotePath, sort) => {
    const transport = getDesktopTransport();
    const normPath = normalizeRemotePath(remotePath);
    const activeSort = sort ?? get().sortMode;
    set((s) => ({
      loadingByDevice: { ...s.loadingByDevice, [deviceId]: true },
      errorByDevice: { ...s.errorByDevice, [deviceId]: null },
      activeRootByDevice: { ...s.activeRootByDevice, [deviceId]: rootId },
      currentPathByDevice: { ...s.currentPathByDevice, [deviceId]: normPath },
    }));
    try {
      const resp = await transport.listFiles(deviceId, rootId, normPath, {
        limit: 200,
        sort: activeSort,
      });
      set((s) => ({
        entriesByDevice: { ...s.entriesByDevice, [deviceId]: resp.items },
        currentPathByDevice: { ...s.currentPathByDevice, [deviceId]: resp.path },
        nextCursorByDevice: {
          ...s.nextCursorByDevice,
          [deviceId]: resp.next_cursor ?? null,
        },
        hasMoreByDevice: { ...s.hasMoreByDevice, [deviceId]: resp.has_more },
        loadingByDevice: { ...s.loadingByDevice, [deviceId]: false },
      }));
    } catch (err) {
      set((s) => ({
        loadingByDevice: { ...s.loadingByDevice, [deviceId]: false },
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
    }
  },

  loadMoreEntries: async (deviceId) => {
    const state = get();
    const rootId = state.activeRootByDevice[deviceId];
    const currentPath = state.currentPathByDevice[deviceId] ?? "/";
    const cursor = state.nextCursorByDevice[deviceId];
    if (!rootId || !cursor) return;

    const transport = getDesktopTransport();
    set((s) => ({
      loadingByDevice: { ...s.loadingByDevice, [deviceId]: true },
    }));
    try {
      const resp = await transport.listFiles(deviceId, rootId, currentPath, {
        limit: 200,
        cursor,
        sort: state.sortMode,
      });
      set((s) => ({
        entriesByDevice: {
          ...s.entriesByDevice,
          [deviceId]: [...(s.entriesByDevice[deviceId] ?? []), ...resp.items],
        },
        nextCursorByDevice: {
          ...s.nextCursorByDevice,
          [deviceId]: resp.next_cursor ?? null,
        },
        hasMoreByDevice: { ...s.hasMoreByDevice, [deviceId]: resp.has_more },
        loadingByDevice: { ...s.loadingByDevice, [deviceId]: false },
      }));
    } catch (err) {
      set((s) => ({
        loadingByDevice: { ...s.loadingByDevice, [deviceId]: false },
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
    }
  },

  setSortMode: async (deviceId, sort) => {
    set({ sortMode: sort });
    const rootId = get().activeRootByDevice[deviceId];
    const currentPath = get().currentPathByDevice[deviceId] ?? "/";
    if (rootId) {
      await get().browsePath(deviceId, rootId, currentPath, sort);
    }
  },

  createFolder: async (deviceId, folderName) => {
    const rootId = get().activeRootByDevice[deviceId];
    const currentPath = get().currentPathByDevice[deviceId] ?? "/";
    const trimmed = folderName.trim();
    if (!rootId || !trimmed) return;
    const targetPath = joinRemotePath(currentPath, trimmed);
    set((s) => ({
      busyActionByDevice: { ...s.busyActionByDevice, [deviceId]: true },
      errorByDevice: { ...s.errorByDevice, [deviceId]: null },
    }));
    try {
      await getDesktopTransport().createDirectory(deviceId, {
        root_id: rootId,
        path: targetPath,
      });
      set((s) => ({
        busyActionByDevice: { ...s.busyActionByDevice, [deviceId]: false },
        feedbackByDevice: {
          ...s.feedbackByDevice,
          [deviceId]: `Created folder ${targetPath}`,
        },
      }));
      await get().browsePath(deviceId, rootId, currentPath);
    } catch (err) {
      set((s) => ({
        busyActionByDevice: { ...s.busyActionByDevice, [deviceId]: false },
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
    }
  },

  renameOrMove: async (deviceId, sourcePath, destinationPath, overwrite = false) => {
    const rootId = get().activeRootByDevice[deviceId];
    const currentPath = get().currentPathByDevice[deviceId] ?? "/";
    if (!rootId) return;
    set((s) => ({
      busyActionByDevice: { ...s.busyActionByDevice, [deviceId]: true },
      errorByDevice: { ...s.errorByDevice, [deviceId]: null },
    }));
    try {
      await getDesktopTransport().moveFile(deviceId, {
        root_id: rootId,
        source_path: normalizeRemotePath(sourcePath),
        destination_path: normalizeRemotePath(destinationPath),
        overwrite,
      });
      set((s) => ({
        busyActionByDevice: { ...s.busyActionByDevice, [deviceId]: false },
        feedbackByDevice: {
          ...s.feedbackByDevice,
          [deviceId]: `Moved ${sourcePath} -> ${destinationPath}`,
        },
      }));
      await get().browsePath(deviceId, rootId, currentPath);
    } catch (err) {
      set((s) => ({
        busyActionByDevice: { ...s.busyActionByDevice, [deviceId]: false },
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
    }
  },

  deleteEntry: async (deviceId, remotePath, recursive = false) => {
    const rootId = get().activeRootByDevice[deviceId];
    const currentPath = get().currentPathByDevice[deviceId] ?? "/";
    if (!rootId) return;
    set((s) => ({
      busyActionByDevice: { ...s.busyActionByDevice, [deviceId]: true },
      errorByDevice: { ...s.errorByDevice, [deviceId]: null },
    }));
    try {
      await getDesktopTransport().deleteFile(
        deviceId,
        rootId,
        normalizeRemotePath(remotePath),
        recursive,
      );
      set((s) => ({
        busyActionByDevice: { ...s.busyActionByDevice, [deviceId]: false },
        feedbackByDevice: {
          ...s.feedbackByDevice,
          [deviceId]: `Deleted ${remotePath}`,
        },
      }));
      await get().browsePath(deviceId, rootId, currentPath);
    } catch (err) {
      set((s) => ({
        busyActionByDevice: { ...s.busyActionByDevice, [deviceId]: false },
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
    }
  },

  computeChecksum: async (deviceId, remotePath) => {
    const rootId = get().activeRootByDevice[deviceId];
    if (!rootId) return null;
    try {
      const entry = await getDesktopTransport().statFile(
        deviceId,
        rootId,
        normalizeRemotePath(remotePath),
        true,
      );
      if (entry.sha256) {
        const key = `${deviceId}:${rootId}:${entry.path}`;
        set((s) => ({
          sha256ByPath: { ...s.sha256ByPath, [key]: entry.sha256 as string },
        }));
      }
      return entry.sha256 ?? null;
    } catch (err) {
      set((s) => ({
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
      return null;
    }
  },

  startUpload: async (deviceId, localPath, remotePath, overwrite = true) => {
    const rootId = get().activeRootByDevice[deviceId];
    if (!rootId) return null;
    try {
      const item = await getDesktopTransport().enqueueFileUpload(
        deviceId,
        rootId,
        normalizeRemotePath(remotePath),
        localPath.trim(),
        overwrite,
      );
      set((s) => ({
        transfersById: { ...s.transfersById, [item.transfer_id]: item },
        feedbackByDevice: {
          ...s.feedbackByDevice,
          [deviceId]: `Queued upload to ${item.remote_path}`,
        },
      }));
      return item;
    } catch (err) {
      set((s) => ({
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
      return null;
    }
  },

  startDownload: async (deviceId, remotePath, localPath) => {
    const rootId = get().activeRootByDevice[deviceId];
    if (!rootId) return null;
    try {
      const item = await getDesktopTransport().enqueueFileDownload(
        deviceId,
        rootId,
        normalizeRemotePath(remotePath),
        localPath.trim(),
      );
      set((s) => ({
        transfersById: { ...s.transfersById, [item.transfer_id]: item },
        feedbackByDevice: {
          ...s.feedbackByDevice,
          [deviceId]: `Queued download of ${item.remote_path}`,
        },
      }));
      return item;
    } catch (err) {
      set((s) => ({
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
      return null;
    }
  },

  refreshTransfers: async (deviceId) => {
    try {
      const list = await getDesktopTransport().listFileTransfers(deviceId);
      set((s) => {
        const next = { ...s.transfersById };
        for (const item of list) {
          next[item.transfer_id] = item;
        }
        return { transfersById: next };
      });
    } catch {
      // ignore transient transfer polling errors
    }
  },

  pauseTransfer: async (transferId) => {
    const item = await getDesktopTransport().pauseFileTransfer(transferId);
    set((s) => ({
      transfersById: { ...s.transfersById, [item.transfer_id]: item },
    }));
  },

  resumeTransfer: async (transferId) => {
    const item = await getDesktopTransport().resumeFileTransfer(transferId);
    set((s) => ({
      transfersById: { ...s.transfersById, [item.transfer_id]: item },
    }));
  },

  cancelTransfer: async (transferId) => {
    const item = await getDesktopTransport().cancelFileTransfer(transferId);
    set((s) => ({
      transfersById: { ...s.transfersById, [item.transfer_id]: item },
    }));
  },

  handleTransferEvent: (item) => {
    const prev = get().transfersById[item.transfer_id];
    set((s) => ({
      transfersById: { ...s.transfersById, [item.transfer_id]: item },
    }));
    // Refresh directory listing automatically when an upload finishes
    if (
      item.direction === "upload" &&
      item.status === "completed" &&
      prev?.status !== "completed"
    ) {
      const activeRoot = get().activeRootByDevice[item.device_id];
      const currentPath = get().currentPathByDevice[item.device_id] ?? "/";
      if (activeRoot === item.root_id) {
        void get().browsePath(item.device_id, activeRoot, currentPath);
      }
    }
  },

  clearFeedback: (deviceId) => {
    set((s) => ({
      feedbackByDevice: { ...s.feedbackByDevice, [deviceId]: null },
      errorByDevice: { ...s.errorByDevice, [deviceId]: null },
    }));
  },

  reset: () => set({ ...initialState }),
}));
