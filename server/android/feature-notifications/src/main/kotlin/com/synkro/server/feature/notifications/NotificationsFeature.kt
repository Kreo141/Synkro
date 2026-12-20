package com.synkro.server.feature.notifications

import com.synkro.server.core.server.http.NotificationsController

/**
 * Entry-point contract for `:feature-notifications` (Task S-12):
 * mirrors active Android notifications, caches PNG app icons, executes
 * dismissals and RemoteInput inline replies, and publishes live WS events.
 */
interface NotificationsFeature : NotificationsController
