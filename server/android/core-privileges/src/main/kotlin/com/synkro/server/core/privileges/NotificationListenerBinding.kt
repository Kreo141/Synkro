package com.synkro.server.core.privileges

import android.service.notification.NotificationListenerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks the live bound [NotificationListenerService] instance so [CapabilityRegistry] and
 * [AndroidPermissionProbe] react immediately when Notification Access is granted, bound, or revoked
 * (Task S-12), mirroring [AccessibilityBinding].
 */
object NotificationListenerBinding {
    private val active = MutableStateFlow<NotificationListenerService?>(null)
    val service: StateFlow<NotificationListenerService?> = active.asStateFlow()

    val isConnected: Boolean
        get() = active.value != null

    fun connected(service: NotificationListenerService) {
        active.value = service
    }

    fun disconnected(service: NotificationListenerService) {
        // A stale onDestroy/onListenerDisconnected must not clear a newer bound instance.
        active.compareAndSet(service, null)
    }
}
