package moe.chenxy.huaweipods.hook

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import java.lang.reflect.Method
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import moe.chenxy.huaweipods.platform.RomFamily
import moe.chenxy.huaweipods.platform.RomIntegrationPolicy

/**
 * OriginOS 7 Bluetooth wear-detection gate & audio routing controller (`com.android.bluetooth`).
 *
 * Unlike ColorOS (`OplusBTFactory` / `OplusBluetoothWearCheck`), OriginOS 7 routes A2DP and HFP
 * active-device switches directly through standard `A2dpService.setActiveDevice(BluetoothDevice)`
 * and `HeadsetService.setActiveDevice(BluetoothDevice, boolean)`. Hooking these two entry points
 * directly prevents unsolicited bounce-back while both earbuds are out of ear or locked to another
 * host, without touching any OPLUS classes.
 */
internal object OriginOsBluetoothWearGateHook : HookContext() {
    private const val TAG = "HuaweiPods-OriginOsWearGate"
    private const val A2DP_SERVICE_CLASS = "com.android.bluetooth.a2dp.A2dpService"
    private const val HEADSET_SERVICE_CLASS = "com.android.bluetooth.hfp.HeadsetService"
    private const val ADAPTER_SERVICE_CLASS = "com.android.bluetooth.btservice.AdapterService"
    private const val AUDIO_STATE_DISCONNECTED = 10
    private const val ZERO_MAC = "00:00:00:00:00:00"
    private const val DUMMY_ANDROID_MAC = "02:00:00:00:00:00"
    private val MAC_REGEX = Regex("^[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}$")

    private val suppressedAddresses = ConcurrentHashMap.newKeySet<String>()
    private val restoringInternally = ThreadLocal.withInitial { false }

    @Volatile
    private var a2dpServiceRef: Any? = null
    @Volatile
    private var headsetServiceRef: Any? = null
    @Volatile
    private var adapterServiceRef: Any? = null

    private val isOriginOs: Boolean by lazy {
        RomIntegrationPolicy.detect(Build.MANUFACTURER, Build.BRAND) == RomFamily.ORIGIN_OS
    }

    override fun onHook() {
        if (!isOriginOs) return
        hookServiceConstructors()
        hookA2dpSetActiveDevice()
        hookHeadsetSetActiveDevice()
    }

    override fun onClose() {
        suppressedAddresses.clear()
        a2dpServiceRef = null
        headsetServiceRef = null
        adapterServiceRef = null
    }

    fun isActivationSuppressed(address: String?): Boolean {
        val normalized = address?.trim()?.uppercase(Locale.ROOT) ?: return false
        return normalized in suppressedAddresses
    }

    fun clearDevice(address: String?) {
        val normalized = address?.trim()?.uppercase(Locale.ROOT) ?: return
        suppressedAddresses.remove(normalized)
    }

    @SuppressLint("MissingPermission")
    fun suppressAudioRoute(
        context: Context,
        device: BluetoothDevice,
        suppressNoisyIntent: Boolean,
    ) {
        if (!isOriginOs) return
        val address = runCatching { device.address?.uppercase(Locale.ROOT) }.getOrNull() ?: return
        suppressedAddresses.add(address)
        Log.i(TAG, "Suppressing OriginOS audio route address=$address suppressNoisy=$suppressNoisyIntent")

        val a2dp = resolveA2dpService(context)
        if (a2dp != null && isMatchingActiveDevice(a2dp, address)) {
            removeA2dpActiveDevice(a2dp, suppressNoisyIntent)
        }

        val headset = resolveHeadsetService(context)
        if (headset != null && isMatchingActiveDevice(headset, address)) {
            removeHeadsetActiveDevice(headset, device)
        }

        clearCommunicationDeviceIfNeeded(context, address, headset)
    }

    @SuppressLint("MissingPermission")
    fun restoreAudioRoute(context: Context, device: BluetoothDevice) {
        if (!isOriginOs) return
        val address = runCatching { device.address?.uppercase(Locale.ROOT) }.getOrNull() ?: return
        val wasSuppressed = suppressedAddresses.remove(address)
        if (wasSuppressed) {
            Log.i(TAG, "Restoring OriginOS audio route address=$address")
        }

        restoringInternally.set(true)
        try {
            val a2dp = resolveA2dpService(context)
            if (
                a2dp != null &&
                getConnectionState(a2dp, device) == BluetoothProfile.STATE_CONNECTED &&
                getActiveDevice(a2dp) == null
            ) {
                setActiveDevice(a2dp, device, "A2DP")
            }

            val headset = resolveHeadsetService(context)
            if (
                headset != null &&
                getConnectionState(headset, device) == BluetoothProfile.STATE_CONNECTED &&
                getActiveDevice(headset) == null
            ) {
                setActiveDevice(headset, device, "HFP")
            }
        } finally {
            restoringInternally.set(false)
        }
    }

