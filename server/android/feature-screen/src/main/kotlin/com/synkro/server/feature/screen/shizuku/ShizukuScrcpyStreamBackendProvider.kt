package com.synkro.server.feature.screen.shizuku

import android.content.Context
import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.StreamBackendPreference
import com.synkro.server.core.server.http.DeviceStatusProvider
import com.synkro.server.core.server.http.SynkroApiException
import com.synkro.server.core.server.stream.StreamBackendAdapter
import com.synkro.server.core.server.stream.StreamBackendProvider
import com.synkro.server.feature.screen.scrcpy.ScrcpyAssetVerifier
import com.synkro.server.feature.screen.scrcpy.ScrcpyJarLoader
import io.ktor.http.HttpStatusCode

/**
 * Selects the active screen capture backend for `StreamSessionManager` (Milestone 2 Checkpoint 2).
 *
 * When Shizuku is active & authorized and `AUTO` or `SHIZUKU_SCRCPY` is requested, constructs a
 * `ShizukuScrcpyAdapter`. Fallback `MediaProjection` (`Task S-10`) lands in Checkpoint 3.
 */
class ShizukuScrcpyStreamBackendProvider(
    private val context: Context,
    private val shizukuStateManager: ShizukuStateManager,
    private val ownerSwitchesStore: OwnerMasterSwitchesStore,
    private val deviceStatusProvider: DeviceStatusProvider,
) : StreamBackendProvider {

    override fun selectBackend(preferred: StreamBackendPreference): StreamBackendAdapter {
        if (preferred == StreamBackendPreference.MEDIA_PROJECTION) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.NotImplemented,
                code = ErrorCodes.PRIVILEGE_REQUIRED,
                category = ErrorCategory.PRIVILEGE,
                message = "MediaProjection fallback backend is not yet enabled in this milestone checkpoint.",
                retryable = false,
                remediation = "Use preferred_backend='auto' or 'shizuku_scrcpy' with authorized Shizuku; MediaProjection fallback lands in Milestone 2 Checkpoint 3 (Task S-10).",
            )
        }

        val shizuku = shizukuStateManager.refresh()
        if (!shizuku.binderActive || !shizuku.authorized) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.NotImplemented,
                code = ErrorCodes.PRIVILEGE_REQUIRED,
                category = ErrorCategory.PRIVILEGE,
                message = if (!shizuku.binderActive) {
                    "Shizuku binder is not active; cannot launch shizuku_scrcpy screen stream."
                } else {
                    "Shizuku permission has not been granted to Synkro."
                },
                retryable = false,
                remediation = "Start Shizuku via Wireless Debugging and authorize Synkro on Android; MediaProjection fallback lands in Checkpoint 3 (Task S-10).",
            )
        }

        return ShizukuScrcpyAdapter(
            jarLoader = ScrcpyJarLoader { ScrcpyAssetVerifier.loadFromAssets(context) },
            userServiceConnector = FallbackScrcpyUserServiceConnector(
                primary = ShizukuRemoteProcessConnector.forAndroid(context),
                fallback = AndroidShizukuUserServiceConnector(context),
            ),
            shizukuStateManager = shizukuStateManager,
            displayMetricsProvider = DeviceStatusDisplayMetricsProvider(deviceStatusProvider),
            clipboardSyncEnabled = { ownerSwitchesStore.current().clipboardSync },
        )
    }
}
