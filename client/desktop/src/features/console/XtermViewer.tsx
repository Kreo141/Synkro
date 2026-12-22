/**
 * Lazy-loaded xterm.js + FitAddon terminal output renderer (Task C-17).
 *
 * Safely loads `@xterm/xterm` inside a browser `useEffect` so Node/SSR tests
 * remain clean without DOM globals, and renders ANSI-colored stdout/stderr chunks.
 */
import { useEffect, useRef, useState } from "react";
import type { OutputChunk } from "./store.ts";

export interface XtermViewerProps {
  commandId: string | null;
  chunks: OutputChunk[];
}

interface TerminalHandle {
  write: (data: string) => void;
  reset: () => void;
  dispose: () => void;
}

export function XtermViewer({ commandId, chunks }: XtermViewerProps) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const terminalRef = useRef<TerminalHandle | null>(null);
  const writtenCountRef = useRef<number>(0);
  const lastCommandIdRef = useRef<string | null>(null);
  const [xtermReady, setXtermReady] = useState(false);

  useEffect(() => {
    if (typeof window === "undefined" || !containerRef.current) return;
    let disposed = false;
    let resizeObserver: ResizeObserver | null = null;

    void (async () => {
      try {
        const [{ Terminal }, { FitAddon }] = await Promise.all([
          import("@xterm/xterm"),
          import("@xterm/addon-fit"),
        ]);
        await import("@xterm/xterm/css/xterm.css");
        if (disposed || !containerRef.current) return;

        const term = new Terminal({
          convertEol: true,
          disableStdin: true,
          fontSize: 12,
          fontFamily: "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace",
          theme: {
            background: "#090d16",
            foreground: "#e2e8f0",
            cursor: "#38bdf8",
            red: "#fb7185",
            green: "#34d399",
            yellow: "#fbbf24",
            blue: "#38bdf8",
          },
          scrollback: 5000,
        });
        const fitAddon = new FitAddon();
        term.loadAddon(fitAddon);
        term.open(containerRef.current);
        fitAddon.fit();

        terminalRef.current = term;
        writtenCountRef.current = 0;
        lastCommandIdRef.current = null;
        setXtermReady(true);

        if (typeof ResizeObserver !== "undefined") {
          resizeObserver = new ResizeObserver(() => {
            try {
              fitAddon.fit();
            } catch {
              // ignore resize race during unmount
            }
          });
          resizeObserver.observe(containerRef.current);
        }
      } catch {
        // Degrade cleanly to fallback <pre> view if xterm fails to initialize
      }
    })();

    return () => {
      disposed = true;
      resizeObserver?.disconnect();
      terminalRef.current?.dispose();
      terminalRef.current = null;
      setXtermReady(false);
    };
  }, []);

  useEffect(() => {
    const term = terminalRef.current;
    if (!term || !xtermReady) return;

    if (
      lastCommandIdRef.current !== commandId ||
      chunks.length < writtenCountRef.current
    ) {
      term.reset();
      writtenCountRef.current = 0;
      lastCommandIdRef.current = commandId;
    }

    for (let i = writtenCountRef.current; i < chunks.length; i += 1) {
      const entry = chunks[i];
      if (!entry) continue;
      if (entry.stream === "stderr") {
        term.write(`\x1b[31m${entry.chunk}\x1b[0m`);
      } else {
        term.write(entry.chunk);
      }
    }
    writtenCountRef.current = chunks.length;
  }, [commandId, chunks, xtermReady]);

  return (
    <div className="relative rounded-lg border border-synkro-border bg-[#090d16] overflow-hidden">
      <div
        ref={containerRef}
        className="h-80 w-full p-2"
        aria-label="Remote debugging console output"
      />
      {!xtermReady && (
        <pre className="absolute inset-0 h-80 overflow-auto p-3 text-xs font-mono text-slate-200 whitespace-pre-wrap">
          {chunks.length > 0
            ? chunks.map((c) => c.chunk).join("")
            : "Select a command template or run a command to stream output here."}
        </pre>
      )}
    </div>
  );
}
