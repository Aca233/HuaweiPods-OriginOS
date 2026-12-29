package moe.chenxy.huaweipods.hook

import moe.chenxy.huaweipods.platform.RomFamily
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.BatteryParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.PodParams
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginOsBatteryBridgeTest {
    @Test
    fun `encodes and decodes 4-byte big-endian vivo metadata integers`() {
        assertArrayEquals(byteArrayOf(0, 0, 0, 85), vivoIntToBigEndianBytes(85))
        assertArrayEquals(
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            vivoIntToBigEndianBytes(-1),
        )
        assertEquals(85, vivoBigEndianBytesToInt(vivoIntToBigEndianBytes(85)))
        assertEquals(-1, vivoBigEndianBytesToInt(vivoIntToBigEndianBytes(-1)))
        assertEquals(7, vivoBigEndianBytesToInt(vivoIntToBigEndianBytes(7)))
        assertEquals(42, vivoBigEndianBytesToInt("42".toByteArray()))
        assertNull(vivoBigEndianBytesToInt(null))
        assertNull(vivoBigEndianBytesToInt(byteArrayOf()))
    }

    @Test
    fun `computes vivo charge bitmask and 3-segment payload`() {
        val battery = BatteryParams(
            left = PodParams(battery = 92, isCharging = true, isConnected = true),
            right = PodParams(battery = 87, isCharging = false, isConnected = true),
            case = PodParams(battery = 65, isCharging = true, isConnected = true),
        )
        val payload = originOsBatteryPayload(battery)
        assertEquals(92, payload.left)
        assertEquals(87, payload.right)
        assertEquals(65, payload.case)
        assertEquals(VIVO_CHARGE_LEFT_BIT or VIVO_CHARGE_CASE_BIT, payload.chargeStatus)
        assertEquals(87, payload.aggregate)
    }

    @Test
    fun `disconnected pods emit unknown level and clear their charge bit`() {
        val battery = BatteryParams(
            left = PodParams(battery = 50, isCharging = true, isConnected = false),
            right = PodParams(battery = 74, isCharging = true, isConnected = true),
            case = PodParams(battery = 100, isCharging = true, isConnected = false),
        )
        val payload = originOsBatteryPayload(battery)
        assertEquals(VIVO_BATTERY_UNKNOWN, payload.left)
        assertEquals(74, payload.right)
        assertEquals(VIVO_BATTERY_UNKNOWN, payload.case)
        assertEquals(VIVO_CHARGE_RIGHT_BIT, payload.chargeStatus)
        assertEquals(74, payload.aggregate)
    }

    @Test
    fun `aggregate battery falls back to case when neither earbud is connected`() {
        val battery = BatteryParams(
            left = PodParams(battery = 0, isCharging = false, isConnected = false),
            right = PodParams(battery = 0, isCharging = false, isConnected = false),
            case = PodParams(battery = 40, isCharging = false, isConnected = true),
        )
        assertEquals(40, vivoAggregateBatteryLevel(battery))
    }

    @Test
    fun `suppresses VivoBatteryHelper SPPBatteryHelper only for OriginOS supported Huawei routes`() {
        assertTrue(shouldSuppressVivoSppBattery(RomFamily.ORIGIN_OS, HuaweiDeviceRoute.HUAWEI_FREECLIP2))
        assertTrue(shouldSuppressVivoSppBattery(RomFamily.ORIGIN_OS, HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO4))
        assertFalse(shouldSuppressVivoSppBattery(RomFamily.ORIGIN_OS, HuaweiDeviceRoute.UNSUPPORTED))
        assertFalse(shouldSuppressVivoSppBattery(RomFamily.COLOR_OS, HuaweiDeviceRoute.HUAWEI_FREECLIP2))
        assertFalse(shouldSuppressVivoSppBattery(RomFamily.GENERIC_ANDROID, HuaweiDeviceRoute.HUAWEI_FREECLIP2))
    }
}
