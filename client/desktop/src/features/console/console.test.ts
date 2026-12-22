import { afterEach, describe, expect, it, vi } from "vitest";
import {
  createStubDesktopTransport,
  resetDesktopTransport,
  setDesktopTransport,
} from "../../lib/tauri.ts";
import { useConsoleStore } from "./store.ts";

afterEach(() => {
  resetDesktopTransport();
  useConsoleStore.getState().reset();
});

describe("console store", () => {
  it("loads catalog policy + templates and executes structured templates", async () => {
    const executeCommand = vi.fn().mockResolvedValue({
      command_id: "cmd_01",
      status: "running",
      truncated: false,
      started_at: "2026-12-22T00:00:00Z",
    });
    const cancelCommandJob = vi.fn().mockResolvedValue(undefined);

    setDesktopTransport(
      createStubDesktopTransport({
        getCommandCatalog: async () => ({
          policy: {
            readonly_enabled: true,
            mutating_enabled: false,
            arbitrary_shell_enabled: false,
          },
          templates: [
            {
              template_id: "logcat_tail",
              name: "Logcat Tail",
              description: "Tail Android logcat",
              privilege: "shizuku",
              risk_tier: "readonly",
              allowed_now: true,
              args_schema: {
                type: "object",
                properties: {
                  lines: { type: "integer", default: 100 },
                },
              },
            },
          ],
        }),
        executeCommand,
        cancelCommandJob,
      }),
    );

    await useConsoleStore.getState().loadCatalog("dev_1");
    expect(useConsoleStore.getState().catalogByDevice.dev_1?.templates).toHaveLength(1);

    const job = await useConsoleStore
      .getState()
      .executeTemplate("dev_1", "logcat_tail", { lines: 50 }, { streamOutput: true });
    expect(job?.command_id).toBe("cmd_01");
    expect(executeCommand).toHaveBeenCalledWith("dev_1", {
      mode: "template",
      template_id: "logcat_tail",
      template_args: { lines: 50 },
      timeout_ms: 30_000,
      stream_output: true,
    });

    // Stream live WS command.output and command.completed events
    useConsoleStore.getState().handleDeviceEvent({
      device_id: "dev_1",
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_1",
          type: "command.output",
          seq: 10,
          timestamp: "2026-12-22T00:00:01Z",
          payload: {
            command_id: "cmd_01",
            stream: "stdout",
            chunk: "I/Synkro: hello\n",
            offset_bytes: 0,
            truncated: false,
          },
        },
      },
    });
    useConsoleStore.getState().handleDeviceEvent({
      device_id: "dev_1",
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_2",
          type: "command.completed",
          seq: 11,
          timestamp: "2026-12-22T00:00:02Z",
          payload: {
            command_id: "cmd_01",
            status: "completed",
            exit_code: 0,
            duration_ms: 1200,
            truncated: false,
          },
        },
      },
    });

    expect(useConsoleStore.getState().outputByCommandId.cmd_01).toHaveLength(1);
    const completedJob = useConsoleStore
      .getState()
      .jobsByDevice.dev_1?.find((j) => j.command_id === "cmd_01");
    expect(completedJob?.status).toBe("completed");
    expect(completedJob?.exit_code).toBe(0);

    await useConsoleStore.getState().cancelJob("dev_1", "cmd_01");
    expect(cancelCommandJob).toHaveBeenCalledWith("dev_1", "cmd_01");
  });
});
