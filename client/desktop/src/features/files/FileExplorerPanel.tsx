/**
 * Milestone 5 — Remote File Explorer & Resumable Transfer Drawer UI (Tasks C-15, C-16).
 */
import { useState, type FormEvent } from "react";
import type { FileEntry, StorageRoot } from "../../contracts/v1.ts";
import type { TransferItem } from "../../lib/tauri.ts";
import {
  joinRemotePath,
  parentRemotePath,
  type FileSortMode,
} from "./store.ts";

export interface FileExplorerPanelProps {
  deviceId: string;
  deviceName: string;
  connected: boolean;
  roots: StorageRoot[];
  activeRootId: string;
  currentPath: string;
  entries: FileEntry[];
  hasMore: boolean;
  sortMode: FileSortMode;
  transfers: TransferItem[];
  sha256ByPath: Record<string, string>;
  loading: boolean;
  busyAction: boolean;
  error: string | null;
  feedback: string | null;
  onRefreshRoots: () => void;
  onSelectRoot: (rootId: string) => void;
  onNavigate: (remotePath: string) => void;
  onLoadMore: () => void;
  onSortChange: (sort: FileSortMode) => void;
  onCreateFolder: (folderName: string) => void;
  onRenameOrMove: (sourcePath: string, destinationPath: string) => void;
  onDelete: (remotePath: string, recursive: boolean) => void;
  onComputeChecksum: (remotePath: string) => void;
  onUpload: (localPath: string, remotePath: string, overwrite: boolean) => void;
  onDownload: (remotePath: string, localPath: string) => void;
  onPauseTransfer: (transferId: string) => void;
  onResumeTransfer: (transferId: string) => void;
  onCancelTransfer: (transferId: string) => void;
  onDismissFeedback: () => void;
}

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return "0 B";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let value = bytes;
  let idx = 0;
  while (value >= 1024 && idx < units.length - 1) {
    value /= 1024;
    idx += 1;
  }
  return idx === 0 ? `${value} B` : `${value.toFixed(1)} ${units[idx]}`;
}

