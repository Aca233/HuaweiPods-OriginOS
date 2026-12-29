package moe.chenxy.huaweipods.hook

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.Build
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import moe.chenxy.huaweipods.config.DeviceRoutePrefs
import moe.chenxy.huaweipods.platform.RomFamily
import moe.chenxy.huaweipods.platform.RomIntegrationPolicy
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.pods.isSupported
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.BatteryParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.PodParams

internal const val VIVO_METADATA_LEFT_BATTERY = 10
internal const val VIVO_METADATA_RIGHT_BATTERY = 11
internal const val VIVO_METADATA_CASE_BATTERY = 12
internal const val VIVO_METADATA_CHARGE_STATUS = 19
internal const val VIVO_BATTERY_UNKNOWN = -1

internal const val VIVO_CHARGE_LEFT_BIT = 1
internal const val VIVO_CHARGE_RIGHT_BIT = 2
internal const val VIVO_CHARGE_CASE_BIT = 4

internal const val VIVO_ACTION_SPEC_BATTERY_LEVEL_CHANGED =
    "android.bluetooth.device.action.SPEC_BATTERY_LEVEL_CHANGED"

internal data class OriginOsBatteryPayload(
    val left: Int,
    val right: Int,
    val case: Int,
    val chargeStatus: Int,
    val aggregate: Int,
)

/** Matches `VivoBatteryHelper.int2Byte(int)` (4-byte big-endian int). */
internal fun vivoIntToBigEndianBytes(value: Int): ByteArray = byteArrayOf(
    ((value ushr 24) and 0xFF).toByte(),
    ((value ushr 16) and 0xFF).toByte(),
    ((value ushr 8) and 0xFF).toByte(),
    (value and 0xFF).toByte(),
)

/** Decodes 4-byte big-endian metadata written by `VivoBatteryHelper` (or ASCII decimal fallback). */
internal fun vivoBigEndianBytesToInt(bytes: ByteArray?): Int? {
    if (bytes == null || bytes.isEmpty()) return null
    if (bytes.size == 4) {
        return ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
    }
    return runCatching { String(bytes, Charsets.UTF_8).trim().toInt() }.getOrNull()
}

internal fun vivoBatteryChargeMask(battery: BatteryParams): Int {
    var mask = 0
    if (battery.left?.isConnected == true && battery.left?.isCharging == true) {
        mask = mask or VIVO_CHARGE_LEFT_BIT
    }
    if (battery.right?.isConnected == true && battery.right?.isCharging == true) {
        mask = mask or VIVO_CHARGE_RIGHT_BIT
    }
    if (battery.case?.isConnected == true && battery.case?.isCharging == true) {
        mask = mask or VIVO_CHARGE_CASE_BIT
    }
    return mask
}

internal fun vivoAggregateBatteryLevel(battery: BatteryParams): Int {
    val earbudMin = listOfNotNull(battery.left, battery.right)
        .filter { it.isConnected }
        .minOfOrNull { it.battery.coerceIn(0, 100) }
    if (earbudMin != null) return earbudMin
    return battery.case?.takeIf { it.isConnected }?.battery?.coerceIn(0, 100) ?: VIVO_BATTERY_UNKNOWN
}

internal fun originOsBatteryPayload(battery: BatteryParams): OriginOsBatteryPayload {
    fun level(pod: PodParams?): Int =
        pod?.takeIf { it.isConnected }?.battery?.coerceIn(0, 100) ?: VIVO_BATTERY_UNKNOWN

    return OriginOsBatteryPayload(
        left = level(battery.left),
        right = level(battery.right),
        case = level(battery.case),
        chargeStatus = vivoBatteryChargeMask(battery),
        aggregate = vivoAggregateBatteryLevel(battery),
    )
}

internal fun shouldSuppressVivoSppBattery(
    romFamily: RomFamily,
    route: HuaweiDeviceRoute,
): Boolean = romFamily == RomFamily.ORIGIN_OS && route.isSupported

/**
 * Publishes Huawei earbud 3-segment battery into OriginOS 7's native `VivoBatteryHelper` channel:
 * - `BluetoothDevice.setMetadata(10/11/12/19)` (4-byte big-endian int)
 * - `android.bluetooth.device.action.SPEC_BATTERY_LEVEL_CHANGED`
 * - `AdapterService.setBatteryLevel(device, aggregate, false)`
 *
 * This lights up OriginOS status bar battery and `com.vivo.devicepower` desktop/lockscreen
 * multi-device widgets natively with zero widget hooks.
 */
