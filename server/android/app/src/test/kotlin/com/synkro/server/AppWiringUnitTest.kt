package com.synkro.server

import com.synkro.server.core.server.auth.PairingApprovalDecision
import com.synkro.server.core.server.auth.PendingPairingApproval
import com.synkro.server.core.server.contract.ClientOs
import com.synkro.server.data.db.RoomAuditLogRepository
import com.synkro.server.data.prefs.PairingApprovalCoordinator
import com.synkro.server.service.SynkroCoreService
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM unit tests for :app orchestration components (Tasks S-04 & S-05).
 */
class AppWiringUnitTest {

    @Test
    fun pairingApprovalCoordinator_resolvesDecisionAndClearsPendingState() = runTest {
        val coordinator = PairingApprovalCoordinator()
        val pending = PendingPairingApproval(
            clientName = "ako-thinkpad",
            clientOs = ClientOs.LINUX,
            sourceIp = "100.64.0.10",
            clientPublicKeyFingerprint = "abcd1234",
        )

        val deferredDecision = async { coordinator.requestApproval(pending) }
        testScheduler.runCurrent()

        assertEquals(pending, coordinator.pendingApproval.value)
        coordinator.submitDecision(PairingApprovalDecision.APPROVED)

        assertEquals(PairingApprovalDecision.APPROVED, deferredDecision.await())
        assertNull(coordinator.pendingApproval.value)
    }

    @Test
    fun auditRetentionWindow_isThirtyDaysAndServiceActionsAreDistinct() {
        assertEquals(30L * 24L * 60L * 60L * 1000L, RoomAuditLogRepository.RETENTION_WINDOW_MS)
        assertEquals("com.synkro.server.action.STOP_SERVER", SynkroCoreService.ACTION_STOP_SERVER)
    }
}
