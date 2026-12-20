package com.synkro.server.core.privileges

import android.accessibilityservice.AccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Settings alone do not guarantee a live service (binding delays, process death or OEM restrictions). */
object AccessibilityBinding {
    private val active = MutableStateFlow<AccessibilityService?>(null)
    val service = active.asStateFlow()

    fun connected(service: AccessibilityService) {
        active.value = service
    }

    fun disconnected(service: AccessibilityService) {
        // A stale onDestroy must not clear a newer instance.
        active.compareAndSet(service, null)
    }
}
