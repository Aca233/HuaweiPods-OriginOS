package moe.chenxy.huaweipods.hook

/**
 * 摘下耳机时的手机侧媒体策略。
 * - [SWITCH_TO_SPEAKER]：仅切换音频路由至手机扬声器（不广播 AUDIO_BECOMING_NOISY，尽量继续播放）。
 * - [PAUSE_MEDIA]：切换音频路由并暂停媒体，且仅在佩戴数量严格增加（0→1 / 1→2）时恢复播放。
 */
enum class WearRemoveMediaAction(val prefValue: Int) {
    SWITCH_TO_SPEAKER(0),
    PAUSE_MEDIA(1);

    companion object {
        fun fromPrefValue(value: Int): WearRemoveMediaAction =
            entries.firstOrNull { it.prefValue == value } ?: SWITCH_TO_SPEAKER
    }
}

enum class AudioRouteDecision {
    ROUTE_TO_EARBUDS,
    ROUTE_TO_PHONE_SEAMLESS,
    ROUTE_TO_PHONE_AND_PAUSE,
}

enum class WearMediaCommand {
    NONE,
    PAUSE,
    RESUME,
}

data class AudioRouteGateInput(
    val wearDetectionEnabled: Boolean,
    val wornCount: Int?,
    val lockedToOtherDevice: Boolean,
    val wearRemoveAction: WearRemoveMediaAction,
)

data class AudioRouteTransition(
    val decision: AudioRouteDecision,
    val decisionChanged: Boolean,
    val mediaCommand: WearMediaCommand,
)

/**
 * 纯逻辑状态机：综合处理连接锁定（`2B33`/`2B36`）与实时入耳状态（`2B25`）。
 *
 * 1. 锁定到其他设备（例如 Windows PC）优先级最高，强制走手机侧路由（媒体/通话/录音）。
 * 2. 佩戴检测开启且 `wornCount == 0` 时，按用户策略切到手机扬声器或暂停媒体。
 * 3. 单耳暂停/恢复严格按 `wornCount` 跳变触发，避免重复帧导致“暂停 1 秒后自动播放”。
 */
internal class ColorOsAudioRoutePolicyTracker {
    private var lastDecision = AudioRouteDecision.ROUTE_TO_EARBUDS
    private var lastWornCount: Int? = null
    private var pausedByWearPolicy = false

    fun evaluate(input: AudioRouteGateInput, isMusicActive: Boolean): AudioRouteTransition {
        val decision = when {
            input.lockedToOtherDevice -> AudioRouteDecision.ROUTE_TO_PHONE_SEAMLESS
            input.wearDetectionEnabled && input.wornCount == 0 -> when (input.wearRemoveAction) {
                WearRemoveMediaAction.PAUSE_MEDIA -> AudioRouteDecision.ROUTE_TO_PHONE_AND_PAUSE
                WearRemoveMediaAction.SWITCH_TO_SPEAKER -> AudioRouteDecision.ROUTE_TO_PHONE_SEAMLESS
            }
            else -> AudioRouteDecision.ROUTE_TO_EARBUDS
        }

        val mediaCommand = if (
            input.lockedToOtherDevice ||
            !input.wearDetectionEnabled ||
            input.wearRemoveAction != WearRemoveMediaAction.PAUSE_MEDIA
        ) {
            pausedByWearPolicy = false
            WearMediaCommand.NONE
        } else {
            val prev = lastWornCount
            val curr = input.wornCount
            when {
                prev != null && curr != null && curr < prev -> {
                    if (isMusicActive) {
                        pausedByWearPolicy = true
                        WearMediaCommand.PAUSE
                    } else {
                        WearMediaCommand.NONE
                    }
                }
                prev != null && curr != null && curr > prev && pausedByWearPolicy -> {
                    pausedByWearPolicy = false
                    WearMediaCommand.RESUME
                }
                else -> WearMediaCommand.NONE
            }
        }

        lastWornCount = if (input.wearDetectionEnabled) input.wornCount else null
        val decisionChanged = decision != lastDecision
        lastDecision = decision
        return AudioRouteTransition(
            decision = decision,
            decisionChanged = decisionChanged,
            mediaCommand = mediaCommand,
        )
    }

    fun reset() {
        lastDecision = AudioRouteDecision.ROUTE_TO_EARBUDS
        lastWornCount = null
        pausedByWearPolicy = false
    }
}
