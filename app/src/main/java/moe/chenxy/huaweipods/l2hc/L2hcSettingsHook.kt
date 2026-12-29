package moe.chenxy.huaweipods.l2hc

import android.app.BroadcastOptions
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecType
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Locale
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.hook.HookContext
import moe.chenxy.huaweipods.hook.Log

internal const val L2HC_LIST_VALUE: String = L2hcConstants.CODEC_INDEX.toString()

internal fun appendUniqueString(values: Array<*>?, item: String): Array<String>? {
    values ?: return null
    val out = values.mapNotNull { it?.toString() }.toMutableList()
    if (item !in out) out.add(item)
    return out.toTypedArray()
}

internal fun appendUniqueCharSequence(values: Array<*>?, item: CharSequence): Array<CharSequence>? {
    values ?: return null
    val out = values.filterIsInstance<CharSequence>().toMutableList()
    if (out.none { item.contentEquals(it) }) {
        out.add(item)
    }
    return out.toTypedArray()
}

internal fun findL2hcListIndex(values: Array<*>?): Int {
    values ?: return -1
    val valueIdx = values.indexOfFirst { it?.toString() == L2HC_LIST_VALUE }
    if (valueIdx >= 0) return valueIdx
    return values.indexOfFirst { it?.toString() == L2hcConstants.CODEC_NAME }
}

internal fun isL2hcListValue(value: Any?): Boolean {
    val text = value?.toString() ?: return false
    return text == L2HC_LIST_VALUE || text == L2hcConstants.CODEC_NAME
}

object L2hcSettingsHook : HookContext() {
    private const val TAG = "HuaweiPods-L2HC-Settings"
    private const val PACKAGE_BLUETOOTH = "com.android.bluetooth"
    private val CONTROLLER_CLASSES = listOf(
        "com.android.settings.development.BluetoothAudioCodecPreferenceController",
        "com.oplus.settings.feature.othersettings.development.BluetoothAudioCodecPreferenceController",
        "com.oplus.settings.feature.othersettings.development.NewBluetoothAudioCodecPreferenceController",
    )
    private const val EXTENSIBLE_CODEC_CONTROLLER =
        "com.android.settings.development.bluetooth.BluetoothCodecListPreferenceController"
    private const val CONFIG_STORE_CLASS =
        "com.android.settings.development.BluetoothA2dpConfigStore"
    private const val DEVICE_PREFERENCE = "com.android.settings.bluetooth.BluetoothDevicePreference"
    private const val L2HC_QUALITY_KEY = "bluetooth_a2dp_l2hc_bitrate_mode"
    private const val LDAC_QUALITY_KEY_AOSP = "bluetooth_a2dp_ldac_playback_quality"
    private const val LDAC_QUALITY_KEY_LEGACY = "bluetooth_select_a2dp_ldac_playback_quality"
    private const val LIST_PREFERENCE_CLASS = "androidx.preference.ListPreference"
    private const val PREFERENCE_CLASS = "androidx.preference.Preference"
    private const val PREF_CHANGE_LISTENER_CLASS =
        "androidx.preference.Preference\$OnPreferenceChangeListener"

    private const val ROLE_ADAPTIVE = 0
    private const val ROLE_CONNECTION = 1
    private const val ROLE_BALANCED = 2
    private const val ROLE_QUALITY = 3
    private const val ROLE_OVERCLOCK = 4

    @Volatile private var qualityPref: Any? = null
    @Volatile private var qualityMode: Int = 0
    @Volatile private var l2hcActiveInSettings: Boolean = false
    @Volatile private var qualityReceiverRegistered: Boolean = false
    @Volatile private var displayPairs: IntArray = IntArray(0)

    override fun onHook() {
        if (!shouldLoadL2hcHooks(ConfigManager.l2hcEnabled())) {
            Log.i(TAG, "L2HC disabled in config; skipping Settings codec hooks")
            return
        }
        L2hcCodecTypes.installCreateFromType(module)
        L2hcCodecTypes.installCodecName(module)
        installCodecControllers()
        installExtensibleCodecController()
        installDeviceLabel()
    }

    override fun onClose() {
        qualityPref = null
        l2hcActiveInSettings = false
    }

