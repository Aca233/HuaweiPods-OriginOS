package moe.chenxy.huaweipods.hook

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import moe.chenxy.huaweipods.BuildConfig
import moe.chenxy.huaweipods.MainActivity
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.platform.RomFamily
import moe.chenxy.huaweipods.platform.RomIntegrationPolicy
import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.NoiseControlMode
import moe.chenxy.huaweipods.pods.decodeHuaweiDeviceRouteFromBroadcast
import moe.chenxy.huaweipods.pods.displayName
import moe.chenxy.huaweipods.pods.encodeHuaweiDeviceRouteForBroadcast
import moe.chenxy.huaweipods.pods.isKnown
import moe.chenxy.huaweipods.pods.isSupported
import moe.chenxy.huaweipods.pods.resolveHuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.supportsAnc
import moe.chenxy.huaweipods.pods.supportsSpatialAudio
import moe.chenxy.huaweipods.pods.supportsTransparency
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.addHuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast

/** OriginOS 7 `NoiseReductionTile` mode & version constants (from `SystemUIPlugin.apk`). */
internal const val ORIGIN_OS_NOISE_ANC = 0
internal const val ORIGIN_OS_NOISE_OFF = 1
internal const val ORIGIN_OS_NOISE_TRANSPARENCY = 2
internal const val ORIGIN_OS_NOISE_ADAPTIVE = 4
internal const val ORIGIN_OS_NOISE_VERSION_THREE_MODE = 1
internal const val ORIGIN_OS_NOISE_VERSION_TOGGLE = 16

/** OriginOS 7 `SpatialVoice.VivoTwsSpatialVoice` bitmask & mode constants. */
internal const val ORIGIN_OS_SPATIAL_OFF = 0
internal const val ORIGIN_OS_SPATIAL_FIXED = 1
internal const val ORIGIN_OS_SPATIAL_HEAD_TRACKING = 2
/** bit0=supported(1) | bit1=supportsHeadTracking(2) | bit2=useSpatialAudioNaming(4) */
internal const val ORIGIN_OS_SPATIAL_CAP_FULL = 7
internal const val ORIGIN_OS_GAIA_CONNECTED = 1

internal fun originOsNoiseVersion(route: HuaweiDeviceRoute): Int = when {
    !route.supportsAnc -> 0
    route.supportsTransparency -> ORIGIN_OS_NOISE_VERSION_THREE_MODE
    else -> ORIGIN_OS_NOISE_VERSION_TOGGLE
}

internal fun noiseModeToOriginOsCode(mode: NoiseControlMode?): Int = when (mode) {
    NoiseControlMode.NOISE_CANCELLATION -> ORIGIN_OS_NOISE_ANC
    NoiseControlMode.TRANSPARENCY -> ORIGIN_OS_NOISE_TRANSPARENCY
    else -> ORIGIN_OS_NOISE_OFF
}

internal fun originOsCodeToNoiseMode(code: Int): NoiseControlMode? = when (code) {
    ORIGIN_OS_NOISE_ANC, ORIGIN_OS_NOISE_ADAPTIVE -> NoiseControlMode.NOISE_CANCELLATION
    ORIGIN_OS_NOISE_OFF -> NoiseControlMode.OFF
    ORIGIN_OS_NOISE_TRANSPARENCY -> NoiseControlMode.TRANSPARENCY
    else -> null
}

internal fun originOsSpatialCapability(route: HuaweiDeviceRoute): Int =
    if (route.supportsSpatialAudio) ORIGIN_OS_SPATIAL_CAP_FULL else 0

internal fun spatialModeToOriginOsCode(mode: FreeClip2SpatialAudioMode?): Int = when (mode) {
    FreeClip2SpatialAudioMode.FIXED -> ORIGIN_OS_SPATIAL_FIXED
    FreeClip2SpatialAudioMode.HEAD_TRACKING -> ORIGIN_OS_SPATIAL_HEAD_TRACKING
    else -> ORIGIN_OS_SPATIAL_OFF
}

