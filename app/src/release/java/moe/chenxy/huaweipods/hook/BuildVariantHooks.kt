package moe.chenxy.huaweipods.hook

internal object BuildVariantHooks {
    fun supportsPackage(packageName: String): Boolean = packageName == "com.huawei.smartaudio"

    fun installForPackage(entry: HookEntry, packageName: String, classLoader: ClassLoader) {
        if (packageName != "com.huawei.smartaudio") return
        if (packageName == "com.huawei.smartaudio") {
            entry.loadHook(
                "smart-audio-battery-relay",
                SmartAudioBatteryRelayHook,
                classLoader,
                packageName,
            )
        }
        entry.loadHook("smart-audio-hvs", SmartAudioHvsHook, classLoader, packageName)
        entry.loadHook(
            "smart-audio-freeclip2-bridge",
            SmartAudioFreeClip2BridgeHook,
            classLoader,
            packageName,
        )
    }
}
