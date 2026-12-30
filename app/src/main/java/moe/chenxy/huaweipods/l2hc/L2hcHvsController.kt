package moe.chenxy.huaweipods.l2hc

import android.annotation.SuppressLint
import android.app.BroadcastOptions
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.hook.Log
import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.FreeClip2SpatialScene
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.HuaweiL2capAncController
import moe.chenxy.huaweipods.pods.HuaweiHfpController
import moe.chenxy.huaweipods.pods.HuaweiFreeClip2Controller
import moe.chenxy.huaweipods.pods.isSupported
import moe.chenxy.huaweipods.pods.huaweiDeviceRoute
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction

/**
 * 蓝牙进程内的 HVS 1.5 高清空间音频协调器（B1 外置资产架构）。
 *
 * 复用 HuaweiPods 现有的 `HuaweiL2capAncController` 串行 RFCOMM 通道与 `2B 25` 佩戴状态，
 * 不另开第二个 SPP socket，也不依赖 Huawei Smart Audio / DexKit。
 */
@SuppressLint("MissingPermission")
object L2hcHvsController {
    private const val TAG = "HuaweiPods-HVS"
    private const val PREFS_NAME = "huaweipods_l2hc_hvs"
    private const val PREF_ENABLED = "hvs_enabled"
    private const val PREF_MODE = "hvs_mode"
    private const val PREF_USER_ROOM = "hvs_user_room"
    private const val PREF_TARGET_ADDR = "hvs_target_addr"

    private const val PLAYBACK_POLL_MS = 200L
    private const val AUDIBLE_ACTIVE_MS = 500
    private const val AUDIBLE_STOP_MS = 1000
    private const val HIECHO_SCENE_DEFAULT = 0
    private const val HIECHO_SCENE_SPATIAL = 17
    private const val HIECHO_CONNECT_DELAY_MS = 1500L

    private val imuPolicy = HvsImuPolicy()
    private val monitorRunning = AtomicBoolean(false)

    @Volatile private var hostContext: Context? = null
    @Volatile private var mainHandler: Handler? = null
    @Volatile private var prefs: SharedPreferences? = null

    @Volatile private var hvsEnabled = false
    @Volatile private var hvsMode = 2
    @Volatile private var hvsUserRoom = HvsRoomMapper.ROOM_FIDELITY
    @Volatile private var hvsWearMode = HvsRoomMapper.DEFAULT_WEAR
    @Volatile private var hvsRoomIndex = HvsRoomMapper.mapRoomIndex(
        HvsRoomMapper.ROOM_FIDELITY,
        HvsRoomMapper.DEFAULT_WEAR,
    )
    @Volatile private var targetAddr: String? = null
    @Volatile private var targetDevice: BluetoothDevice? = null
    @Volatile private var targetRoute: HuaweiDeviceRoute = HuaweiDeviceRoute.UNSUPPORTED
    @Volatile private var targetL2hcActive = false
    @Volatile private var assetsReady = false
    @Volatile private var lastLocalWriteElapsedMs: Long = -1L
    @Volatile private var hvsDisabledIndependentSpatial = false

    @Volatile private var trackingReady = false
    private var followFrameBaseline = 0L
    private var lastProxyImuAt = 0L
    private var trackingFault = ""
    private var modeGeneration = 0L
    private var pendingSpatialDone: ((Boolean) -> Unit)? = null
    private var followQueued = false
    private var spatialSyncPending = false

    private val playbackMonitorTask = object : Runnable {
        override fun run() {
            if (!hvsEnabled || !targetL2hcActive) {
                monitorRunning.set(false)
                return
            }
            pollPlaybackAndHid()
            mainHandler?.postDelayed(this, PLAYBACK_POLL_MS)
        }
    }

