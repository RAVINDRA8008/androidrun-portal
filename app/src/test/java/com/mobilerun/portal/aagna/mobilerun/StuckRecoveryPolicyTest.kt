package com.mobilerun.portal.aagna.mobilerun

import com.mobilerun.portal.aagna.bridge.AgentAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class StuckRecoveryPolicyTest {

    @Test
    fun constants_matchLockedThresholds() {
        assertEquals(48, StuckRecoveryPolicy.COORD_GRID_PX)
        assertEquals(3, StuckRecoveryPolicy.SAME_ACTION_WARN)
        assertEquals(5, StuckRecoveryPolicy.SAME_ACTION_STOP)
        assertEquals(3, StuckRecoveryPolicy.UNCHANGED_SCREEN_WARN)
        assertEquals(5, StuckRecoveryPolicy.UNCHANGED_SCREEN_STOP)
        assertEquals(3, StuckRecoveryPolicy.REPEATED_FINGERPRINT_WARN)
        assertEquals(4, StuckRecoveryPolicy.REPEATED_FINGERPRINT_STOP)
    }

    @Test
    fun sameTapWithinGrid_warnsAtThreeAndStopsAtFive() {
        val policy = StuckRecoveryPolicy()

        // (100,100) and (110,115) both bucket to (2,2) on a 48px grid.
        val d1 = policy.recordStep(AgentAction.Tap(100, 100), screenChanged = true, fingerprintDigest = "fp-1")
        val d2 = policy.recordStep(AgentAction.Tap(110, 115), screenChanged = true, fingerprintDigest = "fp-2")
        val d3 = policy.recordStep(AgentAction.Tap(105, 120), screenChanged = true, fingerprintDigest = "fp-3")
        val d4 = policy.recordStep(AgentAction.Tap(115, 105), screenChanged = true, fingerprintDigest = "fp-4")
        val d5 = policy.recordStep(AgentAction.Tap(102, 118), screenChanged = true, fingerprintDigest = "fp-5")

        assertEquals(RecoveryStatus.OK, d1.status)
        assertEquals(RecoveryStatus.OK, d2.status)
        assertEquals(RecoveryStatus.WARN, d3.status)
        assertNotNull(d3.guidance)
        assertEquals(RecoveryStatus.WARN, d4.status)
        assertEquals(RecoveryStatus.STOP, d5.status)
        assertEquals("stuck", d5.reason)
    }

    @Test
    fun unchangedScreens_warnsAtThreeStopsAtFiveAndResetsOnChange() {
        val policy = StuckRecoveryPolicy()

        val d1 = policy.recordStep(AgentAction.TapElement(1), screenChanged = false, fingerprintDigest = "fp-a")
        val d2 = policy.recordStep(AgentAction.TapElement(2), screenChanged = false, fingerprintDigest = "fp-b")
        val d3 = policy.recordStep(AgentAction.TapElement(3), screenChanged = false, fingerprintDigest = "fp-c")

        assertEquals(RecoveryStatus.OK, d1.status)
        assertEquals(RecoveryStatus.OK, d2.status)
        assertEquals(RecoveryStatus.WARN, d3.status)

        // Screen changes -> unchanged counter must reset.
        val resetDecision = policy.recordStep(AgentAction.TapElement(4), screenChanged = true, fingerprintDigest = "fp-d")
        assertEquals(RecoveryStatus.OK, resetDecision.status)

        // Run 5 fresh unchanged steps with distinct actions/fingerprints.
        assertEquals(RecoveryStatus.OK, policy.recordStep(AgentAction.TapElement(5), false, "fp-e").status)
        assertEquals(RecoveryStatus.OK, policy.recordStep(AgentAction.TapElement(6), false, "fp-f").status)
        assertEquals(RecoveryStatus.WARN, policy.recordStep(AgentAction.TapElement(7), false, "fp-g").status)
        assertEquals(RecoveryStatus.WARN, policy.recordStep(AgentAction.TapElement(8), false, "fp-h").status)
        val stopDecision = policy.recordStep(AgentAction.TapElement(9), false, "fp-i")
        assertEquals(RecoveryStatus.STOP, stopDecision.status)
        assertEquals("stuck", stopDecision.reason)
    }

    @Test
    fun repeatedFingerprint_warnsAtThreeAndStopsAtFourWithCycleReason() {
        val policy = StuckRecoveryPolicy()

        val d1 = policy.recordStep(AgentAction.TapElement(1), screenChanged = true, fingerprintDigest = "fp-loop")
        val d2 = policy.recordStep(AgentAction.TapElement(2), screenChanged = true, fingerprintDigest = "fp-loop")
        val d3 = policy.recordStep(AgentAction.TapElement(3), screenChanged = true, fingerprintDigest = "fp-loop")
        val d4 = policy.recordStep(AgentAction.TapElement(4), screenChanged = true, fingerprintDigest = "fp-loop")

        assertEquals(RecoveryStatus.OK, d1.status)
        assertEquals(RecoveryStatus.OK, d2.status)
        assertEquals(RecoveryStatus.WARN, d3.status)
        assertEquals(RecoveryStatus.STOP, d4.status)
        assertEquals("cycle", d4.reason)
    }

    @Test
    fun reset_clearsAllCounters() {
        val policy = StuckRecoveryPolicy()

        repeat(4) { i ->
            policy.recordStep(AgentAction.Tap(100, 100), screenChanged = false, fingerprintDigest = "fp-same-$i")
        }

        policy.reset()

        val fresh = policy.recordStep(AgentAction.Tap(100, 100), screenChanged = false, fingerprintDigest = "fp-same-0")
        assertEquals(RecoveryStatus.OK, fresh.status)
    }
}
