package com.synkro.server.feature.screen.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import com.synkro.server.core.privileges.AccessibilityBinding

/** Bound only by Android after the owner enables the service in Settings. No event subscriptions. */
class SynkroAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBinding.connected(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        AccessibilityBinding.disconnected(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessibilityBinding.disconnected(this)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
}
