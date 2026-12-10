/**
 * Cross-App QR Pairing URI Parser (matches Android Server S-06 exactly):
 * `synkro://pair?v=1&host=<tailscale-or-local-host>&port=8443&code=<8-char-code>&spki=<url-encoded-sha256:base64url>&name=<url-encoded-device-name>`
 */
import { SYNKRO_DEFAULT_API_PORT } from "../../contracts/v1.ts";

export const SPKI_PIN_REGEX = /^sha256:[A-Za-z0-9_-]{43}$/;
export const PAIRING_CODE_REGEX = /^[A-Za-z0-9]{8}$/;

export interface ParsedPairingUri {
  version: number;
  host: string;
  port: number;
  code: string;
  spki: string;
  deviceName: string | null;
}

export type PairingUriParseResult =
  | { ok: true; value: ParsedPairingUri }
  | { ok: false; error: string };

export function isValidSpkiPin(pin: string): boolean {
  return SPKI_PIN_REGEX.test(pin.trim());
}

export function isValidPairingCode(code: string): boolean {
  return PAIRING_CODE_REGEX.test(code.trim());
}

export function isValidPort(port: number): boolean {
  return Number.isInteger(port) && port >= 1 && port <= 65535;
}

export function parsePairingUri(raw: string): PairingUriParseResult {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: false, error: "Pairing QR URI is empty." };
  }

  let parsedUrl: URL;
  try {
    parsedUrl = new URL(trimmed);
  } catch {
    return {
      ok: false,
      error: "Invalid URI syntax. Expected synkro://pair?v=1&host=...&port=8443&code=...&spki=...",
    };
  }

  if (parsedUrl.protocol !== "synkro:") {
    return {
      ok: false,
      error: `Unsupported URI scheme "${parsedUrl.protocol}". Expected "synkro:".`,
    };
  }

  const action = (parsedUrl.hostname || parsedUrl.pathname.replace(/^\/+/, "")).toLowerCase();
  if (action !== "pair") {
    return {
      ok: false,
      error: `Unsupported Synkro action "${action}". Expected "synkro://pair".`,
    };
  }

  const params = parsedUrl.searchParams;
  const rawVersion = params.get("v") ?? "1";
  const version = Number(rawVersion);
  if (!Number.isInteger(version) || version !== 1) {
    return {
      ok: false,
      error: `Unsupported pairing QR version "${rawVersion}". Expected v=1.`,
    };
  }

  const host = (params.get("host") ?? "").trim();
  if (!host) {
    return { ok: false, error: "Missing required 'host' parameter in pairing URI." };
  }

  const rawPort = params.get("port");
  const port =
    rawPort === null || rawPort.trim() === ""
      ? SYNKRO_DEFAULT_API_PORT
      : Number(rawPort.trim());
  if (!isValidPort(port)) {
    return {
      ok: false,
      error: `Invalid port "${rawPort ?? ""}". Must be an integer between 1 and 65535.`,
    };
  }

  const code = (params.get("code") ?? "").trim().toUpperCase();
  if (!isValidPairingCode(code)) {
    return {
      ok: false,
      error: "Invalid pairing 'code'. Must be an 8-character alphanumeric code.",
    };
  }

  const spki = (params.get("spki") ?? "").trim();
  if (!isValidSpkiPin(spki)) {
    return {
      ok: false,
      error: "Invalid 'spki' fingerprint. Expected sha256:<43-char base64url>.",
    };
  }

  const rawName = params.get("name");
  const deviceName = rawName && rawName.trim().length > 0 ? rawName.trim() : null;

  return {
    ok: true,
    value: {
      version,
      host,
      port,
      code,
      spki,
      deviceName,
    },
  };
}
