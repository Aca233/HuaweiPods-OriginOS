package moe.chenxy.huaweipods.l2hc

import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HvsActivationPolicyTest {
    @Test
    fun routesOnlyVerifiedFreeClipWithL2hcAndAssetsReady() {
        assertTrue(
            HvsActivationPolicy.shouldRouteSpatialToHvs(
                HuaweiDeviceRoute.HUAWEI_FREECLIP2,
                "HUAWEI FreeClip 2",
                isL2hcActive = true,
                hvsAssetsReady = true,
            ),
        )
        assertFalse(
            HvsActivationPolicy.shouldRouteSpatialToHvs(
                HuaweiDeviceRoute.HUAWEI_FREECLIP2,
                "HUAWEI FreeClip 2",
                isL2hcActive = false,
                hvsAssetsReady = true,
            ),
        )
        assertFalse(
            HvsActivationPolicy.shouldRouteSpatialToHvs(
                HuaweiDeviceRoute.HUAWEI_FREECLIP2,
                "HUAWEI FreeClip 2",
                isL2hcActive = true,
                hvsAssetsReady = false,
            ),
        )
        assertFalse(
            HvsActivationPolicy.shouldRouteSpatialToHvs(
                HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5,
                "HUAWEI FreeBuds Pro 5",
                isL2hcActive = true,
                hvsAssetsReady = true,
            ),
        )
    }

    @Test
    fun mapsSpatialModesCleanly() {
        assertEquals(0, HvsActivationPolicy.toHvsMode(FreeClip2SpatialAudioMode.OFF))
        assertEquals(1, HvsActivationPolicy.toHvsMode(FreeClip2SpatialAudioMode.HEAD_TRACKING))
        assertEquals(2, HvsActivationPolicy.toHvsMode(FreeClip2SpatialAudioMode.FIXED))
        assertEquals(FreeClip2SpatialAudioMode.OFF, HvsActivationPolicy.fromHvsMode(false, 1))
        assertEquals(FreeClip2SpatialAudioMode.HEAD_TRACKING, HvsActivationPolicy.fromHvsMode(true, 1))
        assertEquals(FreeClip2SpatialAudioMode.FIXED, HvsActivationPolicy.fromHvsMode(true, 2))
    }

    @Test
    fun ignoresSmartAudioEchoesWhenHvsOwnsSessionOrJustWrote() {
        // 1. 本模块发起的刷新查询不得覆盖正在接管的 HVS。
        assertTrue(
            HvsActivationPolicy.shouldIgnoreSmartAudioSpatialMode(
                hvsControlling = true,
                hvsDisabledIndependentSpatial = false,
                wasOurQuery = true,
                incomingMode = FreeClip2SpatialAudioMode.HEAD_TRACKING,
                elapsedSinceLocalHvsWriteMs = 10_000L,
            ),
        )
        // 2. 本地 HVS 写入（包括关闭）后的 4 秒防抖窗口内忽略异步旧态。
        assertTrue(
            HvsActivationPolicy.shouldIgnoreSmartAudioSpatialMode(
                hvsControlling = false,
                hvsDisabledIndependentSpatial = false,
                wasOurQuery = false,
                incomingMode = FreeClip2SpatialAudioMode.HEAD_TRACKING,
                elapsedSinceLocalHvsWriteMs = HvsActivationPolicy.SMART_AUDIO_ECHO_GUARD_MS - 1L,
            ),
        )
        // 3. HVS 主动关闭独立空间音频后，忽略智慧音频被动读到的 OFF。
        assertTrue(
            HvsActivationPolicy.shouldIgnoreSmartAudioSpatialMode(
                hvsControlling = true,
                hvsDisabledIndependentSpatial = true,
                wasOurQuery = false,
                incomingMode = FreeClip2SpatialAudioMode.OFF,
                elapsedSinceLocalHvsWriteMs = 10_000L,
            ),
        )
        // 4. 防抖窗口外用户在智慧音频里主动切换到 FIXED / HEAD_TRACKING 允许同步。
        assertFalse(
            HvsActivationPolicy.shouldIgnoreSmartAudioSpatialMode(
                hvsControlling = true,
                hvsDisabledIndependentSpatial = true,
                wasOurQuery = false,
                incomingMode = FreeClip2SpatialAudioMode.FIXED,
                elapsedSinceLocalHvsWriteMs = HvsActivationPolicy.SMART_AUDIO_ECHO_GUARD_MS,
            ),
        )
        // 5. 未由 HVS 主动关闭独立空间音频时，允许智慧音频上报 OFF 同步关闭。
        assertFalse(
            HvsActivationPolicy.shouldIgnoreSmartAudioSpatialMode(
                hvsControlling = true,
                hvsDisabledIndependentSpatial = false,
                wasOurQuery = false,
                incomingMode = FreeClip2SpatialAudioMode.OFF,
                elapsedSinceLocalHvsWriteMs = HvsActivationPolicy.SMART_AUDIO_ECHO_GUARD_MS,
            ),
        )
    }
}
