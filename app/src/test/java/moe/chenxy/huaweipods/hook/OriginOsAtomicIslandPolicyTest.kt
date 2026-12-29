package moe.chenxy.huaweipods.hook

import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.BatteryParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.PodParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class OriginOsAtomicIslandPolicyTest {
    private val sampleBattery = BatteryParams(
        left = PodParams(battery = 90, isCharging = false, isConnected = true),
        right = PodParams(battery = 95, isCharging = true, isConnected = true),
        case = PodParams(battery = 80, isCharging = false, isConnected = true),
    )

    @Test
    fun `formats chip text and permanent content with battery and active mode`() {
        assertEquals("90%", originOsIslandChipText(sampleBattery))
        assertEquals(
            "左 90% · 右 95%⚡ · 盒 80% · 降噪",
            originOsIslandPermanentContent(
                battery = sampleBattery,
                route = HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO4,
                ancMode = NoiseControlMode.NOISE_CANCELLATION,
                spatialMode = null,
                chinese = true,
            ),
        )
        assertEquals(
            "L 90% · R 95%⚡ · Case 80% · Head Track",
            originOsIslandPermanentContent(
                battery = sampleBattery,
                route = HuaweiDeviceRoute.HUAWEI_FREECLIP2,
                ancMode = null,
                spatialMode = FreeClip2SpatialAudioMode.HEAD_TRACKING,
                chinese = false,
            ),
        )
    }

    @Test
    fun `selects ANC cycle action for ANC models and spatial cycle action for FreeClip 2`() {
        val ancAction = resolveOriginOsIslandAction(
            route = HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5,
            ancMode = NoiseControlMode.NOISE_CANCELLATION,
            spatialMode = null,
            chinese = true,
        )
        assertEquals(OriginOsIslandActionKind.CYCLE_ANC, ancAction.kind)
        assertEquals("通透", ancAction.label)

        val ancToggleOnlyAction = resolveOriginOsIslandAction(
            route = HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO4,
            ancMode = NoiseControlMode.NOISE_CANCELLATION,
            spatialMode = null,
            chinese = true,
        )
        assertEquals(OriginOsIslandActionKind.CYCLE_ANC, ancToggleOnlyAction.kind)
        assertEquals("关闭", ancToggleOnlyAction.label)

        val spatialAction = resolveOriginOsIslandAction(
            route = HuaweiDeviceRoute.HUAWEI_FREECLIP2,
            ancMode = null,
            spatialMode = FreeClip2SpatialAudioMode.FIXED,
            chinese = true,
        )
        assertEquals(OriginOsIslandActionKind.CYCLE_SPATIAL, spatialAction.kind)
        assertEquals(FreeClip2SpatialAudioMode.HEAD_TRACKING, spatialAction.nextSpatialMode)
        assertEquals("追踪", spatialAction.label)

        val noneAction = resolveOriginOsIslandAction(
            route = HuaweiDeviceRoute.HUAWEI_FREECLIP,
            ancMode = null,
            spatialMode = null,
            chinese = true,
        )
        assertEquals(OriginOsIslandActionKind.NONE, noneAction.kind)
    }

    @Test
    fun `cycles spatial audio modes cleanly`() {
        assertEquals(FreeClip2SpatialAudioMode.FIXED, nextOriginOsSpatialMode(null))
        assertEquals(FreeClip2SpatialAudioMode.FIXED, nextOriginOsSpatialMode(FreeClip2SpatialAudioMode.OFF))
        assertEquals(FreeClip2SpatialAudioMode.HEAD_TRACKING, nextOriginOsSpatialMode(FreeClip2SpatialAudioMode.FIXED))
        assertEquals(FreeClip2SpatialAudioMode.OFF, nextOriginOsSpatialMode(FreeClip2SpatialAudioMode.HEAD_TRACKING))
    }

    @Test
    fun `switches progress ring colors at 15 percent low-battery threshold`() {
        val normal = originOsIslandProgressColors(50)
        val low = originOsIslandProgressColors(15)
        assertNotEquals(normal.foregroundArgb, low.foregroundArgb)
        assertEquals(originOsIslandProgressColors(16), normal)
        assertEquals(originOsIslandProgressColors(5), low)
    }
}
