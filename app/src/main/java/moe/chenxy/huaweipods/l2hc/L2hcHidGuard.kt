package moe.chenxy.huaweipods.l2hc

import android.bluetooth.BluetoothDevice
import android.os.Message
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import moe.chenxy.huaweipods.hook.Log

/**
 * Protects FreeClip / FreeClip 2 incoming HID IMU (2B59 head-tracking) channels inside
 * `com.android.bluetooth`:
 * 1. Suppresses phone-initiated `HidHostService.connect(BluetoothDevice)` for active HVS target
 *    earbuds so the earbuds establish their own incoming HID interrupt channel cleanly.
 * 2. Seeds `HidHostService.mInputDevices` via `getOrCreateInputDevice` before
 *    `handleMessageConnectStateChanged` runs for incoming native resume callbacks, resolving
 *    `"mInputDevices"` by name first so vivo/MTK's 3-Map `HidHostService` (`mInputDevices`,
 *    `mHidHostConnectTimes`, `mRetryMap`) never fails closed as ambiguous.
 */
internal object L2hcHidGuard {
    private const val TAG = "HuaweiPods-HVS-HID"
    private const val HID_HOST_SERVICE = "com.android.bluetooth.hid.HidHostService"

    private val installed = AtomicBoolean(false)

    @Volatile
    private var cachedInputDevicesField: Field? = null

    fun install(module: XposedModule, classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        runCatching {
            val hidClass = Class.forName(HID_HOST_SERVICE, false, classLoader)
            val connectMethod = hidClass.declaredMethods.firstOrNull { m ->
                m.name == "connect" &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == BluetoothDevice::class.java
            }
            if (connectMethod != null) {
                connectMethod.isAccessible = true
                val retType = connectMethod.returnType
                module.hook(connectMethod).intercept { chain ->
                    val device = chain.args.getOrNull(0) as? BluetoothDevice
                    if (device != null && L2hcHvsController.isTargetForHidGuard(device)) {
                        Log.i(TAG, "skipped phone-initiated HID connect for HVS target addr=${device.address}")
                        return@intercept when (retType) {
                            Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> false
                            Int::class.javaPrimitiveType, Int::class.javaObjectType -> 0
                            else -> null
                        }
                    }
                    chain.proceed()
                }
            }

            val stateChanged = hidClass.declaredMethods.firstOrNull { m ->
                m.name == "handleMessageConnectStateChanged" &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == Message::class.java
            }
            if (stateChanged != null) {
                stateChanged.isAccessible = true
                module.hook(stateChanged).intercept { chain ->
                    runCatching {
                        seedHidInputDevice(
                            service = chain.thisObject,
                            cls = hidClass,
                            message = chain.args.getOrNull(0) as? Message,
                        )
                    }.onFailure {
                        Log.w(TAG, "seedHidInputDevice failed", it)
                    }
                    chain.proceed()
                }
            }
            Log.i(
                TAG,
                "HidHostService guard installed connect=${connectMethod != null} state=${stateChanged != null}",
            )
        }.onFailure {
            installed.set(false)
            Log.w(TAG, "HidHostService guard unavailable", it)
        }
    }

    internal fun resolveInputDevicesField(service: Any, cls: Class<*>): Field? {
        val cached = cachedInputDevicesField
        if (cached != null && cached.declaringClass.isAssignableFrom(cls)) return cached
        val mapFields = mutableListOf<Field>()
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                if (!Map::class.java.isAssignableFrom(f.type)) continue
                if (f.name == "mInputDevices") {
                    f.isAccessible = true
                    cachedInputDevicesField = f
                    return f
                }
                mapFields += f
            }
            c = c.superclass
        }
        if (mapFields.size == 1) {
            val only = mapFields[0].apply { isAccessible = true }
            cachedInputDevicesField = only
            return only
        }
        var chosen: Field? = null
        for (f in mapFields) {
            val map = runCatching {
                f.isAccessible = true
                f.get(service) as? Map<*, *>
            }.getOrNull() ?: continue
            if (map.keys.any { it is BluetoothDevice }) {
                if (chosen != null) return null
                chosen = f
            }
        }
        chosen?.let { cachedInputDevicesField = it }
        return chosen
    }

    private fun seedHidInputDevice(service: Any?, cls: Class<*>, message: Message?) {
        if (service == null || message == null || message.obj !is ByteArray) return
        val state = message.arg2
        if (state != 1 && state != 2) return
        val adapterService = invokeMethod(service, "getAdapterService") ?: return
        val device = invokeMethod(adapterService, "getDeviceFromByte", ByteArray::class.java, message.obj)
            as? BluetoothDevice ?: return
        if (!L2hcHvsController.isTargetForHidGuard(device)) return

        val field = resolveInputDevicesField(service, cls) ?: return
        val map = field.get(service) as? Map<*, *> ?: return
        if (map.containsKey(device)) return
        invokeMethod(service, "getOrCreateInputDevice", BluetoothDevice::class.java, device)
        Log.i(TAG, "seeded HidHostService mInputDevices addr=${device.address} state=$state")
    }

    private fun invokeMethod(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            runCatching {
                return c.getDeclaredMethod(name).apply { isAccessible = true }.invoke(target)
            }
            c = c.superclass
        }
        return null
    }

    private fun invokeMethod(target: Any, name: String, paramType: Class<*>, arg: Any): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            runCatching {
                return c.getDeclaredMethod(name, paramType).apply { isAccessible = true }
                    .invoke(target, arg)
            }
            c = c.superclass
        }
        return null
    }
}