    /**
     * Android 15-17 / OriginOS 7 Developer Options uses BluetoothCodecListPreferenceController.
     * It already populates "L2HC" dynamically from BluetoothCodecStatus; here we inject the L2HC
     * bitrate quality ListPreference right after LDAC playback quality and ensure L2HC preference
     * priority is applied in BluetoothA2dpConfigStore.
     */
    private fun installExtensibleCodecController() {
        val controllerClass = runCatching { findClass(EXTENSIBLE_CODEC_CONTROLLER) }.getOrNull()
            ?: return
        val screenClass = runCatching { findClass("androidx.preference.PreferenceScreen") }.getOrNull()
            ?: return
        val prefClass = runCatching { findClass(PREFERENCE_CLASS) }.getOrNull() ?: return

        runCatching {
            val display = findDeclaredMethod(controllerClass, "displayPreference", screenClass)
                ?: return@runCatching
            hookAfter(display) {
                val screen = args.getOrNull(0) ?: return@hookAfter
                scheduleQualityInsert(screen, 0)
            }
        }.onFailure {
            Log.w(TAG, "extensible displayPreference hook failed", it)
        }

        runCatching {
            val updateState = findDeclaredMethod(controllerClass, "updateState", prefClass)
                ?: return@runCatching
            val getCurrent = findDeclaredMethod(controllerClass, "getCurrentCodecConfig")
                ?: return@runCatching
            hookAfter(updateState) {
                val ctrl = instance ?: return@hookAfter
                val cfg = runCatching { getCurrent.invoke(ctrl) as? BluetoothCodecConfig }.getOrNull()
                l2hcActiveInSettings = L2hcConstants.matches(cfg)
                refreshQualityPreference()
            }
        }.onFailure {
            Log.w(TAG, "extensible updateState hook failed", it)
        }

        runCatching {
            val storeClass = findClass(CONFIG_STORE_CLASS)
            val createConfig = findDeclaredMethod(storeClass, "createCodecConfig") ?: return@runCatching
            val getCodecType = findDeclaredMethod(storeClass, "getCodecType") ?: return@runCatching
            val setPriority = findDeclaredMethod(
                storeClass,
                "setCodecPriority",
                Int::class.javaPrimitiveType!!,
            ) ?: return@runCatching
            val getNativeType = runCatching {
                BluetoothCodecType::class.java
                    .getDeclaredMethod("getNativeCodecType")
                    .apply { isAccessible = true }
            }.getOrNull()
            hookBefore(createConfig) {
                val store = instance ?: return@hookBefore
                val codecType = runCatching { getCodecType.invoke(store) as? BluetoothCodecType }
                    .getOrNull() ?: return@hookBefore
                val nativeType = runCatching { (getNativeType?.invoke(codecType) as? Number)?.toInt() }
                    .getOrNull() ?: -1
                if (L2hcConstants.matchesRaw(nativeType, codecType.codecId, codecType.codecName)) {
                    runCatching { setPriority.invoke(store, L2hcConstants.CODEC_PRIORITY) }
                }
            }
        }.onFailure {
            Log.w(TAG, "BluetoothA2dpConfigStore priority hook skipped: ${it.message}")
        }

        Log.i(TAG, "installed extensible OriginOS/AOSP BluetoothCodecListPreferenceController hook")
    }

    private fun scheduleQualityInsert(screen: Any, attempt: Int) {
        val handler = Handler(Looper.getMainLooper())
        val task = Runnable {
            runCatching { ensureQualityPreference(screen) }.onFailure { error ->
                if (attempt < 5) {
                    scheduleQualityInsert(screen, attempt + 1)
                } else {
                    Log.w(TAG, "insert L2HC quality preference failed after 6 attempts: ${error.message}")
                }
            }
        }
        if (attempt == 0) handler.post(task) else handler.postDelayed(task, 60L)
    }

