package com.synkro.server.core.privileges

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-module on-device owner master switches per docs/SECURITY.md Section 4.1 (Task S-06).
 * High-risk capabilities (`commandsMutating`, `commandsArbitraryShell`, `connectivityRadioToggle`)
 * are strictly disabled by default and require explicit physical opt-in on the Android device.
 */
data class OwnerSwitchesSnapshot(
    val screenStream: Boolean = true,
    val screenInput: Boolean = true,
    val clipboardSync: Boolean = true,
    val notifications: Boolean = true,
    val smsRead: Boolean = true,
    val smsSend: Boolean = true,
    val filesRead: Boolean = true,
    val filesWrite: Boolean = true,
    val location: Boolean = true,
    val commandsReadonly: Boolean = true,
    val commandsMutating: Boolean = false,
    val commandsArbitraryShell: Boolean = false,
    val connectivityRadioToggle: Boolean = false,
)

interface OwnerMasterSwitchesStore {
    val switches: StateFlow<OwnerSwitchesSnapshot>

    fun current(): OwnerSwitchesSnapshot
    fun update(transform: (OwnerSwitchesSnapshot) -> OwnerSwitchesSnapshot): OwnerSwitchesSnapshot
}

class InMemoryOwnerMasterSwitchesStore(
    initial: OwnerSwitchesSnapshot = OwnerSwitchesSnapshot(),
) : OwnerMasterSwitchesStore {
    private val _switches = MutableStateFlow(initial)
    override val switches: StateFlow<OwnerSwitchesSnapshot> = _switches.asStateFlow()

    override fun current(): OwnerSwitchesSnapshot = _switches.value

    override fun update(transform: (OwnerSwitchesSnapshot) -> OwnerSwitchesSnapshot): OwnerSwitchesSnapshot {
        val next = transform(_switches.value)
        _switches.value = next
        return next
    }
}

@Singleton
class SharedPrefsOwnerMasterSwitchesStore @Inject constructor(
    @ApplicationContext context: Context,
) : OwnerMasterSwitchesStore {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _switches = MutableStateFlow(readFromPrefs())
    override val switches: StateFlow<OwnerSwitchesSnapshot> = _switches.asStateFlow()

    override fun current(): OwnerSwitchesSnapshot = _switches.value

    @Synchronized
    override fun update(transform: (OwnerSwitchesSnapshot) -> OwnerSwitchesSnapshot): OwnerSwitchesSnapshot {
        val next = transform(_switches.value)
        persist(next)
        _switches.value = next
        return next
    }

    private fun readFromPrefs(): OwnerSwitchesSnapshot = OwnerSwitchesSnapshot(
        screenStream = prefs.getBoolean(KEY_SCREEN_STREAM, true),
        screenInput = prefs.getBoolean(KEY_SCREEN_INPUT, true),
        clipboardSync = prefs.getBoolean(KEY_CLIPBOARD_SYNC, true),
        notifications = prefs.getBoolean(KEY_NOTIFICATIONS, true),
        smsRead = prefs.getBoolean(KEY_SMS_READ, true),
        smsSend = prefs.getBoolean(KEY_SMS_SEND, true),
        filesRead = prefs.getBoolean(KEY_FILES_READ, true),
        filesWrite = prefs.getBoolean(KEY_FILES_WRITE, true),
        location = prefs.getBoolean(KEY_LOCATION, true),
        commandsReadonly = prefs.getBoolean(KEY_COMMANDS_READONLY, true),
        commandsMutating = prefs.getBoolean(KEY_COMMANDS_MUTATING, false),
        commandsArbitraryShell = prefs.getBoolean(KEY_COMMANDS_ARBITRARY_SHELL, false),
        connectivityRadioToggle = prefs.getBoolean(KEY_CONNECTIVITY_RADIO_TOGGLE, false),
    )

    private fun persist(snapshot: OwnerSwitchesSnapshot) {
        prefs.edit()
            .putBoolean(KEY_SCREEN_STREAM, snapshot.screenStream)
            .putBoolean(KEY_SCREEN_INPUT, snapshot.screenInput)
            .putBoolean(KEY_CLIPBOARD_SYNC, snapshot.clipboardSync)
            .putBoolean(KEY_NOTIFICATIONS, snapshot.notifications)
            .putBoolean(KEY_SMS_READ, snapshot.smsRead)
            .putBoolean(KEY_SMS_SEND, snapshot.smsSend)
            .putBoolean(KEY_FILES_READ, snapshot.filesRead)
            .putBoolean(KEY_FILES_WRITE, snapshot.filesWrite)
            .putBoolean(KEY_LOCATION, snapshot.location)
            .putBoolean(KEY_COMMANDS_READONLY, snapshot.commandsReadonly)
            .putBoolean(KEY_COMMANDS_MUTATING, snapshot.commandsMutating)
            .putBoolean(KEY_COMMANDS_ARBITRARY_SHELL, snapshot.commandsArbitraryShell)
            .putBoolean(KEY_CONNECTIVITY_RADIO_TOGGLE, snapshot.connectivityRadioToggle)
            .apply()
    }

    companion object {
        const val PREFS_NAME: String = "synkro_owner_master_switches"
        private const val KEY_SCREEN_STREAM = "screen_stream"
        private const val KEY_SCREEN_INPUT = "screen_input"
        private const val KEY_CLIPBOARD_SYNC = "clipboard_sync"
        private const val KEY_NOTIFICATIONS = "notifications"
        private const val KEY_SMS_READ = "sms_read"
        private const val KEY_SMS_SEND = "sms_send"
        private const val KEY_FILES_READ = "files_read"
        private const val KEY_FILES_WRITE = "files_write"
        private const val KEY_LOCATION = "location"
        private const val KEY_COMMANDS_READONLY = "commands_readonly"
        private const val KEY_COMMANDS_MUTATING = "commands_mutating"
        private const val KEY_COMMANDS_ARBITRARY_SHELL = "commands_arbitrary_shell"
        private const val KEY_CONNECTIVITY_RADIO_TOGGLE = "connectivity_radio_toggle"
    }
}
