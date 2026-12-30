package moe.chenxy.huaweipods.l2hc

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecType
import moe.chenxy.huaweipods.platform.RomIntegrationPolicy

internal object L2hcConstants {
    // ColorOS 17 PLK110 reserves 16=AptX-Adaptive, 18=LHDCv3, 19=LHDCv5; 17 is free.
    const val CODEC_INDEX = 17
    // MediaTek Android 17 (vivo X300 OriginOS 7) places indices > 8 into ordered_sink_codecs_;
    // slot 5 (unused LC3 source slot, <= 8) is used on vivo MTK stacks.
    const val CODEC_INDEX_ORIGINOS_MTK = 5
    const val CODEC_ID = 0x0000004c37027dffL
    // BluetoothCodecType.CODEC_ID_OPUS -> AudioSystem.AUDIO_FORMAT_OPUS (0x08000000):
    // non-zero (avoids BtHelper fallback to offloaded SBC 0x1f000000) and absent from
    // QCOM & MTK primary HALs' offloaded encodedFormats, routing A2DP to the SW bluetooth HAL.
    const val AUDIO_SW_ROUTING_CODEC_ID = 0x0100e0ffL
    const val CODEC_NAME = "L2HC"
    const val CODEC_PRIORITY = BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST

    const val BITRATE_ADAPTIVE = 0
    const val BITRATE_320 = 320
    const val BITRATE_640 = 640
    const val BITRATE_960 = 960

    const val CODEC_MODE_L2HC = 0
    const val CODEC_MODE_AAC = 1
    const val CODEC_TARGET_L2HC = "l2hc"
    const val CODEC_TARGET_AAC = "aac"
    const val CODEC_TARGET_OTHER = "other"

    const val SAMPLE_RATE_48K = 48000
    const val SAMPLE_RATE_96K = 96000

    const val ACTION_QUALITY_SET = "moe.chenxy.huaweipods.action.L2HC_QUALITY_SET"
    const val ACTION_QUALITY_QUERY = "moe.chenxy.huaweipods.action.L2HC_QUALITY_QUERY"
    const val ACTION_QUALITY_STATE = "moe.chenxy.huaweipods.action.L2HC_QUALITY_STATE"
    const val EXTRA_MODE = "mode"
    const val EXTRA_LADDER = "ladder"

    fun activeCodecIndex(): Int =
        RomIntegrationPolicy.l2hcCodecIndex(RomIntegrationPolicy.isCurrentOriginOsMtk())

    fun extendedCodecType(config: BluetoothCodecConfig?): BluetoothCodecType? = config?.extendedCodecType

    fun codecId(type: BluetoothCodecType?): Long = type?.codecId ?: 0L

    fun matchesRaw(
        actualType: Int,
        actualCodecId: Long,
        actualName: String?,
        expectedIndex: Int = activeCodecIndex(),
    ): Boolean {
        if (actualCodecId == CODEC_ID) return true
        if (CODEC_NAME == actualName) {
            if ((actualCodecId and 0xFFFFFFFFL) == (CODEC_ID and 0xFFFFFFFFL)) return true
            if (actualCodecId == AUDIO_SW_ROUTING_CODEC_ID && actualType == expectedIndex) return true
            if (actualType == expectedIndex) return true
        }
        // When using slot 5 (LC3) on MTK, refuse to match a non-L2HC named LC3 config.
        if (actualType == expectedIndex) {
            if (expectedIndex == CODEC_INDEX_ORIGINOS_MTK &&
                actualName != null &&
                actualName != CODEC_NAME
            ) {
                return false
            }
            return true
        }
        return false
    }

    fun matches(config: BluetoothCodecConfig?): Boolean {
        if (config == null) return false
        val ext = extendedCodecType(config)
        val extId = codecId(ext)
        val extName = ext?.codecName
        return matchesRaw(config.codecType, extId, extName)
    }

    fun isAacRaw(
        actualType: Int,
        actualCodecId: Long,
        actualName: String?,
        expectedL2hcIndex: Int = activeCodecIndex(),
    ): Boolean {
        if (matchesRaw(actualType, actualCodecId, actualName, expectedL2hcIndex)) return false
        return actualType == BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC ||
            "AAC".equals(actualName, ignoreCase = true)
    }

    fun isAac(config: BluetoothCodecConfig?): Boolean {
        if (config == null) return false
        val ext = extendedCodecType(config)
        return isAacRaw(config.codecType, codecId(ext), ext?.codecName)
    }
}