internal fun originOsCodeToSpatialMode(code: Int): FreeClip2SpatialAudioMode? = when (code) {
    ORIGIN_OS_SPATIAL_OFF -> FreeClip2SpatialAudioMode.OFF
    ORIGIN_OS_SPATIAL_FIXED -> FreeClip2SpatialAudioMode.FIXED
    ORIGIN_OS_SPATIAL_HEAD_TRACKING -> FreeClip2SpatialAudioMode.HEAD_TRACKING
    else -> null
}

internal fun isOriginOsBluetoothVolumeDeviceType(type: Int): Boolean = type == 3 || type == 6

/**
 * Integrates HuaweiPods-managed headsets into OriginOS 7's Control Center expanded volume slider
 * panel (`SystemUIPlugin` loaded inside `com.android.systemui`), exposing native
 * `NoiseReductionTile` and `SpatialVoiceTile` controls without touching `com.android.vivo.tws.vivotws`.
 */
internal class OriginOsSystemUiVolumeDetailHook(
    private val initialHostContext: Context? = null,
) : HookContext() {
    private val lifecycleLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val store = ColorOsVolumeDetailStateStore()
    private val strategyListeners = WeakHashMap<Any, Any>()
    private val strategyActiveMac = WeakHashMap<Any, String>()
    private val lastRefreshRequestMs = ConcurrentHashMap<String, Long>()
    private val loggedOnce = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var receiver: BroadcastReceiver? = null
    @Volatile
    private var snapshotSeeded = false
    @Volatile
    private var stopped = false

    private val isOriginOs: Boolean by lazy {
        RomIntegrationPolicy.detect(Build.MANUFACTURER, Build.BRAND) == RomFamily.ORIGIN_OS
    }

    override fun onHook() {
        if (!isOriginOs) return
        stopped = false
        val factoryClass = runCatching { findClass(STRATEGY_FACTORY_CLASS) }.getOrNull() ?: run {
            Log.i(TAG, "OriginOS volume detail strategy factory not found; skipping hook")
            return
        }
        val strategyClass = runCatching { findClass(VIVO_TWS_STRATEGY_CLASS) }.getOrNull() ?: run {
            Log.i(TAG, "OriginOS VivoTwsStrategy not found; skipping hook")
            return
        }

        runCatching { hookApplicationAttach() }
            .onFailure { Log.w(TAG, "Volume detail application attach hook failed", it) }
        (initialHostContext ?: currentApplicationOrNull())?.let(::ensureAttached)

        runCatching { hookStrategyFactory(factoryClass) }
            .onFailure { Log.w(TAG, "DefaultQuickFunctionStrategyFactory hook failed", it) }
        runCatching { hookVivoTwsStrategy(strategyClass) }
            .onFailure { Log.w(TAG, "VivoTwsStrategy hook failed", it) }
        runCatching { hookTileDetailIntents() }
            .onFailure { Log.w(TAG, "Volume detail tile intent hook failed", it) }

        Log.i(TAG, "OriginOS 7 expanded volume detail hooks installed")
    }

    override fun onClose() {
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
        val registeredContext: Context?
        val registeredReceiver: BroadcastReceiver?
        synchronized(lifecycleLock) {
            registeredContext = appContext
            registeredReceiver = receiver
            receiver = null
            appContext = null
            snapshotSeeded = false
        }
        if (registeredContext != null && registeredReceiver != null) {
            runCatching { registeredContext.unregisterReceiver(registeredReceiver) }
                .onFailure { error ->
                    if (error !is IllegalArgumentException) {
                        Log.w(TAG, "Failed to unregister OriginOS volume detail receiver", error)
                    }
                }
        }
        synchronized(strategyListeners) { strategyListeners.clear() }
        synchronized(strategyActiveMac) { strategyActiveMac.clear() }
        lastRefreshRequestMs.clear()
        loggedOnce.clear()
        store.clear()
    }

    private fun hookApplicationAttach() {
        val attachMethod = Application::class.java.getDeclaredMethod("attach", Context::class.java)
            .apply { isAccessible = true }
        hookAfter(attachMethod) {
            if (stopped) return@hookAfter
            (instance as? Application)?.let(::ensureAttached)
        }
    }

    private fun ensureAttached(context: Context) {
        if (stopped) return
        val hostContext = context.applicationContext ?: context
        synchronized(lifecycleLock) {
            if (stopped) return
            if (appContext == null) appContext = hostContext
            if (receiver != null) return
            val broadcastReceiver = object : BroadcastReceiver() {
                override fun onReceive(recvContext: Context, intent: Intent) {
                    if (stopped) return
                    val trusted = runCatching {
                        recvContext.packageManager.getPackagesForUid(sentFromUid)?.any { sender ->
                            HuaweiPodsBroadcastTrustPolicy.shouldAcceptSystemUiStateBroadcast(
                                intent.action,
                                sender,
                            )
                        } == true
                    }.getOrDefault(false)
                    if (!trusted) return
                    handleStateBroadcast(intent)
                }
            }
            val filter = IntentFilter().apply {
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_CONNECTED)
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_DISCONNECTED)
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED)
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_PODS_ANC_CHANGED)
                addHuaweiPodsAction(HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_CHANGED)
            }
            runCatching {
                hostContext.registerReceiver(broadcastReceiver, filter, Context.RECEIVER_EXPORTED)
                receiver = broadcastReceiver
            }.onFailure {
                Log.w(TAG, "Failed to register OriginOS volume detail receiver", it)
            }
        }
        seedSnapshotOnce(hostContext)
    }

    private fun seedSnapshotOnce(context: Context) {
        synchronized(lifecycleLock) {
            if (stopped || snapshotSeeded) return
            snapshotSeeded = true
        }
        runCatching {
            val pods = ColorOsBatterySnapshot.loadAll(context)
            store.seedSnapshot(pods) { address, name -> resolveHuaweiDeviceRoute(address, name) }
        }.onFailure {
            Log.w(TAG, "OriginOS volume detail snapshot seed failed", it)
        }
    }

    private fun hookStrategyFactory(factoryClass: Class<*>) {
        val createMethod = factoryClass.declaredMethods.firstOrNull { method ->
            method.name == "create" && method.parameterTypes.size == 2
        } ?: error("DefaultQuickFunctionStrategyFactory.create not found")
        createMethod.isAccessible = true
        hookBefore(createMethod) {
            if (stopped) return@hookBefore
            val factory = instance ?: return@hookBefore
            val qsDevice = args.getOrNull(0) ?: return@hookBefore
            runCatching {
                (factory.field("context").get(factory) as? Context)?.let(::ensureAttached)
                val type = qsDevice.field("type").getInt(qsDevice)
                if (!isOriginOsBluetoothVolumeDeviceType(type)) return@hookBefore
                val btDevice = qsDevice.field("btDevice").get(qsDevice) as? BluetoothDevice
                    ?: return@hookBefore
                val target = resolveManagedHuaweiDevice(btDevice) ?: return@hookBefore
                if (!target.route.supportsAnc && !target.route.supportsSpatialAudio) return@hookBefore
                val delegate = factory.field("vivoTwsStrategy\$delegate").get(factory) ?: return@hookBefore
                val strategy = delegate.method("getValue").invoke(delegate) ?: return@hookBefore
                result = strategy
                Log.d(TAG, "Selected VivoTwsStrategy for managed Huawei device=${target.address} route=${target.route}")
            }.onFailure {
                if (loggedOnce.add("factory-create-error")) {
                    Log.w(TAG, "Strategy factory interception failed", it)
                }
            }
        }
    }

    private fun hookVivoTwsStrategy(strategyClass: Class<*>) {
        val startMethod = strategyClass.declaredMethods.firstOrNull { method ->
            method.name == "start" && method.parameterTypes.size == 1
        }
        startMethod?.apply { isAccessible = true }?.let { method ->
            hookAfter(method) {
                if (stopped) return@hookAfter
                val strategy = instance ?: return@hookAfter
                val onChanged = args.getOrNull(0) ?: return@hookAfter
                synchronized(strategyListeners) {
                    strategyListeners[strategy] = onChanged
                }
            }
        }

        val stopMethod = strategyClass.declaredMethods.firstOrNull { method ->
            method.name == "stop" && method.parameterTypes.isEmpty()
        }
        stopMethod?.apply { isAccessible = true }?.let { method ->
            hookAfter(method) {
                val strategy = instance ?: return@hookAfter
                synchronized(strategyListeners) { strategyListeners.remove(strategy) }
                synchronized(strategyActiveMac) { strategyActiveMac.remove(strategy) }
            }
        }

        val queryMethod = strategyClass.declaredMethods.firstOrNull { method ->
            method.name == "query" && method.parameterTypes.size == 2
        } ?: error("VivoTwsStrategy.query not found")
        queryMethod.isAccessible = true
        hookBefore(queryMethod) {
            if (stopped) return@hookBefore
            val strategy = instance ?: return@hookBefore
            val qsDevice = args.getOrNull(0) ?: return@hookBefore
            val btDevice = runCatching { qsDevice.field("btDevice").get(qsDevice) as? BluetoothDevice }
                .getOrNull() ?: return@hookBefore
            val target = resolveManagedHuaweiDevice(btDevice) ?: return@hookBefore

            runCatching {
                val upperMac = target.address.uppercase(Locale.ROOT)
                synchronized(strategyActiveMac) { strategyActiveMac[strategy] = upperMac }
                setCapabilityMac(strategy, "noiseCapability", upperMac)
                setCapabilityMac(strategy, "spatialCapability", upperMac)
                setCapabilityMac(strategy, "gaiaStatusCapability", upperMac)

                val state = store.get(upperMac)
                val deviceFunction = buildDeviceFunction(qsDevice, target.route, state)
                if (deviceFunction != null) {
                    result = deviceFunction
                    appContext?.let { ctx ->
                        refreshModeIfStale(ctx, target, state, FEATURE_ANC)
                        refreshModeIfStale(ctx, target, state, FEATURE_SPATIAL)
                    }
                }
            }.onFailure {
                if (loggedOnce.add("strategy-query-error")) {
                    Log.w(TAG, "VivoTwsStrategy.query override failed", it)
                }
            }
        }

        val setNoiseMethod = strategyClass.declaredMethods.firstOrNull { method ->
            method.name == "setNoiseReductionMode" && method.parameterTypes.size == 1
        }
        setNoiseMethod?.apply { isAccessible = true }?.let { method ->
            hookBefore(method) {
                if (stopped) return@hookBefore
                val strategy = instance ?: return@hookBefore
                val mac = resolveStrategyMac(strategy, "noiseCapability") ?: return@hookBefore
                val target = resolveManagedHuaweiByAddress(mac) ?: return@hookBefore
                val code = (args.getOrNull(0) as? Number)?.toInt() ?: return@hookBefore
                val mode = originOsCodeToNoiseMode(code) ?: run {
                    result = -1
                    return@hookBefore
                }
                val nowMs = SystemClock.elapsedRealtime()
                store.recordOptimisticAncWrite(
                    address = target.address,
                    displayName = target.displayName,
                    route = target.route,
                    mode = mode,
                    nowMs = nowMs,
                )
                appContext?.let { ctx ->
                    dispatchControlBroadcast(
                        context = ctx,
                        action = HuaweiPodsAction.ACTION_ANC_SELECT,
                        address = target.address,
                        route = target.route,
                    ) {
                        putExtra("status", mode.broadcastStatus)
                    }
                }
                notifyStrategyChanged(strategy)
                result = 0
                Log.i(TAG, "OriginOS volume panel ANC set device=${target.address} code=$code mode=$mode")
            }
        }

        val setSpatialMethod = strategyClass.declaredMethods.firstOrNull { method ->
            method.name == "setSpatialAudioMode" && method.parameterTypes.size == 1
        }
        setSpatialMethod?.apply { isAccessible = true }?.let { method ->
            hookBefore(method) {
                if (stopped) return@hookBefore
                val strategy = instance ?: return@hookBefore
                val mac = resolveStrategyMac(strategy, "spatialCapability") ?: return@hookBefore
                val target = resolveManagedHuaweiByAddress(mac) ?: return@hookBefore
                val code = (args.getOrNull(0) as? Number)?.toInt() ?: return@hookBefore
                val mode = originOsCodeToSpatialMode(code) ?: run {
                    result = -1
                    return@hookBefore
                }
                val nowMs = SystemClock.elapsedRealtime()
                store.recordOptimisticSpatialWrite(
                    address = target.address,
                    displayName = target.displayName,
                    route = target.route,
                    mode = mode,
                    nowMs = nowMs,
                )
                appContext?.let { ctx ->
                    dispatchControlBroadcast(
                        context = ctx,
                        action = HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_SET,
                        address = target.address,
                        route = target.route,
                    ) {
                        putExtra(
                            HuaweiPodsAction.EXTRA_HUAWEI_SPATIAL_MODE,
                            encodeOriginOsSpatialExtra(mode),
                        )
                    }
                }
                notifyStrategyChanged(strategy)
                result = 0
                Log.i(TAG, "OriginOS volume panel spatial set device=${target.address} code=$code mode=$mode")
            }
        }
    }

    private fun hookTileDetailIntents() {
        listOf(NOISE_TILE_CLASS, SPATIAL_TILE_CLASS).forEach { className ->
            runCatching {
                val tileClass = findClass(className)
                val method = tileClass.getDeclaredMethod("functionIntent").apply { isAccessible = true }
                hookAfter(method) {
                    if (stopped) return@hookAfter
                    val tile = instance ?: return@hookAfter
                    val cachedFunction = runCatching { tile.method("getCachedFunction").invoke(tile) }
                        .getOrNull() ?: return@hookAfter
                    val qsVolumeDevice = runCatching { cachedFunction.field("volume").get(cachedFunction) }
                        .getOrNull() ?: return@hookAfter
                    val btDevice = runCatching {
                        qsVolumeDevice.field("btDevice").get(qsVolumeDevice) as? BluetoothDevice
                    }.getOrNull() ?: return@hookAfter
                    val target = resolveManagedHuaweiDevice(btDevice) ?: return@hookAfter
                    result = Intent().apply {
                        setClassName(BuildConfig.APPLICATION_ID, MainActivity::class.java.name)
                        putExtra("navigate_page", "earphone_detail")
                        putExtra("device_address", target.address)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                }
            }.onFailure {
                Log.d(TAG, "Optional tile functionIntent hook unavailable for $className")
            }
        }
    }

    private fun buildDeviceFunction(
        qsVolumeDevice: Any,
        route: HuaweiDeviceRoute,
        state: ColorOsVolumeDetailDeviceState?,
    ): Any? {
        val superAudioClass = findClass(SUPER_AUDIO_CAP_CLASS)
        val superAudio = superAudioClass.getField("PLACEHOLDER").get(null)

        val noiseClass = findClass(NOISE_REDUCTION_BEAN_CLASS)
        val noiseCtor = noiseClass.getDeclaredConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val noiseBean = noiseCtor.newInstance(
            originOsNoiseVersion(route),
            noiseModeToOriginOsCode(state?.ancMode),
            route.supportsAnc,
        )

        val spatialClass = findClass(SPATIAL_VOICE_TWS_BEAN_CLASS)
        val spatialCtor = spatialClass.getDeclaredConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val spatialBean = spatialCtor.newInstance(
            originOsSpatialCapability(route),
            spatialModeToOriginOsCode(state?.spatialMode),
            route.supportsSpatialAudio,
        )

        val deviceFunctionClass = findClass(DEVICE_FUNCTION_CLASS)
        val ctor = deviceFunctionClass.declaredConstructors.firstOrNull { c ->
            c.parameterTypes.size == 5 &&
                c.parameterTypes[4] == Int::class.javaPrimitiveType
        }?.apply { isAccessible = true } ?: return null
        return ctor.newInstance(
            qsVolumeDevice,
            superAudio,
            noiseBean,
            spatialBean,
            ORIGIN_OS_GAIA_CONNECTED,
        )
    }

    private fun handleStateBroadcast(intent: Intent) {
        runCatching {
            intent.setExtrasClassLoader(OriginOsSystemUiVolumeDetailHook::class.java.classLoader)
            val action = HuaweiPodsAction.canonical(intent.action) ?: return@runCatching
            val address = intent.getStringExtra("address")?.trim()?.uppercase(Locale.ROOT)
            val displayName = intent.getStringExtra(HuaweiPodsAction.EXTRA_DEVICE_DISPLAY_NAME)
                ?.takeIf(String::isNotBlank)
                ?: intent.getStringExtra("device_name")?.takeIf(String::isNotBlank)
            val explicitRoute = decodeHuaweiDeviceRouteFromBroadcast(
                intent.getStringExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE),
            )
            val resolvedRoute = explicitRoute?.takeIf { it.isSupported }
                ?: address?.let { resolveHuaweiDeviceRoute(it, intent.getStringExtra("device_name")) }
                    ?.takeIf { it.isSupported }
            val nowMs = SystemClock.elapsedRealtime()
            val cached = intent.getBooleanExtra(EXTRA_STATE_CACHED, false)

            var changed = false
            when (action) {
                HuaweiPodsAction.ACTION_PODS_CONNECTED -> {
                    if (address != null && resolvedRoute != null) {
                        changed = store.onConnected(address, displayName, resolvedRoute).deviceChanged
                    }
                }
                HuaweiPodsAction.ACTION_PODS_DISCONNECTED -> {
                    changed = store.onDisconnected(address)
                }
                HuaweiPodsAction.ACTION_PODS_BATTERY_CHANGED -> {
                    if (address != null) {
                        val delta = store.onBattery(
                            address = address,
                            displayName = displayName,
                            route = resolvedRoute,
                            leftConnected = intent.getBooleanExtra("left_connected", false),
                            leftCharging = intent.getBooleanExtra("left_charging", false),
                            rightConnected = intent.getBooleanExtra("right_connected", false),
                            rightCharging = intent.getBooleanExtra("right_charging", false),
                            inEar = if (intent.hasExtra("in_ear")) {
                                intent.getBooleanExtra("in_ear", true)
                            } else {
                                null
                            },
                        )
                        changed = delta.deviceChanged || delta.wearChanged
                    }
                }
                HuaweiPodsAction.ACTION_PODS_ANC_CHANGED -> {
                    val mode = NoiseControlMode.fromBroadcastStatus(intent.getIntExtra("status", -1))
                    if (address != null && mode.isKnown()) {
                        val delta = store.onAncChanged(address, displayName, resolvedRoute, mode, cached, nowMs)
                        changed = delta.deviceChanged || delta.ancChanged
                    }
                }
                HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_CHANGED -> {
                    val mode = decodeOriginOsSpatialExtra(
                        intent.getStringExtra(HuaweiPodsAction.EXTRA_HUAWEI_SPATIAL_MODE),
                    )
                    if (address != null && mode != null) {
                        val delta = store.onSpatialChanged(address, displayName, resolvedRoute, mode, nowMs, cached)
                        changed = delta.deviceChanged || delta.spatialChanged
                    }
                }
            }
            if (changed) {
                notifyAllStrategiesChanged()
            }
        }.onFailure {
            Log.w(TAG, "OriginOS volume detail broadcast handling failed", it)
        }
    }

    private fun refreshModeIfStale(
        context: Context,
        target: ManagedDevice,
        state: ColorOsVolumeDetailDeviceState?,
        feature: String,
    ) {
        val supported = when (feature) {
            FEATURE_ANC -> target.route.supportsAnc
            FEATURE_SPATIAL -> target.route.supportsSpatialAudio
            else -> false
        }
        if (!supported) return
        val nowMs = SystemClock.elapsedRealtime()
        val confirmedAt = if (feature == FEATURE_ANC) state?.ancConfirmedAtMs else state?.spatialConfirmedAtMs
        val lastWrite = if (feature == FEATURE_ANC) state?.lastAncWriteMs else state?.lastSpatialWriteMs
        val key = "${target.address}:$feature"
        if (!shouldRefreshStaleVolumeMode(confirmedAt, lastWrite, lastRefreshRequestMs[key], nowMs)) return
        lastRefreshRequestMs[key] = nowMs
        val action = if (feature == FEATURE_ANC) {
            HuaweiPodsAction.ACTION_HUAWEI_ANC_REFRESH
        } else {
            HuaweiPodsAction.ACTION_HUAWEI_SPATIAL_REFRESH
        }
        dispatchControlBroadcast(context, action, target.address, target.route)
    }

    private fun dispatchControlBroadcast(
        context: Context,
        action: String,
        address: String,
        route: HuaweiDeviceRoute,
        fill: Intent.() -> Unit = {},
    ) {
        runCatching {
            val intent = Intent(action).apply {
                setPackage(BLUETOOTH_PACKAGE)
                putExtra("address", address)
                encodeHuaweiDeviceRouteForBroadcast(route)?.let {
                    putExtra(HuaweiPodsAction.EXTRA_DEVICE_ROUTE, it)
                }
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                fill()
            }
            context.sendIdentitySharingBroadcast(intent)
        }.onFailure {
            Log.w(TAG, "Failed to dispatch OriginOS volume control broadcast action=$action", it)
        }
    }

    private fun notifyStrategyChanged(strategy: Any) {
        val listener = synchronized(strategyListeners) { strategyListeners[strategy] } ?: return
        mainHandler.post {
            if (!stopped) {
                runCatching { listener.method("invoke").invoke(listener) }
            }
        }
    }

    private fun notifyAllStrategiesChanged() {
        val listeners = synchronized(strategyListeners) { strategyListeners.values.toList() }
        if (listeners.isEmpty()) return
        mainHandler.post {
            if (!stopped) {
                listeners.forEach { listener ->
                    runCatching { listener.method("invoke").invoke(listener) }
                }
            }
        }
    }

    private fun setCapabilityMac(strategy: Any, fieldName: String, mac: String) {
        runCatching {
            val cap = strategy.field(fieldName).get(strategy) ?: return@runCatching
            cap.field("mac").set(cap, mac)
        }
    }

    private fun resolveStrategyMac(strategy: Any, fieldName: String): String? {
        synchronized(strategyActiveMac) {
            strategyActiveMac[strategy]?.takeIf(String::isNotBlank)?.let { return it }
        }
        return runCatching {
            val cap = strategy.field(fieldName).get(strategy) ?: return@runCatching null
            (cap.field("mac").get(cap) as? String)?.takeIf(String::isNotBlank)
        }.getOrNull()
    }

    private fun resolveManagedHuaweiDevice(device: BluetoothDevice): ManagedDevice? {
        val address = runCatching { device.address?.uppercase(Locale.ROOT) }.getOrNull()
            ?.takeIf(String::isNotBlank) ?: return null
        if (store.isDisconnected(address)) return null
        store.get(address)?.let { existing ->
            return ManagedDevice(existing.address, existing.displayName, existing.route)
        }
        val name = runCatching { device.name }.getOrNull()
        val route = resolveHuaweiDeviceRoute(address, name)
        if (!route.isSupported) return null
        val display = runCatching { device.alias ?: device.name }.getOrNull()
            ?.takeIf(String::isNotBlank) ?: route.displayName
        return ManagedDevice(address, display, route)
    }

    private fun resolveManagedHuaweiByAddress(address: String): ManagedDevice? {
        val key = address.trim().uppercase(Locale.ROOT)
        if (key.isEmpty() || store.isDisconnected(key)) return null
        store.get(key)?.let { existing ->
            return ManagedDevice(existing.address, existing.displayName, existing.route)
        }
        val route = resolveHuaweiDeviceRoute(key, null)
        if (!route.isSupported) return null
        return ManagedDevice(key, route.displayName, route)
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

    private data class ManagedDevice(
        val address: String,
        val displayName: String,
        val route: HuaweiDeviceRoute,
    )

    private companion object {
        const val TAG = "HuaweiPods-OriginSysUiVol"
        const val BLUETOOTH_PACKAGE = "com.android.bluetooth"
        const val STRATEGY_FACTORY_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.volume.detail.functions.strategy.DefaultQuickFunctionStrategyFactory"
        const val VIVO_TWS_STRATEGY_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.volume.detail.functions.strategy.VivoTwsStrategy"
        const val DEVICE_FUNCTION_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.volume.detail.functions.bean.DeviceFunction"
        const val NOISE_REDUCTION_BEAN_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.volume.detail.functions.bean.NoiseReduction"
        const val SPATIAL_VOICE_TWS_BEAN_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.volume.detail.functions.bean.SpatialVoice\$VivoTwsSpatialVoice"
        const val SUPER_AUDIO_CAP_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.volume.detail.functions.strategy.core.SuperAudioCapability"
        const val NOISE_TILE_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.volume.detail.functions.tile.NoiseReductionTile"
        const val SPATIAL_TILE_CLASS =
            "com.vivo.systemuiplugin.systemui.qs.volume.detail.functions.tile.SpatialVoiceTile"

        const val EXTRA_STATE_CACHED = "state_cached"
        const val FEATURE_ANC = "anc"
        const val FEATURE_SPATIAL = "spatial"
    }
}
