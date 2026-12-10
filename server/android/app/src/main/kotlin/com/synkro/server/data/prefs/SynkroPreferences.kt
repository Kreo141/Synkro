package com.synkro.server.data.prefs

import android.content.Context
import android.content.SharedPreferences
import com.synkro.server.core.server.auth.PairingApprovalDecision
import com.synkro.server.core.server.auth.PairingApprovalHandler
import com.synkro.server.core.server.auth.PendingPairingApproval
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists non-secret server operational preferences (stable device ID, opt-in boot auto-start,
 * desired daemon running state for WorkManager watchdog).
 */
@Singleton
class SynkroPreferences @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val deviceId: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_ID, null)
            if (existing != null) return existing
            val generated = "dev_${UUID.randomUUID().toString().replace("-", "")}"
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
            return generated
        }

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START_ON_BOOT, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_START_ON_BOOT, value).apply()
        }

    var serverDesiredRunning: Boolean
        get() = prefs.getBoolean(KEY_SERVER_DESIRED_RUNNING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SERVER_DESIRED_RUNNING, value).apply()
        }

    companion object {
        const val PREFS_NAME: String = "synkro_server_prefs"
        const val KEY_DEVICE_ID: String = "device_id"
        const val KEY_AUTO_START_ON_BOOT: String = "auto_start_on_boot"
        const val KEY_SERVER_DESIRED_RUNNING: String = "server_desired_running"
    }
}

/**
 * Coordinates blocking on-device owner approval for POST /api/v1/auth/pair (up to 60s).
 * Companion UI (Task S-06) observes [pendingApproval] and calls [submitDecision].
 */
@Singleton
class PairingApprovalCoordinator @Inject constructor() : PairingApprovalHandler {
    private val lock = Any()
    private var activeDeferred: CompletableDeferred<PairingApprovalDecision>? = null

    private val _pendingApproval = MutableStateFlow<PendingPairingApproval?>(null)
    val pendingApproval: StateFlow<PendingPairingApproval?> = _pendingApproval.asStateFlow()

    override suspend fun requestApproval(pending: PendingPairingApproval): PairingApprovalDecision {
        val deferred = CompletableDeferred<PairingApprovalDecision>()
        synchronized(lock) {
            activeDeferred?.complete(PairingApprovalDecision.DENIED)
            activeDeferred = deferred
            _pendingApproval.value = pending
        }
        return try {
            deferred.await()
        } finally {
            synchronized(lock) {
                if (activeDeferred === deferred) {
                    activeDeferred = null
                    _pendingApproval.value = null
                }
            }
        }
    }

    fun submitDecision(decision: PairingApprovalDecision) {
        synchronized(lock) {
            activeDeferred?.complete(decision)
            activeDeferred = null
            _pendingApproval.value = null
        }
    }
}
