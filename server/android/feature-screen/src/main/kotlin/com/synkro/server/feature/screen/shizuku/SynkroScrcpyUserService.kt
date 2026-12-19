package com.synkro.server.feature.screen.shizuku

import android.util.Log
import androidx.annotation.Keep
import kotlin.system.exitProcess

/**
 * Legacy Shizuku `UserService` Binder fallback running under `uid 2000` (`shell`).
 *
 * Delegates all `scrcpy-server` deployment, SHA-256 verification, socket bridging, and display
 * power restoration to [ScrcpyBridgeController]. The primary path on Android 10–16+ is now the
 * `UserService`-free [SynkroScrcpyBridgeMain] launched via `IShizukuService.newProcess`, which
 * avoids Android 16 / OEM `LoadedApk.makeApplicationInner()` crashes inside Shizuku's
 * `ServiceStarter`.
 */
@Keep
class SynkroScrcpyUserService() : ISynkroScrcpyUserService.Stub() {
    private val controller = ScrcpyBridgeController()

    override fun startSession(
        serverJarBytes: ByteArray?,
        expectedSha256: String?,
        scrcpyArgs: Array<String>?,
        scidHex: String?,
        videoBridgePort: Int,
        videoNonce: ByteArray?,
        controlBridgePort: Int,
        controlNonce: ByteArray?,
    ) {
        val jarBytes = serverJarBytes ?: throw IllegalArgumentException("serverJarBytes is null")
        val sha256 = expectedSha256 ?: throw IllegalArgumentException("expectedSha256 is null")
        val args = scrcpyArgs ?: emptyArray()
        val scid = scidHex ?: throw IllegalArgumentException("scidHex is null")
        val vNonce = videoNonce ?: throw IllegalArgumentException("videoNonce is null")
        val cNonce = controlNonce ?: throw IllegalArgumentException("controlNonce is null")

        controller.startSession(
            serverJarBytes = jarBytes,
            expectedSha256 = sha256,
            scrcpyArgs = args,
            scidHex = scid,
            videoBridgePort = videoBridgePort,
            videoNonce = vNonce,
            controlBridgePort = controlBridgePort,
            controlNonce = cNonce,
        )
    }

    override fun setDisplayPower(on: Boolean) {
        controller.setDisplayPower(on)
    }

    override fun stopSession() {
        controller.stopSession()
    }

    override fun isRunning(): Boolean = controller.isRunning()

    override fun destroy() {
        runCatching { Log.i(TAG, "Destroying SynkroScrcpyUserService") }
        runCatching { controller.stopSession() }
        exitProcess(0)
    }

    companion object {
        private const val TAG: String = "SynkroScrcpySvc"
    }
}
