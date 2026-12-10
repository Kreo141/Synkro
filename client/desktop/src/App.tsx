import {
  SYNKRO_CONTRACT_VERSION,
  SYNKRO_DEFAULT_API_PORT,
  SYNKRO_DEFAULT_STREAM_PORT,
  SYNKRO_SBSP_PROTOCOL,
} from "./contracts/v1.ts";
import { CONSOLE_FEATURE_ID } from "./features/console/index.ts";
import { DEVICES_FEATURE_ID } from "./features/devices/index.ts";
import { FILES_FEATURE_ID } from "./features/files/index.ts";
import { LOCATION_FEATURE_ID } from "./features/location/index.ts";
import { NOTIFICATIONS_FEATURE_ID } from "./features/notifications/index.ts";
import { SCREEN_CONTROLS_FEATURE_ID } from "./features/screen-controls/index.ts";
import { SMS_FEATURE_ID } from "./features/sms/index.ts";
import { TELEMETRY_FEATURE_ID } from "./features/telemetry/index.ts";

const WORKSPACE_MODULES = [
  { id: DEVICES_FEATURE_ID, label: "Devices & Pairing", task: "C-05" },
  { id: SCREEN_CONTROLS_FEATURE_ID, label: "Native Screen Mirror", task: "C-08..C-10" },
  { id: NOTIFICATIONS_FEATURE_ID, label: "Notifications", task: "C-11" },
  { id: SMS_FEATURE_ID, label: "SMS Inbox", task: "C-13" },
  { id: FILES_FEATURE_ID, label: "File Explorer", task: "C-16" },
  { id: LOCATION_FEATURE_ID, label: "Location Map", task: "C-14" },
  { id: CONSOLE_FEATURE_ID, label: "Remote Console", task: "C-17" },
  { id: TELEMETRY_FEATURE_ID, label: "Battery & Connectivity", task: "C-12" },
] as const;

export function App() {
  return (
    <div className="min-h-screen bg-synkro-bg text-slate-100 flex flex-col">
      <header className="border-b border-synkro-border bg-synkro-surface px-6 py-4 flex items-center justify-between">
        <div>
          <h1 className="text-lg font-semibold tracking-tight text-white">
            Synkro Desktop
          </h1>
          <p className="text-xs text-slate-400">
            Contract baseline v{SYNKRO_CONTRACT_VERSION} · REST/WSS :{SYNKRO_DEFAULT_API_PORT} ·{" "}
            {SYNKRO_SBSP_PROTOCOL.toUpperCase()} :{SYNKRO_DEFAULT_STREAM_PORT}
          </p>
        </div>
        <span className="inline-flex items-center rounded-full border border-sky-500/40 bg-sky-500/10 px-3 py-1 text-xs font-medium text-sky-300">
          Milestone 1 Scaffold (C-01)
        </span>
      </header>

      <main className="flex-1 p-6 max-w-5xl w-full mx-auto space-y-6">
        <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5">
          <h2 className="text-sm font-medium text-slate-200">
            Registered Feature Modules
          </h2>
          <p className="mt-1 text-xs text-slate-400">
            Tauri v2 shell initialized. Live video decoding runs strictly in the
            native Rust FFmpeg + wgpu viewport (zero WebKitGTK WebCodecs).
          </p>
          <div className="mt-4 grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-3">
            {WORKSPACE_MODULES.map((mod) => (
              <div
                key={mod.id}
                className="rounded-lg border border-synkro-border bg-synkro-bg/70 p-3"
              >
                <div className="text-sm font-medium text-slate-100">
                  {mod.label}
                </div>
                <div className="mt-1 text-xs text-slate-400">
                  Module: <code>{mod.id}</code> · {mod.task}
                </div>
              </div>
            ))}
          </div>
        </section>
      </main>
    </div>
  );
}

export default App;
