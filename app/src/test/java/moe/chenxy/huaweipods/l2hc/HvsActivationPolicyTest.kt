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
}
