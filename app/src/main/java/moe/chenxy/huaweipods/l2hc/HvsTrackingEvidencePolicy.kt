package moe.chenxy.huaweipods.l2hc

/** Rendering enabled and requested=FOLLOW alone are never evidence of head tracking. */
internal object HvsTrackingEvidencePolicy {
    fun canConfirmHid(followAcked: Boolean, baseline: Long, count: Long, ageMs: Long): Boolean =
        followAcked && count > baseline && ageMs in 0L..1500L
    fun validQuaternion(order: Int, q: FloatArray): Boolean = order >= 0 && q.size == 4 &&
        q.all(Float::isFinite) && q.sumOf { (it * it).toDouble() } in 0.25..4.0
}
