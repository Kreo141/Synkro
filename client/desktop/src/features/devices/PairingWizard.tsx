import { useState, type FormEvent } from "react";
import {
  SYNKRO_DEFAULT_API_PORT,
  type ClientOs,
  type HealthResponse,
} from "../../contracts/v1.ts";
import type { PairDeviceParams } from "../../lib/tauri.ts";
import {
  isValidPairingCode,
  isValidPort,
  isValidSpkiPin,
  parsePairingUri,
} from "./pairingUri.ts";
import type { PairingErrorInfo, PairingStage } from "./store.ts";

export interface PairingWizardProps {
  defaultClientName?: string;
  defaultClientOs?: ClientOs;
  stage: PairingStage;
  error: PairingErrorInfo | null;
  lastHealthCheck: HealthResponse | null;
  onVerifyHealth: (
    host: string,
    apiPort: number,
    spkiSha256Pin: string,
  ) => Promise<unknown>;
  onPair: (params: PairDeviceParams) => Promise<unknown>;
  onCancel?: () => void;
}

export function PairingWizard({
  defaultClientName = "synkro-desktop",
  defaultClientOs = "linux",
  stage,
  error,
  lastHealthCheck,
  onVerifyHealth,
  onPair,
  onCancel,
}: PairingWizardProps) {
  const [qrInput, setQrInput] = useState("");
  const [qrFeedback, setQrFeedback] = useState<{
    ok: boolean;
    message: string;
  } | null>(null);

  const [host, setHost] = useState("");
  const [portText, setPortText] = useState(String(SYNKRO_DEFAULT_API_PORT));
  const [pairingCode, setPairingCode] = useState("");
  const [spkiPin, setSpkiPin] = useState("");
  const [clientName, setClientName] = useState(defaultClientName);
  const [clientOs, setClientOs] = useState<ClientOs>(defaultClientOs);
  const [validationError, setValidationError] = useState<string | null>(null);

  const busy = stage === "verifying_health" || stage === "awaiting_approval";

  function handleQrChange(raw: string) {
    setQrInput(raw);
    if (!raw.trim()) {
      setQrFeedback(null);
      return;
    }
    const parsed = parsePairingUri(raw);
    if (parsed.ok) {
      setHost(parsed.value.host);
      setPortText(String(parsed.value.port));
      setPairingCode(parsed.value.code);
      setSpkiPin(parsed.value.spki);
      setValidationError(null);
      setQrFeedback({
        ok: true,
        message: parsed.value.deviceName
          ? `Loaded pairing details for "${parsed.value.deviceName}".`
          : "Loaded pairing details from QR URI.",
      });
    } else {
      setQrFeedback({ ok: false, message: parsed.error });
    }
  }

  function validateConnectionInputs(): { port: number } | null {
    const trimmedHost = host.trim();
    if (!trimmedHost) {
      setValidationError("Enter the Android device's Tailscale hostname or LAN IP.");
      return null;
    }
    const parsedPort = Number(portText.trim());
    if (!isValidPort(parsedPort)) {
      setValidationError("Port must be an integer between 1 and 65535.");
      return null;
    }
    if (!isValidSpkiPin(spkiPin)) {
      setValidationError(
        "SPKI fingerprint must match sha256:<43-char base64url>.",
      );
      return null;
    }
    return { port: parsedPort };
  }

  async function handleVerifyClick() {
    setValidationError(null);
    const valid = validateConnectionInputs();
    if (!valid) return;
    try {
      await onVerifyHealth(host.trim(), valid.port, spkiPin.trim());
    } catch {
      // Error surfaced via store `error` prop
    }
  }

  async function handleSubmit(e: FormEvent) {
    e.preventDefault();
    setValidationError(null);
    const valid = validateConnectionInputs();
    if (!valid) return;
    if (!isValidPairingCode(pairingCode)) {
      setValidationError("Pairing code must be 8 alphanumeric characters.");
      return;
    }
    if (!clientName.trim()) {
      setValidationError("Enter a desktop client display name.");
      return;
    }

    try {
      await onPair({
        host: host.trim(),
        apiPort: valid.port,
        spkiSha256Pin: spkiPin.trim(),
        pairingCode: pairingCode.trim().toUpperCase(),
        clientName: clientName.trim(),
        clientOs,
      });
    } catch {
      // Error surfaced via store `error` prop
    }
  }

  return (
    <section
      data-testid="pairing-wizard"
      className="rounded-xl border border-synkro-border bg-synkro-surface p-6 max-w-2xl w-full space-y-5"
    >
      <div className="flex items-start justify-between gap-4">
        <div>
          <h2 className="text-base font-semibold text-white">
            Pair Android Device
          </h2>
          <p className="mt-1 text-xs text-slate-400">
            Open Synkro on your phone, tap <strong>Pair New Device</strong>, and
            paste the <code>synkro://pair?...</code> QR URI or enter the fields
            manually. Connections use TLS 1.3 with strict SPKI pinning.
          </p>
        </div>
        {onCancel && (
          <button
            type="button"
            onClick={onCancel}
            disabled={busy}
            className="rounded-lg border border-synkro-border px-2.5 py-1 text-xs text-slate-300 hover:bg-synkro-bg disabled:opacity-50"
          >
            Close
          </button>
        )}
      </div>

      <div className="space-y-1.5">
        <label
          htmlFor="synkro-qr-uri"
          className="block text-xs font-medium text-slate-300"
        >
          Paste QR Pairing URI (Optional)
        </label>
        <input
          id="synkro-qr-uri"
          type="text"
          value={qrInput}
          onChange={(e) => handleQrChange(e.target.value)}
          disabled={busy}
          placeholder="synkro://pair?v=1&host=pixel9.tailnet.ts.net&port=8443&code=K7M9P2XQ&spki=sha256%3A..."
          className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-3 py-2 text-xs font-mono text-slate-100 placeholder:text-slate-500 focus:border-sky-500 focus:outline-none"
        />
        {qrFeedback && (
          <p
            className={`text-xs ${
              qrFeedback.ok ? "text-emerald-300" : "text-amber-300"
            }`}
          >
            {qrFeedback.message}
          </p>
        )}
      </div>

      <form onSubmit={handleSubmit} className="space-y-4">
        <div className="grid grid-cols-1 sm:grid-cols-4 gap-3">
          <div className="sm:col-span-3 space-y-1">
            <label
              htmlFor="synkro-host"
              className="block text-xs font-medium text-slate-300"
            >
              Tailscale Hostname or LAN IP
            </label>
            <input
              id="synkro-host"
              type="text"
              value={host}
              onChange={(e) => setHost(e.target.value)}
              disabled={busy}
              placeholder="pixel9.tailnet.ts.net or 100.88.12.34"
              className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-3 py-2 text-xs text-slate-100 focus:border-sky-500 focus:outline-none"
            />
          </div>
          <div className="space-y-1">
            <label
              htmlFor="synkro-port"
              className="block text-xs font-medium text-slate-300"
            >
              Port
            </label>
            <input
              id="synkro-port"
              type="number"
              min={1}
              max={65535}
              value={portText}
              onChange={(e) => setPortText(e.target.value)}
              disabled={busy}
              className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-3 py-2 text-xs font-mono text-slate-100 focus:border-sky-500 focus:outline-none"
            />
          </div>
        </div>

        <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
          <div className="space-y-1">
            <label
              htmlFor="synkro-code"
              className="block text-xs font-medium text-slate-300"
            >
              8-Char Pairing Code
            </label>
            <input
              id="synkro-code"
              type="text"
              maxLength={8}
              value={pairingCode}
              onChange={(e) => setPairingCode(e.target.value.toUpperCase())}
              disabled={busy}
              placeholder="K7M9P2XQ"
              className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-3 py-2 text-xs font-mono uppercase tracking-wider text-slate-100 focus:border-sky-500 focus:outline-none"
            />
          </div>

          <div className="space-y-1">
            <label
              htmlFor="synkro-client-name"
              className="block text-xs font-medium text-slate-300"
            >
              Desktop Name
            </label>
            <input
              id="synkro-client-name"
              type="text"
              value={clientName}
              onChange={(e) => setClientName(e.target.value)}
              disabled={busy}
              className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-3 py-2 text-xs text-slate-100 focus:border-sky-500 focus:outline-none"
            />
          </div>

          <div className="space-y-1">
            <label
              htmlFor="synkro-client-os"
              className="block text-xs font-medium text-slate-300"
            >
              Desktop OS
            </label>
            <select
              id="synkro-client-os"
              value={clientOs}
              onChange={(e) => setClientOs(e.target.value as ClientOs)}
              disabled={busy}
              style={{ colorScheme: "dark" }}
              className="w-full rounded-lg border border-synkro-border bg-slate-900 px-3 py-2 text-xs text-slate-100 [color-scheme:dark] focus:border-sky-500 focus:outline-none"
            >
              <option value="linux" className="bg-slate-900 text-slate-100">
                Linux
              </option>
              <option value="windows" className="bg-slate-900 text-slate-100">
                Windows
              </option>
            </select>
          </div>
        </div>

        <div className="space-y-1">
          <label
            htmlFor="synkro-spki"
            className="block text-xs font-medium text-slate-300"
          >
            Pinned Server SPKI Fingerprint (TLS 1.3)
          </label>
          <input
            id="synkro-spki"
            type="text"
            value={spkiPin}
            onChange={(e) => setSpkiPin(e.target.value)}
            disabled={busy}
            placeholder="sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU"
            className="w-full rounded-lg border border-synkro-border bg-synkro-bg px-3 py-2 text-xs font-mono text-slate-100 focus:border-sky-500 focus:outline-none"
          />
        </div>

        {lastHealthCheck && (
          <div
            data-testid="health-verified-banner"
            className="rounded-lg border border-emerald-500/40 bg-emerald-500/10 px-3.5 py-2.5 text-xs text-emerald-200"
          >
            TLS 1.3 SPKI pin verified · Device{" "}
            <code className="font-mono">{lastHealthCheck.device_id}</code> ·
            Server v{lastHealthCheck.server_version} · Contract v
            {lastHealthCheck.contract_version} ({lastHealthCheck.status})
          </div>
        )}

        {stage === "awaiting_approval" && (
          <div
            role="status"
            data-testid="awaiting-approval-banner"
            className="rounded-lg border border-sky-500/40 bg-sky-500/10 px-3.5 py-3 text-xs text-sky-200"
          >
            <div className="font-semibold">
              Waiting for on-device approval (up to 60 seconds)...
            </div>
            <p className="mt-1 text-sky-300/90">
              Tap <strong>Approve</strong> on your Android device to complete
              Ed25519 key exchange and store credentials in your OS keychain.
            </p>
          </div>
        )}

        {validationError && (
          <div
            role="alert"
            className="rounded-lg border border-amber-500/40 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-200"
          >
            {validationError}
          </div>
        )}

        {error && (
          <div
            role="alert"
            data-testid="pairing-error-banner"
            className="rounded-lg border border-rose-500/40 bg-rose-500/10 px-3.5 py-3 text-xs text-rose-200"
          >
            <div className="font-semibold">
              {error.title}
              {error.code ? ` (${error.code})` : ""}
            </div>
            <p className="mt-1 text-rose-200/90">{error.message}</p>
          </div>
        )}

        <div className="flex flex-wrap items-center justify-end gap-2.5 pt-2">
          <button
            type="button"
            onClick={handleVerifyClick}
            disabled={busy}
            className="rounded-lg border border-synkro-border bg-synkro-bg px-3.5 py-2 text-xs font-medium text-slate-200 hover:border-sky-500/50 disabled:opacity-50"
          >
            {stage === "verifying_health"
              ? "Verifying TLS Pin..."
              : "Verify TLS Pin & Health"}
          </button>
          <button
            type="submit"
            disabled={busy}
            className="rounded-lg bg-sky-500 px-4 py-2 text-xs font-semibold text-slate-950 hover:bg-sky-400 disabled:opacity-50"
          >
            {stage === "awaiting_approval" ? "Awaiting Approval..." : "Pair Device"}
          </button>
        </div>
      </form>
    </section>
  );
}