export function FileExplorerPanel(props: FileExplorerPanelProps) {
  const [newFolderName, setNewFolderName] = useState("");
  const [uploadLocalPath, setUploadLocalPath] = useState("");
  const [uploadRemoteName, setUploadRemoteName] = useState("");
  const [downloadTargetDir, setDownloadTargetDir] = useState("");
  const [renamingPath, setRenamingPath] = useState<string | null>(null);
  const [renameDest, setRenameDest] = useState("");
  const [confirmDeletePath, setConfirmDeletePath] = useState<string | null>(null);

  const activeRoot = props.roots.find((r) => r.root_id === props.activeRootId) ?? null;
  const breadcrumbs = props.currentPath
    .split("/")
    .filter((segment) => segment.length > 0);

  const handleCreateFolder = (e: FormEvent) => {
    e.preventDefault();
    if (!newFolderName.trim()) return;
    props.onCreateFolder(newFolderName.trim());
    setNewFolderName("");
  };

  const handleUploadSubmit = (e: FormEvent) => {
    e.preventDefault();
    const local = uploadLocalPath.trim();
    if (!local) return;
    const inferredName =
      uploadRemoteName.trim() || local.split(/[\\/]/).pop() || "upload.bin";
    const remotePath = joinRemotePath(props.currentPath, inferredName);
    props.onUpload(local, remotePath, true);
    setUploadLocalPath("");
    setUploadRemoteName("");
  };

  const triggerDownload = (entry: FileEntry) => {
    const baseDir = downloadTargetDir.trim().replace(/[\\/]+$/, "");
    const targetPath = baseDir ? `${baseDir}/${entry.name}` : entry.name;
    props.onDownload(entry.path, targetPath);
  };

  return (
    <div className="space-y-5 max-w-6xl">
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 className="text-base font-semibold text-white">
              Remote File Explorer — {props.deviceName}
            </h2>
            <p className="text-xs text-slate-400">
              Resumable chunked uploads (`PATCH` + SHA-256) and RFC 9110 `Range` downloads with OS-restricted path awareness.
            </p>
          </div>
          <div className="flex items-center gap-2">
            <select
              aria-label="Sort files"
              value={props.sortMode}
              onChange={(e) => props.onSortChange(e.target.value as FileSortMode)}
              className="rounded-lg border border-synkro-border bg-synkro-bg px-2.5 py-1.5 text-xs text-slate-200"
            >
              <option value="name">Sort: Name</option>
              <option value="modified">Sort: Modified</option>
              <option value="size">Sort: Size</option>
            </select>
            <button
              type="button"
              onClick={props.onRefreshRoots}
              disabled={!props.connected || props.loading}
              className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs text-slate-200 hover:border-sky-400/60 disabled:opacity-50"
            >
              {props.loading ? "Refreshing..." : "Refresh"}
            </button>
          </div>
        </div>

        {/* Storage Roots Strip */}
        <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
          {props.roots.map((root) => {
            const usedBytes = Math.max(0, root.total_bytes - root.free_bytes);
            const usedPct =
              root.total_bytes > 0
                ? Math.min(100, Math.round((usedBytes / root.total_bytes) * 100))
                : 0;
            const selected = root.root_id === props.activeRootId;
            return (
              <button
                key={root.root_id}
                type="button"
                onClick={() => props.onSelectRoot(root.root_id)}
                className={`text-left rounded-lg border p-3 transition ${
                  selected
                    ? "border-sky-500/70 bg-sky-500/10"
                    : "border-synkro-border bg-synkro-bg/70 hover:border-slate-600"
                }`}
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="text-xs font-semibold text-white truncate">
                    {root.label}
                  </span>
                  <span className="rounded bg-slate-800 px-1.5 py-0.5 text-[10px] font-mono text-sky-300">
                    {root.access_mode}
                  </span>
                </div>
                <div className="mt-2 h-1.5 w-full rounded-full bg-slate-800 overflow-hidden">
                  <div
                    className="h-full bg-sky-400"
                    style={{ width: `${usedPct}%` }}
                  />
                </div>
                <p className="mt-1.5 text-[11px] text-slate-400">
                  {formatBytes(root.free_bytes)} free of {formatBytes(root.total_bytes)}
                  {!root.writable ? " · Read-only" : ""}
                </p>
              </button>
            );
          })}
          {props.roots.length === 0 && (
            <p className="text-xs text-slate-400 col-span-full">
              {props.connected
                ? "No storage roots available yet. Grant Storage / All Files Access on the Android device."
                : "Connect the device to browse storage roots."}
            </p>
          )}
        </div>

        {/* Alerts */}
        {props.error && (
          <div className="rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-200 flex items-center justify-between gap-2">
            <span>{props.error}</span>
            <button
              type="button"
              onClick={props.onDismissFeedback}
              className="text-[11px] underline"
            >
              Dismiss
            </button>
          </div>
        )}
        {props.feedback && (
          <div className="rounded-lg border border-emerald-500/40 bg-emerald-500/10 px-3 py-2 text-xs text-emerald-200 flex items-center justify-between gap-2">
            <span>{props.feedback}</span>
            <button
              type="button"
              onClick={props.onDismissFeedback}
              className="text-[11px] underline"
            >
              Dismiss
            </button>
          </div>
        )}

        {/* Breadcrumbs + Actions */}
        <div className="flex flex-wrap items-center justify-between gap-3 border-t border-synkro-border pt-3">
          <div className="flex flex-wrap items-center gap-1 text-xs font-mono">
            <button
              type="button"
              onClick={() => props.onNavigate("/")}
              className="rounded px-2 py-1 text-sky-300 hover:bg-slate-800"
            >
              /
            </button>
            {breadcrumbs.map((seg, idx) => {
              const target = `/${breadcrumbs.slice(0, idx + 1).join("/")}`;
              return (
                <span key={target} className="flex items-center gap-1">
                  <span className="text-slate-600">/</span>
                  <button
                    type="button"
                    onClick={() => props.onNavigate(target)}
                    className="rounded px-1.5 py-0.5 text-slate-200 hover:bg-slate-800"
                  >
                    {seg}
                  </button>
                </span>
              );
            })}
            {props.currentPath !== "/" && (
              <button
                type="button"
                onClick={() => props.onNavigate(parentRemotePath(props.currentPath))}
                className="ml-2 rounded border border-synkro-border px-2 py-0.5 text-[11px] text-slate-300 hover:bg-slate-800"
              >
                Up
              </button>
            )}
          </div>

          <form onSubmit={handleCreateFolder} className="flex items-center gap-2">
            <input
              type="text"
              value={newFolderName}
              onChange={(e) => setNewFolderName(e.target.value)}
              placeholder="New folder name"
              disabled={!props.connected || !activeRoot?.writable || props.busyAction}
              className="rounded-lg border border-synkro-border bg-synkro-bg px-2.5 py-1 text-xs text-slate-100 placeholder:text-slate-500"
            />
            <button
              type="submit"
              disabled={
                !props.connected ||
                !activeRoot?.writable ||
                !newFolderName.trim() ||
                props.busyAction
              }
              className="rounded-lg bg-sky-600 px-3 py-1 text-xs font-medium text-white hover:bg-sky-500 disabled:opacity-50"
            >
              New Folder
            </button>
          </form>
        </div>

        {/* Upload & Download Local Folder Controls */}
        <div className="grid gap-3 md:grid-cols-2 rounded-lg border border-synkro-border bg-synkro-bg/60 p-3">
          <form onSubmit={handleUploadSubmit} className="space-y-2">
            <p className="text-[11px] font-semibold uppercase tracking-wider text-slate-400">
              Upload Local File to {props.currentPath}
            </p>
            <div className="flex flex-wrap gap-2">
              <input
                type="text"
                value={uploadLocalPath}
                onChange={(e) => setUploadLocalPath(e.target.value)}
                placeholder="/path/to/local/file.bin"
                className="flex-1 min-w-[180px] rounded border border-synkro-border bg-synkro-surface px-2.5 py-1 text-xs text-slate-100"
              />
              <input
                type="text"
                value={uploadRemoteName}
                onChange={(e) => setUploadRemoteName(e.target.value)}
                placeholder="Optional remote name"
                className="w-40 rounded border border-synkro-border bg-synkro-surface px-2.5 py-1 text-xs text-slate-100"
              />
              <button
                type="submit"
                disabled={!props.connected || !activeRoot?.writable || !uploadLocalPath.trim()}
                className="rounded bg-emerald-600 px-3 py-1 text-xs font-medium text-white hover:bg-emerald-500 disabled:opacity-50"
              >
                Upload
              </button>
            </div>
          </form>

          <div className="space-y-2">
            <p className="text-[11px] font-semibold uppercase tracking-wider text-slate-400">
              Local Download Destination Directory
            </p>
            <input
              type="text"
              value={downloadTargetDir}
              onChange={(e) => setDownloadTargetDir(e.target.value)}
              placeholder="/home/user/Downloads (defaults to current working dir)"
              className="w-full rounded border border-synkro-border bg-synkro-surface px-2.5 py-1 text-xs text-slate-100"
            />
          </div>
        </div>

        {/* Directory Table */}
        <div className="overflow-x-auto rounded-lg border border-synkro-border">
          <table className="w-full text-left text-xs">
            <thead className="bg-synkro-bg/90 text-[11px] uppercase tracking-wider text-slate-400">
              <tr>
                <th className="px-3 py-2">Name</th>
                <th className="px-3 py-2">Size</th>
                <th className="px-3 py-2">Modified</th>
                <th className="px-3 py-2 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-synkro-border">
              {props.entries.map((entry) => {
                const checksumKey = `${props.deviceId}:${entry.root_id}:${entry.path}`;
                const checksum = props.sha256ByPath[checksumKey] ?? entry.sha256 ?? null;
                const isRenaming = renamingPath === entry.path;
                const isConfirmDelete = confirmDeletePath === entry.path;
                return (
                  <tr key={entry.path} className="hover:bg-synkro-bg/40">
                    <td className="px-3 py-2">
                      <div className="flex items-center gap-2">
                        <span className="font-mono text-[10px] uppercase text-slate-500">
                          {entry.type === "directory" ? "DIR" : "FILE"}
                        </span>
                        {entry.type === "directory" && !entry.os_restricted ? (
                          <button
                            type="button"
                            onClick={() => props.onNavigate(entry.path)}
                            className="font-medium text-sky-300 hover:underline"
                          >
                            {entry.name}
                          </button>
                        ) : (
                          <span className="font-medium text-slate-200">{entry.name}</span>
                        )}
                        {entry.os_restricted && (
                          <span
                            title="Android Scoped Storage blocks direct access to Android/data and Android/obb"
                            className="rounded-full border border-amber-500/40 bg-amber-500/15 px-2 py-0.5 text-[10px] text-amber-200"
                          >
                            OS Restricted
                          </span>
                        )}
                      </div>
                      {checksum && (
                        <p className="mt-1 font-mono text-[10px] text-emerald-300 break-all">
                          SHA-256: {checksum}
                        </p>
                      )}
                      {isRenaming && (
                        <div className="mt-2 flex items-center gap-2">
                          <input
                            type="text"
                            value={renameDest}
                            onChange={(e) => setRenameDest(e.target.value)}
                            className="flex-1 rounded border border-synkro-border bg-synkro-bg px-2 py-1 text-xs text-slate-100"
                          />
                          <button
                            type="button"
                            onClick={() => {
                              props.onRenameOrMove(entry.path, renameDest);
                              setRenamingPath(null);
                            }}
                            className="rounded bg-sky-600 px-2 py-1 text-[11px] text-white"
                          >
                            Save
                          </button>
                          <button
                            type="button"
                            onClick={() => setRenamingPath(null)}
                            className="rounded border border-synkro-border px-2 py-1 text-[11px] text-slate-300"
                          >
                            Cancel
                          </button>
                        </div>
                      )}
                    </td>
                    <td className="px-3 py-2 text-slate-400">
                      {entry.type === "directory" ? "—" : formatBytes(entry.size_bytes)}
                    </td>
                    <td className="px-3 py-2 text-slate-400 font-mono text-[11px]">
                      {entry.modified_at.replace("T", " ").slice(0, 19)}
                    </td>
                    <td className="px-3 py-2 text-right space-x-1.5 whitespace-nowrap">
                      {!entry.os_restricted && entry.type === "file" && (
                        <>
                          <button
                            type="button"
                            onClick={() => triggerDownload(entry)}
                            className="rounded border border-sky-500/40 px-2 py-0.5 text-[11px] text-sky-200 hover:bg-sky-500/15"
                          >
                            Download
                          </button>
                          <button
                            type="button"
                            onClick={() => props.onComputeChecksum(entry.path)}
                            className="rounded border border-synkro-border px-2 py-0.5 text-[11px] text-slate-300 hover:bg-slate-800"
                          >
                            SHA-256
                          </button>
                        </>
                      )}
                      {!entry.os_restricted && entry.writable && (
                        <>
                          <button
                            type="button"
                            onClick={() => {
                              setRenamingPath(entry.path);
                              setRenameDest(entry.path);
                            }}
                            className="rounded border border-synkro-border px-2 py-0.5 text-[11px] text-slate-300 hover:bg-slate-800"
                          >
                            Move
                          </button>
                          {isConfirmDelete ? (
                            <button
                              type="button"
                              onClick={() => {
                                props.onDelete(entry.path, entry.type === "directory");
                                setConfirmDeletePath(null);
                              }}
                              className="rounded bg-rose-600 px-2 py-0.5 text-[11px] text-white"
                            >
                              Confirm Delete
                            </button>
                          ) : (
                            <button
                              type="button"
                              onClick={() => setConfirmDeletePath(entry.path)}
                              className="rounded border border-rose-500/40 px-2 py-0.5 text-[11px] text-rose-200 hover:bg-rose-500/15"
                            >
                              Delete
                            </button>
                          )}
                        </>
                      )}
                    </td>
                  </tr>
                );
              })}
              {props.entries.length === 0 && !props.loading && (
                <tr>
                  <td colSpan={4} className="px-3 py-6 text-center text-slate-400">
                    This directory is empty.
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>

        {props.hasMore && (
          <div className="flex justify-center">
            <button
              type="button"
              onClick={props.onLoadMore}
              disabled={props.loading}
              className="rounded-lg border border-synkro-border bg-synkro-bg px-4 py-1.5 text-xs text-slate-200 hover:border-sky-400/60"
            >
              Load More Entries
            </button>
          </div>
        )}
      </section>

      {/* Live Resumable Transfer Drawer */}
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 space-y-3">
        <div className="flex items-center justify-between">
          <h3 className="text-sm font-semibold text-white">
            Transfer Queue ({props.transfers.length})
          </h3>
          <span className="text-[11px] text-slate-400">
            Resumable chunked transfers with SHA-256 integrity verification
          </span>
        </div>

        {props.transfers.length === 0 ? (
          <p className="text-xs text-slate-400">No active or recent transfers.</p>
        ) : (
          <div className="space-y-2.5">
            {props.transfers.map((trf) => {
              const pct =
                trf.total_bytes > 0
                  ? Math.min(100, Math.round((trf.transferred_bytes / trf.total_bytes) * 100))
                  : trf.status === "completed"
                    ? 100
                    : 0;
              return (
                <div
                  key={trf.transfer_id}
                  className="rounded-lg border border-synkro-border bg-synkro-bg/70 p-3 space-y-2"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-2 min-w-0">
                      <span
                        className={`rounded px-1.5 py-0.5 text-[10px] font-mono uppercase ${
                          trf.direction === "upload"
                            ? "bg-emerald-500/20 text-emerald-200"
                            : "bg-sky-500/20 text-sky-200"
                        }`}
                      >
                        {trf.direction}
                      </span>
                      <span className="text-xs font-medium text-white truncate">
                        {trf.remote_path}
                      </span>
                      <span className="text-[11px] text-slate-400 uppercase font-mono">
                        {trf.status}
                      </span>
                    </div>
                    <div className="flex items-center gap-1.5">
                      {(trf.status === "running" || trf.status === "queued") && (
                        <button
                          type="button"
                          onClick={() => props.onPauseTransfer(trf.transfer_id)}
                          className="rounded border border-amber-500/40 px-2 py-0.5 text-[11px] text-amber-200 hover:bg-amber-500/15"
                        >
                          Pause
                        </button>
                      )}
                      {(trf.status === "paused" || trf.status === "failed") && (
                        <button
                          type="button"
                          onClick={() => props.onResumeTransfer(trf.transfer_id)}
                          className="rounded border border-emerald-500/40 px-2 py-0.5 text-[11px] text-emerald-200 hover:bg-emerald-500/15"
                        >
                          Resume
                        </button>
                      )}
                      {trf.status !== "completed" && trf.status !== "canceled" && (
                        <button
                          type="button"
                          onClick={() => props.onCancelTransfer(trf.transfer_id)}
                          className="rounded border border-rose-500/40 px-2 py-0.5 text-[11px] text-rose-200 hover:bg-rose-500/15"
                        >
                          Cancel
                        </button>
                      )}
                    </div>
                  </div>
                  <div className="h-1.5 w-full rounded-full bg-slate-800 overflow-hidden">
                    <div
                      className={`h-full transition-all ${
                        trf.status === "completed"
                          ? "bg-emerald-400"
                          : trf.status === "failed"
                            ? "bg-rose-400"
                            : "bg-sky-400"
                      }`}
                      style={{ width: `${pct}%` }}
                    />
                  </div>
                  <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-slate-400">
                    <span>
                      {formatBytes(trf.transferred_bytes)} / {formatBytes(trf.total_bytes)} ({pct}%)
                    </span>
                    <span className="font-mono truncate max-w-md">{trf.local_path}</span>
                  </div>
                  {trf.error && (
                    <p className="text-[11px] text-rose-300">{trf.error}</p>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </section>
    </div>
  );
}
