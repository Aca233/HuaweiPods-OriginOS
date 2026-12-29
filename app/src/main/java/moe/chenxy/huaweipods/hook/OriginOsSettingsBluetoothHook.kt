package moe.chenxy.huaweipods.hook

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.MainActivity
import moe.chenxy.huaweipods.platform.RomFamily
import moe.chenxy.huaweipods.platform.RomIntegrationPolicy
import moe.chenxy.huaweipods.pods.isSupported
import moe.chenxy.huaweipods.pods.resolveHuaweiDeviceRoute

internal data class OriginOsThreePartBattery(
    val left: Int?,
    val leftCharging: Boolean = false,
    val right: Int?,
    val rightCharging: Boolean = false,
    val case: Int?,
    val caseCharging: Boolean = false,
) {
    fun hasAny(): Boolean = left != null || right != null || case != null
}

internal object OriginOsSettingsBatteryText {
    private val SINGLE_BATTERY_CLAUSE_ZH = Regex("""[，,]\s*电量\s*\d{1,3}\s*%""")
    private val SINGLE_BATTERY_CLAUSE_EN = Regex("""[，,]\s*(?:battery\s*)?\d{1,3}\s*%(?:\s*battery)?""", RegexOption.IGNORE_CASE)

    fun fromPodBattery(pod: ColorOsPodBattery?): OriginOsThreePartBattery? {
        if (pod == null) return null
        val result = OriginOsThreePartBattery(
            left = pod.left.takeIf { pod.leftConnected }?.coerceIn(0, 100),
            right = pod.right.takeIf { pod.rightConnected }?.coerceIn(0, 100),
            case = pod.case.takeIf { pod.caseConnected }?.coerceIn(0, 100),
        )
        return result.takeIf { it.hasAny() }
    }

    fun fromVivoMetadata(
        leftBytes: ByteArray?,
        rightBytes: ByteArray?,
        caseBytes: ByteArray?,
        chargeBytes: ByteArray?,
    ): OriginOsThreePartBattery? {
        val left = vivoBigEndianBytesToInt(leftBytes)?.takeIf { it in 0..100 }
        val right = vivoBigEndianBytesToInt(rightBytes)?.takeIf { it in 0..100 }
        val case = vivoBigEndianBytesToInt(caseBytes)?.takeIf { it in 0..100 }
        val chargeMask = vivoBigEndianBytesToInt(chargeBytes) ?: 0
        val result = OriginOsThreePartBattery(
            left = left,
            leftCharging = (chargeMask and VIVO_CHARGE_LEFT_BIT) != 0,
            right = right,
            rightCharging = (chargeMask and VIVO_CHARGE_RIGHT_BIT) != 0,
            case = case,
            caseCharging = (chargeMask and VIVO_CHARGE_CASE_BIT) != 0,
        )
        return result.takeIf { it.hasAny() }
    }

