export const CONSOLE_FEATURE_ID = "console" as const;

export { ConsolePanel, type ConsolePanelProps } from "./ConsolePanel.tsx";
export { XtermViewer, type XtermViewerProps } from "./XtermViewer.tsx";
export { useConsoleStore, type ConsoleState, type OutputChunk } from "./store.ts";
