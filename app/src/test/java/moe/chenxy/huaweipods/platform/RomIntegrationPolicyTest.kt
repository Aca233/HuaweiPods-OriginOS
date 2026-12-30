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
    fun `OriginOS recommends only the four native scopes including systemui host but not system_server`() {
        assertEquals(
            setOf(
                RomIntegrationPolicy.BLUETOOTH_PACKAGE,
                RomIntegrationPolicy.SYSTEMUI_PACKAGE,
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
        assertEquals(true, RomIntegrationPolicy.defaultL2hcEnabled(RomFamily.ORIGIN_OS))
        assertEquals(true, RomIntegrationPolicy.defaultL2hcEnabled(RomFamily.COLOR_OS))
    }

    @Test
    fun `detects vivo MediaTek OriginOS platform and maps L2HC codec index`() {
        assertTrue(
            RomIntegrationPolicy.isVivoMtkPlatform(
                manufacturer = "vivo",
                brand = "vivo",
                hardware = "mt6993",
                socManufacturer = "Mediatek",
            ),
        )
        assertTrue(
            RomIntegrationPolicy.isVivoMtkPlatform(
                manufacturer = "vivo",
                brand = "iQOO",
                hardware = "unknown",
                socManufacturer = "MediaTek",
            ),
        )
        assertEquals(
            false,
            RomIntegrationPolicy.isVivoMtkPlatform(
                manufacturer = "OPPO",
                brand = "OnePlus",
                hardware = "mt6993",
                socManufacturer = "Mediatek",
            ),
        )
        assertEquals(
            false,
            RomIntegrationPolicy.isVivoMtkPlatform(
                manufacturer = "vivo",
                brand = "vivo",
                hardware = "qcom",
                socManufacturer = "Qualcomm",
            ),
        )
        assertEquals(5, RomIntegrationPolicy.l2hcCodecIndex(isOriginOsMtk = true))
        assertEquals(17, RomIntegrationPolicy.l2hcCodecIndex(isOriginOsMtk = false))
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
