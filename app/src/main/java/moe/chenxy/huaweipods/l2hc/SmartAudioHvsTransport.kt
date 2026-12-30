package moe.chenxy.huaweipods.l2hc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.UUID
import moe.chenxy.huaweipods.hook.Log
import moe.chenxy.huaweipods.pods.HuaweiHfpController
import moe.chenxy.huaweipods.pods.HuaweiL2capAncController
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast

/** Single transport owner: borrow SmartAudio's already-connected SPP; never create a second socket. */
internal object SmartAudioHvsTransport {
    private const val TAG = "HuaweiPods-HvsProxy"
    private var context: Context? = null
    private var handler: Handler? = null
    private var receiver: BroadcastReceiver? = null
    private val lease = SmartAudioSppLease()
    private val epoch: String? get() = lease.epoch
    private val queue = ArrayDeque<Job>()
    private val controls = ArrayDeque<Job>()
    private var active: Job? = null
    private class Job(
        val mac: String, val bytes: ByteArray, val prefix: ByteArray?,
        val window: Long, val completeWhen: ((ByteArray) -> Boolean)?, val valid: () -> Boolean,
        val response: ((ByteArray) -> Unit)?, val done: ((Boolean) -> Unit)?,
    ) {
        val queuedAt = SystemClock.elapsedRealtime()
        var id = ""; var epoch = ""; var prefixPhase = prefix != null
        var written = false; var querySent = false; var writeAt = 0L
        val early = mutableListOf<Pair<Long, ByteArray>>()
        val rx = ByteArrayOutputStream()
    }
    fun configure(ctx: Context, main: Handler) {
        if (receiver != null) return
        context = ctx; handler = main
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent == null || sentFromPackage != SmartAudioHvsContract.APP) return
                val address = SmartAudioHvsContract.address(intent.getStringExtra("mac"))
                val now = SystemClock.elapsedRealtime()
                if (intent.action == SmartAudioHvsContract.QUERY) {
                    L2hcHvsController.broadcastStatus(ctx); return
                }
                if (!HuaweiHfpController.isActiveFreeClip2Request(address, intent.getLongExtra("at", 0L)) ||
                    !SmartAudioHvsContract.fresh(intent.getLongExtra("at", 0L), now)) return
                when (intent.action) {
                    SmartAudioHvsContract.CONTROL -> {
                        HuaweiHfpController.onOfficialHvsControl(address!!,
                            intent.getIntExtra("mode", -1), intent.getIntExtra("room", -1))
                    }
                    SmartAudioHvsContract.LINK -> {
                        val next = intent.getStringExtra("epoch")?.takeIf { it.length in 1..64 } ?: return
                        val wasReserved = reserved(address)
                        val wasReady = available(address)
                        val previousEpoch = epoch
                        if (!lease.observe(address, next, intent.getLongExtra("at", 0L), now,
                                intent.getBooleanExtra("ready", false), intent.getBooleanExtra("wanted", false))) return
                        if (previousEpoch != epoch || !reserved(address)) failAll()
                        if (!wasReserved && reserved(address)) {
                            // Close even an in-flight direct connect immediately; don't wait behind its worker.
                            HuaweiL2capAncController.yieldToOfficialSpp()
                            Log.i(TAG, "Official SPP channel reserved before ready; direct socket released")
                        }
                        if (wasReady && !available(address)) L2hcHvsController.onOfficialTransportLost()
                        if (!wasReady && available(address)) Log.i(TAG, "Official SPP lease acquired; real transport ready")
                        pump()
                        L2hcHvsController.broadcastStatus(ctx)
                    }
                    SmartAudioHvsContract.RESULT -> {
                        val j = active ?: return
                        if (!belongs(intent, j) || j.id != intent.getStringExtra("tx")) return
                        if (!intent.getBooleanExtra("ok", false) || !j.valid()) { finish(false); return }
                        j.written = true
                        j.writeAt = intent.getLongExtra("writeAt", Long.MAX_VALUE)
                        if (j.prefixPhase) {
                            j.prefixPhase = false
                            main.postDelayed({ if (active === j) transmit(j) }, 450L)
                        } else if (j.window > 0 && j.response != null) {
                            j.early.toList().forEach { (at, bytes) -> if (active === j) collect(j, at, bytes) }
                            j.early.clear()
                            main.postDelayed({ if (active === j) finish(true) }, j.window)
                        } else finish(true)
                    }
                    SmartAudioHvsContract.RX -> {
                        if (epoch != intent.getStringExtra("epoch") || !available(address)) return
                        val frame = intent.getByteArrayExtra("frame") ?: return
                        if (frame.size !in 8..8192 || !HvsMbbPackets.verifyCrc(frame)) return
                        L2hcHvsController.onOfficialSpatialFrame(address!!, frame)
                        val j = active ?: return
                        if (!belongs(intent, j) || !j.querySent) return
                        val at = intent.getLongExtra("at", 0L)
                        if (j.written) collect(j, at, frame)
                        else if (j.early.sumOf { it.second.size } + frame.size <= 65536) j.early.add(at to frame)
                    }
                }
            }
        }
        ctx.registerReceiver(r, IntentFilter().apply {
            listOf(SmartAudioHvsContract.QUERY, SmartAudioHvsContract.CONTROL, SmartAudioHvsContract.LINK,
                SmartAudioHvsContract.RESULT, SmartAudioHvsContract.RX).forEach(::addAction)
        }, null, main, Context.RECEIVER_EXPORTED)
        receiver = r
    }
    fun reserved(address: String?): Boolean = lease.reserved(address, SystemClock.elapsedRealtime())
    fun available(address: String?): Boolean = lease.available(address, SystemClock.elapsedRealtime())
    private fun belongs(i: Intent, j: Job) = i.getStringExtra("epoch") == j.epoch &&
        SmartAudioHvsContract.matches(i.getStringExtra("mac"), j.mac)
    fun enqueue(address: String, packet: ByteArray, prefix: ByteArray?, window: Long,
        completeWhen: ((ByteArray) -> Boolean)?, valid: () -> Boolean,
        response: ((ByteArray) -> Unit)?, done: ((Boolean) -> Unit)?, priority: Boolean = false): Boolean {
        if (!reserved(address)) return false
        handler?.post {
            if (!reserved(address) || queue.size + controls.size >= 64) { done?.invoke(false); return@post }
            (if (priority) controls else queue).add(Job(address, packet.copyOf(), prefix?.copyOf(), window.coerceIn(0L, 4000L),
                completeWhen, valid, response, done))
            pump()
            mainTimeout()
        } ?: return false
        return true
    }
    private fun pump() {
        if (active != null) return
        while (controls.isNotEmpty() || queue.isNotEmpty()) {
            val source = if (controls.isNotEmpty()) controls else queue
            val j = source.removeFirst()
            if (!reserved(j.mac) || !j.valid() || SystemClock.elapsedRealtime() - j.queuedAt > 8_000L) {
                j.done?.invoke(false); continue
            }
            if (!available(j.mac)) {
                source.addFirst(j)
                return
            }
            active = j; transmit(j); return
        }
    }
    private var waitingCheck = false
    private fun mainTimeout() {
        if (waitingCheck || active != null || (queue.isEmpty() && controls.isEmpty())) return
        waitingCheck = true
        handler?.postDelayed({ waitingCheck = false; pump(); mainTimeout() }, 500L)
    }
    private fun transmit(j: Job) {
        if (!available(j.mac) || !j.valid()) { finish(false); return }
        j.id = UUID.randomUUID().toString(); j.epoch = epoch!!; j.written = false
        j.querySent = !j.prefixPhase; j.writeAt = 0L; j.rx.reset(); j.early.clear()
        val tx = j.id
        context?.sendIdentitySharingBroadcast(Intent(SmartAudioHvsContract.TX).apply {
            setPackage(SmartAudioHvsContract.APP); putExtra("mac", j.mac); putExtra("epoch", j.epoch)
            putExtra("tx", tx); putExtra("at", SystemClock.elapsedRealtime())
            putExtra("frame", if (j.prefixPhase) j.prefix else j.bytes)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        })
        handler?.postDelayed({
            if (active === j && j.id == tx && !j.written) {
                Log.w(TAG, "Official SPP write timed out; not treated as success")
                finish(false)
            }
        }, 5_000L)
    }
    private fun collect(j: Job, at: Long, frame: ByteArray) {
        if (active !== j || at < j.writeAt || !j.written || !j.querySent) return
        if (j.rx.size() + frame.size <= 65536) j.rx.write(frame)
        if (j.completeWhen?.invoke(j.rx.toByteArray()) == true) finish(true)
    }
    private fun finish(ok: Boolean) {
        val j = active ?: return; active = null
        val valid = ok && j.valid() && available(j.mac)
        if (valid && j.response != null) j.response.invoke(j.rx.toByteArray())
        j.done?.invoke(valid)
        handler?.post { pump(); mainTimeout() }
    }
    private fun failAll() {
        val all = controls.toList() + queue.toList(); controls.clear(); queue.clear()
        active?.let { active = null; it.done?.invoke(false) }
        all.forEach { it.done?.invoke(false) }
    }
    fun close() {
        receiver?.let { r -> context?.let { runCatching { it.unregisterReceiver(r) } } }
        receiver = null; lease.clear(); failAll()
        context = null; handler = null
    }
}
