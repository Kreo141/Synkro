/**
 * Milestone 5 — Remote Debugging Console Panel UI (Task C-17).
 *
 * Displays 3-tier command policy badges, Shizuku status remediation, allowlisted
 * preset command templates with typed argument fields, opt-in raw shell input,
 * live xterm.js streaming output, cancellation, and recent command history.
 */
import { useEffect, useMemo, useState, type FormEvent } from "react";
import type {
  CommandCatalogResponse,
  CommandJob,
  CommandTemplate,
} from "../../contracts/v1.ts";
import type { OutputChunk } from "./store.ts";
import { XtermViewer } from "./XtermViewer.tsx";

export interface ConsolePanelProps {
  deviceName: string;
  connected: boolean;
  catalog: CommandCatalogResponse | null;
  jobs: CommandJob[];
  activeJobId: string | null;
  activeOutputChunks: OutputChunk[];
  loadingCatalog: boolean;
  executing: boolean;
  cancelingActive: boolean;
  error: string | null;
  onRefreshCatalog: () => void;
  onExecuteTemplate: (
    templateId: string,
    args: Record<string, unknown>,
    streamOutput: boolean,
  ) => void;
  onExecuteShell: (command: string, streamOutput: boolean) => void;
  onCancelJob: (commandId: string) => void;
  onSelectJob: (commandId: string) => void;
  onClearOutput: (commandId: string) => void;
  onDismissError: () => void;
}

interface SchemaPropertySpec {
  name: string;
  type: string;
  required: boolean;
  defaultValue?: string;
}

function extractArgSpecs(template: CommandTemplate | null): SchemaPropertySpec[] {
  if (!template?.args_schema) return [];
  const schema = template.args_schema as {
    properties?: Record<string, { type?: string; default?: unknown }>;
    required?: string[];
  };
  const props = schema.properties ?? {};
  const required = new Set(schema.required ?? []);
  return Object.entries(props).map(([name, def]) => ({
    name,
    type: def?.type ?? "string",
    required: required.has(name),
    defaultValue: def?.default !== undefined ? String(def.default) : undefined,
  }));
}

