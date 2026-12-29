package moe.chenxy.huaweipods.l2hc

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothCodecType
import android.os.Parcel
import android.util.Log as AndroidLog
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

internal object L2hcCodecTypes {
    private const val TAG = "HuaweiPods-L2HC"
    private val createHookInstalled = AtomicBoolean(false)
    private val statusHookInstalled = AtomicBoolean(false)
    private val codecNameHookInstalled = AtomicBoolean(false)

    @Volatile
    private var l2hcCodecType: BluetoothCodecType? = null

    @Volatile
    private var swRoutingCodecType: BluetoothCodecType? = null

    fun installCreateFromType(module: XposedModule) {
        if (!createHookInstalled.compareAndSet(false, true)) return
        runCatching {
            val activeIndex = L2hcConstants.activeCodecIndex()
            val type = createCodecType()
            l2hcCodecType = type
            val method = BluetoothCodecType::class.java.getDeclaredMethod(
                "createFromType",
                Int::class.javaPrimitiveType,
            )
            module.hook(method)
                .intercept { chain ->
                    val arg = (chain.args.getOrNull(0) as? Number)?.toInt()
                    if (arg == activeIndex) l2hcCodecType else chain.proceed()
                }
            module.log(
                AndroidLog.INFO,
                TAG,
                "installed BluetoothCodecType.createFromType for index=$activeIndex",
            )
        }.onFailure { error ->
            createHookInstalled.set(false)
            module.log(AndroidLog.WARN, TAG, "install createFromType failed", error)
        }
    }

    fun installCodecName(module: XposedModule) {
        if (!codecNameHookInstalled.compareAndSet(false, true)) return
        runCatching {
            val activeIndex = L2hcConstants.activeCodecIndex()
            val method = BluetoothCodecConfig::class.java.getDeclaredMethod(
                "getCodecName",
                Int::class.javaPrimitiveType,
            )
            module.hook(method)
                .intercept { chain ->
                    val arg = (chain.args.getOrNull(0) as? Number)?.toInt()
                    if (arg == activeIndex) L2hcConstants.CODEC_NAME else chain.proceed()
                }
            module.log(
                AndroidLog.INFO,
                TAG,
                "installed BluetoothCodecConfig.getCodecName for index=$activeIndex",
            )
        }.onFailure { error ->
            codecNameHookInstalled.set(false)
            module.log(AndroidLog.WARN, TAG, "install getCodecName failed", error)
        }
    }

    fun installStatusEncoderFormat(module: XposedModule) {
        if (!statusHookInstalled.compareAndSet(false, true)) return
        val hyperOsInstalled = runCatching {
            val encoderFormat = BluetoothCodecConfig::class.java
                .getDeclaredField("mEncoderFormat")
                .apply { isAccessible = true }
            val writeStatus = BluetoothCodecStatus::class.java.getDeclaredMethod(
                "writeToParcel",
                Parcel::class.java,
                Int::class.javaPrimitiveType,
            )
            module.hook(writeStatus)
                .intercept { chain ->
                    val status = chain.thisObject as? BluetoothCodecStatus ?: return@intercept chain.proceed()
                    val config = status.codecConfig
                    if (!L2hcConstants.matches(config)) return@intercept chain.proceed()
                    synchronized(config!!) {
                        val saved = encoderFormat.getInt(config)
                        encoderFormat.setInt(config, 0x7f000000)
                        try {
                            chain.proceed()
                        } finally {
                            encoderFormat.setInt(config, saved)
                        }
                    }
                }
            module.log(AndroidLog.INFO, TAG, "installed mEncoderFormat status parcel hook")
            true
        }.getOrDefault(false)
        if (hyperOsInstalled) return

        // On ColorOS / AOSP (no mEncoderFormat field), rewrite outgoing BluetoothCodecType.writeToParcel
        // to advertise CODEC_ID_OPUS across Binder so AudioSystem maps it to AUDIO_FORMAT_OPUS (0x08000000)
        // and routes to the software Bluetooth Audio HAL instead of falling back to offloaded SBC.
        runCatching {
            val activeIndex = L2hcConstants.activeCodecIndex()
            val swType = swRoutingCodecType ?: createCodecType(L2hcConstants.AUDIO_SW_ROUTING_CODEC_ID)
                .also { swRoutingCodecType = it }
            val nativeTypeField = runCatching {
                BluetoothCodecType::class.java
                    .getDeclaredField("mNativeCodecType")
                    .apply { isAccessible = true }
            }.getOrNull()
            val writeType = BluetoothCodecType::class.java.getDeclaredMethod(
                "writeToParcel",
                Parcel::class.java,
                Int::class.javaPrimitiveType,
            )
            module.hook(writeType)
                .intercept { chain ->
                    val type = chain.thisObject as? BluetoothCodecType ?: return@intercept chain.proceed()
                    if (type === swType) return@intercept chain.proceed()
                    val nativeType = runCatching { nativeTypeField?.getInt(type) }.getOrNull() ?: -1
                    val isL2hc = L2hcConstants.matchesRaw(
                        actualType = nativeType,
                        actualCodecId = type.codecId,
                        actualName = type.codecName,
                        expectedIndex = activeIndex,
                    )
                    if (!isL2hc) return@intercept chain.proceed()
                    val dest = chain.args.getOrNull(0) as? Parcel ?: return@intercept chain.proceed()
                    val flags = (chain.args.getOrNull(1) as? Number)?.toInt() ?: 0
                    swType.writeToParcel(dest, flags)
                    null
                }
            module.log(
                AndroidLog.INFO,
                TAG,
                "installed BluetoothCodecType.writeToParcel SW routing hook (index=$activeIndex codecId=0x100e0ff)",
            )
        }.onFailure { error ->
            statusHookInstalled.set(false)
            module.log(AndroidLog.WARN, TAG, "install BluetoothCodecType writeToParcel hook failed", error)
        }
    }

    private fun createCodecType(codecId: Long = L2hcConstants.CODEC_ID): BluetoothCodecType {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeInt(L2hcConstants.activeCodecIndex())
            parcel.writeLong(codecId)
            parcel.writeString(L2hcConstants.CODEC_NAME)
            parcel.setDataPosition(0)
            BluetoothCodecType.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }
}
