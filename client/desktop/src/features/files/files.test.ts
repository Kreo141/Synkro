import { afterEach, describe, expect, it, vi } from "vitest";
import {
  createStubDesktopTransport,
  resetDesktopTransport,
  setDesktopTransport,
  type TransferItem,
} from "../../lib/tauri.ts";
import {
  joinRemotePath,
  normalizeRemotePath,
  parentRemotePath,
  useFilesStore,
} from "./store.ts";

afterEach(() => {
  resetDesktopTransport();
  useFilesStore.getState().reset();
});

describe("files store & path utilities", () => {
  it("normalizes, joins, and computes parent remote paths cleanly", () => {
    expect(normalizeRemotePath("")).toBe("/");
    expect(normalizeRemotePath("DCIM//Camera/")).toBe("/DCIM/Camera");
    expect(joinRemotePath("/Download", "report.pdf")).toBe("/Download/report.pdf");
    expect(joinRemotePath("/", "notes.txt")).toBe("/notes.txt");
    expect(parentRemotePath("/Download/sub")).toBe("/Download");
    expect(parentRemotePath("/Download")).toBe("/");
    expect(parentRemotePath("/")).toBe("/");
  });

  it("loads roots, browses entries including os_restricted Android/data, and handles CRUD", async () => {
    const createDirectory = vi.fn().mockResolvedValue({
      root_id: "primary",
      path: "/Docs",
      name: "Docs",
      type: "directory",
      size_bytes: 0,
      modified_at: "2026-12-22T00:00:00Z",
      readable: true,
      writable: true,
      os_restricted: false,
    });
    const deleteFile = vi.fn().mockResolvedValue(undefined);
    const statFile = vi.fn().mockResolvedValue({
      root_id: "primary",
      path: "/notes.txt",
      name: "notes.txt",
      type: "file",
      size_bytes: 12,
      modified_at: "2026-12-22T00:00:00Z",
      readable: true,
      writable: true,
      os_restricted: false,
      sha256: "a".repeat(64),
    });

    setDesktopTransport(
      createStubDesktopTransport({
        listStorageRoots: async () => ({
          items: [
            {
              root_id: "primary",
              label: "Internal Storage",
              access_mode: "all_files",
              writable: true,
              total_bytes: 64_000_000_000,
              free_bytes: 20_000_000_000,
              restricted_paths: ["/Android/data", "/Android/obb"],
            },
          ],
        }),
        listFiles: async (_dev, rootId, path) => ({
          root_id: rootId,
          path,
          items: [
            {
              root_id: rootId,
              path: "/Android/data",
              name: "data",
              type: "directory",
              size_bytes: 0,
              modified_at: "2026-12-22T00:00:00Z",
              readable: false,
              writable: false,
              os_restricted: true,
            },
            {
              root_id: rootId,
              path: "/notes.txt",
              name: "notes.txt",
              type: "file",
              size_bytes: 12,
              modified_at: "2026-12-22T00:00:00Z",
              readable: true,
              writable: true,
              os_restricted: false,
            },
          ],
          next_cursor: null,
          has_more: false,
        }),
        createDirectory,
        deleteFile,
        statFile,
      }),
    );

    await useFilesStore.getState().loadRootsAndBrowse("dev_1");
    expect(useFilesStore.getState().activeRootByDevice.dev_1).toBe("primary");
    expect(useFilesStore.getState().entriesByDevice.dev_1).toHaveLength(2);
    expect(useFilesStore.getState().entriesByDevice.dev_1?.[0]?.os_restricted).toBe(true);

    await useFilesStore.getState().createFolder("dev_1", "Docs");
    expect(createDirectory).toHaveBeenCalledWith("dev_1", {
      root_id: "primary",
      path: "/Docs",
    });

    const sha = await useFilesStore.getState().computeChecksum("dev_1", "/notes.txt");
    expect(sha).toBe("a".repeat(64));

    await useFilesStore.getState().deleteEntry("dev_1", "/notes.txt", false);
    expect(deleteFile).toHaveBeenCalledWith("dev_1", "primary", "/notes.txt", false);
  });

  it("tracks transfer queue lifecycle events and pause/resume/cancel transitions", async () => {
    const baseTransfer: TransferItem = {
      transfer_id: "trf_1",
      device_id: "dev_1",
      direction: "upload",
      root_id: "primary",
      remote_path: "/backup.bin",
      local_path: "/tmp/backup.bin",
      upload_id: "upl_1",
      overwrite: true,
      total_bytes: 1024,
      transferred_bytes: 512,
      status: "running",
      sha256: "b".repeat(64),
      error: null,
      created_at_ms: 1000,
      updated_at_ms: 1000,
    };
    const listFiles = vi.fn().mockResolvedValue({
      root_id: "primary",
      path: "/",
      items: [],
      next_cursor: null,
      has_more: false,
    });
    setDesktopTransport(
      createStubDesktopTransport({
        listFiles,
        enqueueFileUpload: async () => baseTransfer,
        pauseFileTransfer: async () => ({ ...baseTransfer, status: "paused" }),
        resumeFileTransfer: async () => ({ ...baseTransfer, status: "queued" }),
        cancelFileTransfer: async () => ({ ...baseTransfer, status: "canceled" }),
      }),
    );

    useFilesStore.setState({
      activeRootByDevice: { dev_1: "primary" },
      currentPathByDevice: { dev_1: "/" },
    });

    const queued = await useFilesStore
      .getState()
      .startUpload("dev_1", "/tmp/backup.bin", "/backup.bin");
    expect(queued?.transfer_id).toBe("trf_1");

    await useFilesStore.getState().pauseTransfer("trf_1");
    expect(useFilesStore.getState().transfersById.trf_1?.status).toBe("paused");

    await useFilesStore.getState().resumeTransfer("trf_1");
    expect(useFilesStore.getState().transfersById.trf_1?.status).toBe("queued");

    useFilesStore.getState().handleTransferEvent({
      ...baseTransfer,
      transferred_bytes: 1024,
      status: "completed",
    });
    expect(useFilesStore.getState().transfersById.trf_1?.status).toBe("completed");
    expect(listFiles).toHaveBeenCalled();
  });
});
