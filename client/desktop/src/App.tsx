import { useEffect, useState } from "react";
import {
  SYNKRO_CONTRACT_VERSION,
  SYNKRO_DEFAULT_API_PORT,
  SYNKRO_DEFAULT_STREAM_PORT,
  SYNKRO_SBSP_PROTOCOL,
  type FeatureCapabilitiesMap,
} from "./contracts/v1.ts";
import {
  CONSOLE_FEATURE_ID,
  ConsolePanel,
  useConsoleStore,
} from "./features/console/index.ts";
import {
  CapabilityBanner,
  ConnectionBadge,
  DEVICES_FEATURE_ID,
  DeviceSwitcher,
  PairingWizard,
  useDevicesStore,
} from "./features/devices/index.ts";
import {
  FILES_FEATURE_ID,
  FileExplorerPanel,
  useFilesStore,
} from "./features/files/index.ts";
import {
  LOCATION_FEATURE_ID,
  LocationPanel,
  useLocationStore,
} from "./features/location/index.ts";
import {
  NOTIFICATIONS_FEATURE_ID,
  NotificationCenterPanel,
  useNotificationsStore,
} from "./features/notifications/index.ts";
import {
  SCREEN_CONTROLS_FEATURE_ID,
  ScreenMirrorPanel,
  useScreenMirrorStore,
} from "./features/screen-controls/index.ts";
import {
  SMS_FEATURE_ID,
  SmsPanel,
  useSmsStore,
} from "./features/sms/index.ts";
import {
  TELEMETRY_FEATURE_ID,
  TelemetryPanel,
  useTelemetryStore,
} from "./features/telemetry/index.ts";
import { getDesktopTransport, type HostDefaults } from "./lib/tauri.ts";

type ModuleNavItem = {
  id: string;
  label: string;
  task: string;
  capabilityKey?: keyof FeatureCapabilitiesMap;
};

const NAV_MODULES: readonly ModuleNavItem[] = [
  { id: DEVICES_FEATURE_ID, label: "Overview & Capabilities", task: "C-05" },
  {
    id: SCREEN_CONTROLS_FEATURE_ID,
    label: "Native Screen Mirror",
    task: "C-08..C-10",
    capabilityKey: "screen_stream",
  },
  {
    id: NOTIFICATIONS_FEATURE_ID,
    label: "Notifications",
    task: "C-11",
    capabilityKey: "notifications",
  },
  { id: SMS_FEATURE_ID, label: "SMS Inbox", task: "C-13", capabilityKey: "sms" },
  {
    id: FILES_FEATURE_ID,
    label: "File Explorer",
    task: "C-16",
    capabilityKey: "files",
  },
  {
    id: LOCATION_FEATURE_ID,
    label: "Location Map",
    task: "C-14",
    capabilityKey: "location",
  },
  {
    id: CONSOLE_FEATURE_ID,
    label: "Remote Console",
    task: "C-17",
    capabilityKey: "commands",
  },
  {
    id: TELEMETRY_FEATURE_ID,
    label: "Battery & Connectivity",
    task: "C-12",
    capabilityKey: "battery",
  },
];

