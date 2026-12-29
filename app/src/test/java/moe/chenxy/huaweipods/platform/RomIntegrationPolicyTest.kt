package moe.chenxy.huaweipods.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RomIntegrationPolicyTest {
    @Test
    fun `detects ColorOS family brands`() {
        listOf("OPPO", "OnePlus", "realme", "OPlus").forEach { brand ->
            assertEquals(brand, RomFamily.COLOR_OS, RomIntegrationPolicy.detect(brand, brand))
        }
    }

    @Test
    fun `detects OriginOS family brands`() {
        listOf("vivo", "VIVO", "iQOO", "iqoo").forEach { brand ->
            assertEquals(brand, RomFamily.ORIGIN_OS, RomIntegrationPolicy.detect(brand, brand))
        }
        assertEquals(RomFamily.ORIGIN_OS, RomIntegrationPolicy.detect("vivo", "PD2509"))
    }

    @Test
    fun `treats every other ROM as generic Android`() {
        listOf("Xiaomi", "Redmi", "Google", "samsung").forEach { brand ->
            assertEquals(brand, RomFamily.GENERIC_ANDROID, RomIntegrationPolicy.detect(brand, brand))
        }
    }

    @Test
    fun `OriginOS recommends only the four native scopes without system_server or systemui`() {
        assertEquals(
            setOf(
                RomIntegrationPolicy.BLUETOOTH_PACKAGE,
                RomIntegrationPolicy.VIVO_SYSTEMUI_PLUGIN_PACKAGE,
                RomIntegrationPolicy.SETTINGS_PACKAGE,
                RomIntegrationPolicy.SMART_AUDIO_PACKAGE,
            ),
            RomIntegrationPolicy.recommendedScopes(RomFamily.ORIGIN_OS),
        )
        assertEquals(
            setOf(RomIntegrationPolicy.BLUETOOTH_PACKAGE),
            RomIntegrationPolicy.requiredCoreScopes(RomFamily.ORIGIN_OS),
        )
        assertTrue(RomIntegrationPolicy.supportsWearRouteControl(RomFamily.ORIGIN_OS))
        assertTrue(RomIntegrationPolicy.supportsWearRouteControl(RomFamily.COLOR_OS))
        assertEquals(false, RomIntegrationPolicy.supportsWearRouteControl(RomFamily.GENERIC_ANDROID))
        assertEquals(false, RomIntegrationPolicy.defaultL2hcEnabled(RomFamily.ORIGIN_OS))
        assertEquals(true, RomIntegrationPolicy.defaultL2hcEnabled(RomFamily.COLOR_OS))
    }

    @Test
    fun `ColorOS only requires the portable Bluetooth protocol scope`() {
        assertEquals(
            setOf(RomIntegrationPolicy.BLUETOOTH_PACKAGE),
            RomIntegrationPolicy.requiredCoreScopes(RomFamily.COLOR_OS),
        )
    }

    @Test
    fun `declares known ColorOS integration hosts`() {
        val packages = RomIntegrationPolicy.colorOsHostPackages()
        assertTrue("com.heytap.accessory" in packages)
        assertTrue("com.heytap.mydevices" in packages)
        assertTrue("com.oplus.melody" in packages)
        assertTrue("com.oplus.wirelesssettings" in packages)
    }

    @Test
    fun `routes notifications to the system Bluetooth process`() {
        assertEquals(
            RomIntegrationPolicy.BLUETOOTH_PACKAGE,
            RomIntegrationPolicy.notificationHostPackage(),
        )
    }
}
