package moe.chenxy.huaweipods.l2hc

import android.annotation.SuppressLint
import android.app.BroadcastOptions
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.hook.HookContext
import moe.chenxy.huaweipods.hook.Log
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.addHuaweiPodsAction

internal fun resolveA2dpServiceFromClasses(
    a2dpClass: Class<*>?,
    adapterClass: Class<*>?,
): Any? {
    a2dpClass?.let { cls ->
        runCatching {
            val method = runCatching { cls.getMethod("getA2dpService") }
                .recoverCatching { cls.getDeclaredMethod("getA2dpService") }
                .getOrThrow()
            method.isAccessible = true
            method.invoke(null)
        }.getOrNull()?.let { return it }
    }
    val adapter = adapterClass?.let { resolveAdapterServiceInstance(it) } ?: return null
    val raw = runCatching {
        val method = runCatching { adapterClass.getMethod("getA2dpService") }
            .recoverCatching { adapterClass.getDeclaredMethod("getA2dpService") }
            .getOrThrow()
        method.isAccessible = true
        method.invoke(adapter)
    }.getOrNull() ?: return null
    return when (raw) {
        is java.util.Optional<*> -> raw.orElse(null)
        else -> raw
    }
}

internal fun resolveAdapterServiceInstance(adapterClass: Class<*>): Any? {
    for (methodName in listOf("getAdapterService", "deprecatedGetAdapterService")) {
        val instance = runCatching {
            val method = runCatching { adapterClass.getMethod(methodName) }
                .recoverCatching { adapterClass.getDeclaredMethod(methodName) }
                .getOrThrow()
            method.isAccessible = true
            method.invoke(null)
        }.getOrNull()
        if (instance != null) return instance
    }
    return runCatching {
        adapterClass.getDeclaredField("sAdapterService").apply { isAccessible = true }.get(null)
    }.getOrNull()
}

@SuppressLint("MissingPermission")
object L2hcBluetoothHook : HookContext() {
    private const val TAG = "HuaweiPods-L2HC"
    private const val PACKAGE_BLUETOOTH = "com.android.bluetooth"
    private const val PACKAGE_SETTINGS = "com.android.settings"
    private const val PACKAGE_WIRELESS_SETTINGS = "com.oplus.wirelesssettings"

    private const val RATE_RENEGO_COOLDOWN_MS = 4000L
    private const val RECONNECT_QUIET_MS = 3000L
    private const val RECONFIG_OBSERVE_MS = 1800L
    private const val RECONFIG_POLL_MS = 150L
    private const val RECONFIG_FRAME_ALIVE_MS = 120

    private val mainHandler = Handler(Looper.getMainLooper())
    private val acceptingCallbacks = AtomicBoolean(false)

    private val lastSelectAt = ConcurrentHashMap<String, Long>()
    private val lastSeenRate = ConcurrentHashMap<String, Int>()
    private val rateRenegoAt = ConcurrentHashMap<String, Long>()
    private val reconnectQuietUntil = ConcurrentHashMap<String, Long>()
    private val rateCorrectAt = ConcurrentHashMap<String, Long>()
    private val rateCorrectTries = ConcurrentHashMap<String, Int>()
    private val reconfigObserving = ConcurrentHashMap.newKeySet<String>()
    private val pendingReconnect = ConcurrentHashMap.newKeySet<String>()
    private val activeL2hcDevices = ConcurrentHashMap<String, Int>()
    private val autoSelectPolicy = L2hcAutoSelectPolicy()
    private val internalSetCodecPreference = ThreadLocal.withInitial { false }

    @Volatile
    private var qualityMode = 0

    @Volatile
    private var lastAppliedSampleRate96k: Boolean? = null

    @Volatile
    private var lastAppliedEnabled: Boolean? = null

    @Volatile
    private var lastAppliedRuntimeCodecMode: Int? = null

    @Volatile
    private var hostContext: Context? = null

    @Volatile
    private var cachedA2dpService: Any? = null

    override fun onHook() {
        if (!shouldLoadL2hcHooks(ConfigManager.l2hcEnabled())) {
            Log.i(TAG, "L2HC disabled in config; skipping native library load and Bluetooth codec hooks")
            return
        }
        acceptingCallbacks.set(true)

        if (!L2hcNative.ensureLoaded()) {
            Log.e(TAG, "L2HC native library unavailable; Java codec hooks skipped")
            return
        }
        if (!L2hcNative.prepareVendor()) {
            Log.e(TAG, "L2HC vendor encoder unavailable; native and Java codec hooks skipped")
            return
        }

        L2hcCodecTypes.installCreateFromType(module)
        L2hcCodecTypes.installCodecName(module)
        L2hcCodecTypes.installStatusEncoderFormat(module)

        applyConfig(triggerRenego = false)

        val configListener: () -> Unit = {
            mainHandler.post {
                if (acceptingCallbacks.get()) {
                    applyConfig(triggerRenego = true)
                }
            }
        }
        ConfigManager.addListener(configListener)
        registerCloseAction { ConfigManager.removeListener(configListener) }

        hookA2dpService()
        L2hcHidGuard.install(module, appClassLoader)
        waitAndRegisterReceiver(attempts = 0)
        Log.i(TAG, "L2hcBluetoothHook installed (${L2hcNative.stats()})")
    }

