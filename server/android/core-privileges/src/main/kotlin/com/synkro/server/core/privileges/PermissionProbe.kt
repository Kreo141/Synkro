package com.synkro.server.core.privileges

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Snapshot of Android runtime and special app access permissions across API 29-35 (Task S-06).
 */
data class PermissionSnapshot(
    val apiLevel: Int = 35,
    val postNotificationsGranted: Boolean = false,
    val notificationListenerEnabled: Boolean = false,
    val accessibilityServiceEnabled: Boolean = false,
    val smsReadGranted: Boolean = false,
    val smsSendGranted: Boolean = false,
    val smsReceiveGranted: Boolean = false,
    val isDefaultSmsApp: Boolean = false,
    val fineLocationGranted: Boolean = false,
    val backgroundLocationGranted: Boolean = false,
    val allFilesAccessGranted: Boolean = false,
    val legacyStorageGranted: Boolean = false,
    val batteryOptimizationIgnored: Boolean = false,
    val projectionCodecs: Set<String> = emptySet(),
    val canNotifyScreenConsent: Boolean = false,
) {
    val isAndroid13OrHigher: Boolean
        get() = apiLevel >= Build.VERSION_CODES.TIRAMISU
}

fun interface PermissionProbe {
    fun probe(): PermissionSnapshot
}

/**
 * Probes live Android 10-15 (API 29-35) runtime permissions, special app access,
 * NotificationListenerService/AccessibilityService bindings, and Doze exemption.
 */
@Singleton
class AndroidPermissionProbe @Inject constructor(
    @ApplicationContext private val context: Context,
) : PermissionProbe {

    override fun probe(): PermissionSnapshot {
        val apiLevel = Build.VERSION.SDK_INT
        val postNotifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            isGranted(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            true
        }

        val notifListenerEnabled = NotificationListenerBinding.isConnected ||
            isPackageEnabledInSecureSetting(
                settingKey = ENABLED_NOTIFICATION_LISTENERS_KEY,
            )

        val isDefaultSms = runCatching {
            val roleManager = context.getSystemService(RoleManager::class.java)
            roleManager?.isRoleHeld(RoleManager.ROLE_SMS) == true
        }.getOrDefault(false)

        val allFilesAccess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        } else {
            false
        }

        val legacyStorage = when {
            apiLevel == Build.VERSION_CODES.Q ->
                isGranted(Manifest.permission.READ_EXTERNAL_STORAGE) &&
                    isGranted(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            apiLevel in Build.VERSION_CODES.R..Build.VERSION_CODES.S_V2 ->
                isGranted(Manifest.permission.READ_EXTERNAL_STORAGE)
            else -> false
        }

        val batteryIgnored = runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)

        return PermissionSnapshot(
            apiLevel = apiLevel,
            postNotificationsGranted = postNotifications,
            notificationListenerEnabled = notifListenerEnabled,
            accessibilityServiceEnabled = AccessibilityBinding.service.value != null,
            projectionCodecs = ProjectionEncoders.hardware().keys,
            canNotifyScreenConsent = postNotifications && ProjectionEncoders.canNotify(context),
            smsReadGranted = isGranted(Manifest.permission.READ_SMS),
            smsSendGranted = isGranted(Manifest.permission.SEND_SMS),
            smsReceiveGranted = isGranted(Manifest.permission.RECEIVE_SMS),
            isDefaultSmsApp = isDefaultSms,
            fineLocationGranted = isGranted(Manifest.permission.ACCESS_FINE_LOCATION),
            backgroundLocationGranted = isGranted(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            allFilesAccessGranted = allFilesAccess,
            legacyStorageGranted = legacyStorage,
            batteryOptimizationIgnored = batteryIgnored,
        )
    }

    private fun isGranted(permission: String): Boolean =
        runCatching {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    private fun isPackageEnabledInSecureSetting(settingKey: String): Boolean {
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, settingKey)
        }.getOrNull() ?: return false
        return raw.split(':')
            .any { component -> component.startsWith("${context.packageName}/") }
    }

    companion object {
        private const val ENABLED_NOTIFICATION_LISTENERS_KEY: String = "enabled_notification_listeners"
    }
}
