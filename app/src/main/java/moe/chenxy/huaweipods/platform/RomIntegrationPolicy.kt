package moe.chenxy.huaweipods.platform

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
     * Phase 2A 默认在 OriginOS 上关闭内置 ColorOS L2HC Hook，直到 Phase 2B 合并 MTK Android 17
     * 原生编解码引擎，避免未适配 ABI 导致蓝牙进程异常或与独立 CodecInjector 冲突。
     */
    fun defaultL2hcEnabled(family: RomFamily): Boolean = family != RomFamily.ORIGIN_OS

    fun notificationHostPackage(): String = BLUETOOTH_PACKAGE
}