    override fun onClose() {
        acceptingCallbacks.set(false)
        L2hcHvsController.close()
        mainHandler.removeCallbacksAndMessages(null)
        activeL2hcDevices.clear()
        autoSelectPolicy.clearAll()
        hostContext = null
        cachedA2dpService = null
    }

    internal fun isDeviceUsingL2hc(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        return activeL2hcDevices.containsKey(address.uppercase())
    }

    internal fun syncHvsRateGuard(device: BluetoothDevice, hold48k: Boolean) {
        val wantHz = if (hold48k) L2hcConstants.SAMPLE_RATE_48K else configuredRateHz()
        L2hcNative.setRateHz(wantHz)
        runCatching {
            val status = codecStatus(device) ?: return
            val current = status.codecConfig ?: return
            if (!L2hcConstants.matches(current)) return
            val currentHz = highestRateHz(current.sampleRate)
            if (currentHz == wantHz) return
            rateRenegoAt[device.address] = System.currentTimeMillis()
            if (forceRateHz(device, status, wantHz)) {
                observeReconfigOrReconnect(device)
            }
        }.onFailure {
            Log.w(TAG, "syncHvsRateGuard failed hold48k=$hold48k", it)
        }
    }

    private fun applyConfig(triggerRenego: Boolean) {
        val cfg = ConfigManager.current()
        val preferAac = cfg.l2hcRuntimeCodecMode == L2hcConstants.CODEC_MODE_AAC
        L2hcNative.setTargetBitrateKbps(cfg.l2hcBitrateKbps)
        val activeAddr = runCatching { activeDevice()?.address }.getOrNull()
        val wantHz = configuredRateHzFor(activeAddr)
        L2hcNative.setRateHz(wantHz)

        val prevEnabled = lastAppliedEnabled
        val prevMode = lastAppliedRuntimeCodecMode
        lastAppliedEnabled = cfg.l2hcEnabled
        lastAppliedRuntimeCodecMode = cfg.l2hcRuntimeCodecMode

        if (triggerRenego && prevEnabled == true && !cfg.l2hcEnabled) {
            // Gracefully switch any active L2HC earbuds back to original AAC before disabling
            // native routing so media does not drop into silence mid-session.
            val switched = switchRuntimeCodec(
                target = L2hcConstants.CODEC_TARGET_AAC,
                address = null,
                updateRuntimePreference = false,
            )
            L2hcNative.setSelectAllowed(false)
            if (switched) {
                mainHandler.postDelayed({
                    if (!ConfigManager.l2hcEnabled()) {
                        L2hcNative.setEnabled(false)
                    }
                }, 600L)
            } else {
                L2hcNative.setEnabled(false)
            }
        } else {
            L2hcNative.setEnabled(cfg.l2hcEnabled)
            autoSelectPolicy.setRuntimePreferAac(preferAac)
            L2hcNative.setSelectAllowed(cfg.l2hcEnabled && !preferAac)

            if (triggerRenego && cfg.l2hcEnabled && prevEnabled == false && !preferAac) {
                autoSelectPolicy.clearAll()
                switchRuntimeCodec(
                    target = L2hcConstants.CODEC_TARGET_L2HC,
                    address = null,
                    updateRuntimePreference = false,
                )
            } else if (triggerRenego && cfg.l2hcEnabled && prevMode != null && prevMode != cfg.l2hcRuntimeCodecMode) {
                switchRuntimeCodec(
                    target = if (preferAac) L2hcConstants.CODEC_TARGET_AAC else L2hcConstants.CODEC_TARGET_L2HC,
                    address = null,
                    updateRuntimePreference = true,
                )
            }
        }

        val prev96k = lastAppliedSampleRate96k
        lastAppliedSampleRate96k = cfg.l2hcSampleRate96k

        if (triggerRenego && cfg.l2hcEnabled && !preferAac && prev96k != null && prev96k != cfg.l2hcSampleRate96k) {
            renegotiateActiveDeviceRate(wantHz)
        }
        Log.d(
            TAG,
            "applied config enabled=${cfg.l2hcEnabled} runtimeMode=${cfg.l2hcRuntimeCodecMode} " +
                "kbps=${cfg.l2hcBitrateKbps} rate96k=${cfg.l2hcSampleRate96k}",
        )
    }

    private fun renegotiateActiveDeviceRate(wantHz: Int) {
        runCatching {
            val device = activeDevice() ?: return
            val status = codecStatus(device) ?: return
            val current = status.codecConfig ?: return
            if (!L2hcConstants.matches(current)) return
            val targetBit = sampleRateBit(wantHz)
            if (current.sampleRate == targetBit) return
            val addr = device.address
            rateRenegoAt[addr] = System.currentTimeMillis()
            if (forceRateHz(device, status, wantHz)) {
                observeReconfigOrReconnect(device)
            }
        }.onFailure {
            Log.w(TAG, "renegotiate active rate failed", it)
        }
    }

