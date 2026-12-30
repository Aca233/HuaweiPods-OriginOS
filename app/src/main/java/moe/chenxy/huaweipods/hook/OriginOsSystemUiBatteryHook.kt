package moe.chenxy.huaweipods.hook

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import moe.chenxy.huaweipods.platform.RomFamily
import moe.chenxy.huaweipods.platform.RomIntegrationPolicy

internal fun formatOriginOsBluetoothTileBattery(
    pod: ColorOsPodBattery?,
    chinese: Boolean,
): String? {
    if (pod == null) return null
    val parts = buildList {
        if (pod.leftConnected) add("${if (chinese) "左" else "L"}${pod.left.coerceIn(0, 100)}%")
        if (pod.rightConnected) add("${if (chinese) "右" else "R"}${pod.right.coerceIn(0, 100)}%")
        if (pod.caseConnected) add("${if (chinese) "盒" else "C"}${pod.case.coerceIn(0, 100)}%")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
}

internal fun rewriteOriginOsBluetoothTileSubtitle(
    enabled: Boolean,
    connected: Boolean,
    addresses: List<String?>,
    pod: ColorOsPodBattery?,
    chinese: Boolean,
): String? {
    if (!enabled || !connected || addresses.size != 1) return null
    val address = addresses.single()?.takeIf(String::isNotBlank) ?: return null
    if (pod == null || !pod.address.equals(address, ignoreCase = true)) return null
    return formatOriginOsBluetoothTileBattery(pod, chinese)
}

/**
 * OriginOS 7 Control Center Bluetooth tile 3-segment battery hook (targets `SystemUIPlugin`
 * loaded dynamically inside `com.android.systemui`).
 *
 * Hooks `VivoBluetoothTileBase.handleUpdateState(QSTile.State, Object)` to render compact
 * L/R/Case battery text in `secondaryLabel` when a single HuaweiPods-managed headset is connected.
 */
internal class OriginOsSystemUiBatteryHook(
    private val initialHostContext: Context? = null,
) : HookContext() {
    private val main = Handler(Looper.getMainLooper())
    private val lifecycleLock = Any()
    private val tiles = WeakHashMap<Any, Unit>()
    private val loggedOnce = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var source: ColorOsBatterySource? = null
    @Volatile
    private var stopped = false

    private val refresh = Runnable { if (!stopped) refreshTiles() }

    private val isOriginOs: Boolean by lazy {
        RomIntegrationPolicy.detect(Build.MANUFACTURER, Build.BRAND) == RomFamily.ORIGIN_OS
    }

    override fun onHook() {
        if (!isOriginOs) return
        stopped = false
        runCatching { hookTileState() }
            .onSuccess { Log.i(TAG, "OriginOS VivoBluetoothTileBase hook installed") }
            .onFailure { Log.w(TAG, "OriginOS VivoBluetoothTileBase hook unavailable", it) }

        runCatching {
            hookAfter(
                Application::class.java.getDeclaredMethod("attach", Context::class.java)
                    .apply { isAccessible = true },
            ) { (instance as? Application)?.let(::attachSource) }
        }.onFailure { Log.w(TAG, "OriginOS SystemUIPlugin application hook unavailable", it) }

        (initialHostContext ?: currentApplicationOrNull())?.let(::attachSource)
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
            refreshTiles()
            synchronized(tiles) { tiles.clear() }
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
                        main.removeCallbacks(refresh)
                        if (!stopped) main.post(refresh)
                    }
                    next.start()
                    source = next
                    Log.i(TAG, "OriginOS SystemUIPlugin battery source attached")
                    main.post(refresh)
                }.onFailure { Log.w(TAG, "OriginOS SystemUIPlugin battery source unavailable", it) }
            }
        }
    }

    private fun hookTileState() {
        val tileClass = findClass(TILE_BASE_CLASS)
        val method = runCatching {
            val stateClass = findClass(STATE_CLASS)
            tileClass.getDeclaredMethod("handleUpdateState", stateClass, Any::class.java)
        }.getOrElse {
            tileClass.declaredMethods.firstOrNull { candidate ->
                candidate.name == "handleUpdateState" && candidate.parameterTypes.size == 2
            } ?: throw NoSuchMethodException("VivoBluetoothTileBase.handleUpdateState")
        }.apply { isAccessible = true }

        hookAfter(method) {
            if (stopped) return@hookAfter
            runCatching {
                val tile = instance ?: return@runCatching
                synchronized(tiles) { tiles[tile] = Unit }
                val state = args.getOrNull(0) ?: return@runCatching
                val controller = tile.field("mController").get(tile) ?: return@runCatching
                val enabled = runCatching {
                    (controller.method("isBluetoothEnabled").invoke(controller) as? Boolean) == true
                }.getOrDefault(false) && runCatching {
                    state.field("value").getBoolean(state)
                }.getOrDefault(false)
                val connected = runCatching {
                    (controller.method("isBluetoothConnected").invoke(controller) as? Boolean) == true
                }.getOrDefault(false)
                val devices = controller.method("getConnectedDevices").invoke(controller) as? List<*>
                    ?: return@runCatching
                if (devices.size != 1) return@runCatching
                val addresses = devices.map(::resolveDelegatorAddress)
                val address = addresses.single() ?: return@runCatching
                val pod = source?.get(address) ?: return@runCatching
                val replacement = rewriteOriginOsBluetoothTileSubtitle(
                    enabled = enabled,
                    connected = connected,
                    addresses = addresses,
                    pod = pod,
                    chinese = Locale.getDefault().language == Locale.CHINESE.language,
                ) ?: return@runCatching
                val secondaryField = state.field("secondaryLabel")
                val current = (secondaryField.get(state) as? CharSequence)?.toString().orEmpty()
                if (replacement != current) {
                    secondaryField.set(state, replacement)
                    Log.d(TAG, "OriginOS BT tile secondaryLabel=\"$current\" -> \"$replacement\"")
                }
            }.onFailure {
                if (loggedOnce.add("tile-state-error")) {
                    Log.w(TAG, "OriginOS VivoBluetoothTileBase state update failed", it)
                }
            }
        }
    }

    private fun resolveDelegatorAddress(delegator: Any?): String? {
        if (delegator == null) return null
        runCatching { delegator.method("getAddress").invoke(delegator) as? String }
            .getOrNull()?.takeIf(String::isNotBlank)?.let { return it }
        return runCatching {
            (delegator.method("getDevice").invoke(delegator) as? BluetoothDevice)?.address
        }.getOrNull()?.takeIf(String::isNotBlank)
    }

    private fun refreshTiles() {
        val snapshot = synchronized(tiles) { tiles.keys.toList() }
        snapshot.forEach { tile ->
            runCatching { tile.method("refreshState").invoke(tile) }
                .recoverCatching { tile.method("refreshState", Any::class.java).invoke(tile, null) }
                .onFailure {
                    Log.d(TAG, "OriginOS BT tile refresh unavailable: ${it.javaClass.simpleName}")
                }
        }
    }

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

    private companion object {
        const val TAG = "HuaweiPods-OriginSysUiBt"
        const val TILE_BASE_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.tiles.VivoBluetoothTileBase"
        const val STATE_CLASS = "com.android.systemui.plugins.qs.QSTile\$State"
    }
}