    fun configure(context: Context, handler: Handler) {
        val app = context.applicationContext ?: context
        hostContext = app
        mainHandler = handler
        prefs = runCatching {
            app.createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        restoreState()
        SmartAudioHvsTransport.configure(app, handler)
        broadcastStatus(app, forceProbe = true)
        HvsBuiltinAssetInstaller.installAsync(app) { installed ->
            if (installed) {
                handler.post {
                    val activeApp = hostContext ?: app
                    val ready = L2hcNative.hvsProbeExternal()
                    assetsReady = ready
                    if (ready && !hvsEnabled && prefs?.getBoolean(PREF_ENABLED, false) == true) {
                        restoreState()
                    }
                    broadcastStatus(activeApp, forceProbe = true)
                }
            }
        }
    }

    internal fun isTargetForHidGuard(device: BluetoothDevice?): Boolean {
        if (device == null) return false
        val addr = device.address ?: return false
        val name = runCatching { device.name }.getOrNull()
        return isHidGuardTarget(
            candidateAddress = addr,
            candidateName = name,
            activeTargetAddress = targetAddr,
            hvsEnabled = hvsEnabled,
        )
    }

    internal fun isHidGuardTarget(
        candidateAddress: String?,
        candidateName: String?,
        activeTargetAddress: String?,
        hvsEnabled: Boolean,
    ): Boolean {
        val addr = candidateAddress?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (activeTargetAddress != null && addr.equals(activeTargetAddress, ignoreCase = true)) {
            return true
        }
        // Evaluate ONLY the candidate device's own identity (never global targetRoute),
        // so unrelated Bluetooth HID peripherals (keyboards/mice/gamepads) are never blocked.
        return hvsEnabled && HvsActivationPolicy.isVerifiedHvsRoute(
            HuaweiDeviceRoute.UNSUPPORTED,
            candidateName,
        )
    }

    fun close() {
        stopPlaybackMonitor()
        SmartAudioHvsTransport.close()
        pendingSpatialDone?.invoke(false); pendingSpatialDone = null
        mainHandler?.removeCallbacksAndMessages(null)
        imuPolicy.onDisconnected()
        L2hcNative.setHvsEnabled(false)
        L2hcNative.setHvsTargetAddr(null)
        targetDevice = null
        targetL2hcActive = false
        lastLocalWriteElapsedMs = -1L
        hvsDisabledIndependentSpatial = false
        hostContext = null
        mainHandler = null
    }

    private fun restoreState() {
        val p = prefs
        if (p != null) {
            hvsEnabled = p.getBoolean(PREF_ENABLED, false)
            hvsMode = p.getInt(PREF_MODE, 2).let { if (it in 1..2) it else 2 }
            hvsUserRoom = HvsRoomMapper.normalizeUserRoom(
                p.getInt(PREF_USER_ROOM, HvsRoomMapper.ROOM_FIDELITY),
            )
            targetAddr = p.getString(PREF_TARGET_ADDR, null)?.uppercase()
        }
        hvsRoomIndex = HvsRoomMapper.mapRoomIndex(hvsUserRoom, hvsWearMode)
        assetsReady = L2hcNative.hvsProbeExternal()
        L2hcNative.setHvsMode(if (hvsMode == 1 && !trackingReady) 2 else hvsMode)
        L2hcNative.setHvsRoom(hvsRoomIndex)
        if (hvsEnabled && assetsReady) {
            // Persisted intent is not proof of the earbud's current DSP state after a process restart.
            // Re-verify the address-bound OFF readback when its real L2HC connection is restored.
            L2hcNative.setHvsEnabled(false)
        } else {
            // Keep persisted PREF_ENABLED intact if builtin assets are still extracting async;
            // only keep runtime hvsEnabled=false until probe succeeds.
            hvsEnabled = false
            L2hcNative.setHvsEnabled(false)
        }
        L2hcNative.setHvsTargetAddr(HvsMbbPackets.macToBytes(targetAddr))
        Log.i(
            TAG,
            "HVS restored enabled=$hvsEnabled mode=$hvsMode room=$hvsRoomIndex " +
                "assetsReady=$assetsReady target=$targetAddr fault=${L2hcNative.hvsFaultName()}",
        )
    }

    private fun persistState() {
        prefs?.edit()
            ?.putBoolean(PREF_ENABLED, hvsEnabled)
            ?.putInt(PREF_MODE, hvsMode)
            ?.putInt(PREF_USER_ROOM, hvsUserRoom)
            ?.apply {
                val addr = targetAddr
                if (addr != null) putString(PREF_TARGET_ADDR, addr)
                else remove(PREF_TARGET_ADDR)
            }
            ?.apply()
    }

    fun isHolding48kFor(address: String?): Boolean {
        if (!hvsEnabled || address == null) return false
        val target = targetAddr ?: return false
        return target.equals(address, ignoreCase = true)
    }

    fun isHvsControlling(address: String?): Boolean =
        hvsEnabled && targetL2hcActive && isTargetAddress(address)

    fun shouldIgnoreSmartAudioSpatialMode(
        address: String?,
        wasOurQuery: Boolean,
        incomingMode: FreeClip2SpatialAudioMode,
    ): Boolean {
        if (!isTargetAddress(address)) return false
        val elapsed = lastLocalWriteElapsedMs
            .takeIf { it >= 0L }
            ?.let { SystemClock.elapsedRealtime() - it }
        return HvsActivationPolicy.shouldIgnoreSmartAudioSpatialMode(
            hvsControlling = isHvsControlling(address),
            hvsDisabledIndependentSpatial = hvsDisabledIndependentSpatial,
            wasOurQuery = wasOurQuery,
            incomingMode = incomingMode,
            elapsedSinceLocalHvsWriteMs = elapsed,
        )
    }

    internal fun resolveSpatialModeForUi(
        hvsEnabled: Boolean,
        nativeActive: Boolean,
        hvsMode: Int,
    ): FreeClip2SpatialAudioMode =
        HvsActivationPolicy.fromHvsMode(hvsEnabled && nativeActive, hvsMode)

    internal fun resolveConfirmedRendererSpatialMode(
        hvsEnabled: Boolean,
        nativeActive: Boolean,
        hvsMode: Int,
        trackingReady: Boolean,
    ): FreeClip2SpatialAudioMode =
        HvsActivationPolicy.fromHvsMode(
            hvsEnabled && nativeActive,
            if (hvsMode == 1 && !trackingReady) 2 else hvsMode,
        )

    internal fun shouldCompletePendingWriteAfterVerify(
        hvsMode: Int,
        streamActive: Boolean,
        canStartFollow: Boolean,
    ): Boolean = hvsMode != 1 || !streamActive || !canStartFollow

    internal fun isHvsCodecStateCandidate(
        candidateAddress: String?,
        candidateRoute: HuaweiDeviceRoute,
        candidateName: String?,
        activeTargetAddress: String?,
    ): Boolean {
        val addr = candidateAddress?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (activeTargetAddress != null && addr.equals(activeTargetAddress, ignoreCase = true)) {
            return true
        }
        // Evaluate ONLY the candidate device's own route/name (never global targetRoute),
        // so unrelated L2HC devices (e.g. FreeBuds Pro) cannot hijack targetAddr.
        return HvsActivationPolicy.isVerifiedHvsRoute(candidateRoute, candidateName)
    }

    fun currentSpatialMode(): FreeClip2SpatialAudioMode =
        resolveSpatialModeForUi(hvsEnabled, L2hcNative.hvsActive(), hvsMode)

    private fun confirmedRendererSpatialMode(): FreeClip2SpatialAudioMode =
        resolveConfirmedRendererSpatialMode(
            hvsEnabled,
            L2hcNative.hvsActive(),
            hvsMode,
            trackingReady,
        )

    fun currentSpatialScene(): FreeClip2SpatialScene =
        HvsRoomMapper.userRoomToScene(hvsUserRoom)

    fun onL2hcCodecState(device: BluetoothDevice, isL2hc: Boolean) {
        val addr = device.address ?: return
        val name = runCatching { device.name }.getOrNull()
        val candidateRoute = device.huaweiDeviceRoute()
        val isVerifiedCandidate = HvsActivationPolicy.isVerifiedHvsRoute(candidateRoute, name)
        val isCandidate = isHvsCodecStateCandidate(
            candidateAddress = addr,
            candidateRoute = candidateRoute,
            candidateName = name,
            activeTargetAddress = targetAddr,
        )
        if (!isCandidate) return

        targetDevice = device
        if (candidateRoute.isSupported) {
            targetRoute = candidateRoute
        }
        if (isVerifiedCandidate &&
            (targetAddr == null || !targetAddr.equals(addr, ignoreCase = true))
        ) {
            targetAddr = addr.uppercase()
            persistState()
        }
        val effectiveRoute = candidateRoute.takeIf { it.isSupported } ?: targetRoute
        hvsWearMode = HvsRoomMapper.wearingModeForRoute(effectiveRoute, name)
        hvsRoomIndex = HvsRoomMapper.mapRoomIndex(hvsUserRoom, hvsWearMode)
        L2hcNative.setHvsTargetAddr(HvsMbbPackets.macToBytes(targetAddr))

        val wasActive = targetL2hcActive
        val wasNativeActive = L2hcNative.hvsActive()
        targetL2hcActive = isL2hc
        if (isL2hc && hvsEnabled && assetsReady && !spatialSyncPending) {
            L2hcNative.setHvsMode(if (hvsMode == 1 && !trackingReady) 2 else hvsMode)
            L2hcNative.setHvsRoom(hvsRoomIndex)
            if (!L2hcNative.hvsActive()) {
                val ctx = hostContext ?: return
                val route = candidateRoute.takeIf { it.isSupported } ?: return
                applySpatialMode(ctx, device, route,
                    HvsActivationPolicy.fromHvsMode(true, hvsMode), sendRfcomm = true)
                return
            }
            if (L2hcNative.hvsActive()) {
                if (!wasActive) {
                    L2hcBluetoothHook.syncHvsRateGuard(device, hold48k = true)
                    mainHandler?.postDelayed({
                        if (hvsEnabled && targetL2hcActive && isTargetAddress(device.address)) {
                            sendHiechoScene(device.address, HIECHO_SCENE_SPATIAL)
                        }
                    }, HIECHO_CONNECT_DELAY_MS)
                    HuaweiHfpController.publishHvsSpatialState()
                    hostContext?.let(::broadcastStatus)
                }
                startPlaybackMonitor()
            } else {
                disableFailClosed(hostContext, device, "codec_state_inactive")
            }
        } else if (isL2hc && !wasActive) {
            hostContext?.let(::broadcastStatus)
        } else if (!isL2hc) {
            spatialSyncPending = false
            trackingReady = false; followQueued = false; modeGeneration++
            pendingSpatialDone?.invoke(false); pendingSpatialDone = null
            L2hcNative.setHvsEnabled(false)
            L2hcNative.setHvsMode(2)
            stopPlaybackMonitor()
            imuPolicy.onDisconnected()
            if (wasActive || wasNativeActive) {
                HuaweiHfpController.onHvsSpatialSuspended(addr)
            }
            hostContext?.let(::broadcastStatus)
        }
    }

    /**
     * Gracefully exits phone-side HVS 1.5 rendering before an active L2HC device switches back to
     * original AAC, so native HVS never lingers across codec switches and SmartAudio / earbud
     * onboard spatial audio works cleanly on AAC.
     */
    fun suspendForAacSwitch(device: BluetoothDevice?) {
        val addr = device?.address
        if (addr != null && targetAddr != null && !isTargetAddress(addr)) return
        val wasControlling = targetL2hcActive || L2hcNative.hvsActive() || hvsEnabled
        spatialSyncPending = false
        targetL2hcActive = false
        trackingReady = false; followQueued = false; modeGeneration++
        pendingSpatialDone?.invoke(false); pendingSpatialDone = null
        L2hcNative.setHvsEnabled(false)
        L2hcNative.setHvsMode(2)
        stopPlaybackMonitor()
        imuPolicy.onDisconnected()
        if (wasControlling) {
            HuaweiHfpController.onHvsSpatialSuspended(addr ?: targetAddr)
        }
        hostContext?.let(::broadcastStatus)
    }

    fun onDeviceDisconnected(address: String?) {
        if (!isTargetAddress(address)) return
        stopPlaybackMonitor()
        imuPolicy.onDisconnected()
        targetL2hcActive = false
        trackingReady = false; followQueued = false; modeGeneration++
        pendingSpatialDone?.invoke(false); pendingSpatialDone = null
        L2hcNative.setHvsEnabled(false)
        L2hcNative.setHvsMode(2)
        targetDevice = null
        lastLocalWriteElapsedMs = -1L
        hvsDisabledIndependentSpatial = false
        Log.i(TAG, "HVS target disconnected addr=$address")
    }

    fun onWearCountChanged(address: String?, wornCount: Int?) {
        if (!isTargetAddress(address)) return
        if (wornCount == null) {
            imuPolicy.clearWear()
            return
        }
        val left = wornCount >= 1
        val right = wornCount >= 2
        imuPolicy.onWear(left, right)
        if (!imuPolicy.isBothWorn()) {
            if (trackingReady) { trackingReady = false; L2hcNative.setHvsMode(2); hostContext?.let(::broadcastStatus) }
            if (imuPolicy.isFollowActiveOrPending()) {
                imuPolicy.onImuOff(expectAck = false)
                Log.i(TAG, "HVS wear lost (wornCount=$wornCount); paused IMU follow locally")
            }
            return
        }
        if (!hvsEnabled || hvsMode != 1 || !targetL2hcActive || !imuPolicy.isStreamActive()) return
        if (imuPolicy.isFollowPending() || imuPolicy.imuMode() == 1) return
        val ctx = hostContext ?: return
        val dev = targetDevice ?: return
        sendImuFollow(ctx, dev, newSequence = true, reason = "wear_both")
    }

    fun tryHandleSpatialMode(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        mode: FreeClip2SpatialAudioMode,
        onDone: (Boolean) -> Unit,
    ): Boolean {
        val name = runCatching { device.name }.getOrNull()
        val l2hcActive = L2hcBluetoothHook.isDeviceUsingL2hc(device.address)
        val ready = L2hcNative.hvsProbeExternal()
        assetsReady = ready
        if (!HvsActivationPolicy.shouldRouteSpatialToHvs(route, name, l2hcActive, ready)) {
            return false
        }
        pendingSpatialDone?.invoke(false)
        pendingSpatialDone = onDone
        val handled = applySpatialMode(context, device, route, mode, sendRfcomm = true)
        if (!handled) {
            pendingSpatialDone?.invoke(false); pendingSpatialDone = null
            // Route was selected deliberately. Do not silently switch to earbud DSP after HVS failed.
            return true
        }
        return true
    }

    fun tryHandleSpatialScene(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        scene: FreeClip2SpatialScene,
    ): Boolean {
        if (!isHvsControlling(device.address)) return false
        val name = runCatching { device.name }.getOrNull()
        targetRoute = route
        hvsWearMode = HvsRoomMapper.wearingModeForRoute(route, name)
        hvsUserRoom = HvsRoomMapper.sceneToUserRoom(scene)
        hvsRoomIndex = HvsRoomMapper.mapRoomIndex(hvsUserRoom, hvsWearMode)
        L2hcNative.setHvsRoom(hvsRoomIndex)
        persistState()
        if (!L2hcNative.hvsActive()) {
            disableFailClosed(context, device, "room_change_inactive")
            return false
        }
        if (hvsMode == 1 && imuPolicy.isStreamActive() && !imuPolicy.isFollowPending() &&
            imuPolicy.canStartFollow()
        ) {
            sendImuFollow(context, device, newSequence = true, reason = "room_change")
        }
        broadcastStatus(context)
        Log.i(TAG, "HVS scene updated scene=$scene userRoom=$hvsUserRoom roomIndex=$hvsRoomIndex")
        return true
    }

    fun syncFromSmartAudioState(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        mode: FreeClip2SpatialAudioMode,
    ) {
        val name = runCatching { device.name }.getOrNull()
        val l2hcActive = L2hcBluetoothHook.isDeviceUsingL2hc(device.address)
        val ready = L2hcNative.hvsProbeExternal()
        assetsReady = ready
        if (!HvsActivationPolicy.shouldRouteSpatialToHvs(route, name, l2hcActive, ready)) {
            return
        }
        if (hvsEnabled) {
            Log.d(TAG, "Earbud-independent readback is not a phone HVS control request: $mode")
        }
    }

    fun reloadAssetsAndBroadcast(context: Context) {
        val ok = L2hcNative.hvsReload()
        assetsReady = ok && L2hcNative.hvsProbeExternal()
        if (!assetsReady && hvsEnabled) {
            disableFailClosed(context, targetDevice, "assets_removed_on_reload")
        }
        Log.i(
            TAG,
            "HVS assets reloaded ok=$ok ready=$assetsReady active=${L2hcNative.hvsActive()} " +
                "fault=${L2hcNative.hvsFaultName()}",
        )
        broadcastStatus(context, forceProbe = true)
    }

    fun broadcastStatus(context: Context) = broadcastStatus(context, forceProbe = false)

    fun broadcastStatus(context: Context, forceProbe: Boolean) {
        val ready = if (forceProbe || !assetsReady) L2hcNative.hvsProbeExternal() else true
        assetsReady = ready
        val active = hvsEnabled && L2hcNative.hvsActive()
        val fault = L2hcNative.hvsFault()
        val faultName = L2hcNative.hvsFaultName()
        val source = L2hcNative.hvsSource()
        val vendorSource = L2hcNative.vendorSource()
        val options = BroadcastOptions.makeBasic().apply { isShareIdentityEnabled = true }
        runCatching {
            val intent = Intent(HuaweiPodsAction.ACTION_HVS_STATUS_CHANGED)
                .setPackage(HuaweiPodsBroadcastTrustPolicy.PACKAGE_APP)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_ASSETS_READY, ready)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_ACTIVE, active)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_MODE, hvsMode)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_FAULT, fault)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_FAULT_NAME, faultName)
                .putExtra(HuaweiPodsAction.EXTRA_HVS_SOURCE, source)
                .putExtra(HuaweiPodsAction.EXTRA_L2HC_VENDOR_SOURCE, vendorSource)
            context.sendBroadcast(intent, null, options.toBundle())
        }.onFailure {
            Log.w(TAG, "broadcast HVS status failed", it)
        }
        val address = targetAddr
        val connected = HuaweiHfpController.isActiveFreeClip2Address(address)
        val followState = when {
            trackingFault.isNotEmpty() -> trackingFault
            spatialSyncPending -> "waiting_device_readback"
            !active -> "off"
            hvsMode != 1 -> "fixed"
            trackingReady -> "tracking"
            !imuPolicy.canStartFollow() -> "waiting_both_worn"
            !imuPolicy.isStreamActive() -> "waiting_playback"
            imuPolicy.imuMode() == 1 -> "waiting_motion"
            else -> "waiting_follow_ack"
        }
        val status = Intent(SmartAudioHvsContract.STATUS).setPackage(SmartAudioHvsContract.APP)
            .putExtra("mac", address).putExtra("at", SystemClock.elapsedRealtime())
            .putExtra("connected", connected).putExtra("available", connected && targetL2hcActive && ready)
            .putExtra("active", active)
            .putExtra("mode", HvsActivationPolicy.toHvsMode(confirmedRendererSpatialMode()))
            .putExtra("requestedMode", if (hvsEnabled) hvsMode else 0).putExtra("room", hvsUserRoom)
            .putExtra("tracking", trackingReady).putExtra("state", followState)
        context.sendBroadcast(status, null, options.toBundle())
    }

    private fun applySpatialMode(
        context: Context,
        device: BluetoothDevice,
        route: HuaweiDeviceRoute,
        mode: FreeClip2SpatialAudioMode,
        sendRfcomm: Boolean,
    ): Boolean {
        val wasFollowing = hvsEnabled && hvsMode == 1 || imuPolicy.isFollowActiveOrPending()
        modeGeneration++
        trackingReady = false; trackingFault = ""; followQueued = false
        imuPolicy.onImuOff(expectAck = false)
        val wasEnabled = hvsEnabled
        val hvsCode = HvsActivationPolicy.toHvsMode(mode)
        val enable = hvsCode != 0
        val name = runCatching { device.name }.getOrNull()

        targetDevice = device
        targetRoute = route
        targetAddr = device.address.uppercase()
        targetL2hcActive = L2hcBluetoothHook.isDeviceUsingL2hc(device.address)
        hvsWearMode = HvsRoomMapper.wearingModeForRoute(route, name)
        hvsRoomIndex = HvsRoomMapper.mapRoomIndex(hvsUserRoom, hvsWearMode)
        if (enable) hvsMode = hvsCode
        hvsEnabled = enable

        L2hcNative.setHvsTargetAddr(HvsMbbPackets.macToBytes(targetAddr))
        L2hcNative.setHvsMode(if (hvsMode == 1) 2 else hvsMode)
        if (enable) L2hcNative.setHvsRoom(hvsRoomIndex)
        L2hcNative.setHvsEnabled(enable)

        if (enable && !L2hcNative.hvsActive()) {
            disableFailClosed(context, device, "enable_failed")
            return false
        }

        if (enable) L2hcNative.setHvsEnabled(false)
        spatialSyncPending = enable
        persistState()
        if (enable) {
            val stopImu = hvsMode != 1 && wasFollowing
            if (stopImu) {
                imuPolicy.onImuOff(expectAck = sendRfcomm)
            }
            if (sendRfcomm) {
                hvsDisabledIndependentSpatial = true
                lastLocalWriteElapsedMs = SystemClock.elapsedRealtime()
            } else {
                hvsDisabledIndependentSpatial = false
            }
            L2hcBluetoothHook.syncHvsRateGuard(device, hold48k = true)
            sendHiechoScene(device.address, HIECHO_SCENE_SPATIAL)
            if (sendRfcomm) {
                val packet = (if (stopImu) HvsMbbPackets.imuReport(false) else byteArrayOf()) +
                    HvsMbbPackets.independentSpatialOff() +
                    HvsMbbPackets.spatialStatusSync(hvsMode)
                val gen = modeGeneration
                verifyIndependentOff(context, device, route, packet) { ok ->
                    if (gen != modeGeneration) return@verifyIndependentOff
                    spatialSyncPending = false
                    if (!ok) {
                        disableFailClosed(context, device, "earbud_spatial_off_not_confirmed")
                    } else {
                        hvsDisabledIndependentSpatial = true
                        L2hcNative.setHvsEnabled(true)
                        if (!L2hcNative.hvsActive()) {
                            disableFailClosed(context, device, "renderer_inactive_after_readback")
                        } else {
                            startPlaybackMonitor()
                            if (shouldCompletePendingWriteAfterVerify(
                                    hvsMode = hvsMode,
                                    streamActive = imuPolicy.isStreamActive(),
                                    canStartFollow = imuPolicy.canStartFollow(),
                                )
                            ) {
                                val done = pendingSpatialDone
                                pendingSpatialDone = null
                                if (done != null) {
                                    done.invoke(true)
                                } else {
                                    HuaweiHfpController.publishHvsSpatialState()
                                }
                            } else {
                                sendImuFollow(context, device, true, "mode_follow")
                            }
                        }
                    }
                    broadcastStatus(context)
                }
            }
        } else {
            stopPlaybackMonitor()
            hvsDisabledIndependentSpatial = false
            val shouldStopImu = wasFollowing
            imuPolicy.onImuOff(expectAck = shouldStopImu && sendRfcomm)
            if (wasEnabled) {
                L2hcBluetoothHook.syncHvsRateGuard(device, hold48k = false)
                sendHiechoScene(device.address, HIECHO_SCENE_DEFAULT)
            }
            if (sendRfcomm) {
                lastLocalWriteElapsedMs = SystemClock.elapsedRealtime()
                val packet = (if (shouldStopImu) HvsMbbPackets.imuReport(false) else byteArrayOf()) +
                    HvsMbbPackets.independentSpatialOff() +
                    HvsMbbPackets.spatialStatusSync(0)
                val gen = modeGeneration
                sendRfcommPacket(context, device, route, packet, "hvs-disable-sync") { ok ->
                    if (gen != modeGeneration) return@sendRfcommPacket
                    pendingSpatialDone?.invoke(ok); pendingSpatialDone = null
                    broadcastStatus(context)
                }
            }
        }
        broadcastStatus(context)
        Log.i(
            TAG,
            "HVS spatial applied mode=$mode enabled=$hvsEnabled hvsMode=$hvsMode " +
                "room=$hvsRoomIndex rfcomm=$sendRfcomm fault=${L2hcNative.hvsFaultName()}",
        )
        return true
    }

    private fun disableFailClosed(context: Context?, device: BluetoothDevice?, reason: String) {
        val wasEnabled = hvsEnabled
        trackingReady = false; followQueued = false; spatialSyncPending = false; trackingFault = reason
        pendingSpatialDone?.invoke(false); pendingSpatialDone = null
        hvsEnabled = false
        stopPlaybackMonitor()
        imuPolicy.onImuOff(expectAck = false)
        L2hcNative.setHvsEnabled(false)
        persistState()
        if (wasEnabled && device != null) {
            L2hcBluetoothHook.syncHvsRateGuard(device, hold48k = false)
            sendHiechoScene(device.address, HIECHO_SCENE_DEFAULT)
        }
        HuaweiHfpController.publishHvsSpatialState()
        context?.let(::broadcastStatus)
        Log.w(TAG, "HVS fail-closed disabled reason=$reason fault=${L2hcNative.hvsFaultName()}")
    }

    private fun startPlaybackMonitor() {
        val handler = mainHandler ?: return
        if (monitorRunning.compareAndSet(false, true)) {
            handler.postDelayed(playbackMonitorTask, PLAYBACK_POLL_MS)
        }
    }

    private fun stopPlaybackMonitor() {
        if (monitorRunning.compareAndSet(true, false)) {
            mainHandler?.removeCallbacks(playbackMonitorTask)
        }
    }

    private fun pollPlaybackAndHid() {
        val ctx = hostContext ?: return
        val dev = targetDevice ?: return
        if (L2hcNative.takeHidImuAbnormal()) {
            Log.w(TAG, "HVS HID IMU abnormal (order=-1)")
            if (hvsMode == 1 && imuPolicy.isFollowActiveOrPending()) {
                imuPolicy.onImuOff(expectAck = true)
                sendRfcommPacket(
                    ctx,
                    dev,
                    targetRoute,
                    HvsMbbPackets.imuReport(false),
                    "hvs-imu-abnormal-stop",
                )
            }
        }
        if (hvsMode == 1 && imuPolicy.imuMode() == 1 && !trackingReady &&
            HvsTrackingEvidencePolicy.canConfirmHid(true, followFrameBaseline,
                L2hcNative.hidImuFrameCount(), L2hcNative.hidImuAgeMs())) {
            confirmTracking("hid_after_follow_ack")
        }
        if (hvsMode == 1 && trackingReady && imuPolicy.isStreamActive()) {
            val proxyAge = if (lastProxyImuAt > 0) SystemClock.elapsedRealtime() - lastProxyImuAt else Long.MAX_VALUE
            val hidAge = L2hcNative.hidImuAgeMs()
            if (proxyAge > 3000 && (hidAge < 0 || hidAge > 3000)) failTracking("imu_stream_lost")
        }
        val silenceMs = L2hcNative.msSinceLastAudible()
        val now = SystemClock.elapsedRealtime()
        if (silenceMs in 0..AUDIBLE_ACTIVE_MS) {
            val frameAt = (now - silenceMs).coerceAtLeast(0L)
            if (imuPolicy.setStreamActive(true, frameAt)) {
                if (hvsMode == 1 && imuPolicy.needsFollow(now) && imuPolicy.canStartFollow()) {
                    sendImuFollow(ctx, dev, newSequence = true, reason = "stream_start")
                }
            }
        } else if (silenceMs >= AUDIBLE_STOP_MS || silenceMs == Int.MAX_VALUE) {
            val stopAt = if (silenceMs == Int.MAX_VALUE) now else (now - silenceMs).coerceAtLeast(0L)
            if (imuPolicy.setStreamActive(false, stopAt)) {
                val gen = imuPolicy.streamGeneration()
                mainHandler?.postDelayed({
                    if (imuPolicy.isStopDebounceCurrent(gen)) {
                        Log.d(TAG, "HVS playback virtual stop debounced gen=$gen")
                    }
                }, HvsImuPolicy.STOP_DEBOUNCE_MS)
            }
        }
    }

    private fun sendImuFollow(
        context: Context, device: BluetoothDevice, newSequence: Boolean, reason: String,
    ) {
        if (followQueued) return
        followQueued = true; trackingReady = false
        followFrameBaseline = L2hcNative.hidImuFrameCount(); lastProxyImuAt = 0L
        L2hcNative.setHvsMode(2)
        imuPolicy.onFollowSent(SystemClock.elapsedRealtime(), newSequence)
        val gen = imuPolicy.actionGeneration(); val modeGen = modeGeneration
        if (newSequence) L2hcNative.hvsRecenter()
        HuaweiL2capAncController.requestRawPacketOnce(
            context, device, targetRoute, HvsMbbPackets.imuReport(true), "hvs-imu-follow-$reason",
            responseWindowMs = 800L, keepSocket = true,
            shouldWrite = { modeGeneration == modeGen && hvsEnabled && hvsMode == 1 &&
                isTargetAddress(device.address) && imuPolicy.canStartFollow() },
            responseComplete = { HvsMbbPackets.parseImuFollowAck(it) != null },
            onResponse = { bytes ->
                if (modeGeneration == modeGen) HvsMbbPackets.parseImuFollowAck(bytes)?.let(::acceptFollowAck)
            },
            onComplete = { ok ->
                if (modeGeneration != modeGen) return@requestRawPacketOnce
                followQueued = false
                if (!ok) { failTracking("imu_transport_write_failed"); return@requestRawPacketOnce }
                // Start timeout only AFTER the actual transport operation, not when queued.
                mainHandler?.postDelayed({
                    if (modeGeneration != modeGen || trackingReady || hvsMode != 1) return@postDelayed
                    if (imuPolicy.imuMode() == 1) {
                        failTracking("follow_ack_without_motion_data")
                    } else if (imuPolicy.actionGeneration() == gen) {
                        when (imuPolicy.nextFollowRetry(imuPolicy.canStartFollow())) {
                            HvsImuPolicy.TimeoutAction.RETRY -> sendImuFollow(context, device, false,
                                "retry_${imuPolicy.retryCount()}")
                            HvsImuPolicy.TimeoutAction.EXHAUSTED -> failTracking("follow_ack_timeout")
                            else -> Unit
                        }
                    }
                }, HvsImuPolicy.ACK_TIMEOUT_MS)
            },
        )
        broadcastStatus(context)
    }

    private fun acceptFollowAck(result: Int) {
        if (!hvsEnabled || hvsMode != 1) return
        when (imuPolicy.onFollowAck(result)) {
            HvsImuPolicy.AckOutcome.CONFIRMED -> {
                L2hcNative.hvsMarkFollowAck()
                Log.i(TAG, "HVS follow ACK received; waiting for actual IMU data")
            }
            HvsImuPolicy.AckOutcome.NACK -> failTracking("follow_nack_$result")
            else -> Unit
        }
    }

    internal fun onOfficialSpatialFrame(address: String, frame: ByteArray) {
        if (!isTargetAddress(address) || !hvsEnabled || hvsMode != 1) return
        HvsMbbPackets.parseImuFollowAck(frame)?.let(::acceptFollowAck)
        val report = HvsMbbPackets.parseImuReport(frame) ?: return
        if (report.isAbnormal) { failTracking("imu_abnormal"); return }
        val q = report.toHvsQuaternion()
        if (!HvsTrackingEvidencePolicy.validQuaternion(report.order, q)) return
        lastProxyImuAt = SystemClock.elapsedRealtime()
        L2hcNative.setHvsQuaternion(q[0], q[1], q[2], q[3])
        if (imuPolicy.imuMode() == 1 || (report.order == 1 && imuPolicy.isFollowPending())) {
            imuPolicy.confirmFollow(); confirmTracking("official_spp_imu")
        }
    }

    private fun confirmTracking(source: String) {
        if (trackingReady || !hvsEnabled || hvsMode != 1) return
        trackingReady = true; trackingFault = ""
        L2hcNative.setHvsMode(1)
        val done = pendingSpatialDone
        pendingSpatialDone = null
        if (done != null) {
            done.invoke(true)
        } else {
            HuaweiHfpController.publishHvsSpatialState()
        }
        hostContext?.let(::broadcastStatus)
        Log.i(TAG, "HVS head tracking VERIFIED by real motion data source=$source")
    }

    private fun failTracking(reason: String) {
        if (!hvsEnabled || hvsMode != 1) return
        trackingReady = false; followQueued = false; trackingFault = reason
        imuPolicy.onImuOff(false)
        hvsMode = 2; L2hcNative.setHvsMode(2); persistState()
        val ctx = hostContext; val dev = targetDevice
        if (ctx != null && dev != null) sendRfcommPacket(ctx, dev, targetRoute,
            HvsMbbPackets.imuReport(false), "hvs-tracking-failed-stop")
        pendingSpatialDone?.invoke(false); pendingSpatialDone = null
        HuaweiHfpController.publishHvsSpatialState()
        hostContext?.let(::broadcastStatus)
        Log.w(TAG, "HVS head tracking failed; honestly fell back to FIXED reason=$reason")
    }

    internal fun onOfficialTransportLost() {
        if (hvsMode == 1) failTracking("official_spp_disconnected")
    }

    private fun verifyIndependentOff(
        context: Context, device: BluetoothDevice, route: HuaweiDeviceRoute,
        sync: ByteArray, onComplete: (Boolean) -> Unit,
    ) {
        val gen = modeGeneration
        var offConfirmed = false
        HuaweiL2capAncController.requestRawPacketOnce(
            context, device, route, HuaweiFreeClip2Controller.spatialAudioStateQueryPacket(),
            "hvs-enable-sync-verified", responseWindowMs = 1600L, keepSocket = true,
            writeBeforeQuery = sync, discardBufferedInput = true,
            shouldWrite = { modeGeneration == gen && hvsEnabled && isTargetAddress(device.address) },
            responseComplete = { HuaweiFreeClip2Controller.parseSpatialAudioState(it)?.mode != null },
            onResponse = { bytes ->
                offConfirmed = HuaweiFreeClip2Controller.parseSpatialAudioState(bytes)?.mode == FreeClip2SpatialAudioMode.OFF
                Log.i(TAG, "Earbud independent spatial OFF real readback=$offConfirmed")
            },
            onComplete = { ok -> if (modeGeneration == gen) onComplete(ok && offConfirmed) },
        )
    }

    private fun sendRfcommPacket(
        context: Context, device: BluetoothDevice, route: HuaweiDeviceRoute,
        packet: ByteArray, description: String, onComplete: ((Boolean) -> Unit)? = null,
    ) {
        if (!route.isSupported) { onComplete?.invoke(false); return }
        val gen = modeGeneration
        HuaweiL2capAncController.requestRawPacketOnce(
            context, device, route, packet, description,
            responseWindowMs = 500L, keepSocket = true,
            shouldWrite = { gen == modeGeneration && isTargetAddress(device.address) },
            onComplete = onComplete, onResponse = {},
        )
    }

    private fun sendHiechoScene(address: String?, scene: Int) {
        val raw = HvsMbbPackets.macToBytes(address) ?: return
        val ok = L2hcNative.sendHiechoAudioScene(raw, scene)
        Log.i(TAG, "HVS Hiecho audio scene=$scene ok=$ok addr=$address")
    }

    private fun isTargetAddress(address: String?): Boolean {
        val target = targetAddr ?: return false
        return address != null && target.equals(address, ignoreCase = true)
    }
}