    @SuppressLint("MissingPermission")
    fun resolveLocalBluetoothAddress(context: Context): String? {
        val adapterService = resolveAdapterService(context)
        if (adapterService != null) {
            val fromProperties = runCatching {
                val props = adapterService.javaClass.findMethod("getAdapterProperties")
                    .invoke(adapterService) ?: return@runCatching null
                val field = props.javaClass.getDeclaredField("mAddress")
                    .apply { isAccessible = true }
                val bytes = field.get(props) as? ByteArray ?: return@runCatching null
                if (bytes.size != 6) return@runCatching null
                bytes.joinToString(":") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }
            }.getOrNull()
            normalizeUsableMac(fromProperties)?.let { return it }
        }
        val fromAdapter = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.address
        }.getOrNull()
        return normalizeUsableMac(fromAdapter)
    }

    private fun hookServiceConstructors() {
        listOf(
            A2DP_SERVICE_CLASS to { ref: Any -> a2dpServiceRef = ref },
            HEADSET_SERVICE_CLASS to { ref: Any -> headsetServiceRef = ref },
            ADAPTER_SERVICE_CLASS to { ref: Any -> adapterServiceRef = ref },
        ).forEach { (className, store) ->
            runCatching {
                val clazz = findClass(className)
                clazz.declaredConstructors.forEach { ctor ->
                    ctor.isAccessible = true
                    hookConstructorAfter(ctor) {
                        instance?.let(store)
                    }
                }
            }.onFailure {
                Log.w(TAG, "Unable to hook constructor for $className", it)
            }
        }
    }

    private fun hookA2dpSetActiveDevice() {
        runCatching {
            val a2dpClass = findClass(A2DP_SERVICE_CLASS)
            val method = a2dpClass.getDeclaredMethod("setActiveDevice", BluetoothDevice::class.java)
                .apply { isAccessible = true }
            hookBefore(method) {
                if (restoringInternally.get() == true) return@hookBefore
                val device = args.firstOrNull() as? BluetoothDevice ?: return@hookBefore
                val address = runCatching { device.address }.getOrNull()
                if (isActivationSuppressed(address)) {
                    Log.d(TAG, "Blocked A2dpService.setActiveDevice for suppressed device=$address")
                    result = false
                }
            }
            Log.i(TAG, "Hooked A2dpService.setActiveDevice for OriginOS wear gate")
        }.onFailure {
            Log.w(TAG, "Unable to hook A2dpService.setActiveDevice", it)
        }
    }

    private fun hookHeadsetSetActiveDevice() {
        runCatching {
            val headsetClass = findClass(HEADSET_SERVICE_CLASS)
            val methods = headsetClass.declaredMethods.filter { method ->
                method.name == "setActiveDevice" &&
                    method.returnType == Boolean::class.javaPrimitiveType &&
                    method.parameterTypes.firstOrNull() == BluetoothDevice::class.java
            }
            methods.forEach { method ->
                method.isAccessible = true
                hookBefore(method) {
                    if (restoringInternally.get() == true) return@hookBefore
                    val device = args.firstOrNull() as? BluetoothDevice ?: return@hookBefore
                    val address = runCatching { device.address }.getOrNull()
                    if (isActivationSuppressed(address)) {
                        Log.d(TAG, "Blocked HeadsetService.setActiveDevice for suppressed device=$address")
                        result = false
                    }
                }
            }
            Log.i(TAG, "Hooked HeadsetService.setActiveDevice count=${methods.size} for OriginOS wear gate")
        }.onFailure {
            Log.w(TAG, "Unable to hook HeadsetService.setActiveDevice", it)
        }
    }

    private fun removeA2dpActiveDevice(a2dp: Any, suppressNoisyIntent: Boolean) {
        val removed = runCatching {
            a2dp.javaClass.findMethod("removeActiveDevice", Boolean::class.javaPrimitiveType!!)
                .invoke(a2dp, suppressNoisyIntent) as? Boolean
        }.onFailure {
            Log.w(TAG, "A2dpService.removeActiveDevice(boolean) unavailable", it)
        }.isSuccess
        if (removed) return

        runCatching {
            a2dp.javaClass.findMethod("setActiveDevice", BluetoothDevice::class.java)
                .invoke(a2dp, arrayOf<Any?>(null)[0])
        }.onFailure {
            Log.w(TAG, "A2dpService.setActiveDevice(null) fallback failed", it)
        }
    }

    private fun removeHeadsetActiveDevice(headset: Any, device: BluetoothDevice) {
        runCatching {
            val audioState = headset.javaClass
                .findMethod("getAudioState", BluetoothDevice::class.java)
                .invoke(headset, device) as? Int
            if (audioState != null && audioState != AUDIO_STATE_DISCONNECTED) {
                headset.javaClass
                    .findMethod("disconnectAudio", BluetoothDevice::class.java)
                    .invoke(headset, device)
            }
        }.onFailure {
            Log.d(TAG, "HeadsetService.disconnectAudio unavailable: ${it.javaClass.simpleName}")
        }
        val removed = runCatching {
            headset.javaClass.findMethod("removeActiveDevice").invoke(headset)
            true
        }.getOrDefault(false)
        if (removed) return

        runCatching {
            headset.javaClass.findMethod("setActiveDevice", BluetoothDevice::class.java)
                .invoke(headset, arrayOf<Any?>(null)[0])
        }.onFailure {
            Log.w(TAG, "HeadsetService.setActiveDevice(null) fallback failed", it)
        }
    }

    private fun clearCommunicationDeviceIfNeeded(
        context: Context,
        address: String,
        headset: Any?,
    ) {
        runCatching {
            val audioManager = context.getSystemService(AudioManager::class.java) ?: return
            val commDevice = audioManager.communicationDevice ?: return
            val isBluetoothComm = commDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                commDevice.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            if (!isBluetoothComm) return
            val commAddress = runCatching { commDevice.address }.getOrNull()
            if (commAddress.isNullOrBlank() || commAddress.equals(address, ignoreCase = true)) {
                audioManager.clearCommunicationDevice()
                Log.i(TAG, "Cleared AudioManager communication device type=${commDevice.type}")
            }
        }.onFailure {
            Log.d(TAG, "clearCommunicationDevice unavailable: ${it.javaClass.simpleName}")
        }
        if (headset != null) {
            runCatching {
                headset.javaClass.findMethod("stopScoUsingVirtualVoiceCall").invoke(headset)
            }
        }
    }

    private fun setActiveDevice(service: Any, device: BluetoothDevice, label: String) {
        runCatching {
            service.javaClass.findMethod("setActiveDevice", BluetoothDevice::class.java)
                .invoke(service, device)
        }.onFailure {
            Log.w(TAG, "$label setActiveDevice failed", it)
        }
    }

    private fun isMatchingActiveDevice(service: Any, targetAddress: String): Boolean {
        val active = getActiveDevice(service) ?: return false
        val activeAddress = runCatching { active.address }.getOrNull() ?: return false
        return activeAddress.equals(targetAddress, ignoreCase = true)
    }

    private fun getActiveDevice(service: Any): BluetoothDevice? = runCatching {
        service.javaClass.findMethod("getActiveDevice").invoke(service) as? BluetoothDevice
    }.getOrNull()

    private fun getConnectionState(service: Any, device: BluetoothDevice): Int = runCatching {
        service.javaClass.findMethod("getConnectionState", BluetoothDevice::class.java)
            .invoke(service, device) as? Int
    }.getOrNull() ?: BluetoothProfile.STATE_DISCONNECTED

    private fun resolveA2dpService(context: Context): Any? {
        a2dpServiceRef?.let { return it }
        if (context.javaClass.name == A2DP_SERVICE_CLASS) return context.also { a2dpServiceRef = it }
        val classLoader = context.classLoader ?: return null
        runCatching {
            Class.forName(A2DP_SERVICE_CLASS, false, classLoader)
                .getMethod("getA2dpService")
                .invoke(null)
        }.getOrNull()?.let { return it.also { a2dpServiceRef = it } }
        return resolveProfileFromAdapter(context, "getA2dpService")?.also { a2dpServiceRef = it }
    }

    private fun resolveHeadsetService(context: Context): Any? {
        headsetServiceRef?.let { return it }
        if (context.javaClass.name == HEADSET_SERVICE_CLASS) return context.also { headsetServiceRef = it }
        val classLoader = context.classLoader ?: return null
        runCatching {
            Class.forName(HEADSET_SERVICE_CLASS, false, classLoader)
                .getMethod("getHeadsetService")
                .invoke(null)
        }.getOrNull()?.let { return it.also { headsetServiceRef = it } }
        return resolveProfileFromAdapter(context, "getHeadsetService")?.also { headsetServiceRef = it }
    }

    private fun resolveProfileFromAdapter(context: Context, getterName: String): Any? {
        val adapter = resolveAdapterService(context) ?: return null
        val raw = runCatching { adapter.javaClass.findMethod(getterName).invoke(adapter) }
            .getOrNull() ?: return null
        return when (raw) {
            is Optional<*> -> raw.orElse(null)
            else -> raw
        }
    }

    private fun resolveAdapterService(context: Context): Any? {
        adapterServiceRef?.let { return it }
        return OriginOsSystemBatteryBridge.resolveAdapterService(context)?.also {
            adapterServiceRef = it
        }
    }

    private fun normalizeUsableMac(value: String?): String? {
        val normalized = value?.trim()?.uppercase(Locale.ROOT) ?: return null
        if (!MAC_REGEX.matches(normalized)) return null
        if (normalized == ZERO_MAC || normalized == DUMMY_ANDROID_MAC) return null
        return normalized
    }

    private fun Class<*>.findMethod(name: String, vararg parameterTypes: Class<*>): Method {
        var type: Class<*>? = this
        while (type != null) {
            runCatching { return type.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true } }
            type = type.superclass
        }
        throw NoSuchMethodException(name)
    }
}
