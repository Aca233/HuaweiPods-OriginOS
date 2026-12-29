package moe.chenxy.huaweipods.hook

import android.content.SharedPreferences
import java.util.Optional
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.l2hc.resolveA2dpServiceFromClasses
import moe.chenxy.huaweipods.platform.RomFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginOsCompatGuardsTest {
    @Test
    fun `ConfigManager defaults l2hcEnabled on for both OriginOS and ColorOS and respects explicit disable`() {
        val emptyPrefs = InMemorySharedPreferences()
        val originConfig = ConfigManager.readConfigForRom(emptyPrefs, "test", RomFamily.ORIGIN_OS)
        val colorConfig = ConfigManager.readConfigForRom(emptyPrefs, "test", RomFamily.COLOR_OS)
        assertTrue(originConfig.l2hcEnabled)
        assertTrue(colorConfig.l2hcEnabled)

        val explicitDisablePrefs = InMemorySharedPreferences(
            mapOf(ConfigManager.PREF_KEY_L2HC_ENABLED to false),
        )
        assertFalse(
            ConfigManager.readConfigForRom(explicitDisablePrefs, "test", RomFamily.ORIGIN_OS).l2hcEnabled,
        )
    }

    @Test
    fun `resolves A2dpService via Android 17 getAdapterService Optional without deprecatedGetAdapterService`() {
        assertSame(
            FAKE_A2DP_SERVICE,
            resolveA2dpServiceFromClasses(null, FakeAndroid17AdapterService::class.java),
        )
        assertSame(
            FAKE_A2DP_SERVICE,
            resolveA2dpServiceFromClasses(FakeStaticA2dpService::class.java, null),
        )
        assertSame(
            FAKE_A2DP_SERVICE,
            resolveA2dpServiceFromClasses(null, FakeFieldOnlyAdapterService::class.java),
        )
    }

    @Test
    fun `SmartAudio CurrentDeviceBus guard rejects unrelated classes such as ZXing q7_a`() {
        assertTrue(SmartAudioFreeClip2BridgeHook.isCompatibleCurrentDeviceBusClass(FakeHuaweiBus::class.java))
        assertFalse(SmartAudioFreeClip2BridgeHook.isCompatibleCurrentDeviceBusClass(FakeZxingClass::class.java))
        assertFalse(SmartAudioFreeClip2BridgeHook.isCompatibleCurrentDeviceBusClass(FakeUnrelatedInterface::class.java))
    }

    private interface FakeHuaweiBus {
        fun getDeviceInfo(): Any?
    }

    private class FakeZxingClass {
        fun decode(): String = "zxing"
    }

    private interface FakeUnrelatedInterface {
        fun runSomething()
    }

    @Suppress("unused")
    private class FakeStaticA2dpService {
        companion object {
            @JvmStatic
            fun getA2dpService(): Any = FAKE_A2DP_SERVICE
        }
    }

    @Suppress("unused")
    private class FakeAndroid17AdapterService {
        fun getA2dpService(): Optional<Any> = Optional.of(FAKE_A2DP_SERVICE)

        companion object {
            @JvmStatic
            fun getAdapterService(): FakeAndroid17AdapterService = FakeAndroid17AdapterService()
        }
    }

    @Suppress("unused")
    private class FakeFieldOnlyAdapterService {
        fun getA2dpService(): Any = FAKE_A2DP_SERVICE

        companion object {
            @JvmField
            val sAdapterService: FakeFieldOnlyAdapterService = FakeFieldOnlyAdapterService()
        }
    }

    private class InMemorySharedPreferences(
        private val data: Map<String, Any?> = emptyMap(),
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    companion object {
        private val FAKE_A2DP_SERVICE = Any()
    }
}