internal object OriginOsSystemBatteryBridge {
    private const val TAG = "HuaweiPods-OriginOsBattery"
    private const val ADAPTER_SERVICE = "com.android.bluetooth.btservice.AdapterService"
    private const val PERMISSION_BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"

    @Volatile
    private var lastPublishSignature: String? = null

    private val enabled: Boolean by lazy {
        RomIntegrationPolicy.detect(Build.MANUFACTURER, Build.BRAND) == RomFamily.ORIGIN_OS
    }

    @SuppressLint("MissingPermission")
    fun publish(
        context: Context,
        device: BluetoothDevice,
        battery: BatteryParams,
        inEar: Boolean? = null,
    ) {
        if (!enabled) return
        val payload = originOsBatteryPayload(battery)
        runCatching {
            ColorOsBatterySnapshot.save(
                context,
                ColorOsPodBattery(
                    address = device.address,
                    left = battery.left?.battery ?: 0,
                    leftConnected = battery.left?.isConnected == true,
                    right = battery.right?.battery ?: 0,
                    rightConnected = battery.right?.isConnected == true,
                    case = battery.case?.battery ?: 0,
                    caseConnected = battery.case?.isConnected == true,
                    name = device.name,
                ),
            )
        }
        writeDeviceMetadata(context, device, payload)
        broadcastSpecBattery(context, device, payload, active = true)
        if (payload.aggregate >= 0) {
            setAndroidBatteryLevel(context, device, payload.aggregate)
        }
        val signature = "${device.address}|${payload.left},${payload.right},${payload.case}," +
            "${payload.chargeStatus},${payload.aggregate}|$inEar"
        if (signature != lastPublishSignature) {
            lastPublishSignature = signature
            Log.i(
                TAG,
                "OriginOS battery published L=${payload.left} R=${payload.right} C=${payload.case} " +
                    "charge=${payload.chargeStatus} agg=${payload.aggregate}",
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun clear(context: Context, device: BluetoothDevice) {
        if (!enabled) return
        ColorOsBatterySnapshot.clear(context, device.address)
        val cleared = OriginOsBatteryPayload(
            left = VIVO_BATTERY_UNKNOWN,
            right = VIVO_BATTERY_UNKNOWN,
            case = VIVO_BATTERY_UNKNOWN,
            chargeStatus = 0,
            aggregate = VIVO_BATTERY_UNKNOWN,
        )
        writeDeviceMetadata(context, device, cleared)
        broadcastSpecBattery(context, device, cleared, active = false)
        setAndroidBatteryLevel(context, device, VIVO_BATTERY_UNKNOWN)
        lastPublishSignature = null
    }

    private fun writeDeviceMetadata(
        context: Context,
        device: BluetoothDevice,
        payload: OriginOsBatteryPayload,
    ) {
        val entries = listOf(
            VIVO_METADATA_LEFT_BATTERY to payload.left,
            VIVO_METADATA_RIGHT_BATTERY to payload.right,
            VIVO_METADATA_CASE_BATTERY to payload.case,
            VIVO_METADATA_CHARGE_STATUS to payload.chargeStatus,
        )
        val adapterService = resolveAdapterService(context)
        entries.forEach { (key, value) ->
            val bytes = vivoIntToBigEndianBytes(value)
            val wroteViaDevice = runCatching {
                device.javaClass.findMethod(
                    "setMetadata",
                    Int::class.javaPrimitiveType!!,
                    ByteArray::class.java,
                ).invoke(device, key, bytes)
                true
            }.getOrDefault(false)
            if (!wroteViaDevice && adapterService != null) {
                runCatching {
                    adapterService.javaClass.findMethod(
                        "setMetadata",
                        BluetoothDevice::class.java,
                        Int::class.javaPrimitiveType!!,
                        ByteArray::class.java,
                    ).invoke(adapterService, device, key, bytes)
                }.onFailure {
                    Log.w(TAG, "OriginOS metadata write failed key=$key", it)
                }
            }
        }
    }

    private fun broadcastSpecBattery(
        context: Context,
        device: BluetoothDevice,
        payload: OriginOsBatteryPayload,
        active: Boolean,
    ) {
        runCatching {
            val intent = Intent(VIVO_ACTION_SPEC_BATTERY_LEVEL_CHANGED).apply {
                putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                putExtra("android.bluetooth.device.extra.BATTERY_LEVEL", payload.aggregate)
                putExtra("leftBattery", payload.left)
                putExtra("rightBattery", payload.right)
                putExtra("caseBattery", payload.case)
                putExtra("chargeStatus", payload.chargeStatus)
                putExtra("isActiveBattery", active)
                addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND)
            }
            context.sendBroadcast(intent, PERMISSION_BLUETOOTH_CONNECT)
        }.onFailure {
            Log.w(TAG, "SPEC_BATTERY_LEVEL_CHANGED broadcast failed", it)
        }
    }

    private fun setAndroidBatteryLevel(context: Context, device: BluetoothDevice, level: Int) {
        val adapterService = resolveAdapterService(context) ?: return
        runCatching {
            adapterService.javaClass.findMethod(
                "setBatteryLevel",
                BluetoothDevice::class.java,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
            ).invoke(adapterService, device, level, false)
        }.onFailure {
            Log.w(TAG, "OriginOS AdapterService.setBatteryLevel failed level=$level", it)
        }
    }

    internal fun resolveAdapterService(context: Context): Any? {
        if (context.javaClass.name == ADAPTER_SERVICE) return context
        runCatching { context.javaClass.findMethod("getAdapterService").invoke(context) }
            .getOrNull()?.let { return it }
        val adapterClass = runCatching {
            Class.forName(ADAPTER_SERVICE, false, context.classLoader)
        }.getOrNull() ?: return null
        for (methodName in listOf("getAdapterService", "deprecatedGetAdapterService")) {
            runCatching { adapterClass.getMethod(methodName).invoke(null) }
                .getOrNull()?.let { return it }
        }
        return runCatching {
            adapterClass.getDeclaredField("sAdapterService").apply { isAccessible = true }.get(null)
        }.getOrNull()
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

/**
 * Suppresses OriginOS 7's `VivoBatteryHelper.SPPBatteryHelper` for HuaweiPods-managed earbuds so
 * vivo's built-in Huawei battery query (`0x5a0009000108...`) does not contend on RFCOMM UUID 1101
 * with HuaweiPods's MBB protocol engine.
 */
internal object OriginOsBatteryBridgeHook : HookContext() {
    private const val TAG = "HuaweiPods-OriginOsSppGuard"
    private const val SPP_BATTERY_HELPER_CLASS =
        "com.android.bluetooth.vivo.VivoBatteryHelper\$SPPBatteryHelper"

    private val suppressedLogged = ConcurrentHashMap.newKeySet<String>()

    private val romFamily: RomFamily by lazy {
        RomIntegrationPolicy.detect(Build.MANUFACTURER, Build.BRAND)
    }

    override fun onHook() {
        if (romFamily != RomFamily.ORIGIN_OS) return
        val sppHelperClass = runCatching { findClass(SPP_BATTERY_HELPER_CLASS) }.getOrNull() ?: run {
            Log.i(TAG, "VivoBatteryHelper.SPPBatteryHelper not present; SPP guard skipped")
            return
        }

        val connectMethods = sppHelperClass.declaredMethods.filter { method ->
            method.name == "connectToBluetoothDevice" &&
                method.parameterTypes.firstOrNull() == BluetoothDevice::class.java
        }
        connectMethods.forEach { method ->
            method.isAccessible = true
            hookBefore(method) {
                val device = args.firstOrNull() as? BluetoothDevice ?: return@hookBefore
                if (isManagedHuaweiDevice(device)) {
                    val address = runCatching { device.address }.getOrNull().orEmpty()
                    if (suppressedLogged.add(address)) {
                        Log.i(TAG, "Suppressed VivoBatteryHelper.SPPBatteryHelper for managed device=$address")
                    }
                    result = null
                }
            }
        }

        runCatching {
            val writeMethod = sppHelperClass.getDeclaredMethod("writeToDevice").apply {
                isAccessible = true
            }
            val deviceField = sppHelperClass.getDeclaredField("mDevice").apply {
                isAccessible = true
            }
            hookBefore(writeMethod) {
                val helper = instance ?: return@hookBefore
                val device = runCatching { deviceField.get(helper) as? BluetoothDevice }.getOrNull()
                    ?: return@hookBefore
                if (isManagedHuaweiDevice(device)) {
                    result = null
                }
            }
        }.onFailure {
            Log.d(TAG, "SPPBatteryHelper.writeToDevice guard optional: ${it.javaClass.simpleName}")
        }

        Log.i(TAG, "OriginOS VivoBatteryHelper.SPPBatteryHelper guard installed count=${connectMethods.size}")
    }

    override fun onClose() {
        suppressedLogged.clear()
    }

    @SuppressLint("MissingPermission")
    private fun isManagedHuaweiDevice(device: BluetoothDevice): Boolean {
        val address = runCatching { device.address }.getOrNull() ?: return false
        val name = runCatching { device.name }.getOrNull()
        val route = DeviceRoutePrefs.resolve(prefs, address, name)
        return shouldSuppressVivoSppBattery(romFamily, route)
    }
}
