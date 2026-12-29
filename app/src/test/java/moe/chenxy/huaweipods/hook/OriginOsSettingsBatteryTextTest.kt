package moe.chenxy.huaweipods.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginOsSettingsBatteryTextTest {
    @Test
    fun `decodes vivo big-endian metadata into three-part battery with charging flags`() {
        val battery = OriginOsSettingsBatteryText.fromVivoMetadata(
            leftBytes = vivoIntToBigEndianBytes(88),
            rightBytes = vivoIntToBigEndianBytes(91),
            caseBytes = vivoIntToBigEndianBytes(64),
            chargeBytes = vivoIntToBigEndianBytes(VIVO_CHARGE_LEFT_BIT or VIVO_CHARGE_CASE_BIT),
        )
        assertEquals(
            "左耳 88%⚡  右耳 91%  充电盒 64%⚡",
            OriginOsSettingsBatteryText.formatLine(battery, chinese = true),
        )
        assertEquals(
            "L 88%⚡  R 91%  Case 64%⚡",
            OriginOsSettingsBatteryText.formatLine(battery, chinese = false),
        )
    }

    @Test
    fun `rewrites CachedBluetoothDevice connection summary without duplicating single battery`() {
        val battery = OriginOsThreePartBattery(left = 90, right = 95, case = 80)
        assertEquals(
            "已连接，用于通话和媒体\n左耳 90%  右耳 95%  充电盒 80%",
            OriginOsSettingsBatteryText.rewriteConnectionSummary(
                rawSummary = "已连接，用于通话和媒体，电量 90%",
                battery = battery,
                chinese = true,
            ),
        )
        assertEquals(
            "Connected for calls and media\nL 90%  R 95%  Case 80%",
            OriginOsSettingsBatteryText.rewriteConnectionSummary(
                rawSummary = "Connected for calls and media, 90% battery",
                battery = battery,
                chinese = false,
            ),
        )
        assertNull(
            OriginOsSettingsBatteryText.rewriteConnectionSummary(
                rawSummary = "",
                battery = battery,
                chinese = true,
            ),
        )
    }

    @Test
    fun `guards connection summary rewrite on active connected state`() {
        assertTrue(OriginOsSettingsBatteryText.shouldRewriteConnectionSummary(true, "已连接，用于通话和媒体"))
        assertFalse(OriginOsSettingsBatteryText.shouldRewriteConnectionSummary(false, "正在连接..."))
        assertFalse(OriginOsSettingsBatteryText.shouldRewriteConnectionSummary(false, "正在断开连接..."))
        assertFalse(OriginOsSettingsBatteryText.shouldRewriteConnectionSummary(null, "已配对"))
        assertFalse(OriginOsSettingsBatteryText.shouldRewriteConnectionSummary(true, ""))
        assertFalse(OriginOsSettingsBatteryText.shouldRewriteConnectionSummary(true, "   "))
    }
}
