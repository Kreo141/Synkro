/**
 * Milestone 5 — Remote Debugging Console & Command Policy Zustand store (Task C-17).
 *
 * Tracks command catalog (3-tier policy + allowlisted templates), active & recent jobs,
 * and live `command.output` / `command.completed` WebSocket streaming buffers.
 */
import { create } from "zustand";
import type {
  CommandCatalogResponse,
  CommandCompletedEvent,
  CommandJob,
  CommandOutputEvent,
  ExecuteCommandRequest,
} from "../../contracts/v1.ts";
import {
  getDesktopTransport,
  type DeviceEventEnvelope,
} from "../../lib/tauri.ts";

export interface OutputChunk {
  stream: "stdout" | "stderr" | string;
  chunk: string;
  offset_bytes: number;
}

export interface ConsoleState {
  catalogByDevice: Record<string, CommandCatalogResponse>;
  jobsByDevice: Record<string, CommandJob[]>;
  activeJobIdByDevice: Record<string, string | null>;
  outputByCommandId: Record<string, OutputChunk[]>;
  loadingCatalogByDevice: Record<string, boolean>;
  executingByDevice: Record<string, boolean>;
  cancelingByCommandId: Record<string, boolean>;
  errorByDevice: Record<string, string | null>;

  loadCatalog: (deviceId: string) => Promise<void>;
  executeTemplate: (
    deviceId: string,
    templateId: string,
    args: Record<string, unknown>,
    options?: { streamOutput?: boolean; timeoutMs?: number },
  ) => Promise<CommandJob | null>;
  executeShell: (
    deviceId: string,
    command: string,
    options?: { streamOutput?: boolean; timeoutMs?: number },
  ) => Promise<CommandJob | null>;
  cancelJob: (deviceId: string, commandId: string) => Promise<void>;
  selectJob: (deviceId: string, commandId: string | null) => void;
  clearOutput: (commandId: string) => void;
  handleDeviceEvent: (envelope: DeviceEventEnvelope) => void;
  clearError: (deviceId: string) => void;
  reset: () => void;
}

const initialState = {
  catalogByDevice: {} as Record<string, CommandCatalogResponse>,
  jobsByDevice: {} as Record<string, CommandJob[]>,
  activeJobIdByDevice: {} as Record<string, string | null>,
  outputByCommandId: {} as Record<string, OutputChunk[]>,
  loadingCatalogByDevice: {} as Record<string, boolean>,
  executingByDevice: {} as Record<string, boolean>,
  cancelingByCommandId: {} as Record<string, boolean>,
  errorByDevice: {} as Record<string, string | null>,
};

function upsertJob(list: CommandJob[], job: CommandJob): CommandJob[] {
  const existingIdx = list.findIndex((j) => j.command_id === job.command_id);
  if (existingIdx >= 0) {
    const copy = list.slice();
    copy[existingIdx] = { ...copy[existingIdx], ...job };
    return copy;
  }
  return [job, ...list].slice(0, 50);
}

function initialChunksFromJob(job: CommandJob): OutputChunk[] {
  const chunks: OutputChunk[] = [];
  if (job.stdout) {
    chunks.push({ stream: "stdout", chunk: job.stdout, offset_bytes: 0 });
  }
  if (job.stderr) {
    chunks.push({ stream: "stderr", chunk: job.stderr, offset_bytes: 0 });
  }
  return chunks;
}

