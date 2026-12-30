package moe.chenxy.huaweipods.l2hc

import org.junit.Assert.*
import org.junit.Test

class HvsTrackingEvidencePolicyTest {
    @Test fun ackAloneNeverConfirmsTracking() {
        assertFalse(HvsTrackingEvidencePolicy.canConfirmHid(true, 10, 10, 0))
        assertFalse(HvsTrackingEvidencePolicy.canConfirmHid(true, 10, 11, 1501))
        assertFalse(HvsTrackingEvidencePolicy.canConfirmHid(true, 10, 11, -1))
    }
    @Test fun unacknowledgedOrOldMotionNeverConfirmsTracking() {
        assertFalse(HvsTrackingEvidencePolicy.canConfirmHid(false, 10, 100, 0))
        assertFalse(HvsTrackingEvidencePolicy.canConfirmHid(true, 10, 9, 0))
    }
    @Test fun recentNewDataPlusAckConfirmsTracking() {
        assertTrue(HvsTrackingEvidencePolicy.canConfirmHid(true, 10, 11, 0))
        assertTrue(HvsTrackingEvidencePolicy.canConfirmHid(true, 10, 99, 1500))
    }
    @Test fun malformedQuaternionsNeverBecomeEvidence() {
        val good = floatArrayOf(1f,0f,0f,0f)
        assertTrue(HvsTrackingEvidencePolicy.validQuaternion(1, good))
        assertFalse(HvsTrackingEvidencePolicy.validQuaternion(-1, good))
        assertFalse(HvsTrackingEvidencePolicy.validQuaternion(1, floatArrayOf(Float.NaN,0f,0f,0f)))
        assertFalse(HvsTrackingEvidencePolicy.validQuaternion(1, floatArrayOf(Float.POSITIVE_INFINITY,0f,0f,0f)))
        assertFalse(HvsTrackingEvidencePolicy.validQuaternion(1, FloatArray(4)))
        assertFalse(HvsTrackingEvidencePolicy.validQuaternion(1, FloatArray(3)))
        assertFalse(HvsTrackingEvidencePolicy.validQuaternion(1, floatArrayOf(100f,0f,0f,0f)))
    }
}
