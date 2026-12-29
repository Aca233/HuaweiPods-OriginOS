package moe.chenxy.huaweipods.platform

import android.os.Build
import java.util.Locale

enum class RomFamily {
    COLOR_OS,
    ORIGIN_OS,
    GENERIC_ANDROID,
}

/** 识别 ColorOS 与 OriginOS，并在各自 ROM 上按需启用对应的原生系统集成。 */
object RomIntegrationPolicy {
    const val BLUETOOTH_PACKAGE = "com.android.bluetooth"
    const val SETTINGS_PACKAGE = "com.android.settings"
    const val SYSTEMUI_PACKAGE = "com.android.systemui"
    const val VIVO_SYSTEMUI_PLUGIN_PACKAGE = "com.vivo.systemuiplugin"
    const val SMART_AUDIO_PACKAGE = "com.huawei.smartaudio"
    const val OPLUS_MELODY_PACKAGE = "com.oplus.melody"
    const val OPLUS_WIRELESS_SETTINGS_PACKAGE = "com.oplus.wirelesssettings"
    const val HEYTAP_ACCESSORY_PACKAGE = "com.heytap.accessory"
    const val HEYTAP_MY_DEVICES_PACKAGE = "com.heytap.mydevices"

    fun detect(manufacturer: String?, brand: String?): RomFamily {
        val identity = listOf(manufacturer, brand)
            .joinToString(" ")
            .lowercase()
        return when {
            listOf("oppo", "oneplus", "realme", "oplus").any(identity::contains) ->
                RomFamily.COLOR_OS
            listOf("vivo", "iqoo").any(identity::contains) ->
                RomFamily.ORIGIN_OS
            else -> RomFamily.GENERIC_ANDROID
        }
    }

    /** 华为协议引擎、连接弹窗、常驻通知/原子岛与系统电量都运行在系统蓝牙进程中。 */
    fun requiredCoreScopes(family: RomFamily): Set<String> = setOf(BLUETOOTH_PACKAGE)

    /** 推荐勾选的 LSPosed 作用域，按 ROM 最小化暴露面。 */
    fun recommendedScopes(family: RomFamily): Set<String> = when (family) {
        RomFamily.ORIGIN_OS -> linkedSetOf(
            BLUETOOTH_PACKAGE,
            VIVO_SYSTEMUI_PLUGIN_PACKAGE,
            SETTINGS_PACKAGE,
            SMART_AUDIO_PACKAGE,
        )
        RomFamily.COLOR_OS -> linkedSetOf(
            BLUETOOTH_PACKAGE,
            HEYTAP_MY_DEVICES_PACKAGE,
            HEYTAP_ACCESSORY_PACKAGE,
            OPLUS_WIRELESS_SETTINGS_PACKAGE,
            SETTINGS_PACKAGE,
            SYSTEMUI_PACKAGE,
            SMART_AUDIO_PACKAGE,
        )
        RomFamily.GENERIC_ANDROID -> linkedSetOf(
            BLUETOOTH_PACKAGE,
            SMART_AUDIO_PACKAGE,
        )
    }

    fun colorOsHostPackages(): Set<String> = setOf(
        HEYTAP_ACCESSORY_PACKAGE,
        HEYTAP_MY_DEVICES_PACKAGE,
        OPLUS_MELODY_PACKAGE,
        OPLUS_WIRELESS_SETTINGS_PACKAGE,
    )

    fun originOsHostPackages(): Set<String> = setOf(
        VIVO_SYSTEMUI_PLUGIN_PACKAGE,
        SETTINGS_PACKAGE,
        SMART_AUDIO_PACKAGE,
    )

    /** 是否启用佩戴检测闸门与双设备锁定轮询。 */
    fun supportsWearRouteControl(family: RomFamily): Boolean =
        family == RomFamily.COLOR_OS || family == RomFamily.ORIGIN_OS

    /**
     * Phase 2B 合并了 MediaTek Android 17 (vivo OriginOS 7) 原生 L2HC 2.0 + HVS 1.5 引擎，
     * OriginOS 与 ColorOS 默认均启用内置 L2HC（用户仍可在模块设置页按需关闭）。
     */
    fun defaultL2hcEnabled(family: RomFamily): Boolean = true

    fun isVivoMtkPlatform(
        manufacturer: String?,
        brand: String?,
        hardware: String?,
        socManufacturer: String?,
        boardPlatform: String? = null,
        mtkPlatform: String? = null,
    ): Boolean {
        if (detect(manufacturer, brand) != RomFamily.ORIGIN_OS) return false
        if (startsWithMt(hardware) || startsWithMt(boardPlatform) || startsWithMt(mtkPlatform)) {
            return true
        }
        return socManufacturer?.trim()?.lowercase(Locale.ROOT)?.contains("mediatek") == true
    }

    fun isCurrentOriginOsMtk(): Boolean = isVivoMtkPlatform(
        manufacturer = safeBuildField { Build.MANUFACTURER },
        brand = safeBuildField { Build.BRAND },
        hardware = safeBuildField { Build.HARDWARE },
        socManufacturer = safeBuildField { Build.SOC_MANUFACTURER },
        boardPlatform = safeSystemProperty("ro.board.platform"),
        mtkPlatform = safeSystemProperty("ro.mediatek.platform"),
    )

    fun l2hcCodecIndex(isOriginOsMtk: Boolean): Int = if (isOriginOsMtk) 5 else 17

    private fun startsWithMt(value: String?): Boolean {
        val s = value?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return s.startsWith("mt") && s.length >= 4 && s[2].isDigit()
    }

    private inline fun safeBuildField(read: () -> String?): String? =
        runCatching(read).getOrNull()

    private fun safeSystemProperty(key: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        cls.getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String
    }.getOrNull()

    fun notificationHostPackage(): String = BLUETOOTH_PACKAGE
}
