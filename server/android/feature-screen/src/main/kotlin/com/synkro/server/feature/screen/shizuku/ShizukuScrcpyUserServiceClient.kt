package com.synkro.server.feature.screen.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.synkro.server.core.server.http.DeviceStatusProvider
import com.synkro.server.feature.screen.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.io.IOException

/**
 * Snapshot of current physical display dimensions and rotation (`0..3` SBSP encoding).
 */
data class DisplayGeometry(
    val width: Int,
    val height: Int,
    val rotation: Int,
)

fun interface DisplayMetricsProvider {
    fun currentDisplay(): DisplayGeometry
}

/**
 * Adapts `DeviceStatusProvider` into `DisplayMetricsProvider`, converting canonical degree
 * rotation (`0, 90, 180, 270`) into SBSP/1 rotation (`0, 1, 2, 3`).
 */
class DeviceStatusDisplayMetricsProvider(
    private val deviceStatusProvider: DeviceStatusProvider,
) : DisplayMetricsProvider {
    override fun currentDisplay(): DisplayGeometry {
        val display = deviceStatusProvider.getDeviceStatus().display
        val sbspRotation = ((display.rotationDeg / 90) and 3)
        return DisplayGeometry(
            width = display.widthPx.coerceAtLeast(16),
            height = display.heightPx.coerceAtLeast(16),
            rotation = sbspRotation,
        )
    }
}

/**
 * Testable handle wrapping the bound `ISynkroScrcpyUserService` Binder proxy.
 */
interface ScrcpyUserServiceHandle {
    fun startSession(
        serverJarBytes: ByteArray,
        expectedSha256: String,
        scrcpyArgs: Array<String>,
        scidHex: String,
        videoBridgePort: Int,
        videoNonce: ByteArray,
        controlBridgePort: Int,
        controlNonce: ByteArray,
    )

    fun setDisplayPower(on: Boolean)

    fun stopSession()

    fun isRunning(): Boolean

    fun unbind()
}

fun interface ScrcpyUserServiceConnector {
    suspend fun bind(): ScrcpyUserServiceHandle
}

/**
 * Production Android Shizuku `UserService` binder connector (Task S-08).
 */
class AndroidShizukuUserServiceConnector(
    private val context: Context,
    private val bindTimeoutMs: Long = DEFAULT_BIND_TIMEOUT_MS,
) : ScrcpyUserServiceConnector {

    override suspend fun bind(): ScrcpyUserServiceHandle {
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, SynkroScrcpyUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix(PROCESS_SUFFIX)
            .debuggable(BuildConfig.DEBUG)
            .version(SERVICE_VERSION)

        val boundDeferred = CompletableDeferred<ISynkroScrcpyUserService>()

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val service = ISynkroScrcpyUserService.Stub.asInterface(binder)
                if (service != null) {
                    boundDeferred.complete(service)
                } else {
                    boundDeferred.completeExceptionally(
                        IOException("Received null ISynkroScrcpyUserService binder"),
                    )
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!boundDeferred.isCompleted) {
                    boundDeferred.completeExceptionally(
                        IOException("SynkroScrcpyUserService disconnected before bind completed"),
                    )
                }
            }
        }

        try {
            Shizuku.bindUserService(args, connection)
            val service = withTimeout(bindTimeoutMs) { boundDeferred.await() }
            return BoundHandle(service = service, args = args, connection = connection)
        } catch (ex: Throwable) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
            throw IOException("Failed to bind Shizuku UserService: ${ex.message}", ex)
        }
    }

    private class BoundHandle(
        private val service: ISynkroScrcpyUserService,
        private val args: Shizuku.UserServiceArgs,
        private val connection: ServiceConnection,
    ) : ScrcpyUserServiceHandle {
        @Volatile private var unbound = false

        override fun startSession(
            serverJarBytes: ByteArray,
            expectedSha256: String,
            scrcpyArgs: Array<String>,
            scidHex: String,
            videoBridgePort: Int,
            videoNonce: ByteArray,
            controlBridgePort: Int,
            controlNonce: ByteArray,
        ) {
            service.startSession(
                serverJarBytes,
                expectedSha256,
                scrcpyArgs,
                scidHex,
                videoBridgePort,
                videoNonce,
                controlBridgePort,
                controlNonce,
            )
        }

        override fun setDisplayPower(on: Boolean) {
            runCatching { service.setDisplayPower(on) }
                .onFailure { ex -> runCatching { Log.w(TAG, "setDisplayPower($on) failed: ${ex.message}") } }
        }

        override fun stopSession() {
            runCatching { service.stopSession() }
                .onFailure { ex -> runCatching { Log.w(TAG, "stopSession() failed: ${ex.message}") } }
        }

        override fun isRunning(): Boolean = runCatching { service.isRunning() }.getOrDefault(false)

        override fun unbind() {
            if (unbound) return
            unbound = true
            runCatching { Shizuku.unbindUserService(args, connection, true) }
        }
    }

    companion object {
        private const val TAG: String = "SynkroScrcpyBind"
        private const val PROCESS_SUFFIX: String = "scrcpy"
        private const val SERVICE_VERSION: Int = 1
        const val DEFAULT_BIND_TIMEOUT_MS: Long = 10_000L
    }
}
