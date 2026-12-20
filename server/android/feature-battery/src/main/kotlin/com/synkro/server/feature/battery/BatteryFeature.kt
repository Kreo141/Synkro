package com.synkro.server.feature.battery

import com.synkro.server.core.server.http.BatteryController
import kotlinx.coroutines.flow.StateFlow

/**
 * Entry-point contract for `:feature-battery` (Task S-13):
 * monitors Android battery & thermal telemetry, persists alert/power-saver config,
 * posts dismissible local warnings, and exposes Synkro internal power-saver hooks.
 */
interface BatteryFeature : BatteryController {
    val periodicLocationPausedByBatterySaver: StateFlow<Boolean>
}
