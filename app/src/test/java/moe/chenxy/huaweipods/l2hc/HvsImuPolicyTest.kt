package moe.chenxy.huaweipods.l2hc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HvsImuPolicyTest {
    @Test
    fun confirmsFollowAckAndIgnoresStaleStopAck() {
        val policy = HvsImuPolicy()
        policy.onImuOff(expectAck = true)
        assertEquals(HvsImuPolicy.AckOutcome.STOP_ACK, policy.onFollowAck(0))
        assertEquals(0, policy.imuMode())

        policy.onFollowSent(now = 1_000L, newSequence = true)
        assertTrue(policy.isFollowPending())
        assertEquals(HvsImuPolicy.AckOutcome.CONFIRMED, policy.onFollowAck(0))
        assertFalse(policy.isFollowPending())
        assertEquals(1, policy.imuMode())
    }

    @Test
    fun enforcesRecenterGapAndRetryLimits() {
        val policy = HvsImuPolicy()
        assertTrue(policy.setStreamActive(true, 1_000L))
        policy.onFollowSent(1_000L, newSequence = true)
        assertEquals(HvsImuPolicy.AckOutcome.CONFIRMED, policy.onFollowAck(0))

        assertTrue(policy.setStreamActive(false, 2_000L))
        assertFalse(policy.recenterGapElapsed(3_899L))
        assertFalse(policy.needsFollow(3_899L))
        assertTrue(policy.recenterGapElapsed(3_900L))
        assertTrue(policy.needsFollow(3_900L))

        policy.onFollowSent(4_000L, newSequence = true)
        repeat(HvsImuPolicy.MAX_FOLLOW_RETRIES) {
            assertEquals(HvsImuPolicy.TimeoutAction.RETRY, policy.nextFollowRetry(true))
        }
        assertEquals(HvsImuPolicy.TimeoutAction.EXHAUSTED, policy.nextFollowRetry(true))
        assertFalse(policy.isFollowPending())
    }

    @Test
    fun allowsUnboundedRetriesOnResult2() {
        val policy = HvsImuPolicy()
        policy.onFollowSent(1_000L, newSequence = true)
        assertEquals(HvsImuPolicy.AckOutcome.RETRY_UNBOUNDED, policy.onFollowAck(2))
        repeat(6) {
            assertEquals(HvsImuPolicy.TimeoutAction.RETRY, policy.nextFollowRetry(true))
        }
    }

    @Test
    fun gatesFollowOnWearStateWhenKnown() {
        val policy = HvsImuPolicy()
        assertTrue(policy.canStartFollow())

        policy.onWear(left = true, right = false)
        assertFalse(policy.canStartFollow())

        policy.onWear(left = true, right = true)
        assertTrue(policy.canStartFollow())

        policy.clearWear()
        assertTrue(policy.canStartFollow())
    }
}
