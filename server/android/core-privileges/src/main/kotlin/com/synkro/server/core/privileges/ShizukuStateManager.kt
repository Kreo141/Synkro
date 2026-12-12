package com.synkro.server.core.privileges

import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Snapshot of Shizuku binder availability and authorization state (Task S-06).
 */
data class ShizukuState(
    val binderActive: Boolean = false,
    val authorized: Boolean = false,
    val version: Int? = null,
    val uid: Int? = null,
)

/**
 * Testable lifecycle manager for Shizuku API 13.1.5 binder state and runtime permission grants.
 */
interface ShizukuStateManager {
    val state: StateFlow<ShizukuState>

    fun startMonitoring()
    fun stopMonitoring()
    fun refresh(): ShizukuState
    fun requestPermission(requestCode: Int = DEFAULT_PERMISSION_REQUEST_CODE): Boolean

    companion object {
        const val DEFAULT_PERMISSION_REQUEST_CODE: Int = 6001
    }
}

/**
 * Real Android Shizuku API 13.1.5 implementation.
 * All binder queries are safely guarded so devices without Shizuku installed or with a dead
 * binder degrade cleanly without throwing RuntimeException or SecurityException.
 */
@Singleton
class AndroidShizukuStateManager @Inject constructor() : ShizukuStateManager {
    private val monitoring = AtomicBoolean(false)
    private val _state = MutableStateFlow(ShizukuState())
    override val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        logInfo("Shizuku binder received; refreshing state.")
        refresh()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        logWarn("Shizuku binder dead; reverting to fallback mode.")
        _state.value = ShizukuState(
            binderActive = false,
            authorized = false,
            version = null,
            uid = null,
        )
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            logInfo("Shizuku permission result: requestCode=$requestCode granted=$granted")
            val current = refresh()
            if (current.binderActive && current.authorized != granted) {
                _state.value = current.copy(authorized = granted)
            }
        }

    override fun startMonitoring() {
        if (!monitoring.compareAndSet(false, true)) {
            refresh()
            return
        }
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceivedListener) }
            .onFailure { ex -> logWarn("Failed to register Shizuku binderReceived listener", ex) }
        runCatching { Shizuku.addBinderDeadListener(binderDeadListener) }
            .onFailure { ex -> logWarn("Failed to register Shizuku binderDead listener", ex) }
        runCatching { Shizuku.addRequestPermissionResultListener(permissionResultListener) }
            .onFailure { ex -> logWarn("Failed to register Shizuku permission listener", ex) }
        refresh()
    }

    override fun stopMonitoring() {
        if (!monitoring.compareAndSet(true, false)) {
            return
        }
        runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionResultListener) }
    }

    override fun refresh(): ShizukuState {
        val previous = _state.value
        val active = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!active) {
            val dead = ShizukuState(binderActive = false, authorized = false, version = null, uid = null)
            _state.value = dead
            if (previous != dead) {
                logInfo("Shizuku state transition: binderActive=false authorized=false")
            }
            return dead
        }

        val isPreV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(true)
        val authorized = if (isPreV11) {
            false
        } else {
            runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }
        val version = runCatching { Shizuku.getVersion() }.getOrNull()
        val uid = runCatching { Shizuku.getUid() }.getOrNull()

        val updated = ShizukuState(
            binderActive = true,
            authorized = authorized,
            version = version,
            uid = uid,
        )
        _state.value = updated
        if (previous != updated) {
            logInfo(
                "Shizuku state transition: binderActive=true authorized=$authorized version=$version uid=$uid",
            )
        }
        return updated
    }

    override fun requestPermission(requestCode: Int): Boolean {
        val active = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!active) {
            logWarn("Cannot request Shizuku permission: binder is not active.")
            return false
        }
        val isPreV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(true)
        if (isPreV11) {
            logWarn("Cannot request Shizuku permission: server is pre-v11.")
            return false
        }

        val alreadyGranted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (alreadyGranted) {
            refresh()
            return true
        }

        return runCatching {
            Shizuku.requestPermission(requestCode)
            logInfo("Requested Shizuku permission (requestCode=$requestCode).")
            true
        }.onFailure { ex ->
            logWarn("Failed to request Shizuku permission (requestCode=$requestCode)", ex)
        }.getOrDefault(false)
    }

    private fun logInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun logWarn(message: String, throwable: Throwable? = null) {
        runCatching {
            if (throwable != null) {
                Log.w(TAG, message, throwable)
            } else {
                Log.w(TAG, message)
            }
        }
    }

    companion object {
        private const val TAG: String = "SynkroShizuku"
    }
}
