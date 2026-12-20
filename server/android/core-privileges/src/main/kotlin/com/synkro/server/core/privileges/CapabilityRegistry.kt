package com.synkro.server.core.privileges

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.server.contract.CapabilitiesSnapshot
import com.synkro.server.core.server.contract.CapabilityEntry
import com.synkro.server.core.server.contract.FeatureCapabilities
import com.synkro.server.core.server.contract.FeatureStatus
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.http.CapabilitiesProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Authoritative runtime capability registry combining Shizuku privilege state, Android
 * permission probes, and owner master switches into canonical `CapabilitiesSnapshot`
 * payloads and live `capability.changed` WebSocket events (Task S-06).
 */
interface CapabilityRegistry : CapabilitiesProvider {
    val capabilities: StateFlow<CapabilitiesSnapshot>

    fun snapshot(): CapabilitiesSnapshot

    override fun getCapabilities(): CapabilitiesSnapshot = snapshot()

    suspend fun refreshAndNotify(): CapabilitiesSnapshot

    fun startObserving(scope: CoroutineScope)
}

class DefaultCapabilityRegistry(
    private val shizukuStateManager: ShizukuStateManager,
    private val permissionProbe: PermissionProbe,
    private val ownerSwitches: OwnerMasterSwitchesStore,
    private val eventBus: SynkroEventBus,
    private val clock: Clock = Clock.systemUTC(),
) : CapabilityRegistry {

    private data class SemanticState(
        val shizukuActive: Boolean,
        val shizukuAuthorized: Boolean,
        val features: FeatureCapabilities,
    )

    private val lock = Any()
    private val observing = AtomicBoolean(false)
    private var lastSemanticState: SemanticState

    private val _capabilities: MutableStateFlow<CapabilitiesSnapshot>
    override val capabilities: StateFlow<CapabilitiesSnapshot>
        get() = _capabilities.asStateFlow()

    init {
        val initial = computeSnapshot()
        lastSemanticState = initial.toSemanticState()
        _capabilities = MutableStateFlow(initial)
    }

    override fun snapshot(): CapabilitiesSnapshot {
        val latest = computeSnapshot()
        synchronized(lock) {
            _capabilities.value = latest
        }
        return latest
    }

    override suspend fun refreshAndNotify(): CapabilitiesSnapshot {
        val latest = computeSnapshot()
        val shouldPublish = synchronized(lock) {
            _capabilities.value = latest
            val nextSemantic = latest.toSemanticState()
            if (nextSemantic != lastSemanticState) {
                lastSemanticState = nextSemantic
                true
            } else {
                false
            }
        }

        if (shouldPublish) {
            val payload = SynkroJson.instance.encodeToJsonElement(latest).jsonObject
            eventBus.publish(
                type = WsEventTypes.CAPABILITY_CHANGED,
                topic = WsTopic.CAPABILITIES,
                payload = payload,
            )
        }
        return latest
    }

    override fun startObserving(scope: CoroutineScope) {
        if (!observing.compareAndSet(false, true)) {
            return
        }
        scope.coroutineContext.job.invokeOnCompletion { observing.set(false) }
        scope.launch {
            AccessibilityBinding.service.collect { refreshAndNotify() }
        }
        scope.launch {
            NotificationListenerBinding.service.collect { refreshAndNotify() }
        }
        scope.launch {
            shizukuStateManager.state.collect {
                refreshAndNotify()
            }
        }
        scope.launch {
            ownerSwitches.switches.collect {
                refreshAndNotify()
            }
        }
    }

    private fun computeSnapshot(): CapabilitiesSnapshot {
        val shizuku = shizukuStateManager.state.value
        val perms = permissionProbe.probe()
        val switches = ownerSwitches.current()
        val shizukuReady = shizuku.binderActive && shizuku.authorized

        val screenStream = evaluateScreenStream(switches, shizukuReady, perms)
        val screenInput = evaluateScreenInput(switches, shizukuReady, perms)
        val notifications = evaluateNotifications(switches, perms)
        val sms = evaluateSms(switches, perms)
        val commands = evaluateCommands(switches, shizukuReady)
        val location = evaluateLocation(switches, perms)
        val files = evaluateFiles(switches, perms)
        val connectivity = evaluateConnectivity(switches, shizukuReady)
        val battery = evaluateBattery(perms)

        return CapabilitiesSnapshot(
            updatedAt = DateTimeFormatter.ISO_INSTANT.format(clock.instant()),
            shizukuActive = shizuku.binderActive,
            shizukuAuthorized = shizuku.authorized,
            features = FeatureCapabilities(
                screenStream = screenStream,
                screenInput = screenInput,
                notifications = notifications,
                sms = sms,
                commands = commands,
                location = location,
                files = files,
                connectivity = connectivity,
                battery = battery,
            ),
        )
    }

    private fun evaluateScreenStream(
        switches: OwnerSwitchesSnapshot,
        shizukuReady: Boolean,
        perms: PermissionSnapshot,
    ): CapabilityEntry {
        if (!switches.screenStream) {
            return CapabilityEntry(
                status = FeatureStatus.DISABLED_BY_OWNER,
                degraded = false,
                details = buildJsonObject { put("backend", "disabled") },
                remediation = "Enable 'Screen Streaming' in Synkro on Android.",
            )
        }
        // scrcpy selects its own system encoder. App-process probes only govern MediaProjection.
        val codecs = if (shizukuReady) setOf("h264", "h265") else perms.projectionCodecs
        val status = when {
            codecs.isEmpty() -> FeatureStatus.UNSUPPORTED_ON_OS
            !shizukuReady && !perms.canNotifyScreenConsent -> FeatureStatus.PERMISSION_REQUIRED
            else -> FeatureStatus.AVAILABLE
        }
        return CapabilityEntry(
            status = status,
            degraded = !shizukuReady,
            details = buildJsonObject {
                put("backend", if (shizukuReady) "shizuku_scrcpy" else "media_projection")
                put("supported_codecs", buildJsonArray {
                    codecs.forEach { add(JsonPrimitive(it)) }
                })
                if (!shizukuReady) put("requires_consent_each_session", true)
            },
            remediation = when {
                status == FeatureStatus.UNSUPPORTED_ON_OS -> "No hardware H.264 or H.265 surface encoder detected."
                status == FeatureStatus.PERMISSION_REQUIRED ->
                    "Allow Synkro notifications and its screen consent channel on Android, then retry."
                !shizukuReady -> "Tap the Synkro notification on Android and approve screen sharing for each session."
                else -> null
            },
        )
    }

    private fun evaluateScreenInput(
        switches: OwnerSwitchesSnapshot,
        shizukuReady: Boolean,
        perms: PermissionSnapshot,
    ): CapabilityEntry {
        if (!switches.screenInput) {
            return CapabilityEntry(
                status = FeatureStatus.DISABLED_BY_OWNER,
                degraded = false,
                details = buildJsonObject {
                    put("can_inject_keycodes", false)
                    put("can_inject_touch", false)
                },
                remediation = "Enable 'Remote Input' in Synkro on Android (currently View-Only Mode).",
            )
        }
        if (shizukuReady) {
            return CapabilityEntry(
                status = FeatureStatus.AVAILABLE,
                degraded = false,
                details = buildJsonObject {
                    put("can_inject_keycodes", true)
                    put("can_inject_touch", true)
                    put("backend", "shizuku_scrcpy")
                },
                remediation = null,
            )
        }
        if (perms.accessibilityServiceEnabled) {
            return CapabilityEntry(
                status = FeatureStatus.AVAILABLE,
                degraded = true,
                details = buildJsonObject {
                    put("can_inject_keycodes", false)
                    put("can_inject_touch", true)
                    put("backend", "accessibility")
                },
                remediation = "Accessibility supports gestures, navigation and best-effort text in focused editable fields. Authorize Shizuku for raw keys and clipboard sync.",
            )
        }
        val restrictedHint = if (perms.isAndroid13OrHigher) {
            " On Android 13+ sideloaded builds, open App Info -> menu -> 'Allow restricted settings' first."
        } else {
            ""
        }
        return CapabilityEntry(
            status = FeatureStatus.PERMISSION_REQUIRED,
            degraded = true,
            details = buildJsonObject {
                put("can_inject_keycodes", false)
                put("can_inject_touch", false)
                put("restricted_setting_hint", perms.isAndroid13OrHigher)
            },
            remediation = "Authorize Shizuku or enable Synkro Accessibility Service in Android Settings.$restrictedHint",
        )
    }

    private fun evaluateNotifications(
        switches: OwnerSwitchesSnapshot,
        perms: PermissionSnapshot,
    ): CapabilityEntry {
        if (!switches.notifications) {
            return CapabilityEntry(
                status = FeatureStatus.DISABLED_BY_OWNER,
                degraded = false,
                details = buildJsonObject {
                    put("can_dismiss", false)
                    put("can_reply", false)
                },
                remediation = "Enable 'Notifications' in Synkro on Android.",
            )
        }
        if (perms.notificationListenerEnabled) {
            val a15OtpNote = perms.apiLevel >= 35
            return CapabilityEntry(
                status = FeatureStatus.AVAILABLE,
                degraded = a15OtpNote,
                details = buildJsonObject {
                    put("can_dismiss", true)
                    put("can_reply", true)
                    put("sensitive_otp_redaction_possible", a15OtpNote)
                },
                remediation = if (a15OtpNote) {
                    "Android 15+ may redact sensitive OTP notifications for sideloaded listeners."
                } else {
                    null
                },
            )
        }
        val restrictedHint = if (perms.isAndroid13OrHigher) {
            " On Android 13+ sideloaded builds, open App Info -> menu -> 'Allow restricted settings' first."
        } else {
            ""
        }
        return CapabilityEntry(
            status = FeatureStatus.PERMISSION_REQUIRED,
            degraded = false,
            details = buildJsonObject {
                put("can_dismiss", false)
                put("can_reply", false)
                put("restricted_setting_hint", perms.isAndroid13OrHigher)
            },
            remediation = "Open Synkro on Android -> Setup -> Notification Access.$restrictedHint",
        )
    }

    private fun evaluateSms(
        switches: OwnerSwitchesSnapshot,
        perms: PermissionSnapshot,
    ): CapabilityEntry {
        if (!switches.smsRead && !switches.smsSend) {
            return CapabilityEntry(
                status = FeatureStatus.DISABLED_BY_OWNER,
                degraded = false,
                details = buildJsonObject {
                    put("can_read", false)
                    put("can_send", false)
                    put("can_delete", false)
                    put("can_mark_read", false)
                },
                remediation = "Enable 'SMS Read' or 'SMS Send' in Synkro on Android.",
            )
        }
        val canRead = switches.smsRead && perms.smsReadGranted
        val canSend = switches.smsSend && perms.smsSendGranted
        if (canRead || canSend) {
            val missingPartial = (switches.smsRead && !perms.smsReadGranted) ||
                (switches.smsSend && !perms.smsSendGranted)
            val degraded = !perms.isDefaultSmsApp || missingPartial
            val remediation = when {
                missingPartial -> "Grant remaining SMS runtime permissions in Android App Info."
                !perms.isDefaultSmsApp -> "Deleting or marking SMS read requires the Default SMS App role."
                else -> null
            }
            return CapabilityEntry(
                status = FeatureStatus.AVAILABLE,
                degraded = degraded,
                details = buildJsonObject {
                    put("can_read", canRead)
                    put("can_send", canSend)
                    put("can_delete", perms.isDefaultSmsApp)
                    put("can_mark_read", perms.isDefaultSmsApp)
                },
                remediation = remediation,
            )
        }
        val restrictedHint = if (perms.isAndroid13OrHigher) {
            " On Android 13+ sideloaded builds, unlock 'Allow restricted settings' in App Info before granting SMS permissions."
        } else {
            ""
        }
        return CapabilityEntry(
            status = FeatureStatus.PERMISSION_REQUIRED,
            degraded = false,
            details = buildJsonObject {
                put("can_read", false)
                put("can_send", false)
                put("can_delete", false)
                put("can_mark_read", false)
                put("restricted_setting_hint", perms.isAndroid13OrHigher)
            },
            remediation = "Grant READ_SMS and SEND_SMS permissions in Synkro on Android.$restrictedHint",
        )
    }

    private fun evaluateCommands(
        switches: OwnerSwitchesSnapshot,
        shizukuReady: Boolean,
    ): CapabilityEntry {
        val anyEnabled = switches.commandsReadonly ||
            switches.commandsMutating ||
            switches.commandsArbitraryShell
        val details = buildJsonObject {
            put("readonly_enabled", switches.commandsReadonly)
            put("mutating_enabled", switches.commandsMutating)
            put("arbitrary_shell_enabled", switches.commandsArbitraryShell)
        }
        if (!anyEnabled) {
            return CapabilityEntry(
                status = FeatureStatus.DISABLED_BY_OWNER,
                degraded = false,
                details = details,
                remediation = "Enable at least Read-Only Diagnostics in Synkro on Android.",
            )
        }
        if (!shizukuReady) {
            return CapabilityEntry(
                status = FeatureStatus.PRIVILEGE_REQUIRED,
                degraded = false,
                details = details,
                remediation = "Start Shizuku via Wireless Debugging and authorize Synkro to execute remote diagnostic commands.",
            )
        }
        return CapabilityEntry(
            status = FeatureStatus.AVAILABLE,
            degraded = false,
            details = details,
            remediation = null,
        )
    }

    private fun evaluateLocation(
        switches: OwnerSwitchesSnapshot,
        perms: PermissionSnapshot,
    ): CapabilityEntry {
        if (!switches.location) {
            return CapabilityEntry(
                status = FeatureStatus.DISABLED_BY_OWNER,
                degraded = false,
                details = buildJsonObject {
                    put("engine", "framework_location_manager")
                    put("background_granted", false)
                },
                remediation = "Enable 'Location Monitoring' in Synkro on Android.",
            )
        }
        if (!perms.fineLocationGranted) {
            return CapabilityEntry(
                status = FeatureStatus.PERMISSION_REQUIRED,
                degraded = false,
                details = buildJsonObject {
                    put("engine", "framework_location_manager")
                    put("background_granted", false)
                },
                remediation = "Grant Fine Location permission in Synkro on Android.",
            )
        }
        return CapabilityEntry(
            status = FeatureStatus.AVAILABLE,
            degraded = !perms.backgroundLocationGranted,
            details = buildJsonObject {
                put("engine", "framework_location_manager")
                put("background_granted", perms.backgroundLocationGranted)
            },
            remediation = if (!perms.backgroundLocationGranted) {
                "Grant 'Allow all the time' location access to enable periodic background monitoring."
            } else {
                null
            },
        )
    }

    private fun evaluateFiles(
        switches: OwnerSwitchesSnapshot,
        perms: PermissionSnapshot,
    ): CapabilityEntry {
        val restrictedPaths = buildJsonArray {
            add(JsonPrimitive("/Android/data"))
            add(JsonPrimitive("/Android/obb"))
        }
        if (!switches.filesRead && !switches.filesWrite) {
            return CapabilityEntry(
                status = FeatureStatus.DISABLED_BY_OWNER,
                degraded = false,
                details = buildJsonObject {
                    put("access_mode", "disabled")
                    put("restricted_paths", restrictedPaths)
                },
                remediation = "Enable 'Files Read' or 'Files Write' in Synkro on Android.",
            )
        }
        if (perms.allFilesAccessGranted) {
            return CapabilityEntry(
                status = FeatureStatus.AVAILABLE,
                degraded = false,
                details = buildJsonObject {
                    put("access_mode", "all_files")
                    put("can_read", switches.filesRead)
                    put("can_write", switches.filesWrite)
                    put("restricted_paths", restrictedPaths)
                },
                remediation = null,
            )
        }
        if (perms.legacyStorageGranted) {
            return CapabilityEntry(
                status = FeatureStatus.AVAILABLE,
                degraded = perms.apiLevel >= 30,
                details = buildJsonObject {
                    put("access_mode", "legacy")
                    put("can_read", switches.filesRead)
                    put("can_write", switches.filesWrite)
                    put("restricted_paths", restrictedPaths)
                },
                remediation = if (perms.apiLevel >= 30) {
                    "Grant 'All files access' in Android Settings for full shared storage access."
                } else {
                    null
                },
            )
        }
        return CapabilityEntry(
            status = FeatureStatus.PERMISSION_REQUIRED,
            degraded = false,
            details = buildJsonObject {
                put("access_mode", "none")
                put("can_read", false)
                put("can_write", false)
                put("restricted_paths", restrictedPaths)
            },
            remediation = "Open Synkro on Android -> Setup -> All Files Access to grant shared storage access.",
        )
    }

    private fun evaluateConnectivity(
        switches: OwnerSwitchesSnapshot,
        shizukuReady: Boolean,
    ): CapabilityEntry {
        val radioToggleReady = switches.connectivityRadioToggle && shizukuReady
        val remediation = if (switches.connectivityRadioToggle && !shizukuReady) {
            "Radio toggle switch is enabled but requires active authorized Shizuku privilege."
        } else {
            null
        }
        return CapabilityEntry(
            status = FeatureStatus.AVAILABLE,
            degraded = switches.connectivityRadioToggle && !shizukuReady,
            details = buildJsonObject {
                put("radio_toggle_enabled", radioToggleReady)
            },
            remediation = remediation,
        )
    }

    private fun evaluateBattery(perms: PermissionSnapshot): CapabilityEntry = CapabilityEntry(
        status = FeatureStatus.AVAILABLE,
        degraded = false,
        details = buildJsonObject {
            put("alerts_supported", true)
            put("battery_optimization_ignored", perms.batteryOptimizationIgnored)
        },
        remediation = if (!perms.batteryOptimizationIgnored) {
            "Exempt Synkro from Android battery optimization (Unrestricted) to prevent Doze disconnects."
        } else {
            null
        },
    )

    private fun CapabilitiesSnapshot.toSemanticState(): SemanticState = SemanticState(
        shizukuActive = shizukuActive,
        shizukuAuthorized = shizukuAuthorized,
        features = features,
    )
}