    fun formatLine(battery: OriginOsThreePartBattery?, chinese: Boolean): String? {
        if (battery == null || !battery.hasAny()) return null
        val parts = buildList {
            battery.left?.let {
                add("${if (chinese) "左耳" else "L"} $it%${if (battery.leftCharging) "⚡" else ""}")
            }
            battery.right?.let {
                add("${if (chinese) "右耳" else "R"} $it%${if (battery.rightCharging) "⚡" else ""}")
            }
            battery.case?.let {
                add("${if (chinese) "充电盒" else "Case"} $it%${if (battery.caseCharging) "⚡" else ""}")
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("  ")
    }

    fun shouldRewriteConnectionSummary(
        isConnected: Boolean?,
        rawSummary: String?,
    ): Boolean = isConnected == true && !rawSummary.isNullOrBlank()

    /**
     * Rewrites OriginOS 7 `CachedBluetoothDevice.getConnectionSummary(boolean)` output so the
     * paired device list shows OriginOS-native L/R/Case battery on a second line (matching vivo
     * TWS `getTwsSummary` style) without duplicating the single-value percentage.
     */
    fun rewriteConnectionSummary(
        rawSummary: String?,
        battery: OriginOsThreePartBattery?,
        chinese: Boolean,
    ): String? {
        val raw = rawSummary?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val batteryLine = formatLine(battery, chinese) ?: return null
        if (raw.contains(batteryLine)) return null
        val cleanedFirstLine = raw.lineSequence().first().let { line ->
            SINGLE_BATTERY_CLAUSE_ZH.replace(line, "").let { stripped ->
                SINGLE_BATTERY_CLAUSE_EN.replace(stripped, "")
            }.trim().trimEnd('，', ',')
        }
        val prefix = cleanedFirstLine.ifBlank { raw.lineSequence().first().trim() }
        return "$prefix\n$batteryLine"
    }
}

/**
 * OriginOS 7 Bluetooth Settings integration (`com.android.settings`):
 * 1. Hooks `com.vivo.settings.bluetooth.settingslib.CachedBluetoothDevice.getConnectionSummary(boolean)`
 *    to render 3-segment L/R/Case battery in the Bluetooth paired-device list.
 * 2. Hooks `com.vivo.settings.bluetooth.BluetoothDeviceDetailsFragment` (`VivoSubSettings`) to
 *    inject a live L/R/Case battery readout and a "HuaweiPods / 华为耳机设置" shortcut entry.
 */
internal object OriginOsSettingsBluetoothHook : HookContext() {
    private const val TAG = "HuaweiPods-OriginSettings"
    private const val CACHED_DEVICE_CLASS =
        "com.vivo.settings.bluetooth.settingslib.CachedBluetoothDevice"
    private const val DETAILS_FRAGMENT_CLASS =
        "com.vivo.settings.bluetooth.BluetoothDeviceDetailsFragment"
    private const val PREFERENCE_CLASS = "androidx.preference.Preference"
    private const val PREF_CLICK_LISTENER_CLASS =
        "androidx.preference.Preference\$OnPreferenceClickListener"

    private const val PREF_KEY_BATTERY = "huaweipods_originos_battery"
    private const val PREF_KEY_SETTINGS_ENTRY = "huaweipods_originos_settings_entry"
    private const val PREF_ORDER_BATTERY = -20
    private const val PREF_ORDER_SETTINGS_ENTRY = -19

    private val main = Handler(Looper.getMainLooper())
    private val lifecycleLock = Any()
    private val activeDetailFragments = WeakHashMap<Any, Unit>()
    private val loggedOnce = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var source: ColorOsBatterySource? = null
    @Volatile
    private var stopped = false

    private val refreshDetails = Runnable { if (!stopped) refreshTrackedDetailFragments() }

    private val isOriginOs: Boolean by lazy {
        RomIntegrationPolicy.detect(Build.MANUFACTURER, Build.BRAND) == RomFamily.ORIGIN_OS
    }

    override fun onHook() {
        if (!isOriginOs) return
        stopped = false

        runCatching {
            hookAfter(
                Application::class.java.getDeclaredMethod("attach", Context::class.java)
                    .apply { isAccessible = true },
            ) { (instance as? Application)?.let(::attachSource) }
        }.onFailure { Log.w(TAG, "Settings application attach hook unavailable", it) }

        currentApplicationOrNull()?.let(::attachSource)

        runCatching { hookCachedDeviceSummary() }
            .onSuccess { Log.i(TAG, "OriginOS CachedBluetoothDevice summary hook installed") }
            .onFailure { Log.w(TAG, "OriginOS CachedBluetoothDevice hook unavailable", it) }

        runCatching { hookDetailsFragment() }
            .onSuccess { Log.i(TAG, "OriginOS BluetoothDeviceDetailsFragment hook installed") }
            .onFailure { Log.w(TAG, "OriginOS BluetoothDeviceDetailsFragment hook unavailable", it) }
    }

    override fun onClose() {
        stopped = true
        main.removeCallbacksAndMessages(null)
        try {
            synchronized(lifecycleLock) {
                val previous = source
                source = null
                previous?.close()
            }
        } finally {
            removeInjectedPreferences()
            synchronized(activeDetailFragments) { activeDetailFragments.clear() }
            loggedOnce.clear()
        }
    }

    private fun attachSource(context: Context) {
        if (stopped) return
        main.post {
            synchronized(lifecycleLock) {
                if (stopped || source != null) return@synchronized
                runCatching {
                    val hostContext = context.applicationContext ?: context
                    val next = ColorOsBatterySource.forContext(hostContext, TAG) {
                        main.removeCallbacks(refreshDetails)
                        if (!stopped) main.post(refreshDetails)
                    }
                    next.start()
                    source = next
                    Log.i(TAG, "OriginOS Settings battery source attached")
                    main.post(refreshDetails)
                }.onFailure { Log.w(TAG, "OriginOS Settings battery source unavailable", it) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun hookCachedDeviceSummary() {
        val cachedClass = findClass(CACHED_DEVICE_CLASS)
        val method = cachedClass.getDeclaredMethod(
            "getConnectionSummary",
            Boolean::class.javaPrimitiveType!!,
        ).apply { isAccessible = true }

        hookAfter(method) {
            if (stopped) return@hookAfter
            val raw = result as? String ?: return@hookAfter
            if (raw.isBlank()) return@hookAfter
            val cached = instance ?: return@hookAfter
            runCatching {
                val isConnected = runCatching {
                    cached.method("isConnected").invoke(cached) as? Boolean
                }.getOrNull()
                if (!OriginOsSettingsBatteryText.shouldRewriteConnectionSummary(isConnected, raw)) {
                    return@runCatching
                }
                val device = cached.field("mDevice").get(cached) as? BluetoothDevice ?: return@runCatching
                val battery = resolveThreePartBattery(device) ?: return@runCatching
                val rewritten = OriginOsSettingsBatteryText.rewriteConnectionSummary(
                    rawSummary = raw,
                    battery = battery,
                    chinese = isChineseLocale(),
                ) ?: return@runCatching
                result = rewritten
            }.onFailure {
                if (loggedOnce.add("summary-error")) {
                    Log.w(TAG, "OriginOS CachedBluetoothDevice summary rewrite failed", it)
                }
            }
        }
    }

    private fun hookDetailsFragment() {
        val fragmentClass = findClass(DETAILS_FRAGMENT_CLASS)
        listOf("onResume", "onDeviceAttributesChanged").forEach { methodName ->
            runCatching {
                val method = fragmentClass.getDeclaredMethod(methodName).apply { isAccessible = true }
                hookAfter(method) {
                    if (stopped) return@hookAfter
                    val fragment = instance ?: return@hookAfter
                    synchronized(activeDetailFragments) { activeDetailFragments[fragment] = Unit }
                    updateDetailFragmentPreferences(fragment)
                }
            }.onFailure {
                Log.w(TAG, "BluetoothDeviceDetailsFragment.$methodName hook unavailable", it)
            }
        }
        runCatching {
            val onDestroy = fragmentClass.getDeclaredMethod("onDestroy").apply { isAccessible = true }
            hookBefore(onDestroy) {
                val fragment = instance ?: return@hookBefore
                synchronized(activeDetailFragments) { activeDetailFragments.remove(fragment) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun updateDetailFragmentPreferences(fragment: Any) {
        runCatching {
            val cachedDevice = fragment.field("mCachedDevice").get(fragment) ?: return@runCatching
            val btDevice = cachedDevice.method("getDevice").invoke(cachedDevice) as? BluetoothDevice
                ?: return@runCatching
            val address = btDevice.address?.takeIf(String::isNotBlank) ?: return@runCatching
            val name = runCatching { btDevice.name }.getOrNull()
            val managed = source?.get(address) != null || resolveHuaweiDeviceRoute(address, name).isSupported
            if (!managed) return@runCatching

            val prefScreen = fragment.method("getPreferenceScreen").invoke(fragment) ?: return@runCatching
            val prefContext = prefScreen.method("getContext").invoke(prefScreen) as? Context
                ?: return@runCatching
            val classLoader = fragment.javaClass.classLoader ?: return@runCatching
            val chinese = isChineseLocale()

            val battery = resolveThreePartBattery(btDevice)
            val batteryLine = OriginOsSettingsBatteryText.formatLine(battery, chinese)
            val existingBatteryPref = prefScreen.method("findPreference", CharSequence::class.java)
                .invoke(prefScreen, PREF_KEY_BATTERY)
            if (batteryLine != null) {
                val batteryPref = existingBatteryPref ?: createPreference(
                    classLoader = classLoader,
                    context = prefContext,
                    key = PREF_KEY_BATTERY,
                    order = PREF_ORDER_BATTERY,
                    selectable = false,
                ).also { pref ->
                    prefScreen.method("addPreference", Class.forName(PREFERENCE_CLASS, false, classLoader))
                        .invoke(prefScreen, pref)
                }
                batteryPref.method("setTitle", CharSequence::class.java)
                    .invoke(batteryPref, if (chinese) "耳机电量" else "Earbud battery")
                batteryPref.method("setSummary", CharSequence::class.java)
                    .invoke(batteryPref, batteryLine)
                batteryPref.method("setVisible", Boolean::class.javaPrimitiveType!!)
                    .invoke(batteryPref, true)
            } else if (existingBatteryPref != null) {
                existingBatteryPref.method("setVisible", Boolean::class.javaPrimitiveType!!)
                    .invoke(existingBatteryPref, false)
            }

            val existingEntryPref = prefScreen.method("findPreference", CharSequence::class.java)
                .invoke(prefScreen, PREF_KEY_SETTINGS_ENTRY)
            val entryPref = existingEntryPref ?: createPreference(
                classLoader = classLoader,
                context = prefContext,
                key = PREF_KEY_SETTINGS_ENTRY,
                order = PREF_ORDER_SETTINGS_ENTRY,
                selectable = true,
            ).also { pref ->
                val listenerClass = Class.forName(PREF_CLICK_LISTENER_CLASS, false, classLoader)
                val listener = Proxy.newProxyInstance(
                    classLoader,
                    arrayOf(listenerClass),
                ) { _, method, _ ->
                    if (method.name == "onPreferenceClick") {
                        openHuaweiPodsDetail(prefContext, address)
                        true
                    } else {
                        false
                    }
                }
                pref.method("setOnPreferenceClickListener", listenerClass).invoke(pref, listener)
                prefScreen.method("addPreference", Class.forName(PREFERENCE_CLASS, false, classLoader))
                    .invoke(prefScreen, pref)
            }
            entryPref.method("setTitle", CharSequence::class.java)
                .invoke(entryPref, if (chinese) "华为耳机设置" else "HuaweiPods settings")
            entryPref.method("setSummary", CharSequence::class.java)
                .invoke(entryPref, if (chinese) "降噪、空间音频、手势与固件功能" else "ANC, spatial audio, gestures & more")
            entryPref.method("setVisible", Boolean::class.javaPrimitiveType!!)
                .invoke(entryPref, true)
        }.onFailure {
            if (loggedOnce.add("detail-fragment-error")) {
                Log.w(TAG, "OriginOS BluetoothDeviceDetailsFragment update failed", it)
            }
        }
    }

    private fun createPreference(
        classLoader: ClassLoader,
        context: Context,
        key: String,
        order: Int,
        selectable: Boolean,
    ): Any {
        val prefClass = Class.forName(PREFERENCE_CLASS, false, classLoader)
        val pref = prefClass.getConstructor(Context::class.java).newInstance(context)
        pref.method("setKey", String::class.java).invoke(pref, key)
        pref.method("setOrder", Int::class.javaPrimitiveType!!).invoke(pref, order)
        pref.method("setPersistent", Boolean::class.javaPrimitiveType!!).invoke(pref, false)
        pref.method("setSelectable", Boolean::class.javaPrimitiveType!!).invoke(pref, selectable)
        return pref
    }

    private fun openHuaweiPodsDetail(context: Context, address: String) {
        runCatching {
            val intent = Intent().apply {
                setClassName(BuildConfig.APPLICATION_ID, MainActivity::class.java.name)
                putExtra("navigate_page", "earphone_detail")
                putExtra("device_address", address)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(intent)
        }.onFailure {
            Log.w(TAG, "Failed to open HuaweiPods detail from OriginOS Settings", it)
        }
    }

    private fun refreshTrackedDetailFragments() {
        val snapshot = synchronized(activeDetailFragments) { activeDetailFragments.keys.toList() }
        snapshot.forEach(::updateDetailFragmentPreferences)
    }

    private fun removeInjectedPreferences() {
        val snapshot = synchronized(activeDetailFragments) { activeDetailFragments.keys.toList() }
        snapshot.forEach { fragment ->
            runCatching {
                val screen = fragment.method("getPreferenceScreen").invoke(fragment) ?: return@runCatching
                val classLoader = fragment.javaClass.classLoader ?: return@runCatching
                val prefClass = Class.forName(PREFERENCE_CLASS, false, classLoader)
                listOf(PREF_KEY_BATTERY, PREF_KEY_SETTINGS_ENTRY).forEach { key ->
                    val pref = screen.method("findPreference", CharSequence::class.java)
                        .invoke(screen, key)
                    if (pref != null) {
                        screen.method("removePreference", prefClass).invoke(screen, pref)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveThreePartBattery(device: BluetoothDevice): OriginOsThreePartBattery? {
        val address = runCatching { device.address }.getOrNull() ?: return null
        val name = runCatching { device.name }.getOrNull()
        val fromSource = source?.get(address)
        val isManaged = fromSource != null || resolveHuaweiDeviceRoute(address, name).isSupported
        if (!isManaged) return null

        val fromMetadata = runCatching {
            val getMetadata = device.javaClass.getMethod("getMetadata", Int::class.javaPrimitiveType!!)
            OriginOsSettingsBatteryText.fromVivoMetadata(
                leftBytes = getMetadata.invoke(device, VIVO_METADATA_LEFT_BATTERY) as? ByteArray,
                rightBytes = getMetadata.invoke(device, VIVO_METADATA_RIGHT_BATTERY) as? ByteArray,
                caseBytes = getMetadata.invoke(device, VIVO_METADATA_CASE_BATTERY) as? ByteArray,
                chargeBytes = getMetadata.invoke(device, VIVO_METADATA_CHARGE_STATUS) as? ByteArray,
            )
        }.getOrNull()
        return fromMetadata ?: OriginOsSettingsBatteryText.fromPodBattery(fromSource)
    }

    private fun isChineseLocale(): Boolean =
        Locale.getDefault().language == Locale.CHINESE.language

    private fun Any.field(name: String): Field {
        var type: Class<*>? = javaClass
        while (type != null) {
            runCatching { return type.getDeclaredField(name).apply { isAccessible = true } }
            type = type.superclass
        }
        throw NoSuchFieldException(name)
    }

    private fun Any.method(name: String, vararg parameters: Class<*>): Method {
        var type: Class<*>? = javaClass
        while (type != null) {
            runCatching { return type.getDeclaredMethod(name, *parameters).apply { isAccessible = true } }
            type = type.superclass
        }
        throw NoSuchMethodException(name)
    }
}