export function ConsolePanel(props: ConsolePanelProps) {
  const templates = props.catalog?.templates ?? [];
  const policy = props.catalog?.policy ?? null;
  const [selectedTemplateId, setSelectedTemplateId] = useState<string>("");
  const [argValues, setArgValues] = useState<Record<string, string>>({});
  const [streamOutput, setStreamOutput] = useState(true);
  const [rawShellInput, setRawShellInput] = useState("");

  useEffect(() => {
    if (!selectedTemplateId && templates.length > 0) {
      setSelectedTemplateId(templates[0]!.template_id);
    }
  }, [selectedTemplateId, templates]);

  const selectedTemplate = useMemo(
    () => templates.find((t) => t.template_id === selectedTemplateId) ?? templates[0] ?? null,
    [templates, selectedTemplateId],
  );

  const argSpecs = useMemo(() => extractArgSpecs(selectedTemplate), [selectedTemplate]);

  useEffect(() => {
    const defaults: Record<string, string> = {};
    for (const spec of argSpecs) {
      if (spec.defaultValue !== undefined) {
        defaults[spec.name] = spec.defaultValue;
      }
    }
    setArgValues(defaults);
  }, [selectedTemplate?.template_id, argSpecs]);

  const activeJob =
    props.jobs.find((j) => j.command_id === props.activeJobId) ?? props.jobs[0] ?? null;

  const shizukuTemplatesBlocked = templates.some(
    (t) => t.privilege === "shizuku" && !t.allowed_now,
  );

  const handleRunTemplate = (e: FormEvent) => {
    e.preventDefault();
    if (!selectedTemplate) return;
    const parsedArgs: Record<string, unknown> = {};
    for (const spec of argSpecs) {
      const raw = (argValues[spec.name] ?? "").trim();
      if (!raw) continue;
      if (spec.type === "integer") {
        const n = Number.parseInt(raw, 10);
        if (!Number.isNaN(n)) parsedArgs[spec.name] = n;
      } else {
        parsedArgs[spec.name] = raw;
      }
    }
    props.onExecuteTemplate(selectedTemplate.template_id, parsedArgs, streamOutput);
  };

  const handleRunShell = (e: FormEvent) => {
    e.preventDefault();
    if (!rawShellInput.trim()) return;
    props.onExecuteShell(rawShellInput.trim(), streamOutput);
    setRawShellInput("");
  };

  return (
    <div className="space-y-5 max-w-6xl">
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 className="text-base font-semibold text-white">
              Remote Debugging Console — {props.deviceName}
            </h2>
            <p className="text-xs text-slate-400">
              Allowlisted diagnostic templates with Shizuku streaming (`command.output`), timeout enforcement, and audit logging.
            </p>
          </div>
          <div className="flex items-center gap-2">
            <label className="flex items-center gap-1.5 text-xs text-slate-300">
              <input
                type="checkbox"
                checked={streamOutput}
                onChange={(e) => setStreamOutput(e.target.checked)}
                className="rounded border-synkro-border bg-synkro-bg"
              />
              Stream over WSS
            </label>
            <button
              type="button"
              onClick={props.onRefreshCatalog}
              disabled={!props.connected || props.loadingCatalog}
              className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs text-slate-200 hover:border-sky-400/60 disabled:opacity-50"
            >
              {props.loadingCatalog ? "Loading..." : "Refresh Catalog"}
            </button>
          </div>
        </div>

        {/* 3-Tier Policy Status Bar */}
        {policy && (
          <div className="flex flex-wrap items-center gap-2 text-[11px]">
            <PolicyBadge label="Tier 1: Read-Only" enabled={policy.readonly_enabled} />
            <PolicyBadge label="Tier 2: Mutating" enabled={policy.mutating_enabled} />
            <PolicyBadge
              label="Tier 3: Arbitrary Shell"
              enabled={policy.arbitrary_shell_enabled}
            />
          </div>
        )}

        {shizukuTemplatesBlocked && (
          <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-200">
            Some privileged templates require an active <strong>Shizuku</strong> binder (or enabling Tier 2 Mutating Commands in the Android Synkro app). Start Shizuku via Wireless Debugging and grant Synkro permission on the phone.
          </div>
        )}

        {props.error && (
          <div className="rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-200 flex items-center justify-between gap-2">
            <span>{props.error}</span>
            <button
              type="button"
              onClick={props.onDismissError}
              className="text-[11px] underline"
            >
              Dismiss
            </button>
          </div>
        )}

        {/* Preset Template Launcher */}
        <form
          onSubmit={handleRunTemplate}
          className="rounded-lg border border-synkro-border bg-synkro-bg/70 p-4 space-y-3"
        >
          <div className="flex flex-wrap items-center justify-between gap-2">
            <label className="text-xs font-semibold text-white">
              Structured Diagnostic Template
            </label>
            {selectedTemplate && (
              <div className="flex items-center gap-1.5 text-[10px] font-mono uppercase">
                <span className="rounded bg-slate-800 px-1.5 py-0.5 text-sky-300">
                  {selectedTemplate.privilege}
                </span>
                <span className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-300">
                  {selectedTemplate.risk_tier}
                </span>
                <span
                  className={`rounded px-1.5 py-0.5 ${
                    selectedTemplate.allowed_now
                      ? "bg-emerald-500/20 text-emerald-200"
                      : "bg-rose-500/20 text-rose-200"
                  }`}
                >
                  {selectedTemplate.allowed_now ? "allowed" : "blocked"}
                </span>
              </div>
            )}
          </div>

          <div className="flex flex-wrap gap-2">
            <select
              aria-label="Command template"
              value={selectedTemplate?.template_id ?? ""}
              onChange={(e) => setSelectedTemplateId(e.target.value)}
              className="flex-1 min-w-[220px] rounded-lg border border-synkro-border bg-synkro-surface px-3 py-1.5 text-xs text-slate-100"
            >
              {templates.map((t) => (
                <option key={t.template_id} value={t.template_id}>
                  {t.name} ({t.template_id}){t.allowed_now ? "" : " [blocked]"}
                </option>
              ))}
            </select>
            <button
              type="submit"
              disabled={
                !props.connected ||
                !selectedTemplate ||
                !selectedTemplate.allowed_now ||
                props.executing
              }
              className="rounded-lg bg-sky-600 px-4 py-1.5 text-xs font-medium text-white hover:bg-sky-500 disabled:opacity-50"
            >
              {props.executing ? "Launching..." : "Run Template"}
            </button>
          </div>

          {selectedTemplate && (
            <p className="text-xs text-slate-400">{selectedTemplate.description}</p>
          )}

          {argSpecs.length > 0 && (
            <div className="grid gap-2 sm:grid-cols-2 lg:grid-cols-3 pt-1">
              {argSpecs.map((spec) => (
                <label key={spec.name} className="space-y-1 text-[11px] text-slate-300">
                  <span className="font-mono">
                    {spec.name}
                    {spec.required ? " *" : ""} ({spec.type})
                  </span>
                  <input
                    type="text"
                    value={argValues[spec.name] ?? ""}
                    onChange={(e) =>
                      setArgValues((prev) => ({ ...prev, [spec.name]: e.target.value }))
                    }
                    placeholder={spec.defaultValue ?? `Enter ${spec.name}`}
                    className="w-full rounded border border-synkro-border bg-synkro-surface px-2.5 py-1 text-xs text-slate-100"
                  />
                </label>
              ))}
            </div>
          )}
        </form>

        {/* Opt-in Raw Shell Execution */}
        <form
          onSubmit={handleRunShell}
          className="rounded-lg border border-synkro-border bg-synkro-bg/50 p-4 space-y-2"
        >
          <div className="flex items-center justify-between">
            <span className="text-xs font-semibold text-white">
              Raw Shell Command (Tier 3 Opt-In)
            </span>
            {!policy?.arbitrary_shell_enabled && (
              <span className="text-[11px] text-amber-300">
                Disabled by Android security policy — enable in Android Synkro app if needed
              </span>
            )}
          </div>
          <div className="flex gap-2">
            <input
              type="text"
              value={rawShellInput}
              onChange={(e) => setRawShellInput(e.target.value)}
              disabled={!props.connected || !policy?.arbitrary_shell_enabled}
              placeholder={
                policy?.arbitrary_shell_enabled
                  ? "e.g. dumpsys activity top | head -n 40"
                  : "Arbitrary shell disabled on Android server"
              }
              className="flex-1 rounded-lg border border-synkro-border bg-synkro-surface px-3 py-1.5 text-xs font-mono text-slate-100 disabled:opacity-50"
            />
            <button
              type="submit"
              disabled={
                !props.connected ||
                !policy?.arbitrary_shell_enabled ||
                !rawShellInput.trim() ||
                props.executing
              }
              className="rounded-lg bg-amber-600 px-4 py-1.5 text-xs font-medium text-white hover:bg-amber-500 disabled:opacity-50"
            >
              Execute Shell
            </button>
          </div>
        </form>
      </section>

      {/* Terminal Output & Job History */}
      <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <span className="font-semibold text-white">Terminal Output</span>
            {activeJob && (
              <>
                <span className="font-mono text-[11px] text-slate-400">
                  {activeJob.command_id}
                </span>
                <span
                  className={`rounded-full px-2 py-0.5 text-[10px] font-mono uppercase ${
                    activeJob.status === "completed"
                      ? "bg-emerald-500/20 text-emerald-200"
                      : activeJob.status === "running"
                        ? "bg-sky-500/20 text-sky-200"
                        : "bg-amber-500/20 text-amber-200"
                  }`}
                >
                  {activeJob.status}
                </span>
                {activeJob.exit_code !== undefined && activeJob.exit_code !== null && (
                  <span className="text-[11px] font-mono text-slate-300">
                    exit={activeJob.exit_code}
                  </span>
                )}
                {activeJob.duration_ms !== undefined && activeJob.duration_ms !== null && (
                  <span className="text-[11px] text-slate-400">
                    {activeJob.duration_ms}ms
                  </span>
                )}
                {activeJob.truncated && (
                  <span className="rounded bg-amber-500/20 px-1.5 py-0.5 text-[10px] text-amber-200">
                    output truncated
                  </span>
                )}
              </>
            )}
          </div>
          <div className="flex items-center gap-2">
            {activeJob && activeJob.status === "running" && (
              <button
                type="button"
                onClick={() => props.onCancelJob(activeJob.command_id)}
                disabled={props.cancelingActive}
                className="rounded border border-rose-500/40 bg-rose-500/15 px-3 py-1 text-xs text-rose-200 hover:bg-rose-500/25 disabled:opacity-50"
              >
                {props.cancelingActive ? "Canceling..." : "Cancel Job"}
              </button>
            )}
            {activeJob && (
              <button
                type="button"
                onClick={() => props.onClearOutput(activeJob.command_id)}
                className="rounded border border-synkro-border px-2.5 py-1 text-xs text-slate-300 hover:bg-slate-800"
              >
                Clear
              </button>
            )}
          </div>
        </div>

        <XtermViewer
          commandId={activeJob?.command_id ?? null}
          chunks={props.activeOutputChunks}
        />

        {props.jobs.length > 0 && (
          <div className="pt-2 space-y-1.5">
            <p className="text-[11px] font-semibold uppercase tracking-wider text-slate-400">
              Recent Jobs
            </p>
            <div className="flex flex-wrap gap-2">
              {props.jobs.map((job) => {
                const selected = job.command_id === activeJob?.command_id;
                return (
                  <button
                    key={job.command_id}
                    type="button"
                    onClick={() => props.onSelectJob(job.command_id)}
                    className={`rounded-lg border px-2.5 py-1 text-[11px] font-mono transition ${
                      selected
                        ? "border-sky-500/70 bg-sky-500/15 text-sky-200"
                        : "border-synkro-border bg-synkro-bg/70 text-slate-300 hover:border-slate-600"
                    }`}
                  >
                    {job.command_id.slice(0, 12)} · {job.status}
                    {job.exit_code !== undefined && job.exit_code !== null
                      ? ` (${job.exit_code})`
                      : ""}
                  </button>
                );
              })}
            </div>
          </div>
        )}
      </section>
    </div>
  );
}

function PolicyBadge({ label, enabled }: { label: string; enabled: boolean }) {
  return (
    <span
      className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 ${
        enabled
          ? "border-emerald-500/40 bg-emerald-500/15 text-emerald-200"
          : "border-slate-700 bg-slate-800/70 text-slate-400"
      }`}
    >
      <span
        className={`h-1.5 w-1.5 rounded-full ${
          enabled ? "bg-emerald-400" : "bg-slate-500"
        }`}
      />
      {label}: {enabled ? "ON" : "OFF"}
    </span>
  );
}