export const useConsoleStore = create<ConsoleState>((set, get) => ({
  ...initialState,

  loadCatalog: async (deviceId) => {
    set((s) => ({
      loadingCatalogByDevice: { ...s.loadingCatalogByDevice, [deviceId]: true },
      errorByDevice: { ...s.errorByDevice, [deviceId]: null },
    }));
    try {
      const catalog = await getDesktopTransport().getCommandCatalog(deviceId);
      set((s) => ({
        catalogByDevice: { ...s.catalogByDevice, [deviceId]: catalog },
        loadingCatalogByDevice: { ...s.loadingCatalogByDevice, [deviceId]: false },
      }));
    } catch (err) {
      set((s) => ({
        loadingCatalogByDevice: { ...s.loadingCatalogByDevice, [deviceId]: false },
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
    }
  },

  executeTemplate: async (deviceId, templateId, args, options) => {
    const req: ExecuteCommandRequest = {
      mode: "template",
      template_id: templateId,
      template_args: args,
      timeout_ms: options?.timeoutMs ?? 30_000,
      stream_output: options?.streamOutput ?? true,
    };
    return runExecution(deviceId, req, set);
  },

  executeShell: async (deviceId, command, options) => {
    const trimmed = command.trim();
    if (!trimmed) return null;
    const req: ExecuteCommandRequest = {
      mode: "shell",
      command: trimmed,
      timeout_ms: options?.timeoutMs ?? 30_000,
      stream_output: options?.streamOutput ?? true,
    };
    return runExecution(deviceId, req, set);
  },

  cancelJob: async (deviceId, commandId) => {
    set((s) => ({
      cancelingByCommandId: { ...s.cancelingByCommandId, [commandId]: true },
      errorByDevice: { ...s.errorByDevice, [deviceId]: null },
    }));
    try {
      await getDesktopTransport().cancelCommandJob(deviceId, commandId);
    } catch (err) {
      set((s) => ({
        errorByDevice: {
          ...s.errorByDevice,
          [deviceId]: err instanceof Error ? err.message : String(err),
        },
      }));
    } finally {
      set((s) => ({
        cancelingByCommandId: { ...s.cancelingByCommandId, [commandId]: false },
      }));
    }
  },

  selectJob: (deviceId, commandId) => {
    set((s) => ({
      activeJobIdByDevice: { ...s.activeJobIdByDevice, [deviceId]: commandId },
    }));
  },

  clearOutput: (commandId) => {
    set((s) => ({
      outputByCommandId: { ...s.outputByCommandId, [commandId]: [] },
    }));
  },

  handleDeviceEvent: (envelope) => {
    if (envelope.event.kind !== "domain_event") return;
    const wsEnv = envelope.event.envelope;
    const deviceId = envelope.device_id;

    if (wsEnv.type === "command.output") {
      const payload = wsEnv.payload as unknown as CommandOutputEvent;
      if (!payload?.command_id) return;
      set((s) => {
        const existing = s.outputByCommandId[payload.command_id] ?? [];
        const nextChunks: OutputChunk[] = [
          ...existing,
          {
            stream: payload.stream,
            chunk: payload.chunk,
            offset_bytes: payload.offset_bytes,
          },
        ];
        const jobs = (s.jobsByDevice[deviceId] ?? []).map((job) =>
          job.command_id === payload.command_id && payload.truncated
            ? { ...job, truncated: true }
            : job,
        );
        return {
          outputByCommandId: {
            ...s.outputByCommandId,
            [payload.command_id]: nextChunks,
          },
          jobsByDevice: { ...s.jobsByDevice, [deviceId]: jobs },
        };
      });
    } else if (wsEnv.type === "command.completed") {
      const payload = wsEnv.payload as unknown as CommandCompletedEvent;
      if (!payload?.command_id) return;
      set((s) => {
        const currentJobs = s.jobsByDevice[deviceId] ?? [];
        const found = currentJobs.some((j) => j.command_id === payload.command_id);
        const updatedJobs = found
          ? currentJobs.map((j) =>
              j.command_id === payload.command_id
                ? {
                    ...j,
                    status: payload.status,
                    exit_code: payload.exit_code ?? null,
                    duration_ms: payload.duration_ms,
                    truncated: j.truncated || payload.truncated,
                    completed_at: wsEnv.timestamp,
                  }
                : j,
            )
          : [
              {
                command_id: payload.command_id,
                status: payload.status,
                exit_code: payload.exit_code ?? null,
                truncated: payload.truncated,
                duration_ms: payload.duration_ms,
                started_at: wsEnv.timestamp,
                completed_at: wsEnv.timestamp,
              },
              ...currentJobs,
            ];
        return {
          jobsByDevice: { ...s.jobsByDevice, [deviceId]: updatedJobs },
        };
      });
    } else if (wsEnv.type === "capability.changed") {
      // Refresh catalog if Shizuku or command policy toggled on Android
      if (get().catalogByDevice[deviceId]) {
        void get().loadCatalog(deviceId);
      }
    }
  },

  clearError: (deviceId) => {
    set((s) => ({
      errorByDevice: { ...s.errorByDevice, [deviceId]: null },
    }));
  },

  reset: () => set({ ...initialState }),
}));

async function runExecution(
  deviceId: string,
  req: ExecuteCommandRequest,
  set: (fn: (s: ConsoleState) => Partial<ConsoleState>) => void,
): Promise<CommandJob | null> {
  set((s) => ({
    executingByDevice: { ...s.executingByDevice, [deviceId]: true },
    errorByDevice: { ...s.errorByDevice, [deviceId]: null },
  }));
  try {
    const job = await getDesktopTransport().executeCommand(deviceId, req);
    const seedChunks = initialChunksFromJob(job);
    set((s) => {
      const existingChunks = s.outputByCommandId[job.command_id] ?? [];
      return {
        executingByDevice: { ...s.executingByDevice, [deviceId]: false },
        jobsByDevice: {
          ...s.jobsByDevice,
          [deviceId]: upsertJob(s.jobsByDevice[deviceId] ?? [], job),
        },
        activeJobIdByDevice: {
          ...s.activeJobIdByDevice,
          [deviceId]: job.command_id,
        },
        outputByCommandId: {
          ...s.outputByCommandId,
          [job.command_id]:
            existingChunks.length > 0 ? existingChunks : seedChunks,
        },
      };
    });
    return job;
  } catch (err) {
    set((s) => ({
      executingByDevice: { ...s.executingByDevice, [deviceId]: false },
      errorByDevice: {
        ...s.errorByDevice,
        [deviceId]: err instanceof Error ? err.message : String(err),
      },
    }));
    return null;
  }
}