    private fun waitAndRegisterReceiver(attempts: Int) {
        if (!acceptingCallbacks.get()) return
        val app = currentApplicationOrNull()
        if (app != null) {
            hostContext = app
            L2hcHvsController.configure(app, mainHandler)
            registerReceivers(app)
            return
        }
        if (attempts < 80) {
            mainHandler.postDelayed({ waitAndRegisterReceiver(attempts + 1) }, 250L)
        }
    }

    private fun registerReceivers(context: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (!acceptingCallbacks.get() || intent == null) return
                val sender = runCatching { sentFromPackage }.getOrNull()
                val action = HuaweiPodsAction.canonical(intent.action)
                if (action == HuaweiPodsAction.ACTION_CONFIG_CHANGED) {
                    if (!HuaweiPodsBroadcastTrustPolicy.isTrustedAppControlSender(sender)) return
                    refreshConfig()
                    applyConfig(triggerRenego = true)
                    return
                }
                if (action == HuaweiPodsAction.ACTION_HVS_ASSETS_RELOAD) {
                    if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(action, sender)) return
                    L2hcHvsController.reloadAssetsAndBroadcast(ctx ?: context)
                    return
                }
                if (action == HuaweiPodsAction.ACTION_HVS_STATUS_QUERY) {
                    if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(action, sender)) return
                    L2hcHvsController.broadcastStatus(ctx ?: context)
                    return
                }
                if (action == HuaweiPodsAction.ACTION_L2HC_CODEC_SWITCH_REQUEST) {
                    if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(action, sender)) return
                    val target = intent.getStringExtra(HuaweiPodsAction.EXTRA_CODEC_TARGET)
                        ?: return
                    val address = intent.getStringExtra("address")
                    val ok = switchRuntimeCodec(
                        target = target,
                        address = address,
                        updateRuntimePreference = true,
                    )
                    val device = resolveTargetDevice(address)
                    broadcastCodecState(ctx ?: context, device, status = null, switchSuccess = ok)
                    return
                }
                if (action == HuaweiPodsAction.ACTION_L2HC_CODEC_STATE_QUERY) {
                    if (!HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(action, sender)) return
                    val address = intent.getStringExtra("address")
                    val device = resolveTargetDevice(address)
                    broadcastCodecState(ctx ?: context, device, status = null, switchSuccess = true)
                    return
                }
                if (action == L2hcConstants.ACTION_QUALITY_SET || action == L2hcConstants.ACTION_QUALITY_QUERY) {
                    if (sender != PACKAGE_SETTINGS && sender != PACKAGE_WIRELESS_SETTINGS) return
                    val mode = if (action == L2hcConstants.ACTION_QUALITY_SET) {
                        intent.getIntExtra(L2hcConstants.EXTRA_MODE, 0)
                    } else {
                        qualityMode
                    }
                    setQualityMode(ctx ?: context, mode)
                }
            }
        }
        val filter = IntentFilter().apply {
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_CONFIG_CHANGED)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HVS_ASSETS_RELOAD)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_HVS_STATUS_QUERY)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_L2HC_CODEC_SWITCH_REQUEST)
            addHuaweiPodsAction(HuaweiPodsAction.ACTION_L2HC_CODEC_STATE_QUERY)
            addAction(L2hcConstants.ACTION_QUALITY_SET)
            addAction(L2hcConstants.ACTION_QUALITY_QUERY)
        }
        runCatching {
            context.registerReceiver(receiver, filter, null, mainHandler, Context.RECEIVER_EXPORTED)
            registerCloseAction {
                runCatching { context.unregisterReceiver(receiver) }
            }
        }.onFailure {
            Log.w(TAG, "register L2HC receiver failed", it)
        }
    }

    private fun hookA2dpService() {
        runCatching {
            val serviceClass = findClass("com.android.bluetooth.a2dp.A2dpService")
            val connectionMethod = serviceClass.getDeclaredMethod(
                "onConnectionStateChangedFromNative",
                BluetoothDevice::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val codecMethod = serviceClass.getDeclaredMethod(
                "codecConfigUpdated",
                BluetoothDevice::class.java,
                BluetoothCodecStatus::class.java,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }

            hookBefore(connectionMethod) {
                instance?.let { cachedA2dpService = it }
                val device = args.getOrNull(0) as? BluetoothDevice ?: return@hookBefore
                val state = (args.getOrNull(1) as? Int) ?: return@hookBefore
                onConnectionState(device, state)
            }
            hookAfter(codecMethod) {
                instance?.let { cachedA2dpService = it }
                val device = args.getOrNull(0) as? BluetoothDevice ?: return@hookAfter
                val status = args.getOrNull(1) as? BluetoothCodecStatus ?: return@hookAfter
                onCodecConfig(device, status)
            }
            runCatching {
                val setPrefMethod = serviceClass.getDeclaredMethod(
                    "setCodecConfigPreference",
                    BluetoothDevice::class.java,
                    BluetoothCodecConfig::class.java,
                ).apply { isAccessible = true }
                hookBefore(setPrefMethod) {
                    if (internalSetCodecPreference.get() == true) return@hookBefore
                    instance?.let { cachedA2dpService = it }
                    val device = (args.getOrNull(0) as? BluetoothDevice)
                        ?: runCatching { activeDevice() }.getOrNull()
                        ?: return@hookBefore
                    val config = args.getOrNull(1) as? BluetoothCodecConfig ?: return@hookBefore
                    val isL2hc = L2hcConstants.matches(config)
                    val hasExt = L2hcConstants.extendedCodecType(config) != null
                    val isSystemDefault =
                        config.codecType == L2HC_SOURCE_CODEC_TYPE_INVALID && !hasExt
                    autoSelectPolicy.onExternalCodecPreference(
                        address = device.address,
                        codecType = config.codecType,
                        hasExtendedCodecType = hasExt,
                        isL2hc = isL2hc,
                    )
                    if (isL2hc || isSystemDefault) {
                        // Re-allow native L2HC selection BEFORE A2dpCodecs::setCodecUserConfig runs
                        // so Developer Options can seamlessly switch back from AAC to L2HC anytime.
                        L2hcNative.setSelectAllowed(ConfigManager.l2hcEnabled())
                    } else {
                        // User explicitly picked AAC/SBC/LDAC in Developer Options: suppress native
                        // L2HC re-selection and exit phone-side HVS cleanly without bounce-back.
                        L2hcNative.setSelectAllowed(false)
                        L2hcHvsController.suspendForAacSwitch(device)
                    }
                    Log.i(
                        TAG,
                        "external codec preference addr=${device.address} codecType=${config.codecType} " +
                            "isL2hc=$isL2hc suppressed=${autoSelectPolicy.isSuppressed(device.address)} " +
                            "runtimePreferAac=${autoSelectPolicy.isRuntimePreferAac()}",
                    )
                }
            }.onFailure {
                Log.w(TAG, "hook setCodecConfigPreference failed", it)
            }
        }.onFailure {
            Log.e(TAG, "hook A2dpService failed", it)
        }
    }

    private fun onConnectionState(device: BluetoothDevice, state: Int) {
        val addr = device.address
        if (state == BluetoothProfile.STATE_DISCONNECTED) {
            lastSeenRate.remove(addr)
            reconfigObserving.remove(addr)
            rateCorrectTries.remove(addr)
            rateCorrectAt.remove(addr)
            activeL2hcDevices.remove(addr.uppercase())
            if (pendingReconnect.contains(addr)) {
                Log.i(TAG, "reconnecting A2DP after stalled rate switch addr=$addr")
                mainHandler.postDelayed({
                    runCatching {
                        val targetRate = sampleRateBit(configuredRateHzFor(addr))
                        lastSeenRate[addr] = targetRate
                        reconnectQuietUntil[addr] = System.currentTimeMillis() + RECONNECT_QUIET_MS
                        connectA2dp(device)
                    }.onFailure {
                        Log.w(TAG, "reconnectA2dp failed", it)
                    }.also {
                        pendingReconnect.remove(addr)
                    }
                }, 800L)
            } else {
                L2hcHvsController.onDeviceDisconnected(addr)
                autoSelectPolicy.onDisconnected(addr)
                L2hcNative.setSelectAllowed(
                    ConfigManager.l2hcEnabled() && !autoSelectPolicy.isRuntimePreferAac(),
                )
            }
            return
        }
        if (state != BluetoothProfile.STATE_CONNECTED) return
        listOf(500L, 1500L, 3500L).forEach { delay ->
            mainHandler.postDelayed({
                if (acceptingCallbacks.get()) {
                    trySelectL2hc(device, "conn+$delay")
                }
            }, delay)
        }
        mainHandler.postDelayed({
            runCatching {
                val cfg = codecStatus(device)?.codecConfig ?: return@runCatching
                if (!L2hcConstants.matches(cfg) || lastSeenRate.containsKey(addr)) return@runCatching
                lastSeenRate[addr] = cfg.sampleRate
            }
        }, 2000L)
    }

    private fun onCodecConfig(device: BluetoothDevice, status: BluetoothCodecStatus) {
        trySelectL2hc(device, "codec_cb")
        val current = status.codecConfig ?: return
        val isL2hc = L2hcConstants.matches(current)
        val addrKey = device.address.uppercase()
        if (isL2hc) {
            activeL2hcDevices[addrKey] = highestRateHz(current.sampleRate).takeIf { it != 0 }
                ?: L2hcConstants.SAMPLE_RATE_48K
        } else {
            activeL2hcDevices.remove(addrKey)
        }
        L2hcHvsController.onL2hcCodecState(device, isL2hc)
        hostContext?.let { broadcastCodecState(it, device, status, switchSuccess = true) }
        if (!isL2hc) return

        hostContext?.let(::broadcastState)
        handleRateSwitchAndCorrection(device, status, current)
    }

    private fun handleRateSwitchAndCorrection(
        device: BluetoothDevice,
        status: BluetoothCodecStatus,
        current: BluetoothCodecConfig,
    ) {
        val addr = device.address
        if (pendingReconnect.contains(addr)) return
        val active = runCatching { activeDevice() }.getOrNull() ?: return
        if (addr != active.address) return

        val rate = current.sampleRate
        val prev = lastSeenRate[addr]
        if (prev == null) {
            lastSeenRate[addr] = rate
            return
        }
        if (prev == rate) return

        val now = System.currentTimeMillis()
        val request = L2hcNative.lastRateRequest()
        val explicit = request == 2 || request == 8 || request == 1 || request == 4
        val quiet = reconnectQuietUntil[addr]
        if (quiet != null && now < quiet && !explicit) {
            lastSeenRate[addr] = rate
            return
        }
        lastSeenRate[addr] = rate

        val last = rateRenegoAt[addr]
        if (!explicit && last != null && now - last < RATE_RENEGO_COOLDOWN_MS) return

        if (explicit) {
            val tries = rateCorrectTries[addr]
            if (tries != null && tries > 0) {
                rateCorrectTries.remove(addr)
                return
            }
            val wantHz = highestRateHz(rate).takeIf { it != 0 } ?: rateHzFromRequest(request)
            if (wantHz != 0) L2hcNative.setRateHz(wantHz)
            rateRenegoAt[addr] = now
            observeReconfigOrReconnect(device)
        } else {
            val preferHz = configuredRateHzFor(addr)
            val chosenHz = highestRateHz(rate)
            if (preferHz != 0 && chosenHz != preferHz) {
                val n = rateCorrectTries[addr] ?: 0
                val lastTry = rateCorrectAt[addr]
                if (n < 3 && (lastTry == null || now - lastTry > 8000L)) {
                    if (forceRateHz(device, status, preferHz)) {
                        rateCorrectAt[addr] = now
                        rateCorrectTries[addr] = n + 1
                    }
                }
            }
        }
    }

    private fun observeReconfigOrReconnect(device: BluetoothDevice) {
        val addr = device.address
        if (!reconfigObserving.add(addr)) return
        val maxPolls = (RECONFIG_OBSERVE_MS / RECONFIG_POLL_MS).toInt()
        var aliveStreak = 0
        var polls = 0
        val task = object : Runnable {
            override fun run() {
                if (!acceptingCallbacks.get() || !reconfigObserving.contains(addr)) return
                val since = L2hcNative.msSinceLastFrame()
                if (since <= RECONFIG_FRAME_ALIVE_MS) aliveStreak++ else aliveStreak = 0
                polls++
                if (aliveStreak >= 3) {
                    reconfigObserving.remove(addr)
                    reconnectQuietUntil[addr] = System.currentTimeMillis() + RECONNECT_QUIET_MS
                    Log.i(TAG, "L2HC rate switch self-recovered addr=$addr")
                    return
                }
                if (polls >= maxPolls) {
                    reconfigObserving.remove(addr)
                    Log.w(TAG, "L2HC rate switch stalled lastFrameMs=$since; reconnecting A2DP")
                    pendingReconnect.add(addr)
                    runCatching { disconnectA2dp(device) }
                        .onFailure {
                            pendingReconnect.remove(addr)
                            Log.w(TAG, "disconnectA2dp failed", it)
                        }
                    return
                }
                mainHandler.postDelayed(this, RECONFIG_POLL_MS)
            }
        }
        mainHandler.postDelayed(task, RECONFIG_POLL_MS)
    }

    private fun trySelectL2hc(device: BluetoothDevice, reason: String) {
        if (!ConfigManager.l2hcEnabled()) return
        if (autoSelectPolicy.isSuppressed(device.address)) return
        runCatching {
            val status = codecStatus(device) ?: return
            val selectable = status.codecsSelectableCapabilities
            val l2hcCandidate = selectable.firstOrNull { L2hcConstants.matches(it) } ?: return
            val hasSbc = selectable.any { it.codecType == BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC }
            if (!hasSbc) return
            val current = status.codecConfig
            if (L2hcConstants.matches(current)) return

            val addr = device.address
            val now = System.currentTimeMillis()
            val prev = lastSelectAt[addr]
            if (prev != null && now - prev < 1500L) return
            lastSelectAt[addr] = now

            val selectedBit = sampleRateBit(configuredRateHzFor(addr))
            mainHandler.post {
                runCatching {
                    setCodecConfigPreference(
                        device,
                        buildCodecConfig(l2hcCandidate, selectedBit, forAutoSelect = true),
                    )
                    Log.i(TAG, "auto-selected L2HC for $addr reason=$reason rateBit=$selectedBit")
                }.onFailure {
                    Log.w(TAG, "auto-select L2HC failed reason=$reason", it)
                }
            }
        }
    }

    private fun configuredRateHz(): Int =
        if (ConfigManager.l2hcSampleRate96k()) L2hcConstants.SAMPLE_RATE_96K else L2hcConstants.SAMPLE_RATE_48K

    private fun configuredRateHzFor(address: String?): Int =
        if (L2hcHvsController.isHolding48kFor(address)) {
            L2hcConstants.SAMPLE_RATE_48K
        } else {
            configuredRateHz()
        }

    private fun setQualityMode(context: Context, candidate: Int) {
        val pairs = L2hcNative.displayEntries()
        val count = (pairs.size / 2).coerceAtLeast(1)
        qualityMode = if (candidate in 0 until count) candidate else 0
        L2hcNative.setQualityMode(qualityMode)
        broadcastState(context)
    }

    private fun broadcastState(context: Context) {
        val entries = L2hcNative.displayEntries()
        val options = BroadcastOptions.makeBasic().apply { isShareIdentityEnabled = true }
        listOf(PACKAGE_SETTINGS, PACKAGE_WIRELESS_SETTINGS).forEach { targetPkg ->
            runCatching {
                val intent = Intent(L2hcConstants.ACTION_QUALITY_STATE)
                    .setPackage(targetPkg)
                    .putExtra(L2hcConstants.EXTRA_MODE, qualityMode)
                    .putExtra(L2hcConstants.EXTRA_LADDER, entries)
                context.sendBroadcast(intent, null, options.toBundle())
            }
        }
    }

    private fun a2dpService(): Any {
        cachedA2dpService?.let { return it }
        val a2dpClass = runCatching { findClass("com.android.bluetooth.a2dp.A2dpService") }.getOrNull()
        val adapterClass = runCatching { findClass("com.android.bluetooth.btservice.AdapterService") }.getOrNull()
        val service = resolveA2dpServiceFromClasses(a2dpClass, adapterClass)
            ?: throw IllegalStateException("Unable to resolve A2dpService via A2dpService/AdapterService")
        cachedA2dpService = service
        return service
    }

    private fun activeDevice(): BluetoothDevice? {
        val service = a2dpService()
        val method = service.javaClass.getDeclaredMethod("getActiveDevice").apply { isAccessible = true }
        return method.invoke(service) as? BluetoothDevice
    }

    private fun codecStatus(device: BluetoothDevice): BluetoothCodecStatus? {
        val service = a2dpService()
        val method = service.javaClass.getDeclaredMethod("getCodecStatus", BluetoothDevice::class.java)
            .apply { isAccessible = true }
        return method.invoke(service, device) as? BluetoothCodecStatus
    }

    private fun setCodecConfigPreference(device: BluetoothDevice, config: BluetoothCodecConfig) {
        val service = a2dpService()
        val method = service.javaClass.getDeclaredMethod(
            "setCodecConfigPreference",
            BluetoothDevice::class.java,
            BluetoothCodecConfig::class.java,
        ).apply { isAccessible = true }
        internalSetCodecPreference.set(true)
        try {
            method.invoke(service, device, config)
        } finally {
            internalSetCodecPreference.set(false)
        }
    }

    private fun disconnectA2dp(device: BluetoothDevice) {
        val service = a2dpService()
        val method = resolveA2dpMethod(service, "disconnect")
            ?: throw NoSuchMethodException("A2dpService.disconnect(BluetoothDevice)")
        method.invoke(service, device)
    }

    private fun connectA2dp(device: BluetoothDevice) {
        val service = a2dpService()
        val method = resolveA2dpMethod(service, "connect")
            ?: throw NoSuchMethodException("A2dpService.connect(BluetoothDevice)")
        method.invoke(service, device)
    }

    private fun resolveA2dpMethod(service: Any, wanted: String): Method? {
        var cls: Class<*>? = service.javaClass
        while (cls != null) {
            val found = cls.declaredMethods.firstOrNull { m ->
                m.name == wanted &&
                    (m.returnType == Void.TYPE || m.returnType == Boolean::class.javaPrimitiveType) &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == BluetoothDevice::class.java
            }
            if (found != null) {
                found.isAccessible = true
                return found
            }
            cls = cls.superclass
        }
        return null
    }

    private fun forceRateHz(device: BluetoothDevice, status: BluetoothCodecStatus, hz: Int): Boolean {
        return runCatching {
            val candidate = status.codecsSelectableCapabilities.firstOrNull { L2hcConstants.matches(it) }
                ?: return false
            setCodecConfigPreference(
                device,
                buildCodecConfig(candidate, sampleRateBit(hz), forAutoSelect = false),
            )
            true
        }.getOrDefault(false)
    }

    internal fun switchRuntimeCodec(
        target: String,
        address: String?,
        updateRuntimePreference: Boolean,
    ): Boolean {
        val wantAac = target.equals(L2hcConstants.CODEC_TARGET_AAC, ignoreCase = true)
        val wantL2hc = target.equals(L2hcConstants.CODEC_TARGET_L2HC, ignoreCase = true)
        if (!wantAac && !wantL2hc) return false
        if (wantL2hc && !ConfigManager.l2hcEnabled()) {
            Log.w(TAG, "runtime switch to L2HC ignored: module L2HC hook disabled")
            return false
        }
        val device = resolveTargetDevice(address)
        val addr = device?.address ?: address
        if (updateRuntimePreference) {
            autoSelectPolicy.setRuntimePreferAac(wantAac)
        } else if (wantAac) {
            autoSelectPolicy.suppress(addr)
        } else {
            autoSelectPolicy.unsuppress(addr)
        }
        L2hcNative.setSelectAllowed(ConfigManager.l2hcEnabled() && !wantAac)
        if (wantAac) {
            L2hcHvsController.suspendForAacSwitch(device)
        }
        if (device == null) {
            Log.i(TAG, "runtime codec preference updated without active device target=$target")
            return true
        }
        return runCatching {
            val status = codecStatus(device) ?: return false
            val current = status.codecConfig
            val selectable = status.codecsSelectableCapabilities
            if (wantAac) {
                if (L2hcConstants.isAac(current)) {
                    Log.i(TAG, "runtime switch to AAC: already on AAC addr=${device.address}")
                    return true
                }
                val aacCandidate = selectable.firstOrNull { L2hcConstants.isAac(it) } ?: run {
                    Log.w(TAG, "runtime switch to AAC failed: AAC not selectable addr=${device.address}")
                    return false
                }
                setCodecConfigPreference(device, buildAacCodecConfig(aacCandidate))
                Log.i(TAG, "runtime switched active device to original AAC addr=${device.address}")
                true
            } else {
                if (L2hcConstants.matches(current)) {
                    Log.i(TAG, "runtime switch to L2HC: already on L2HC addr=${device.address}")
                    return true
                }
                val l2hcCandidate = selectable.firstOrNull { L2hcConstants.matches(it) } ?: run {
                    Log.w(TAG, "runtime switch to L2HC failed: L2HC not selectable addr=${device.address}")
                    return false
                }
                val rateBit = sampleRateBit(configuredRateHzFor(device.address))
                setCodecConfigPreference(
                    device,
                    buildCodecConfig(l2hcCandidate, rateBit, forAutoSelect = false),
                )
                Log.i(
                    TAG,
                    "runtime switched active device to L2HC addr=${device.address} rateBit=$rateBit",
                )
                true
            }
        }.onFailure {
            Log.w(TAG, "runtime switch codec target=$target failed", it)
        }.getOrDefault(false)
    }

    private fun resolveTargetDevice(address: String?): BluetoothDevice? {
        val active = runCatching { activeDevice() }.getOrNull()
        if (address.isNullOrBlank()) return active
        if (active != null && active.address.equals(address, ignoreCase = true)) return active
        return runCatching {
            val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            if (android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address.uppercase())) {
                adapter?.getRemoteDevice(address.uppercase())
            } else {
                active
            }
        }.getOrNull() ?: active
    }

    private fun broadcastCodecState(
        context: Context,
        device: BluetoothDevice?,
        status: BluetoothCodecStatus?,
        switchSuccess: Boolean,
    ) {
        val resolvedStatus = status ?: device?.let { runCatching { codecStatus(it) }.getOrNull() }
        val current = resolvedStatus?.codecConfig
        val selectable = resolvedStatus?.codecsSelectableCapabilities.orEmpty()
        val l2hcAvailable = selectable.any { L2hcConstants.matches(it) }
        val aacAvailable = selectable.any { L2hcConstants.isAac(it) }
        val currentTarget = when {
            L2hcConstants.matches(current) -> L2hcConstants.CODEC_TARGET_L2HC
            L2hcConstants.isAac(current) -> L2hcConstants.CODEC_TARGET_AAC
            else -> L2hcConstants.CODEC_TARGET_OTHER
        }
        val runtimeMode = if (autoSelectPolicy.isRuntimePreferAac()) {
            L2hcConstants.CODEC_MODE_AAC
        } else {
            L2hcConstants.CODEC_MODE_L2HC
        }
        val label = formatCodecSummary(current)
        val options = BroadcastOptions.makeBasic().apply { isShareIdentityEnabled = true }
        runCatching {
            val intent = Intent(HuaweiPodsAction.ACTION_L2HC_CODEC_STATE_CHANGED)
                .setPackage(HuaweiPodsBroadcastTrustPolicy.PACKAGE_APP)
                .putExtra("address", device?.address.orEmpty())
                .putExtra(HuaweiPodsAction.EXTRA_ACTIVE_CODEC, label.orEmpty())
                .putExtra(HuaweiPodsAction.EXTRA_CODEC_TARGET, currentTarget)
                .putExtra(HuaweiPodsAction.EXTRA_CODEC_RUNTIME_MODE, runtimeMode)
                .putExtra(HuaweiPodsAction.EXTRA_L2HC_AVAILABLE, l2hcAvailable)
                .putExtra(HuaweiPodsAction.EXTRA_AAC_AVAILABLE, aacAvailable)
                .putExtra(HuaweiPodsAction.EXTRA_CODEC_SWITCH_SUCCESS, switchSuccess)
            context.sendBroadcast(intent, null, options.toBundle())
        }.onFailure {
            Log.w(TAG, "broadcast L2HC codec state failed", it)
        }
    }

    private fun buildAacCodecConfig(source: BluetoothCodecConfig): BluetoothCodecConfig {
        val builder = BluetoothCodecConfig.Builder()
            .setExtendedCodecType(source.extendedCodecType)
            .setCodecPriority(L2HC_MAX_CONFIG_PRIORITY)
            .setSampleRate(highestSingleBit(source.sampleRate, BluetoothCodecConfig.SAMPLE_RATE_44100))
            .setBitsPerSample(
                highestSingleBit(source.bitsPerSample, BluetoothCodecConfig.BITS_PER_SAMPLE_16),
            )
            .setChannelMode(
                highestSingleBit(source.channelMode, BluetoothCodecConfig.CHANNEL_MODE_STEREO),
            )
            .setCodecSpecific1(source.codecSpecific1)
        runCatching {
            BluetoothCodecConfig.Builder::class.java
                .getMethod("setCodecType", Int::class.javaPrimitiveType)
                .invoke(builder, BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC)
        }
        return builder.build()
    }

    private fun highestSingleBit(mask: Int, fallback: Int): Int {
        if (mask <= 0) return fallback
        return Integer.highestOneBit(mask)
    }

    private fun formatCodecSummary(config: BluetoothCodecConfig?): String? {
        if (config == null) return null
        val label = when {
            L2hcConstants.matches(config) -> L2hcConstants.CODEC_NAME
            L2hcConstants.isAac(config) -> "AAC"
            else -> L2hcConstants.extendedCodecType(config)?.codecName?.takeIf { it.isNotBlank() }
                ?: when (config.codecType) {
                    BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC -> "LDAC"
                    BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC -> "SBC"
                    else -> null
                }
        } ?: return null
        val rate = when (highestRateHz(config.sampleRate)) {
            44100 -> "44.1 kHz"
            48000 -> "48 kHz"
            88200 -> "88.2 kHz"
            96000 -> "96 kHz"
            else -> null
        }
        val depth = when {
            config.bitsPerSample and BluetoothCodecConfig.BITS_PER_SAMPLE_32 != 0 -> "32 bit"
            config.bitsPerSample and BluetoothCodecConfig.BITS_PER_SAMPLE_24 != 0 -> "24 bit"
            config.bitsPerSample and BluetoothCodecConfig.BITS_PER_SAMPLE_16 != 0 -> "16 bit"
            else -> null
        }
        return listOfNotNull(label, rate, depth).joinToString(" / ")
    }

    private fun buildCodecConfig(
        source: BluetoothCodecConfig,
        sampleRateBit: Int,
        forAutoSelect: Boolean = true,
    ): BluetoothCodecConfig {
        val priority = l2hcTargetCodecPriority(forAutoSelect)
        val builder = BluetoothCodecConfig.Builder()
            .setExtendedCodecType(source.extendedCodecType)
            .setCodecPriority(priority)
            .setSampleRate(sampleRateBit)
            .setBitsPerSample(source.bitsPerSample)
            .setChannelMode(source.channelMode)
        runCatching {
            BluetoothCodecConfig.Builder::class.java
                .getMethod("setCodecType", Int::class.javaPrimitiveType)
                .invoke(builder, source.codecType)
        }
        return builder.build()
    }

    private fun sampleRateBit(hz: Int): Int = when (hz) {
        44100 -> BluetoothCodecConfig.SAMPLE_RATE_44100
        48000 -> BluetoothCodecConfig.SAMPLE_RATE_48000
        88200 -> BluetoothCodecConfig.SAMPLE_RATE_88200
        96000 -> BluetoothCodecConfig.SAMPLE_RATE_96000
        else -> BluetoothCodecConfig.SAMPLE_RATE_48000
    }

    private fun highestRateHz(rateBits: Int): Int = when {
        rateBits and BluetoothCodecConfig.SAMPLE_RATE_96000 != 0 -> 96000
        rateBits and BluetoothCodecConfig.SAMPLE_RATE_88200 != 0 -> 88200
        rateBits and BluetoothCodecConfig.SAMPLE_RATE_48000 != 0 -> 48000
        rateBits and BluetoothCodecConfig.SAMPLE_RATE_44100 != 0 -> 44100
        else -> 0
    }

    private fun rateHzFromRequest(request: Int): Int = when (request) {
        1 -> 44100
        2 -> 48000
        4 -> 88200
        8 -> 96000
        else -> 0
    }
}
