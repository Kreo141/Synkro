import { useEffect, useState } from "react";
import {
  SYNKRO_CONTRACT_VERSION,
  SYNKRO_DEFAULT_API_PORT,
  SYNKRO_DEFAULT_STREAM_PORT,
  SYNKRO_SBSP_PROTOCOL,
  type FeatureCapabilitiesMap,
} from "./contracts/v1.ts";
import { CONSOLE_FEATURE_ID } from "./features/console/index.ts";
import {
  CapabilityBanner,
  ConnectionBadge,
  DEVICES_FEATURE_ID,
  DeviceSwitcher,
  PairingWizard,
  useDevicesStore,
} from "./features/devices/index.ts";
import { FILES_FEATURE_ID } from "./features/files/index.ts";
import { LOCATION_FEATURE_ID } from "./features/location/index.ts";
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
import { SMS_FEATURE_ID } from "./features/sms/index.ts";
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

  useEffect(() => {
    const transport = getDesktopTransport();
    void loadProfiles();
    void transport.getHostDefaults().then(setHostDefaults);

    let unlistenDevices: (() => void) | null = null;
    let unlistenMirror: (() => void) | null = null;
    void transport
      .listenDeviceEvents((envelope) => {
        handleDeviceEvent(envelope);
        handleNotificationEvent(envelope);
        handleTelemetryEvent(envelope);
      })
      .then((fn) => {
        unlistenDevices = fn;
      });
    void transport.listenMirrorEvents(handleMirrorEvent).then((fn) => {
      unlistenMirror = fn;
    });
    return () => {
      if (unlistenDevices) unlistenDevices();
      if (unlistenMirror) unlistenMirror();
    };
  }, [
    loadProfiles,
    handleDeviceEvent,
    handleNotificationEvent,
    handleTelemetryEvent,
    handleMirrorEvent,
  ]);

  const activeDevice =
    profiles.find((p) => p.device_id === selectedDeviceId) ?? null;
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
          ) : (
            <section className="rounded-xl border border-synkro-border bg-synkro-surface p-6 max-w-3xl space-y-3">
              <h2 className="text-base font-semibold text-white">
                {activeNavItem?.label}
              </h2>
              <p className="text-xs text-slate-400">
                Scheduled in Milestone task <code>{activeNavItem?.task}</code>.
                Live device capability state is already wired from{" "}
                <code>GET /api/v1/capabilities</code> and WebSocket{" "}
                <code>capability.changed</code>.
              </p>
              {activeNavItem?.capabilityKey &&
                activeDevice.last_capabilities && (
                  <div className="rounded-lg border border-synkro-border bg-synkro-bg p-3.5 text-xs space-y-1.5">
                    <div>
                      <span className="text-slate-400">Current status: </span>
                      <span className="font-mono text-sky-300">
                        {
                          activeDevice.last_capabilities.features[
                            activeNavItem.capabilityKey
                          ].status
                        }
                      </span>
                    </div>
                    {activeDevice.last_capabilities.features[
                      activeNavItem.capabilityKey
                    ].remediation && (
                      <div className="text-amber-300">
                        {
                          activeDevice.last_capabilities.features[
                            activeNavItem.capabilityKey
                          ].remediation
                        }
                      </div>
                    )}
                  </div>
                )}
            </section>
          )}
        </main>
      </div>
    </div>
  );
}

export default App;