    private fun ensureQualityPreference(screen: Any) {
        val findPref = screen.javaClass.getMethod("findPreference", CharSequence::class.java)
        val context = screen.javaClass.getMethod("getContext").invoke(screen) as Context
        registerQualityReceiver(context)

        val ldac = findPref.invoke(screen, LDAC_QUALITY_KEY_AOSP)
            ?: findPref.invoke(screen, LDAC_QUALITY_KEY_LEGACY)
            ?: throw IllegalStateException("ldac_quality_pref_missing")
        val group = runCatching { ldac.javaClass.getMethod("getParent").invoke(ldac) }.getOrNull()
            ?: findPref.invoke(screen, "debug_networking_category")
            ?: throw IllegalStateException("quality_parent_group_missing")

        val loader = screen.javaClass.classLoader ?: appClassLoader
        val existing = findPref.invoke(screen, L2HC_QUALITY_KEY)
        val title = if (isChineseLocale()) "蓝牙音频 L2HC 编解码器：播放质量" else "Bluetooth Audio L2HC Codec: Playback Quality"
        val target = existing ?: run {
            val listPrefClass = Class.forName(LIST_PREFERENCE_CLASS, false, loader)
            val created = listPrefClass.getConstructor(Context::class.java).newInstance(context)
            created.javaClass.getMethod("setKey", String::class.java).invoke(created, L2HC_QUALITY_KEY)
            created.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(created, title)
            runCatching {
                created.javaClass.getMethod("setDialogTitle", CharSequence::class.java)
                    .invoke(created, title)
            }
            created.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType!!)
                .invoke(created, false)
            created.javaClass.getMethod("setEntryValues", Array<CharSequence>::class.java)
                .invoke(created, arrayOf<CharSequence>("0", "1", "2", "3", "4"))
            val prefClass = Class.forName(PREFERENCE_CLASS, false, loader)
            group.javaClass.getMethod("addPreference", prefClass).invoke(group, created)
            created
        }

