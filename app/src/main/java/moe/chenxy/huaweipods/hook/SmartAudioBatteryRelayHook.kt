package moe.chenxy.huaweipods.hook

import android.content.Intent
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import moe.chenxy.huaweipods.pods.SmartAudioBatteryRelayContract
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.sendIdentitySharingBroadcast

/** Observes existing official receive callbacks. Never starts services or opens a socket. */
internal object SmartAudioBatteryRelayHook : HookContext() {
    private val firstPacketLogged = AtomicBoolean(false)

    override fun onHook() {
        runCatching {
            // 2.0.8.343: t9.i.o(ReceiveDataEvent) routes responses and notifications;
            // t9.i.r() is the address of that exact owning Bluetooth session.
            val eventClass = findClass("com.huawei.audiodevicekit.audiobluetooth.layer.data.mbb.i")
            val deviceClass = findClass("t9.i")
            val receive = deviceClass.getDeclaredMethod("o", eventClass).apply { isAccessible = true }
            val address = deviceClass.getMethod("r")
            val success = eventClass.getMethod("j")
            val data = eventClass.getMethod("g")
            hookAfter(receive) {
                runCatching {
                    val event = args.firstOrNull() ?: return@runCatching
                    if (success.invoke(event) != true) return@runCatching
                    val mac = address.invoke(instance ?: return@runCatching) as? String ?: return@runCatching
                    val appData = data.invoke(event) as? ByteArray ?: return@runCatching
                    publish(mac, appData)
                }.onFailure { Log.w(TAG, "Official receive relay failed safely", it) }
            }
            Log.i(TAG, "Passive SmartAudio MBB battery/wear/ANC relay installed")
        }.onFailure { Log.w(TAG, "SmartAudio receive signature unavailable; direct transport retained", it) }
        installTypedBatteryCallbacks()
    }

    private fun installTypedBatteryCallbacks() {
        runCatching {
            val percentClass = findClass("com.huawei.audiodevicekit.audiobluetooth.layer.protocol.mbb.BatteryPercent")
            val beanClass = findClass("com.huawei.audiodevicekit.processkeepalive.model.bean.DeviceBatteryInfo")
            val setter = beanClass.getDeclaredMethod("setBatteryPercent", percentClass).apply { isAccessible = true }
            val macGetter = beanClass.getMethod("getMac")
            hookAfter(setter) {
                runCatching {
                    val percent = args.firstOrNull() ?: return@runCatching
                    val mac = macGetter.invoke(instance ?: return@runCatching) as? String ?: return@runCatching
                    publishBattery(mac, percent)
                }.onFailure { Log.w(TAG, "Official foreground battery relay failed safely", it) }
            }
            // The widget uses a separate store but has the same verified, address-bound callback.
            runCatching {
                val manager = findClass("com.huawei.audiodevicekit.widget.manager.BatteryInfoManager")
                val update = manager.getDeclaredMethod("updateBatteryPercent", String::class.java, percentClass)
                    .apply { isAccessible = true }
                hookAfter(update) {
                    runCatching {
                        val mac = args.getOrNull(0) as? String ?: return@runCatching
                        val percent = args.getOrNull(1) ?: return@runCatching
                        publishBattery(mac, percent)
                    }.onFailure { Log.w(TAG, "Official widget battery relay failed safely", it) }
                }
            }
            Log.i(TAG, "Official foreground/widget typed battery callbacks attached")
        }.onFailure { Log.w(TAG, "Typed battery callbacks unavailable; raw receive relay retained", it) }
    }

    private fun publishBattery(mac: String, percent: Any) {
        val type = percent.javaClass
        if ((type.getMethod("getErrorCode").invoke(percent) as? Int) != 0) return
        val levels = type.getMethod("getArrayBattery").invoke(percent) as? IntArray ?: return
        val charging = type.getMethod("getChargingState").invoke(percent) as? IntArray
        val appData = SmartAudioBatteryRelayContract.batteryPayload(levels, charging) ?: return
        publish(mac, appData)
    }

    private fun publish(mac: String, appData: ByteArray) {
        if (!SmartAudioBatteryRelayContract.isStatePayload(appData)) return
        val context = currentApplicationOrNull() ?: return
        context.sendIdentitySharingBroadcast(
            Intent(SmartAudioBatteryRelayContract.ACTION).apply {
                setPackage(SmartAudioBatteryRelayContract.RECEIVER_PACKAGE)
                putExtra(SmartAudioBatteryRelayContract.EXTRA_ADDRESS, mac)
                putExtra(SmartAudioBatteryRelayContract.EXTRA_APP_DATA, appData.copyOf())
                putExtra(SmartAudioBatteryRelayContract.EXTRA_OBSERVED_AT, SystemClock.elapsedRealtime())
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            },
        )
        if (firstPacketLogged.compareAndSet(false, true)) {
            Log.i(TAG, "First official address-bound battery/wear/ANC packet relayed")
        }
    }

    private const val TAG = "HuaweiPods-SmartBattery"
}
