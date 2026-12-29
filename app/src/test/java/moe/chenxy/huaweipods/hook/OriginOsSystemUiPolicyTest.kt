package moe.chenxy.huaweipods.hook

import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.NoiseControlMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginOsSystemUiPolicyTest {
    @Test
    fun `formats compact Bluetooth QS tile subtitle only for single matching connected pod`() {
        val pod = ColorOsPodBattery(
            address = "AA:BB:CC:DD:EE:FF",
            left = 90,
            leftConnected = true,
            right = 85,
            rightConnected = true,
            case = 70,
            caseConnected = true,
            name = "HUAWEI FreeClip 2",
        )
        assertEquals(
            "左90% 右85% 盒70%",
            rewriteOriginOsBluetoothTileSubtitle(
                enabled = true,
                connected = true,
                addresses = listOf("aa:bb:cc:dd:ee:ff"),
                pod = pod,
                chinese = true,
            ),
        )
        assertEquals(
            "L90% R85% C70%",
            rewriteOriginOsBluetoothTileSubtitle(
                enabled = true,
                connected = true,
                addresses = listOf("AA:BB:CC:DD:EE:FF"),
                pod = pod,
                chinese = false,
            ),
        )
        assertNull(
            rewriteOriginOsBluetoothTileSubtitle(
                enabled = true,
                connected = true,
                addresses = listOf("AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66"),
                pod = pod,
                chinese = true,
            ),
        )
        assertNull(
            rewriteOriginOsBluetoothTileSubtitle(
                enabled = true,
                connected = true,
                addresses = listOf("11:22:33:44:55:66"),
                pod = pod,
                chinese = true,
            ),
        )
    }

    @Test
    fun `maps OriginOS NoiseReduction mode codes and versions accurately`() {
        assertEquals(ORIGIN_OS_NOISE_ANC, noiseModeToOriginOsCode(NoiseControlMode.NOISE_CANCELLATION))
        assertEquals(ORIGIN_OS_NOISE_OFF, noiseModeToOriginOsCode(NoiseControlMode.OFF))
        assertEquals(ORIGIN_OS_NOISE_TRANSPARENCY, noiseModeToOriginOsCode(NoiseControlMode.TRANSPARENCY))
        assertEquals(ORIGIN_OS_NOISE_OFF, noiseModeToOriginOsCode(null))

        assertEquals(NoiseControlMode.NOISE_CANCELLATION, originOsCodeToNoiseMode(ORIGIN_OS_NOISE_ANC))
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, originOsCodeToNoiseMode(ORIGIN_OS_NOISE_ADAPTIVE))
        assertEquals(NoiseControlMode.OFF, originOsCodeToNoiseMode(ORIGIN_OS_NOISE_OFF))
        assertEquals(NoiseControlMode.TRANSPARENCY, originOsCodeToNoiseMode(ORIGIN_OS_NOISE_TRANSPARENCY))
        assertNull(originOsCodeToNoiseMode(99))

        assertEquals(ORIGIN_OS_NOISE_VERSION_THREE_MODE, originOsNoiseVersion(HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5))
        assertEquals(ORIGIN_OS_NOISE_VERSION_TOGGLE, originOsNoiseVersion(HuaweiDeviceRoute.HUAWEI_FREEBUDS3))
        assertEquals(0, originOsNoiseVersion(HuaweiDeviceRoute.HUAWEI_FREECLIP2))
    }

    @Test
    fun `maps OriginOS SpatialVoice capability mask and mode codes accurately`() {
        assertEquals(ORIGIN_OS_SPATIAL_CAP_FULL, originOsSpatialCapability(HuaweiDeviceRoute.HUAWEI_FREECLIP2))
        assertEquals(0, originOsSpatialCapability(HuaweiDeviceRoute.HUAWEI_FREEBUDS3))

        assertEquals(ORIGIN_OS_SPATIAL_OFF, spatialModeToOriginOsCode(FreeClip2SpatialAudioMode.OFF))
        assertEquals(ORIGIN_OS_SPATIAL_FIXED, spatialModeToOriginOsCode(FreeClip2SpatialAudioMode.FIXED))
        assertEquals(ORIGIN_OS_SPATIAL_HEAD_TRACKING, spatialModeToOriginOsCode(FreeClip2SpatialAudioMode.HEAD_TRACKING))

        assertEquals(FreeClip2SpatialAudioMode.OFF, originOsCodeToSpatialMode(ORIGIN_OS_SPATIAL_OFF))
        assertEquals(FreeClip2SpatialAudioMode.FIXED, originOsCodeToSpatialMode(ORIGIN_OS_SPATIAL_FIXED))
        assertEquals(FreeClip2SpatialAudioMode.HEAD_TRACKING, originOsCodeToSpatialMode(ORIGIN_OS_SPATIAL_HEAD_TRACKING))
        assertNull(originOsCodeToSpatialMode(7))

        assertTrue(isOriginOsBluetoothVolumeDeviceType(3))
        assertTrue(isOriginOsBluetoothVolumeDeviceType(6))
        assertFalse(isOriginOsBluetoothVolumeDeviceType(0))
    }
}
