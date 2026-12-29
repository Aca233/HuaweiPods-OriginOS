package moe.chenxy.huaweipods.l2hc

/**
 * HVS 头部追踪 IMU 状态机（纯 Kotlin，移植自 CodecInjectorL2HC）：
 * - 播放起停 600ms 去抖
 * - 暂停 <1900ms 保持声场锚点，>=1900ms 重发 2B58 Follow
 * - ACK result==0 / 首个 order==1 确认，result==2 无限重试，3.2s 超时最多 3 次
 * - 佩戴状态未知时放行；明确非双耳时阻止 Follow
 */
class HvsImuPolicy {
    enum class AckOutcome {
        IGNORED,
        CONFIRMED,
        STOP_ACK,
        RETRY_UNBOUNDED,
        NACK,
    }

    enum class TimeoutAction {
        NONE,
        RETRY,
        EXHAUSTED,
    }

    private var streamActive = false
    private var lastStopAt = 0L
    private var lastStreamStartAt = 0L
    private var streamGeneration = 0L
    private var imuMode = 0
    private var followPending = false
    private var stopPending = false
    private var retryCount = 0
    private var retryUnbounded = false
    private var followSentAt = 0L
    private var actionGeneration = 0L
    private var wearKnown = false
    private var bothWorn = false

    @Synchronized
    fun setStreamActive(active: Boolean, now: Long): Boolean {
        if (active == streamActive) return false
        streamActive = active
        if (active) {
            lastStreamStartAt = now
        } else {
            lastStopAt = now
        }
        streamGeneration++
        return true
    }

    @Synchronized fun isStreamActive(): Boolean = streamActive

    @Synchronized fun lastStreamStartAt(): Long = lastStreamStartAt

    @Synchronized fun streamGeneration(): Long = streamGeneration

    @Synchronized
    fun isStopDebounceCurrent(generation: Long): Boolean =
        generation == streamGeneration && !streamActive

    @Synchronized
    fun sinceStop(now: Long): Long = if (lastStopAt == 0L) -1L else now - lastStopAt

    @Synchronized
    fun recenterGapElapsed(now: Long): Boolean =
        lastStopAt == 0L || now - lastStopAt >= RECENTER_GAP_MS

    @Synchronized
    fun needsFollow(now: Long): Boolean = recenterGapElapsed(now) || imuMode != 1

    @Synchronized fun imuMode(): Int = imuMode

    @Synchronized
    fun onWear(left: Boolean, right: Boolean) {
        wearKnown = true
        bothWorn = left && right
    }

    @Synchronized
    fun clearWear() {
        wearKnown = false
        bothWorn = false
    }

    @Synchronized fun isWearKnown(): Boolean = wearKnown

    @Synchronized fun isBothWorn(): Boolean = bothWorn

    @Synchronized fun canStartFollow(): Boolean = !wearKnown || bothWorn

    @Synchronized fun isFollowPending(): Boolean = followPending

    @Synchronized fun isStopPending(): Boolean = stopPending

    @Synchronized fun isFollowActiveOrPending(): Boolean = imuMode == 1 || followPending

    @Synchronized fun retryCount(): Int = retryCount

    @Synchronized fun isRetryUnbounded(): Boolean = retryUnbounded

    @Synchronized fun followSentAt(): Long = followSentAt

    @Synchronized fun actionGeneration(): Long = actionGeneration

    @Synchronized
    fun onFollowSent(now: Long, newSequence: Boolean) {
        followPending = true
        stopPending = false
        imuMode = 0
        followSentAt = now
        if (newSequence) {
            retryCount = 0
            retryUnbounded = false
        }
        actionGeneration++
    }

    @Synchronized
    fun onImuOff(expectAck: Boolean) {
        followPending = false
        stopPending = expectAck
        imuMode = 0
        retryCount = 0
        retryUnbounded = false
        actionGeneration++
    }

    @Synchronized
    fun onFollowAck(result: Int): AckOutcome {
        if (result == 0) {
            if (stopPending && !followPending) {
                stopPending = false
                actionGeneration++
                return AckOutcome.STOP_ACK
            }
            if (followPending) {
                stopPending = false
                followPending = false
                imuMode = 1
                retryCount = 0
                retryUnbounded = false
                actionGeneration++
                return AckOutcome.CONFIRMED
            }
            return AckOutcome.IGNORED
        }
        if (result == 2) {
            if (followPending) {
                retryUnbounded = true
                return AckOutcome.RETRY_UNBOUNDED
            }
            return AckOutcome.IGNORED
        }
        retryUnbounded = false
        return AckOutcome.NACK
    }

    @Synchronized
    fun confirmFollow(): Boolean {
        if (!followPending && imuMode == 1) return false
        followPending = false
        stopPending = false
        imuMode = 1
        retryCount = 0
        retryUnbounded = false
        actionGeneration++
        return true
    }

    @Synchronized
    fun resetFollow() {
        resetFollowFields()
    }

    @Synchronized
    fun onDisconnected() {
        streamActive = false
        streamGeneration++
        resetFollowFields()
    }

    private fun resetFollowFields() {
        followPending = false
        stopPending = false
        imuMode = 0
        retryCount = 0
        retryUnbounded = false
        actionGeneration++
    }

    @Synchronized
    fun nextFollowRetry(allowed: Boolean): TimeoutAction {
        if (!allowed || !followPending) return TimeoutAction.NONE
        if (!retryUnbounded && retryCount >= MAX_FOLLOW_RETRIES) {
            followPending = false
            actionGeneration++
            return TimeoutAction.EXHAUSTED
        }
        retryCount++
        return TimeoutAction.RETRY
    }

    companion object {
        const val RECENTER_GAP_MS = 1900L
        const val STOP_DEBOUNCE_MS = 600L
        const val ACK_TIMEOUT_MS = 3200L
        const val MAX_FOLLOW_RETRIES = 3
    }
}