export function App() {
  const [activeModule, setActiveModule] = useState<string>(DEVICES_FEATURE_ID);
  const [hostDefaults, setHostDefaults] = useState<HostDefaults>({
    client_os: "linux",
    client_name: "synkro-desktop",
  });

  const profiles = useDevicesStore((s) => s.profiles);
  const selectedDeviceId = useDevicesStore((s) => s.selectedDeviceId);
  const busyDeviceIds = useDevicesStore((s) => s.busyDeviceIds);
  const deviceAlerts = useDevicesStore((s) => s.deviceAlerts);
  const pairingOpen = useDevicesStore((s) => s.pairingOpen);
  const pairingStage = useDevicesStore((s) => s.pairingStage);
  const pairingError = useDevicesStore((s) => s.pairingError);
  const lastHealthCheck = useDevicesStore((s) => s.lastHealthCheck);

  const loadProfiles = useDevicesStore((s) => s.loadProfiles);
  const selectDevice = useDevicesStore((s) => s.selectDevice);
  const openPairingWizard = useDevicesStore((s) => s.openPairingWizard);
  const closePairingWizard = useDevicesStore((s) => s.closePairingWizard);
  const verifyDeviceHealth = useDevicesStore((s) => s.verifyDeviceHealth);
  const pairDevice = useDevicesStore((s) => s.pairDevice);
  const connectDevice = useDevicesStore((s) => s.connectDevice);
  const disconnectDevice = useDevicesStore((s) => s.disconnectDevice);
  const refreshDeviceSnapshot = useDevicesStore((s) => s.refreshDeviceSnapshot);
  const revokeDevice = useDevicesStore((s) => s.revokeDevice);
  const removeLocalProfile = useDevicesStore((s) => s.removeLocalProfile);
  const handleDeviceEvent = useDevicesStore((s) => s.handleDeviceEvent);
  const dismissAlert = useDevicesStore((s) => s.dismissAlert);

  const mirrorActiveDeviceId = useScreenMirrorStore((s) => s.activeDeviceId);
  const mirrorActiveSession = useScreenMirrorStore((s) => s.activeSession);
  const mirrorIsRunning = useScreenMirrorStore((s) => s.isRunning);
  const awaitingConsent = useScreenMirrorStore((s) => s.awaitingConsent);
  const recovering = useScreenMirrorStore((s) => s.recovering);
  const inputCapabilities = useScreenMirrorStore((s) => s.inputCapabilities);
  const quality = useScreenMirrorStore((s) => s.quality);
  const applyQuality = useScreenMirrorStore((s) => s.applyQuality);
  const sendText = useScreenMirrorStore((s) => s.sendText);
  const mirrorBusy = useScreenMirrorStore((s) => s.busy);
  const mirrorTurnScreenOff = useScreenMirrorStore((s) => s.turnScreenOff);
  const mirrorTelemetry = useScreenMirrorStore((s) => s.telemetry);
  const mirrorReceivedClipboard = useScreenMirrorStore(
    (s) => s.receivedClipboard,
  );
  const mirrorStatusMessage = useScreenMirrorStore((s) => s.statusMessage);
  const mirrorError = useScreenMirrorStore((s) => s.error);
  const startMirror = useScreenMirrorStore((s) => s.startMirror);
  const stopMirror = useScreenMirrorStore((s) => s.stopMirror);
  const sendMirrorGlobalAction = useScreenMirrorStore(
    (s) => s.sendGlobalAction,
  );
  const pushMirrorClipboard = useScreenMirrorStore((s) => s.pushClipboard);
  const requestMirrorKeyframe = useScreenMirrorStore((s) => s.requestKeyframe);
  const toggleMirrorScreenOff = useScreenMirrorStore((s) => s.toggleScreenOff);
  const handleMirrorEvent = useScreenMirrorStore((s) => s.handleMirrorEvent);
  const clearMirrorError = useScreenMirrorStore((s) => s.clearError);

  const notificationsByDevice = useNotificationsStore((s) => s.itemsByDevice);
  const notificationIconsByDevice = useNotificationsStore(
    (s) => s.iconsByDevice,
  );
  const notificationsLoadingByDevice = useNotificationsStore(
    (s) => s.loadingByDevice,
  );
  const notificationsErrorByDevice = useNotificationsStore(
    (s) => s.errorByDevice,
  );
  const notificationBusyKeys = useNotificationsStore((s) => s.busyKeys);
  const notificationFeedback = useNotificationsStore((s) => s.actionFeedback);
  const notificationIncludeOngoing = useNotificationsStore(
    (s) => s.includeOngoing,
  );
  const notificationSearchQuery = useNotificationsStore((s) => s.searchQuery);
  const notificationAppFilter = useNotificationsStore((s) => s.appFilter);
  const desktopToastEnabled = useNotificationsStore(
    (s) => s.desktopToastEnabled,
  );
  const desktopToastNote = useNotificationsStore((s) => s.desktopToastNote);
  const loadNotifications = useNotificationsStore((s) => s.loadNotifications);
  const dismissNotification = useNotificationsStore(
    (s) => s.dismissNotification,
  );
  const dismissAllNotifications = useNotificationsStore((s) => s.dismissAll);
  const invokeNotificationAction = useNotificationsStore((s) => s.invokeAction);
  const setNotificationIncludeOngoing = useNotificationsStore(
    (s) => s.setIncludeOngoing,
  );
  const setNotificationSearchQuery = useNotificationsStore(
    (s) => s.setSearchQuery,
  );
  const setNotificationAppFilter = useNotificationsStore((s) => s.setAppFilter);
  const setDesktopToastEnabled = useNotificationsStore(
    (s) => s.setDesktopToastEnabled,
  );
  const clearNotificationFeedback = useNotificationsStore(
    (s) => s.clearFeedback,
  );
  const handleNotificationEvent = useNotificationsStore(
    (s) => s.handleDeviceEvent,
  );

  const batteryByDevice = useTelemetryStore((s) => s.batteryByDevice);
  const batteryConfigByDevice = useTelemetryStore(
    (s) => s.batteryConfigByDevice,
  );
  const connectivityByDevice = useTelemetryStore((s) => s.connectivityByDevice);
  const telemetryAlertsByDevice = useTelemetryStore((s) => s.alertsByDevice);
  const telemetryLoadingByDevice = useTelemetryStore((s) => s.loadingByDevice);
  const telemetrySavingConfigByDevice = useTelemetryStore(
    (s) => s.savingConfigByDevice,
  );
  const telemetryTogglingRadioByDevice = useTelemetryStore(
    (s) => s.togglingRadioByDevice,
  );
  const telemetryErrorByDevice = useTelemetryStore((s) => s.errorByDevice);
  const telemetryConfigFeedbackByDevice = useTelemetryStore(
    (s) => s.configFeedbackByDevice,
  );
  const telemetryRadioErrorByDevice = useTelemetryStore(
    (s) => s.radioErrorByDevice,
  );
  const loadTelemetry = useTelemetryStore((s) => s.loadTelemetry);
  const saveBatteryConfig = useTelemetryStore((s) => s.saveBatteryConfig);
  const toggleRadio = useTelemetryStore((s) => s.toggleRadio);
  const dismissTelemetryAlert = useTelemetryStore((s) => s.dismissAlert);
  const clearTelemetryConfigFeedback = useTelemetryStore(
    (s) => s.clearConfigFeedback,
  );
  const clearTelemetryRadioError = useTelemetryStore((s) => s.clearRadioError);
  const handleTelemetryEvent = useTelemetryStore((s) => s.handleDeviceEvent);

  const smsConversationsByDevice = useSmsStore((s) => s.conversationsByDevice);
  const smsConversationsHasMoreByDevice = useSmsStore(
    (s) => s.conversationsHasMoreByDevice,
  );
  const smsMessagesByDeviceThread = useSmsStore(
    (s) => s.messagesByDeviceThread,
  );
  const smsMessagesHasMoreByDeviceThread = useSmsStore(
    (s) => s.messagesHasMoreByDeviceThread,
  );
  const smsSubscriptionsByDevice = useSmsStore((s) => s.subscriptionsByDevice);
  const smsSelectedThreadByDevice = useSmsStore((s) => s.selectedThreadByDevice);
  const smsSearchQuery = useSmsStore((s) => s.searchQuery);
  const smsLoadingConversationsByDevice = useSmsStore(
    (s) => s.loadingConversationsByDevice,
  );
  const smsLoadingMessagesByDevice = useSmsStore(
    (s) => s.loadingMessagesByDevice,
  );
  const smsSendingByDevice = useSmsStore((s) => s.sendingByDevice);
  const smsErrorByDevice = useSmsStore((s) => s.errorByDevice);
  const smsSendFeedbackByDevice = useSmsStore((s) => s.sendFeedbackByDevice);
  const loadSmsInbox = useSmsStore((s) => s.loadInbox);
  const loadMoreSmsConversations = useSmsStore((s) => s.loadMoreConversations);
  const selectSmsThread = useSmsStore((s) => s.selectThread);
  const loadMoreSmsMessages = useSmsStore((s) => s.loadMoreMessages);
  const sendSmsMessage = useSmsStore((s) => s.sendMessage);
  const setSmsSearchQuery = useSmsStore((s) => s.setSearchQuery);
  const clearSmsFeedback = useSmsStore((s) => s.clearFeedback);
  const handleSmsEvent = useSmsStore((s) => s.handleDeviceEvent);

  const locLatestFixByDevice = useLocationStore((s) => s.latestFixByDevice);
  const locHistoryByDevice = useLocationStore((s) => s.historyByDevice);
  const locHistoryHasMoreByDevice = useLocationStore(
    (s) => s.historyHasMoreByDevice,
  );
  const locConfigByDevice = useLocationStore((s) => s.configByDevice);
  const locStateNoticeByDevice = useLocationStore((s) => s.stateNoticeByDevice);
  const locLoadingByDevice = useLocationStore((s) => s.loadingByDevice);
  const locFetchingCurrentByDevice = useLocationStore(
    (s) => s.fetchingCurrentByDevice,
  );
  const locSavingConfigByDevice = useLocationStore(
    (s) => s.savingConfigByDevice,
  );
  const locErrorByDevice = useLocationStore((s) => s.errorByDevice);
  const locFeedbackByDevice = useLocationStore((s) => s.feedbackByDevice);
  const loadLocation = useLocationStore((s) => s.loadLocation);
  const loadMoreLocationHistory = useLocationStore((s) => s.loadMoreHistory);
  const refreshCurrentLocation = useLocationStore(
    (s) => s.refreshCurrentLocation,
  );
  const saveLocationConfig = useLocationStore((s) => s.saveLocationConfig);
  const clearLocationFeedback = useLocationStore((s) => s.clearFeedback);
  const handleLocationEvent = useLocationStore((s) => s.handleDeviceEvent);

  const fileRootsByDevice = useFilesStore((s) => s.rootsByDevice);
  const fileActiveRootByDevice = useFilesStore((s) => s.activeRootByDevice);
  const fileCurrentPathByDevice = useFilesStore((s) => s.currentPathByDevice);
  const fileEntriesByDevice = useFilesStore((s) => s.entriesByDevice);
  const fileHasMoreByDevice = useFilesStore((s) => s.hasMoreByDevice);
  const fileSortMode = useFilesStore((s) => s.sortMode);
  const transfersById = useFilesStore((s) => s.transfersById);
  const sha256ByPath = useFilesStore((s) => s.sha256ByPath);
  const filesLoadingByDevice = useFilesStore((s) => s.loadingByDevice);
  const filesBusyActionByDevice = useFilesStore((s) => s.busyActionByDevice);
  const filesErrorByDevice = useFilesStore((s) => s.errorByDevice);
  const filesFeedbackByDevice = useFilesStore((s) => s.feedbackByDevice);
  const loadRootsAndBrowse = useFilesStore((s) => s.loadRootsAndBrowse);
  const selectFileRoot = useFilesStore((s) => s.selectRoot);
  const browseFilePath = useFilesStore((s) => s.browsePath);
  const loadMoreFileEntries = useFilesStore((s) => s.loadMoreEntries);
  const setFileSortMode = useFilesStore((s) => s.setSortMode);
  const createFileFolder = useFilesStore((s) => s.createFolder);
  const renameOrMoveFile = useFilesStore((s) => s.renameOrMove);
  const deleteFileEntry = useFilesStore((s) => s.deleteEntry);
  const computeFileChecksum = useFilesStore((s) => s.computeChecksum);
  const startFileUpload = useFilesStore((s) => s.startUpload);
  const startFileDownload = useFilesStore((s) => s.startDownload);
  const pauseFileTransfer = useFilesStore((s) => s.pauseTransfer);
  const resumeFileTransfer = useFilesStore((s) => s.resumeTransfer);
  const cancelFileTransfer = useFilesStore((s) => s.cancelTransfer);
  const handleTransferEvent = useFilesStore((s) => s.handleTransferEvent);
  const clearFilesFeedback = useFilesStore((s) => s.clearFeedback);

  const consoleCatalogByDevice = useConsoleStore((s) => s.catalogByDevice);
  const consoleJobsByDevice = useConsoleStore((s) => s.jobsByDevice);
  const consoleActiveJobIdByDevice = useConsoleStore(
    (s) => s.activeJobIdByDevice,
  );
  const consoleOutputByCommandId = useConsoleStore((s) => s.outputByCommandId);
  const consoleLoadingCatalogByDevice = useConsoleStore(
    (s) => s.loadingCatalogByDevice,
  );
  const consoleExecutingByDevice = useConsoleStore((s) => s.executingByDevice);
  const consoleCancelingByCommandId = useConsoleStore(
    (s) => s.cancelingByCommandId,
  );
  const consoleErrorByDevice = useConsoleStore((s) => s.errorByDevice);
  const loadCommandCatalog = useConsoleStore((s) => s.loadCatalog);
  const executeCommandTemplate = useConsoleStore((s) => s.executeTemplate);
  const executeRawShell = useConsoleStore((s) => s.executeShell);
  const cancelCommandJob = useConsoleStore((s) => s.cancelJob);
  const selectConsoleJob = useConsoleStore((s) => s.selectJob);
  const clearConsoleOutput = useConsoleStore((s) => s.clearOutput);
  const clearConsoleError = useConsoleStore((s) => s.clearError);
  const handleConsoleEvent = useConsoleStore((s) => s.handleDeviceEvent);

  useEffect(() => {
    const transport = getDesktopTransport();
    void loadProfiles();
    void transport.getHostDefaults().then(setHostDefaults);

    let unlistenDevices: (() => void) | null = null;
    let unlistenMirror: (() => void) | null = null;
    let unlistenTransfers: (() => void) | null = null;
    void transport
      .listenDeviceEvents((envelope) => {
        handleDeviceEvent(envelope);
        handleNotificationEvent(envelope);
        handleTelemetryEvent(envelope);
        handleSmsEvent(envelope);
        handleLocationEvent(envelope);
        handleConsoleEvent(envelope);
      })
      .then((fn) => {
        unlistenDevices = fn;
      });
    void transport.listenMirrorEvents(handleMirrorEvent).then((fn) => {
      unlistenMirror = fn;
    });
    void transport.listenTransferEvents(handleTransferEvent).then((fn) => {
      unlistenTransfers = fn;
    });
    return () => {
      if (unlistenDevices) unlistenDevices();
      if (unlistenMirror) unlistenMirror();
      if (unlistenTransfers) unlistenTransfers();
    };
  }, [
    loadProfiles,
    handleDeviceEvent,
    handleNotificationEvent,
    handleTelemetryEvent,
    handleSmsEvent,
    handleLocationEvent,
    handleConsoleEvent,
    handleMirrorEvent,
    handleTransferEvent,
  ]);

  const activeDevice =
    profiles.find((p) => p.device_id === selectedDeviceId) ?? null;

  useEffect(() => {
    if (!activeDevice || activeDevice.connection_state !== "connected") return;
    if (activeModule === SMS_FEATURE_ID) {
      void loadSmsInbox(activeDevice.device_id);
    } else if (activeModule === LOCATION_FEATURE_ID) {
      void loadLocation(activeDevice.device_id);
    } else if (activeModule === FILES_FEATURE_ID) {
      void loadRootsAndBrowse(activeDevice.device_id);
    } else if (activeModule === CONSOLE_FEATURE_ID) {
      void loadCommandCatalog(activeDevice.device_id);
    }
  }, [
    activeDevice?.device_id,
    activeDevice?.connection_state,
    activeModule,
    loadSmsInbox,
    loadLocation,
    loadRootsAndBrowse,
    loadCommandCatalog,
  ]);
  const activeAlerts = activeDevice
    ? (deviceAlerts[activeDevice.device_id] ?? [])
    : [];
  const activeBusy = activeDevice
    ? Boolean(busyDeviceIds[activeDevice.device_id])
    : false;
  const activeNavItem =
    NAV_MODULES.find((m) => m.id === activeModule) ?? NAV_MODULES[0];

  return (
    <div className="min-h-screen bg-synkro-bg text-slate-100 flex flex-col">
      <header className="border-b border-synkro-border bg-synkro-surface px-6 py-3.5 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="text-base font-semibold tracking-tight text-white">
            Synkro Desktop
          </h1>
          <p className="text-[11px] text-slate-400">
            Contract v{SYNKRO_CONTRACT_VERSION} · REST/WSS :
            {SYNKRO_DEFAULT_API_PORT} · {SYNKRO_SBSP_PROTOCOL.toUpperCase()} :
            {SYNKRO_DEFAULT_STREAM_PORT}
          </p>
        </div>

        {activeDevice ? (
          <ConnectionBadge
            connectionState={activeDevice.connection_state}
            rttMs={activeDevice.last_rtt_ms}
            status={activeDevice.last_status}
            capabilities={activeDevice.last_capabilities}
          />
        ) : (
          <span className="inline-flex items-center rounded-full border border-synkro-border bg-synkro-bg px-3 py-1 text-xs text-slate-400">
            No Device Selected
          </span>
        )}
      </header>

      <div className="flex-1 flex flex-col lg:flex-row">
        <aside className="w-full lg:w-72 border-b lg:border-b-0 lg:border-r border-synkro-border bg-synkro-surface/70 p-4 space-y-6">
          <DeviceSwitcher
            profiles={profiles}
            selectedDeviceId={selectedDeviceId}
            busyDeviceIds={busyDeviceIds}
            alerts={activeAlerts}
            onSelectDevice={selectDevice}
            onOpenPairing={openPairingWizard}
            onConnect={(id) => void connectDevice(id)}
            onDisconnect={(id) => void disconnectDevice(id)}
            onRefreshSnapshot={(id) => void refreshDeviceSnapshot(id)}
            onRevoke={(id) => void revokeDevice(id)}
            onRemoveLocalProfile={(id) => void removeLocalProfile(id)}
            onDismissAlert={(alertId) => {
              if (activeDevice) dismissAlert(activeDevice.device_id, alertId);
            }}
          />

          <nav className="space-y-1.5">
            <h2 className="text-xs font-semibold uppercase tracking-wider text-slate-400">
              Modules
            </h2>
            <ul className="space-y-1">
              {NAV_MODULES.map((mod) => {
                const cap =
                  mod.capabilityKey && activeDevice?.last_capabilities
                    ? activeDevice.last_capabilities.features[mod.capabilityKey]
                    : null;
                const dotColor = !cap
                  ? "bg-slate-600"
                  : cap.status === "available" && !cap.degraded
                    ? "bg-emerald-400"
                    : cap.status === "available"
                      ? "bg-amber-400"
                      : "bg-rose-400";
                const isSelected = activeModule === mod.id && !pairingOpen;

                return (
                  <li key={mod.id}>
                    <button
                      type="button"
                      onClick={() => {
                        if (pairingOpen) closePairingWizard();
                        setActiveModule(mod.id);
                      }}
                      className={`w-full flex items-center justify-between rounded-lg px-3 py-2 text-xs transition ${
                        isSelected
                          ? "bg-sky-500/15 text-sky-200 font-medium"
                          : "text-slate-300 hover:bg-synkro-bg/70"
                      }`}
                    >
                      <span className="flex items-center gap-2">
                        <span className={`h-2 w-2 rounded-full ${dotColor}`} />
                        {mod.label}
                      </span>
                      <span className="text-[10px] font-mono text-slate-500">
                        {mod.task}
                      </span>
                    </button>
                  </li>
                );
              })}
            </ul>
          </nav>
        </aside>

        <main className="flex-1 p-6 space-y-6 overflow-y-auto">
          {pairingOpen || !activeDevice ? (
            <div className="flex justify-center">
              <PairingWizard
                defaultClientName={hostDefaults.client_name}
                defaultClientOs={hostDefaults.client_os}
                stage={pairingStage}
                error={pairingError}
                lastHealthCheck={lastHealthCheck}
                onVerifyHealth={verifyDeviceHealth}
                onPair={pairDevice}
                onCancel={activeDevice ? closePairingWizard : undefined}
              />
            </div>
          ) : activeModule === DEVICES_FEATURE_ID ? (
            <div className="space-y-5 max-w-6xl">
              <section className="rounded-xl border border-synkro-border bg-synkro-surface p-5 flex flex-wrap items-center justify-between gap-4">
                <div>
                  <h2 className="text-base font-semibold text-white">
                    {activeDevice.device_name}
                  </h2>
                  <p className="mt-1 text-xs font-mono text-slate-400">
                    {activeDevice.tailscale_host} · SPKI{" "}
                    {activeDevice.spki_sha256_pin.slice(0, 24)}… · Seq{" "}
                    {activeDevice.last_seen_seq ?? "—"}
                  </p>
                </div>
                <button
                  type="button"
                  onClick={openPairingWizard}
                  className="rounded-lg border border-synkro-border bg-synkro-bg px-3 py-1.5 text-xs font-medium text-slate-200 hover:border-sky-500/50"
                >
                  Pair Another Device
                </button>
              </section>

              <CapabilityBanner
                capabilities={activeDevice.last_capabilities}
                refreshing={activeBusy}
                onRefresh={() => void refreshDeviceSnapshot(activeDevice.device_id)}
              />
            </div>
          ) : activeModule === SCREEN_CONTROLS_FEATURE_ID ? (
            <ScreenMirrorPanel
              key={activeDevice.device_id}
              awaitingConsent={awaitingConsent}
              recovering={recovering}
              inputCapabilities={inputCapabilities}
              quality={quality}
              onApplyQuality={applyQuality}
              onSendText={sendText}
              device={activeDevice}
              activeDeviceId={mirrorActiveDeviceId}
              activeSession={activeDevice.device_id === mirrorActiveDeviceId ? mirrorActiveSession : null}
              isRunning={mirrorIsRunning}
              busy={mirrorBusy}
              turnScreenOff={mirrorTurnScreenOff}
              telemetry={activeDevice.device_id === mirrorActiveDeviceId ? mirrorTelemetry : null}
              receivedClipboard={activeDevice.device_id === mirrorActiveDeviceId ? mirrorReceivedClipboard : null}
              statusMessage={mirrorStatusMessage}
              error={mirrorError}
              onStartMirror={(deviceId, req) => {
                void startMirror(deviceId, req).catch(() => {});
              }}
              onStopMirror={() => {
                void stopMirror().catch(() => {});
              }}
              onGlobalAction={(actionId) => {
                void sendMirrorGlobalAction(actionId);
              }}
              onPushClipboard={(text, pasteImmediately) => {
                void pushMirrorClipboard(text, pasteImmediately);
              }}
              onRequestKeyframe={() => {
                void requestMirrorKeyframe();
              }}
              onToggleScreenOff={() => {
                void toggleMirrorScreenOff();
              }}
              onClearError={clearMirrorError}
            />
          ) : activeModule === NOTIFICATIONS_FEATURE_ID ? (
            <NotificationCenterPanel
              key={activeDevice.device_id}
              device={activeDevice}
              items={notificationsByDevice[activeDevice.device_id] ?? []}
              icons={notificationIconsByDevice[activeDevice.device_id] ?? {}}
              loading={Boolean(
                notificationsLoadingByDevice[activeDevice.device_id],
              )}
              error={notificationsErrorByDevice[activeDevice.device_id] ?? null}
              busyKeys={notificationBusyKeys}
              actionFeedback={notificationFeedback}
              includeOngoing={notificationIncludeOngoing}
              searchQuery={notificationSearchQuery}
              appFilter={notificationAppFilter}
              desktopToastEnabled={desktopToastEnabled}
              desktopToastNote={desktopToastNote}
              onRefresh={() => {
                void loadNotifications(activeDevice.device_id);
              }}
              onDismiss={(key) => {
                void dismissNotification(activeDevice.device_id, key);
              }}
              onDismissAll={() => {
                void dismissAllNotifications(activeDevice.device_id);
              }}
              onInvokeAction={(key, actionId, replyText) =>
                invokeNotificationAction(
                  activeDevice.device_id,
                  key,
                  actionId,
                  replyText,
                )
              }
              onIncludeOngoingChange={(value) => {
                setNotificationIncludeOngoing(activeDevice.device_id, value);
              }}
              onSearchQueryChange={setNotificationSearchQuery}
              onAppFilterChange={setNotificationAppFilter}
              onDesktopToastChange={(enabled) => {
                void setDesktopToastEnabled(enabled);
              }}
              onClearFeedback={clearNotificationFeedback}
            />
          ) : activeModule === TELEMETRY_FEATURE_ID ? (
            <TelemetryPanel
              key={activeDevice.device_id}
              device={activeDevice}
              battery={batteryByDevice[activeDevice.device_id] ?? null}
              batteryConfig={
                batteryConfigByDevice[activeDevice.device_id] ?? null
              }
              connectivity={
                connectivityByDevice[activeDevice.device_id] ?? null
              }
              alerts={telemetryAlertsByDevice[activeDevice.device_id] ?? []}
              loading={Boolean(
                telemetryLoadingByDevice[activeDevice.device_id],
              )}
              savingConfig={Boolean(
                telemetrySavingConfigByDevice[activeDevice.device_id],
              )}
              togglingRadio={
                telemetryTogglingRadioByDevice[activeDevice.device_id] ?? null
              }
              error={telemetryErrorByDevice[activeDevice.device_id] ?? null}
              configFeedback={
                telemetryConfigFeedbackByDevice[activeDevice.device_id] ?? null
              }
              radioError={
                telemetryRadioErrorByDevice[activeDevice.device_id] ?? null
              }
              onRefresh={() => {
                void loadTelemetry(activeDevice.device_id);
              }}
              onSaveBatteryConfig={(cfg) =>
                saveBatteryConfig(activeDevice.device_id, cfg)
              }
              onToggleRadio={(req) => toggleRadio(activeDevice.device_id, req)}
              onDismissAlert={(alertId) => {
                dismissTelemetryAlert(activeDevice.device_id, alertId);
              }}
              onClearConfigFeedback={() => {
                clearTelemetryConfigFeedback(activeDevice.device_id);
              }}
              onClearRadioError={() => {
                clearTelemetryRadioError(activeDevice.device_id);
              }}
            />
          ) : activeModule === SMS_FEATURE_ID ? (
            (() => {
              const selectedThreadId =
                smsSelectedThreadByDevice[activeDevice.device_id] ?? null;
              const threadMessages = selectedThreadId
                ? (smsMessagesByDeviceThread[activeDevice.device_id]?.[
                    selectedThreadId
                  ] ?? [])
                : [];
              const threadHasMore = selectedThreadId
                ? Boolean(
                    smsMessagesHasMoreByDeviceThread[activeDevice.device_id]?.[
                      selectedThreadId
                    ],
                  )
                : false;
              return (
                <SmsPanel
                  key={activeDevice.device_id}
                  device={activeDevice}
                  conversations={
                    smsConversationsByDevice[activeDevice.device_id] ?? []
                  }
                  conversationsHasMore={Boolean(
                    smsConversationsHasMoreByDevice[activeDevice.device_id],
                  )}
                  selectedThreadId={selectedThreadId}
                  messages={threadMessages}
                  messagesHasMore={threadHasMore}
                  subscriptions={
                    smsSubscriptionsByDevice[activeDevice.device_id] ?? []
                  }
                  searchQuery={smsSearchQuery}
                  loadingConversations={Boolean(
                    smsLoadingConversationsByDevice[activeDevice.device_id],
                  )}
                  loadingMessages={Boolean(
                    smsLoadingMessagesByDevice[activeDevice.device_id],
                  )}
                  sending={Boolean(smsSendingByDevice[activeDevice.device_id])}
                  error={smsErrorByDevice[activeDevice.device_id] ?? null}
                  sendFeedback={
                    smsSendFeedbackByDevice[activeDevice.device_id] ?? null
                  }
                  onRefresh={() => {
                    void loadSmsInbox(activeDevice.device_id);
                  }}
                  onLoadMoreConversations={() => {
                    void loadMoreSmsConversations(activeDevice.device_id);
                  }}
                  onSelectThread={(tid) => {
                    void selectSmsThread(activeDevice.device_id, tid);
                  }}
                  onLoadMoreMessages={(tid) => {
                    void loadMoreSmsMessages(activeDevice.device_id, tid);
                  }}
                  onSendMessage={(recipient, body, subId, tid) =>
                    sendSmsMessage(
                      activeDevice.device_id,
                      recipient,
                      body,
                      subId,
                      tid,
                    )
                  }
                  onSearchChange={setSmsSearchQuery}
                  onClearFeedback={() => {
                    clearSmsFeedback(activeDevice.device_id);
                  }}
                />
              );
            })()
          ) : activeModule === LOCATION_FEATURE_ID ? (
            <LocationPanel
              key={activeDevice.device_id}
              device={activeDevice}
              latestFix={locLatestFixByDevice[activeDevice.device_id] ?? null}
              history={locHistoryByDevice[activeDevice.device_id] ?? []}
              historyHasMore={Boolean(
                locHistoryHasMoreByDevice[activeDevice.device_id],
              )}
              config={locConfigByDevice[activeDevice.device_id] ?? null}
              stateNotice={
                locStateNoticeByDevice[activeDevice.device_id] ?? null
              }
              loading={Boolean(locLoadingByDevice[activeDevice.device_id])}
              fetchingCurrent={Boolean(
                locFetchingCurrentByDevice[activeDevice.device_id],
              )}
              savingConfig={Boolean(
                locSavingConfigByDevice[activeDevice.device_id],
              )}
              error={locErrorByDevice[activeDevice.device_id] ?? null}
              feedback={locFeedbackByDevice[activeDevice.device_id] ?? null}
              onRefreshAll={() => {
                void loadLocation(activeDevice.device_id);
              }}
              onFetchCurrent={(acc) =>
                refreshCurrentLocation(activeDevice.device_id, acc)
              }
              onSaveConfig={(req) =>
                saveLocationConfig(activeDevice.device_id, req)
              }
              onLoadMoreHistory={() => {
                void loadMoreLocationHistory(activeDevice.device_id);
              }}
              onClearFeedback={() => {
                clearLocationFeedback(activeDevice.device_id);
              }}
            />
          ) : activeModule === FILES_FEATURE_ID ? (
            <FileExplorerPanel
              deviceId={activeDevice.device_id}
              deviceName={activeDevice.device_name}
              connected={activeDevice.connection_state === "connected"}
              roots={fileRootsByDevice[activeDevice.device_id] ?? []}
              activeRootId={fileActiveRootByDevice[activeDevice.device_id] ?? ""}
              currentPath={fileCurrentPathByDevice[activeDevice.device_id] ?? "/"}
              entries={fileEntriesByDevice[activeDevice.device_id] ?? []}
              hasMore={Boolean(fileHasMoreByDevice[activeDevice.device_id])}
              sortMode={fileSortMode}
              transfers={Object.values(transfersById)
                .filter((t) => t.device_id === activeDevice.device_id)
                .sort((a, b) => b.created_at_ms - a.created_at_ms)}
              sha256ByPath={sha256ByPath}
              loading={Boolean(filesLoadingByDevice[activeDevice.device_id])}
              busyAction={Boolean(filesBusyActionByDevice[activeDevice.device_id])}
              error={filesErrorByDevice[activeDevice.device_id] ?? null}
              feedback={filesFeedbackByDevice[activeDevice.device_id] ?? null}
              onRefreshRoots={() => {
                void loadRootsAndBrowse(activeDevice.device_id);
              }}
              onSelectRoot={(rootId) => {
                void selectFileRoot(activeDevice.device_id, rootId);
              }}
              onNavigate={(remotePath) => {
                const rootId = fileActiveRootByDevice[activeDevice.device_id];
                if (rootId) {
                  void browseFilePath(activeDevice.device_id, rootId, remotePath);
                }
              }}
              onLoadMore={() => {
                void loadMoreFileEntries(activeDevice.device_id);
              }}
              onSortChange={(sort) => {
                void setFileSortMode(activeDevice.device_id, sort);
              }}
              onCreateFolder={(name) => {
                void createFileFolder(activeDevice.device_id, name);
              }}
              onRenameOrMove={(src, dest) => {
                void renameOrMoveFile(activeDevice.device_id, src, dest, false);
              }}
              onDelete={(remotePath, recursive) => {
                void deleteFileEntry(activeDevice.device_id, remotePath, recursive);
              }}
              onComputeChecksum={(remotePath) => {
                void computeFileChecksum(activeDevice.device_id, remotePath);
              }}
              onUpload={(localPath, remotePath, overwrite) => {
                void startFileUpload(
                  activeDevice.device_id,
                  localPath,
                  remotePath,
                  overwrite,
                );
              }}
              onDownload={(remotePath, localPath) => {
                void startFileDownload(activeDevice.device_id, remotePath, localPath);
              }}
              onPauseTransfer={(transferId) => {
                void pauseFileTransfer(transferId);
              }}
              onResumeTransfer={(transferId) => {
                void resumeFileTransfer(transferId);
              }}
              onCancelTransfer={(transferId) => {
                void cancelFileTransfer(transferId);
              }}
              onDismissFeedback={() => {
                clearFilesFeedback(activeDevice.device_id);
              }}
            />
          ) : activeModule === CONSOLE_FEATURE_ID ? (
            (() => {
              const jobs = consoleJobsByDevice[activeDevice.device_id] ?? [];
              const activeJobId =
                consoleActiveJobIdByDevice[activeDevice.device_id] ??
                jobs[0]?.command_id ??
                null;
              return (
                <ConsolePanel
                  deviceName={activeDevice.device_name}
                  connected={activeDevice.connection_state === "connected"}
                  catalog={consoleCatalogByDevice[activeDevice.device_id] ?? null}
                  jobs={jobs}
                  activeJobId={activeJobId}
                  activeOutputChunks={
                    activeJobId ? (consoleOutputByCommandId[activeJobId] ?? []) : []
                  }
                  loadingCatalog={Boolean(
                    consoleLoadingCatalogByDevice[activeDevice.device_id],
                  )}
                  executing={Boolean(
                    consoleExecutingByDevice[activeDevice.device_id],
                  )}
                  cancelingActive={Boolean(
                    activeJobId && consoleCancelingByCommandId[activeJobId],
                  )}
                  error={consoleErrorByDevice[activeDevice.device_id] ?? null}
                  onRefreshCatalog={() => {
                    void loadCommandCatalog(activeDevice.device_id);
                  }}
                  onExecuteTemplate={(templateId, args, streamOutput) => {
                    void executeCommandTemplate(
                      activeDevice.device_id,
                      templateId,
                      args,
                      { streamOutput },
                    );
                  }}
                  onExecuteShell={(cmd, streamOutput) => {
                    void executeRawShell(activeDevice.device_id, cmd, {
                      streamOutput,
                    });
                  }}
                  onCancelJob={(commandId) => {
                    void cancelCommandJob(activeDevice.device_id, commandId);
                  }}
                  onSelectJob={(commandId) => {
                    selectConsoleJob(activeDevice.device_id, commandId);
                  }}
                  onClearOutput={(commandId) => {
                    clearConsoleOutput(commandId);
                  }}
                  onDismissError={() => {
                    clearConsoleError(activeDevice.device_id);
                  }}
                />
              );
            })()
          ) : (
            <section className="rounded-xl border border-synkro-border bg-synkro-surface p-6 max-w-3xl space-y-3">
              <h2 className="text-base font-semibold text-white">
                {activeNavItem?.label}
              </h2>
              <p className="text-xs text-slate-400">
                Select a connected device module from the sidebar.
              </p>
            </section>
          )}
        </main>
      </div>
    </div>
  );
}

export default App;