        placePreferenceAfter(group, target, ldac)
        bindQualityPreference(target, loader)
    }

    private fun placePreferenceAfter(group: Any, target: Any, anchor: Any) {
        val count = (group.javaClass.getMethod("getPreferenceCount").invoke(group) as Number).toInt()
        val getPref = group.javaClass.getMethod("getPreference", Int::class.javaPrimitiveType!!)
        val siblings = mutableListOf<Any>()
        for (i in 0 until count) {
            val child = getPref.invoke(group, i) ?: continue
            if (child !== target) siblings += child
        }
        siblings.sortBy { (it.javaClass.getMethod("getOrder").invoke(it) as Number).toInt() }
        var cursor = 0
        for (child in siblings) {
            child.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType!!).invoke(child, cursor)
            if (child === anchor) {
                target.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType!!)
                    .invoke(target, cursor + 1)
            }
            cursor += 2
        }
    }

    private fun bindQualityPreference(target: Any, loader: ClassLoader) {
        val listenerClass = Class.forName(PREF_CHANGE_LISTENER_CLASS, false, loader)
        val listener = Proxy.newProxyInstance(loader, arrayOf(listenerClass)) { proxy, method, args ->
            when (method.name) {
                "onPreferenceChange" -> {
                    if (!l2hcActiveInSettings) return@newProxyInstance false
                    val selected = args?.getOrNull(1)?.toString()?.toIntOrNull() ?: 0
                    sendQualityBroadcast(
                        target,
                        Intent(L2hcConstants.ACTION_QUALITY_SET).putExtra(L2hcConstants.EXTRA_MODE, selected),
                    )
                    qualityMode = selected
                    refreshQualityPreference()
                    true
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "HuaweiPodsL2hcQualityListener"
                else -> null
            }
        }
        target.javaClass.getMethod("setOnPreferenceChangeListener", listenerClass)
            .invoke(target, listener)
        qualityPref = target
        refreshQualityPreference()
        sendQualityBroadcast(target, Intent(L2hcConstants.ACTION_QUALITY_QUERY))
    }

    private fun registerQualityReceiver(context: Context) {
        if (qualityReceiverRegistered) return
        qualityReceiverRegistered = true
        runCatching {
            context.applicationContext.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        if (runCatching { sentFromPackage }.getOrNull() != PACKAGE_BLUETOOTH) return
                        intent ?: return
                        qualityMode = intent.getIntExtra(L2hcConstants.EXTRA_MODE, 0)
                        intent.getIntArrayExtra(L2hcConstants.EXTRA_LADDER)?.let { displayPairs = it }
                        refreshQualityPreference()
                    }
                },
                IntentFilter(L2hcConstants.ACTION_QUALITY_STATE),
                null,
                Handler(Looper.getMainLooper()),
                Context.RECEIVER_EXPORTED,
            )
        }.onFailure {
            qualityReceiverRegistered = false
            Log.w(TAG, "register L2HC quality state receiver failed", it)
        }
    }

    private fun sendQualityBroadcast(target: Any, intent: Intent) {
        runCatching {
            val ctx = target.javaClass.getMethod("getContext").invoke(target) as Context
            val opts = BroadcastOptions.makeBasic().apply { isShareIdentityEnabled = true }
            ctx.sendBroadcast(intent.setPackage(PACKAGE_BLUETOOTH), null, opts.toBundle())
        }
    }

    private fun refreshQualityPreference() {
        val target = qualityPref ?: return
        runCatching {
            val entries = buildQualityEntries(displayPairs, isChineseLocale())
            val values = Array<CharSequence>(entries.size) { it.toString() }
            val c = target.javaClass
            c.getMethod("setEntryValues", Array<CharSequence>::class.java).invoke(target, values)
            c.getMethod("setEntries", Array<CharSequence>::class.java).invoke(target, entries)
            c.getMethod("setEnabled", Boolean::class.javaPrimitiveType!!)
                .invoke(target, l2hcActiveInSettings)
            val safeMode = if (qualityMode in entries.indices) qualityMode else 0
            c.getMethod("setValue", String::class.java).invoke(target, safeMode.toString())
            val disabledSummary = if (isChineseLocale()) "仅在使用 L2HC 时可用" else "Available only when using L2HC"
            c.getMethod("setSummary", CharSequence::class.java)
                .invoke(target, if (l2hcActiveInSettings) entries[safeMode] else disabledSummary)
        }.onFailure {
            Log.w(TAG, "refresh L2HC quality preference failed: ${it.message}")
        }
    }

    internal fun buildQualityEntries(pairs: IntArray, chinese: Boolean): Array<CharSequence> {
        val count = pairs.size / 2
        if (count == 0) {
            return arrayOf(
                if (chinese) "尽可能提供更佳音质（自适应比特率）" else "Best Effort (Adaptive Bitrate)",
            )
        }
        return Array(count) { i ->
            val role = pairs[i * 2]
            val kbps = pairs[i * 2 + 1]
            when (role) {
                ROLE_CONNECTION -> if (chinese) "偏重连接质量（$kbps kbps）" else "Optimized for Connection ($kbps kbps)"
                ROLE_BALANCED -> if (chinese) "兼顾音频和连接质量（$kbps kbps）" else "Balanced Audio and Connection ($kbps kbps)"
                ROLE_QUALITY -> if (chinese) "偏重音频质量（$kbps kbps）" else "Optimized for Audio Quality ($kbps kbps)"
                ROLE_OVERCLOCK -> if (chinese) "超频档位（$kbps kbps）" else "Overclock ($kbps kbps)"
                ROLE_ADAPTIVE -> if (chinese) {
                    "尽可能提供更佳音质（自适应${if (kbps > 0) " $kbps kbps" else "比特率"}）"
                } else {
                    "Best Effort (Adaptive${if (kbps > 0) " $kbps kbps" else " Bitrate"})"
                }
                else -> "$kbps kbps"
            }
        }
    }

    private fun isChineseLocale(): Boolean =
        Locale.getDefault().language == Locale.CHINESE.language

    private fun installCodecControllers() {
        val resolvedControllers = CONTROLLER_CLASSES.mapNotNull { className ->
            runCatching { findClass(className) }.getOrNull()
        }
        val hookedDisplayMethods = mutableSetOf<Method>()
        resolvedControllers.forEach { cls ->
            hookCodecController(cls, resolvedControllers, hookedDisplayMethods)
        }
    }

    private fun hookCodecController(
        controllerClass: Class<*>,
        resolvedControllers: List<Class<*>>,
        hookedDisplayMethods: MutableSet<Method>,
    ) {
        val baseClass = findFieldDeclaringClass(controllerClass, "mBluetoothA2dpConfigStore")
            ?: controllerClass.superclass
        val hookedMethods = mutableListOf<String>()

        runCatching {
            val listValues = findDeclaredMethod(controllerClass, "getListValues") ?: return@runCatching
            hookAfter(listValues) {
                result = appendUniqueString(result as? Array<*>, L2HC_LIST_VALUE)
            }
            hookedMethods += "getListValues"
        }
        runCatching {
            val listSummaries = findDeclaredMethod(controllerClass, "getListSummaries") ?: return@runCatching
            hookAfter(listSummaries) {
                result = appendUniqueString(result as? Array<*>, L2hcConstants.CODEC_NAME)
            }
            hookedMethods += "getListSummaries"
        }
        runCatching {
            val display = baseClass?.let { findDeclaredMethodByName(it, "displayPreference") }
                ?: return@runCatching
            if (!hookedDisplayMethods.add(display)) return@runCatching
            val preferenceField = findField(controllerClass, "mPreference")
            hookAfter(display) {
                val thisObj = instance ?: return@hookAfter
                if (resolvedControllers.none { it.isInstance(thisObj) }) return@hookAfter
                val pref = preferenceField?.get(thisObj) ?: return@hookAfter
                val prefClass = pref.javaClass
                val entries = runCatching {
                    prefClass.getMethod("getEntries").invoke(pref) as? Array<*>
                }.getOrNull()
                val values = runCatching {
                    prefClass.getMethod("getEntryValues").invoke(pref) as? Array<*>
                }.getOrNull()
                if (entries != null) {
                    runCatching {
                        prefClass.getMethod("setEntries", Array<CharSequence>::class.java)
                            .invoke(pref, appendUniqueCharSequence(entries, L2hcConstants.CODEC_NAME))
                    }
                }
                if (values != null) {
                    runCatching {
                        prefClass.getMethod("setEntryValues", Array<CharSequence>::class.java)
                            .invoke(pref, appendUniqueCharSequence(values, L2HC_LIST_VALUE))
                    }
                }
            }
            hookedMethods += "displayPreference"
        }

        val listValuesField = findField(controllerClass, "mListValues")
        listOf("getCurrentIndexByConfig", "getCurrentA2dpSettingIndex").forEach { methodName ->
            runCatching {
                val currentIndex = findDeclaredMethod(
                    controllerClass,
                    methodName,
                    BluetoothCodecConfig::class.java,
                ) ?: return@runCatching
                hookAfter(currentIndex) {
                    val config = args.getOrNull(0) as? BluetoothCodecConfig
                    if (!L2hcConstants.matches(config)) return@hookAfter
                    val idx = findCurrentL2hcIndex(listValuesField, instance)
                    if (idx >= 0) result = idx
                }
                hookedMethods += methodName
            }
        }
        runCatching {
            val currentIndexByCodec = findDeclaredMethod(
                controllerClass,
                "getCurrentIndexByCodec",
                Int::class.javaPrimitiveType!!,
            ) ?: return@runCatching
            hookAfter(currentIndexByCodec) {
                val codecType = (args.getOrNull(0) as? Number)?.toInt()
                if (codecType != L2hcConstants.CODEC_INDEX) return@hookAfter
                val idx = findCurrentL2hcIndex(listValuesField, instance)
                if (idx >= 0) result = idx
            }
            hookedMethods += "getCurrentIndexByCodec"
        }

        runCatching {
            val writeMethod = findDeclaredMethod(
                controllerClass,
                "writeConfigurationValues",
                Any::class.java,
            ) ?: return@runCatching
            val storeField = findField(controllerClass, "mBluetoothA2dpConfigStore")
            hookBefore(writeMethod) {
                if (!isL2hcListValue(args.getOrNull(0))) return@hookBefore
                val thisObj = instance ?: return@hookBefore
                val store = storeField?.get(thisObj) ?: return@hookBefore
                applyL2hcCodecType(store)
                store.javaClass.getMethod("setCodecPriority", Int::class.javaPrimitiveType)
                    .invoke(store, L2hcConstants.CODEC_PRIORITY)
                applySelectableAudioDefaults(thisObj, controllerClass, baseClass, store)
                result = null
            }
            hookedMethods += "writeConfigurationValues"
        }
        Log.i(TAG, "hooked codec controller=${controllerClass.name} methods=${hookedMethods.joinToString(",")}")
    }

    private fun findCurrentL2hcIndex(listValuesField: Field?, instance: Any?): Int {
        val obj = instance ?: return -1
        val values = runCatching { listValuesField?.get(obj) as? Array<*> }.getOrNull()
        return findL2hcListIndex(values)
    }

    private fun applyL2hcCodecType(store: Any) {
        val storeClass = store.javaClass
        val appliedCodecType = runCatching {
            val setCodecTypeObj = storeClass.getMethod("setCodecType", BluetoothCodecType::class.java)
            val createFromType = BluetoothCodecType::class.java.getDeclaredMethod(
                "createFromType",
                Int::class.javaPrimitiveType!!,
            ).apply { isAccessible = true }
            val codecType = createFromType.invoke(null, L2hcConstants.CODEC_INDEX)
            setCodecTypeObj.invoke(store, codecType)
            true
        }.getOrDefault(false)
        if (!appliedCodecType) {
            storeClass.getMethod("setCodecType", Int::class.javaPrimitiveType)
                .invoke(store, L2hcConstants.CODEC_INDEX)
        }
    }

    private fun applySelectableAudioDefaults(
        controller: Any,
        controllerClass: Class<*>,
        baseClass: Class<*>?,
        store: Any,
    ) {
        runCatching {
            val getSelectable = findDeclaredMethod(
                controllerClass,
                "getSelectableByCodecType",
                Int::class.javaPrimitiveType!!,
            ) ?: return@runCatching
            val selectable = getSelectable.invoke(controller, L2hcConstants.CODEC_INDEX)
                as? BluetoothCodecConfig ?: return@runCatching
            val helperOwner = baseClass ?: controllerClass
            val storeClass = store.javaClass
            listOf(
                "getHighestSampleRate" to "setSampleRate",
                "getHighestBitsPerSample" to "setBitsPerSample",
                "getHighestChannelMode" to "setChannelMode",
            ).forEach { (getterName, setterName) ->
                val getter = findDeclaredMethod(
                    helperOwner,
                    getterName,
                    BluetoothCodecConfig::class.java,
                ) ?: return@forEach
                val value = (getter.invoke(null, selectable) as? Number)?.toInt() ?: return@forEach
                storeClass.getMethod(setterName, Int::class.javaPrimitiveType).invoke(store, value)
            }
        }
    }

    private fun installDeviceLabel() {
        runCatching {
            val cls = findClass(DEVICE_PREFERENCE)
            findDeclaredMethod(cls, "getRecognizableCodecType", BluetoothCodecConfig::class.java)?.let { m ->
                hookBefore(m) {
                    val cfg = args.getOrNull(0) as? BluetoothCodecConfig
                    if (L2hcConstants.matches(cfg)) result = L2hcConstants.CODEC_INDEX
                }
            }
            findDeclaredMethod(cls, "getCodecName", java.lang.Integer.TYPE)?.let { m ->
                hookBefore(m) {
                    val idx = (args.getOrNull(0) as? Number)?.toInt()
                    if (idx == L2hcConstants.CODEC_INDEX) result = L2hcConstants.CODEC_NAME
                }
            }
        }.onFailure {
            Log.d(TAG, "BluetoothDevicePreference label hook skipped: ${it.message}")
        }
    }

    private fun findDeclaredMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
        var c: Class<*>? = cls
        while (c != null) {
            runCatching {
                return c.getDeclaredMethod(name, *params).apply { isAccessible = true }
            }
            c = c.superclass
        }
        return null
    }

    private fun findDeclaredMethodByName(cls: Class<*>, name: String): Method? {
        var c: Class<*>? = cls
        while (c != null) {
            c.declaredMethods.firstOrNull { it.name == name }?.let {
                it.isAccessible = true
                return it
            }
            c = c.superclass
        }
        return null
    }

    private fun findField(cls: Class<*>, name: String): Field? {
        var c: Class<*>? = cls
        while (c != null) {
            runCatching {
                return c.getDeclaredField(name).apply { isAccessible = true }
            }
            c = c.superclass
        }
        return null
    }

    private fun findFieldDeclaringClass(cls: Class<*>, name: String): Class<*>? {
        var c: Class<*>? = cls
        while (c != null) {
            if (runCatching { c.getDeclaredField(name) }.isSuccess) return c
            c = c.superclass
        }
        return null
    }
}
