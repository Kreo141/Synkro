package com.synkro.server.core.privileges

import com.synkro.server.core.server.contract.CapabilitiesSnapshot

/**
 * Contract interface for runtime privilege & capability introspection (Shizuku API 13.1.5,
 * Android runtime permissions, special app access, and Restricted Settings hints).
 * Full implementation is scheduled for Task S-06.
 */
interface CapabilityRegistry {
    fun snapshot(): CapabilitiesSnapshot
}
