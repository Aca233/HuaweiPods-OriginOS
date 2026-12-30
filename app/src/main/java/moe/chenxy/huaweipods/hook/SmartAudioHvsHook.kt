package moe.chenxy.huaweipods.hook

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.UUID
import java.util.concurrent.Executors
import moe.chenxy.huaweipods.l2hc.HvsFrameStream
import moe.chenxy.huaweipods.l2hc.SmartAudioHvsContract as C
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast

internal object SmartAudioPreReadyReservationPolicy {
    const val PRE_READY_RESERVATION_MS = 8_000L

    fun onConnectRequested(nowMs: Long): Long = nowMs + PRE_READY_RESERVATION_MS

    fun onStateChanged(state: Int, nowMs: Long): Long =
        if (state > 0) nowMs + PRE_READY_RESERVATION_MS else 0L

    fun isWanted(ready: Boolean, wantedUntilMs: Long, nowMs: Long): Boolean =
        ready || (wantedUntilMs > 0L && nowMs < wantedUntilMs)
}

/** SmartAudio 2.0.8.343 integration. Only exposes the real Bluetooth renderer, never a fake AAM service. */
internal object SmartAudioHvsHook : HookContext() {
    private const val TAG = "HuaweiPods-SmartHVS"
    private val main = Handler(Looper.getMainLooper())
    private val txExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "HuaweiPods-official-SPP").apply { isDaemon = true } }
    private var context: Context? = null
    private var registered = false
    private var spp: Any? = null
    private var sppMac: String? = null
    private var sppReady = false
    private var sppWantedUntilMs = 0L
    private var sppEpoch = UUID.randomUUID().toString()
    private val splitter = HvsFrameStream()
    private var widget = WeakReference<Any>(null)
    @Volatile private var statusMac: String? = null
    @Volatile private var statusAt = 0L
    @Volatile private var statusConnected = false
    @Volatile private var statusAvailable = false
    @Volatile private var confirmedMode = 0
    @Volatile private var room = 0
    private var state = "off"
    private var requestedMode = 0
    private var refreshing = false
    private var lastNotice = ""
    private data class StockWidget(val independent: Boolean, val latch: Boolean, val type: Int, val title: String?)
    private val stockWidgets = java.util.WeakHashMap<Any, StockWidget>()

    internal fun isPhoneHvsTarget(address: String?): Boolean = statusAvailable && statusConnected &&
        C.matches(statusMac, address) && C.fresh(statusAt, SystemClock.elapsedRealtime())
    private fun objectMac(obj: Any?): String? = obj?.let {
        runCatching { it.javaClass.methods.firstOrNull { m -> m.name == "getCurrentDeviceMac" && m.parameterCount == 0 }
            ?.invoke(it) as? String }.getOrNull()
    }?.let(C::address)
    private fun matches(obj: Any? = null): Boolean = isPhoneHvsTarget(objectMac(obj)
        ?: SmartAudioFreeClip2BridgeHook.currentDeviceAddress())
    private fun method(cls: Class<*>, name: String, vararg params: Class<*>): Method =
        cls.getDeclaredMethod(name, *params).apply { isAccessible = true }

    override fun onHook() {
        // Exact version gate: do not hook a similarly-named obfuscated method in another release.
        val app = currentApplicationOrNull()
        if (app != null && !compatible(app)) return
        installSppHooks()
        installSpatialHooks()
        if (app != null) attach(app) else {
            hookAfter(Application::class.java.getDeclaredMethod("attach", Context::class.java).apply { isAccessible = true }) {
                (instance as? Application)?.let(::attach)
            }
        }
    }
    private fun compatible(ctx: Context): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(C.APP, 0).longVersionCode == 20008343L
    }.getOrDefault(false)
    private fun attach(app: Context) {
        if (registered || Application.getProcessName() != C.APP || !compatible(app)) return
        context = app.applicationContext ?: app
        context!!.registerReceiver(receiver, IntentFilter().apply {
            addAction(C.STATUS); addAction(C.TX)
        }, null, main, Context.RECEIVER_EXPORTED)
        registered = true
        main.post(heartbeat)
        Log.i(TAG, "Real HVS UI + address-bound official SPP bridge ready for 2.0.8.343")
    }
    override fun onClose() {
        main.removeCallbacksAndMessages(null)
        runOnMainThreadBlocking {
            stockWidgets.keys.toList().forEach { restoreStock(it, null) }
        }
        if (registered) context?.let { runCatching { it.unregisterReceiver(receiver) } }
        registered = false; statusAt = 0; statusAvailable = false
        sppReady = false; sppWantedUntilMs = 0L
        txExecutor.shutdownNow(); context = null; spp = null
    }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!registered) return
            publishLink()
            send(Intent(C.QUERY))
            // Expire a dead Bluetooth process instead of leaving a clickable, stale card.
            if (statusAt > 0 && !C.fresh(statusAt, SystemClock.elapsedRealtime())) {
                statusAvailable = false; refreshWidget()
            }
            main.postDelayed(this, 3000L)
        }
    }
    private fun send(intent: Intent) {
        context?.sendIdentitySharingBroadcast(intent.apply {
            setPackage(C.BT); if (!hasExtra("at")) putExtra("at", SystemClock.elapsedRealtime())
            if (!hasExtra("mac")) putExtra("mac", sppMac ?: statusMac)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        })
    }
    private fun publishLink() {
        val owner = spp
        val now = SystemClock.elapsedRealtime()
        val ready = owner != null && runCatching {
            owner.javaClass.getMethod("L").invoke(owner) == true
        }.getOrDefault(false)
        if (ready != sppReady) {
            sppReady = ready
            if (ready) { sppEpoch = UUID.randomUUID().toString(); splitter.reset() }
        }
        if (ready || (sppWantedUntilMs > 0L && now >= sppWantedUntilMs)) {
            sppWantedUntilMs = 0L
        }
        val wanted = SmartAudioPreReadyReservationPolicy.isWanted(ready, sppWantedUntilMs, now)
        if (sppMac != null) send(Intent(C.LINK).putExtra("mac", sppMac)
            .putExtra("ready", ready).putExtra("wanted", wanted).putExtra("epoch", sppEpoch))
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null || sentFromPackage != C.BT ||
                !C.fresh(intent.getLongExtra("at", 0L), SystemClock.elapsedRealtime())) return
            if (intent.action == C.STATUS) {
                statusMac = C.address(intent.getStringExtra("mac"))
                statusAt = intent.getLongExtra("at", 0L)
                statusConnected = intent.getBooleanExtra("connected", false)
                statusAvailable = intent.getBooleanExtra("available", false)
                confirmedMode = intent.getIntExtra("mode", 0).coerceIn(0, 2)
                requestedMode = intent.getIntExtra("requestedMode", 0).coerceIn(0, 2)
                room = intent.getIntExtra("room", 0).coerceIn(0, 3)
                val next = intent.getStringExtra("state") ?: "off"
                if (next != state) { state = next; Log.i(TAG, "Phone HVS confirmed mode=$confirmedMode requested=$requestedMode state=$state") }
                refreshWidget()
            } else if (intent.action == C.TX) {
                val bytes = intent.getByteArrayExtra("frame") ?: return
                val tx = intent.getStringExtra("tx")?.takeIf { it.length <= 64 } ?: return
                val epoch = intent.getStringExtra("epoch") ?: return
                val mac = C.address(intent.getStringExtra("mac")) ?: return
                if (bytes.size !in 8..8192 || !C.matches(mac, sppMac) || epoch != sppEpoch) return
                val frames = HvsFrameStream().feed(bytes)
                if (frames.isEmpty() || !frames.fold(byteArrayOf()) { a, f -> a + f }.contentEquals(bytes)) return
                val owner = spp ?: return
                txExecutor.execute {
                    val writeAt = SystemClock.elapsedRealtime()
                    val ok = runCatching {
                        if (!C.fresh(intent.getLongExtra("at", 0L), SystemClock.elapsedRealtime()) ||
                            spp !== owner || sppEpoch != epoch || !sppReady) false
                        else owner.javaClass.getMethod("b0", ByteArray::class.java).invoke(owner, bytes) == true
                    }.getOrDefault(false)
                    main.post {
                        send(Intent(C.RESULT).putExtra("mac", mac).putExtra("epoch", epoch)
                            .putExtra("tx", tx).putExtra("ok", ok).putExtra("writeAt", writeAt))
                        Log.d(TAG, "Official SPP real write complete ok=$ok bytes=${bytes.size}")
                    }
                }
            }
        }
    }
    private fun installSppHooks() = runCatching {
        val cls = findClass("com.huawei.audiodevicekit.audiobluetooth.layer.device.spp.c")
        val macGetter = cls.getMethod("r")
        // Claim at the real connect entry, not only after ready: our fallback may already own SPP.
        hookBefore(method(cls, "k")) {
            val owner = instance ?: return@hookBefore
            val mac = C.address(macGetter.invoke(owner) as? String) ?: return@hookBefore
            main.postAtFrontOfQueue {
                if (spp !== owner || !C.matches(mac, sppMac)) {
                    sppEpoch = UUID.randomUUID().toString(); splitter.reset()
                }
                spp = owner
                sppMac = mac
                sppWantedUntilMs = SmartAudioPreReadyReservationPolicy.onConnectRequested(
                    SystemClock.elapsedRealtime(),
                )
                publishLink()
                Log.i(TAG, "Official SPP connection requested; claiming channel before ready")
            }
        }
        hookAfter(method(cls, "n")) {
            val owner = instance ?: return@hookAfter
            main.post { if (spp === owner) { sppWantedUntilMs = 0L; publishLink() } }
        }
        hookAfter(method(cls, "r0", Int::class.javaPrimitiveType!!)) {
            val owner = instance ?: return@hookAfter
            val mac = C.address(macGetter.invoke(owner) as? String) ?: return@hookAfter
            val state = args.firstOrNull() as? Int ?: 0
            main.post {
                if (spp !== owner || !C.matches(mac, sppMac)) {
                    sppEpoch = UUID.randomUUID().toString(); splitter.reset()
                }
                spp = owner
                sppMac = mac
                sppWantedUntilMs = SmartAudioPreReadyReservationPolicy.onStateChanged(
                    state = state,
                    nowMs = SystemClock.elapsedRealtime(),
                )
                publishLink()
            }
        }
        hookBefore(method(cls, "p0", ByteArray::class.java)) {
            val owner = instance ?: return@hookBefore
            val observedAt = SystemClock.elapsedRealtime()
            val chunk = (args.firstOrNull() as? ByteArray)?.copyOf() ?: return@hookBefore
            val mac = C.address(macGetter.invoke(owner) as? String) ?: return@hookBefore
            main.post {
                if (spp !== owner || !C.matches(sppMac, mac) || !sppReady) return@post
                splitter.feed(chunk).forEach { frame ->
                    send(Intent(C.RX).putExtra("mac", mac).putExtra("epoch", sppEpoch).putExtra("frame", frame).putExtra("at", observedAt))
                }
            }
        }
        Log.i(TAG, "Verified official SPP k/n/r0/p0/b0 session methods attached")
    }.onFailure { Log.w(TAG, "Official SPP signature unavailable; no transport spoofed", it) }

    private fun requestMode(mode: Int): Boolean {
        if (!C.validMode(mode) || !matches()) return false
        send(Intent(C.CONTROL).putExtra("mac", statusMac).putExtra("mode", mode))
        Log.i(TAG, "Official UI submitted HVS mode=$mode; awaiting real confirmation")
        if (mode == 1) notice("正在开启头部跟踪：请佩戴双耳并播放音频；收到传感器数据后才会确认。")
        return true
    }
    private fun requestRoom(value: Int): Boolean {
        if (!C.validRoom(value) || !matches()) return false
        send(Intent(C.CONTROL).putExtra("mac", statusMac).putExtra("room", value))
        return true
    }
    private fun modeArg(arg: Any?): Int = runCatching {
        (arg?.javaClass?.getMethod("getMode")?.invoke(arg) as? Number)?.toInt() ?: -1
    }.getOrDefault(-1)
    private fun notice(text: String) {
        val w = widget.get() as? View ?: return
        if (w.hasWindowFocus()) Toast.makeText(w.context, text, Toast.LENGTH_LONG).show()
    }
    private fun installSpatialHooks() = runCatching {
        val w = findClass("com.huawei.audiodevicekit.spatialaudio.ui.widget.SpatialAudioWidget")
        val repo = findClass("zr.k")
        val mode = findClass("com.huawei.audiodevicekit.spatialaudio.api.b\$d")
        val roomClass = findClass("com.huawei.audiodevicekit.spatialaudio.api.b\$b")
        val bool = Boolean::class.javaPrimitiveType!!; val int = Int::class.javaPrimitiveType!!
        // Capture current widget without reading any other app/device's UI.
        for (name in listOf("W1", "onAttachedToWindow")) {
            runCatching { method(w, name) }.getOrNull()?.let { m -> hookAfter(m) {
                widget = WeakReference(instance); if (!refreshing) main.post { refreshWidget() }
            } }
        }
        hookAfter(method(w, "setCurrentDeviceMac", String::class.java)) {
            widget = WeakReference(instance); main.post { refreshWidget() }
        }
        // Device capability is true only while Bluetooth confirms this target+renderer is available.
        val ability = method(findClass("gs.e"), "h", String::class.java, String::class.java, int)
        hookBefore(ability) {
            if (args.getOrNull(1) == "SpatialAudioWidget" && isPhoneHvsTarget(args[0] as? String)) result = 1
        }
        hookBefore(method(w, "i6", bool)) {
            if (matches(instance)) { widget = WeakReference(instance); proceedWithArgs(true) }
        }
        hookBefore(method(w, "Xl", bool)) {
            if (matches(instance)) { widget = WeakReference(instance); result = null }
        }
        for (name in listOf("setIndHvs", "setIndHvsFromMbb")) hookBefore(method(w, name, bool)) {
            if (args[0] == true && matches(instance)) result = null
        }
        // Use real connection status, never unconditional connected=true.
        hookBefore(method(w, "uc", bool)) {
            if (matches(instance)) proceedWithArgs(statusConnected)
        }
        hookBefore(method(w, "setSpatialAudioState", int)) {
            if (matches(instance)) proceedWithArgs(confirmedMode)
        }
        // Direct card clicks include the earbud-independent path; intercept both before that branch.
        hookBefore(method(w, "l6", View::class.java, mode)) {
            if (matches(instance) && requestMode(modeArg(args.getOrNull(1)))) { result = null; refreshWidget() }
        }
        hookBefore(method(repo, "p0", String::class.java, mode)) {
            if (isPhoneHvsTarget(args[0] as? String)) result = requestMode(modeArg(args[1]))
        }
        hookBefore(method(repo, "I", String::class.java)) {
            if (isPhoneHvsTarget(args[0] as? String)) result = confirmedMode
        }
        hookBefore(method(repo, "I3", roomClass)) {
            if (matches()) result = requestRoom(modeArg(args[0]))
        }
        hookBefore(method(repo, "C", String::class.java)) {
            if (isPhoneHvsTarget(args[0] as? String)) result = room
        }
        val support = repo.declaredMethods.single { it.name == "o" && it.parameterCount == 2 && it.parameterTypes[0] == String::class.java }
        hookBefore(support) {
            if (isPhoneHvsTarget(args[0] as? String)) {
                val callback = args[1] ?: return@hookBefore
                callback.javaClass.methods.first { it.name == "a" && it.parameterTypes.contentEquals(arrayOf(bool)) }
                    .apply { isAccessible = true }.invoke(callback, true)
                result = null
            }
        }
        val presenter = findClass("as.p")
        hookBefore(method(presenter, "zn", String::class.java)) {
            if (isPhoneHvsTarget(args[0] as? String)) result = null
        }
        val service = findClass("com.huawei.audiodevicekit.drouter.core.spatialaudio.SpatialAudioWidgetService")
        hookBefore(method(presenter, "yn", service, bool, bool)) {
            if (matches(args[0])) {
                service.getMethod("showWidget", bool).invoke(args[0], statusConnected); result = null
            }
        }
        Log.i(TAG, "Verified official spatial widget + zr.k control/readback methods attached")
    }.onFailure { Log.w(TAG, "Spatial UI signature mismatch; unsafe overrides not applied", it) }

    private fun titleView(view: View?): View? = view?.let {
        it.findViewById(it.resources.getIdentifier("spatial_audio_textview", "id", C.APP))
    }
    private fun stockTitle(view: View?): String? {
        fun find(v: View?): String? {
            if (v is android.widget.TextView && v.text.toString().contains("空间音频")) return v.text.toString()
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        return find(titleView(view))
    }
    private fun setTitle(view: View?, text: String) {
        val target = titleView(view) ?: return
        target.javaClass.methods.firstOrNull { it.name == "setPrimacyTextView" && it.parameterTypes.contentEquals(arrayOf(String::class.java)) }
            ?.invoke(target, text)
    }

    private fun restoreStock(obj: Any, connected: Boolean?) {
        val saved = stockWidgets.remove(obj) ?: return
        runCatching {
            val cls = obj.javaClass
            cls.getDeclaredField("W").apply { isAccessible = true }.setBoolean(obj, saved.latch)
            cls.getMethod("setWidgetType", Int::class.javaPrimitiveType).invoke(obj, saved.type)
            cls.getMethod("setIndHvs", Boolean::class.javaPrimitiveType).invoke(obj, saved.independent)
            saved.title?.let { setTitle(obj as? View, it) }
            if (connected != null) cls.getMethod("uc", Boolean::class.javaPrimitiveType).invoke(obj, connected)
        }.onFailure { Log.w(TAG, "Unable to restore stock spatial widget", it) }
    }

    private fun refreshWidget() {
        if (refreshing) return
        val obj = widget.get() ?: return
        val mac = objectMac(obj) ?: return
        if (!C.matches(statusMac, mac)) return
        refreshing = true
        runCatching {
            val cls = obj.javaClass
            val bool = Boolean::class.javaPrimitiveType!!
            val connected = isPhoneHvsTarget(mac)
            if (connected) {
                stockWidgets.getOrPut(obj) {
                    StockWidget(cls.getDeclaredField("S").apply { isAccessible = true }.getBoolean(obj),
                        cls.getDeclaredField("W").apply { isAccessible = true }.getBoolean(obj),
                        cls.getDeclaredField("p").apply { isAccessible = true }.getInt(obj), stockTitle(obj as? View))
                }
                // W is the verified 2.0.8.343 independent-branch latch, not a connection or sensor bit.
                cls.getDeclaredField("W").apply { isAccessible = true }.setBoolean(obj, false)
                cls.getMethod("setIndHvs", bool).invoke(obj, false)
                cls.getMethod("setWidgetType", Int::class.javaPrimitiveType).invoke(obj, 1)
                method(cls, "i6", bool).invoke(obj, true)
            }
            if (!connected && stockWidgets.containsKey(obj)) {
                restoreStock(obj, if (C.fresh(statusAt, SystemClock.elapsedRealtime())) statusConnected else false)
                return@runCatching
            }
            cls.getMethod("setConnectState", bool).invoke(obj, connected)
            if (connected) {
                cls.getMethod("setSpatialAudioState", Int::class.javaPrimitiveType).invoke(obj, confirmedMode)
                cls.getMethod("W1").invoke(obj)
                // Explicitly distinguish phone-side rendering from the official earbud-independent mode.
                if (stockWidgets[obj]?.title != null) setTitle(obj as? View, "高清空间音频（手机侧 HVS）")
                if (state != lastNotice && state !in listOf("off", "fixed", "tracking", "waiting_follow_ack", "waiting_motion", "waiting_playback", "waiting_device_readback")) {
                    lastNotice = state
                    notice(if (state == "waiting_both_worn") "头部跟踪等待双耳佩戴。" else "空间音频控制未确认，当前为${if (confirmedMode == 0) "关闭" else "固定声场"}（$state）。")
                }
            }
        }.onFailure { Log.w(TAG, "Spatial widget refresh failed safely", it) }
        refreshing = false
    }
}
