package com.synkro.server.feature.connectivity

import com.synkro.server.core.server.http.ConnectivityController

/**
 * Entry-point contract for `:feature-connectivity` (Task S-14):
 * monitors Wi-Fi, Cellular, and Tailscale TUN connectivity via NetworkCallback
 * and provides optional Shizuku-gated radio toggles with sole-radio safety guard.
 */
interface ConnectivityFeature : ConnectivityController
