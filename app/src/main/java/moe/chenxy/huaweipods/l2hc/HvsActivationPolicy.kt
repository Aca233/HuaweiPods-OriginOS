package moe.chenxy.huaweipods.l2hc

import java.util.Locale
import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute

/**
 * 纯 JVM 策略：判定哪些设备/连接场景应把空间音频路由到原生 HVS 1.5。
 */
object HvsActivationPolicy {
    const val SMART_AUDIO_ECHO_GUARD_MS = 4_000L

    fun isVerifiedHvsRoute(route: HuaweiDeviceRoute, deviceName: String?): Boolean {
        if (route == HuaweiDeviceRoute.HUAWEI_FREECLIP ||
            route == HuaweiDeviceRoute.HUAWEI_FREECLIP2
        ) {
            return true
        }
        return deviceName?.lowercase(Locale.ROOT)?.contains("freeclip") == true
    }

    fun shouldRouteSpatialToHvs(
        route: HuaweiDeviceRoute,
        deviceName: String?,
        isL2hcActive: Boolean,
        hvsAssetsReady: Boolean,
    ): Boolean = isVerifiedHvsRoute(route, deviceName) && isL2hcActive && hvsAssetsReady

    /**
     * 防止智慧音频的异步旧状态或 HVS 主动关闭 `2B B4 18` 后的回显把本地 HVS 状态覆盖回去。
     */
    fun shouldIgnoreSmartAudioSpatialMode(
        hvsControlling: Boolean,
        hvsDisabledIndependentSpatial: Boolean,
        wasOurQuery: Boolean,
        incomingMode: FreeClip2SpatialAudioMode,
        elapsedSinceLocalHvsWriteMs: Long?,
    ): Boolean {
        if (hvsControlling && wasOurQuery) return true
        if (elapsedSinceLocalHvsWriteMs != null &&
            elapsedSinceLocalHvsWriteMs in 0L until SMART_AUDIO_ECHO_GUARD_MS
        ) {
            return true
        }
        if (hvsControlling &&
            hvsDisabledIndependentSpatial &&
            incomingMode == FreeClip2SpatialAudioMode.OFF
        ) {
            return true
        }
        return false
    }

    fun toHvsMode(mode: FreeClip2SpatialAudioMode): Int = when (mode) {
        FreeClip2SpatialAudioMode.OFF -> 0
        FreeClip2SpatialAudioMode.HEAD_TRACKING -> 1
        FreeClip2SpatialAudioMode.FIXED -> 2
    }

    fun fromHvsMode(enabled: Boolean, mode: Int): FreeClip2SpatialAudioMode {
        if (!enabled) return FreeClip2SpatialAudioMode.OFF
        return when (mode) {
            1 -> FreeClip2SpatialAudioMode.HEAD_TRACKING
            2 -> FreeClip2SpatialAudioMode.FIXED
            else -> FreeClip2SpatialAudioMode.OFF
        }
    }
}
