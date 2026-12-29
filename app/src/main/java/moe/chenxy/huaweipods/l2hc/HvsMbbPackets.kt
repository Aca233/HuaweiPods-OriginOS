package moe.chenxy.huaweipods.l2hc

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 华为 HVS 1.5 相关 MBB 协议编解码（CRC16-XMODEM 大端校验，帧头 0x5A）。
 */
object HvsMbbPackets {
    const val SOF = 0x5A
    const val SVC_MBB = 0x2B
    const val CMD_IMU_REPORT = 0x58
    const val CMD_IMU_DATA = 0x59
    const val CMD_SPATIAL_QUERY = 0x5A
    const val CMD_SPATIAL_STATUS = 0xA7
    const val CMD_ABILITY_QUERY = 0xB4
    const val INDEPENDENT_SPATIAL_FEATURE = 0x18

    data class HvsImuReport(
        val order: Int,
        val f0: Float,
        val f1: Float,
        val f2: Float,
        val f3: Float,
    ) {
        val isAbnormal: Boolean get() = order == -1

        /** 对齐官方 AAM16：{w,x,y,z} = {f0, f2, -f3, -f1}。 */
        fun toHvsQuaternion(): FloatArray = floatArrayOf(f0, f2, -f3, -f1)
    }

    fun crc16Xmodem(data: ByteArray, length: Int = data.size): Int {
        var crc = 0
        for (i in 0 until length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc and 0xFFFF
    }

    fun buildFrame(cmd: Int, tlv: ByteArray): ByteArray {
        val len = tlv.size + 3
        val bodyLen = 6 + tlv.size
        val out = ByteArray(bodyLen + 2)
        out[0] = SOF.toByte()
        out[1] = ((len shr 8) and 0xFF).toByte()
        out[2] = (len and 0xFF).toByte()
        out[3] = 0x00
        out[4] = SVC_MBB.toByte()
        out[5] = (cmd and 0xFF).toByte()
        tlv.copyInto(out, destinationOffset = 6)
        val crc = crc16Xmodem(out, bodyLen)
        out[bodyLen] = ((crc shr 8) and 0xFF).toByte()
        out[bodyLen + 1] = (crc and 0xFF).toByte()
        return out
    }

    fun verifyCrc(frame: ByteArray): Boolean {
        if (frame.size < 8) return false
        val expected = crc16Xmodem(frame, frame.size - 2)
        val got = ((frame[frame.size - 2].toInt() and 0xFF) shl 8) or
            (frame[frame.size - 1].toInt() and 0xFF)
        return expected == got
    }

    /** 2B 58 01 01 <01|00>：开关耳机 IMU 上报。 */
    fun imuReport(on: Boolean): ByteArray =
        buildFrame(CMD_IMU_REPORT, byteArrayOf(0x01, 0x01, if (on) 1 else 0))

    /** 2B A7 01 01 <state>：同步空间音频状态（0=关 1=跟随 2=固定）。 */
    fun spatialStatusSync(state: Int): ByteArray =
        buildFrame(CMD_SPATIAL_STATUS, byteArrayOf(0x01, 0x01, (state and 0xFF).toByte()))

    /** 2B B4 01 01 18 02 01 00：关闭耳机端独立空间音频，避免回落 AAC。 */
    fun independentSpatialOff(): ByteArray = buildFrame(
        CMD_ABILITY_QUERY,
        byteArrayOf(0x01, 0x01, INDEPENDENT_SPATIAL_FEATURE.toByte(), 0x02, 0x01, 0x00),
    )

    /** 扫描字节流里的合法 5A 帧，解析 2B 58 的 TLV 0x02 应答码（0/1/2）。 */
    fun parseImuFollowAck(stream: ByteArray): Int? {
        var latest: Int? = null
        for (frame in extractFrames(stream)) {
            if ((frame[4].toInt() and 0xFF) != SVC_MBB) continue
            if ((frame[5].toInt() and 0xFF) != CMD_IMU_REPORT) continue
            val end = frame.size - 2
            var p = 6
            while (p + 2 <= end) {
                val type = frame[p].toInt() and 0xFF
                val len = frame[p + 1].toInt() and 0xFF
                val vStart = p + 2
                if (vStart + len > end) break
                if (type == 0x02 && len >= 1) {
                    latest = frame[vStart].toInt() and 0xFF
                }
                p = vStart + len
            }
        }
        return latest
    }

    /** 解析单个 2B 59 帧里的 order 与四元数。 */
    fun parseImuReport(frame: ByteArray): HvsImuReport? {
        if (frame.size < 8 || (frame[0].toInt() and 0xFF) != SOF) return null
        if (!verifyCrc(frame)) return null
        if ((frame[4].toInt() and 0xFF) != SVC_MBB || (frame[5].toInt() and 0xFF) != CMD_IMU_DATA) {
            return null
        }
        var order: Int? = null
        var q: FloatArray? = null
        val end = frame.size - 2
        var p = 6
        while (p + 2 <= end) {
            val type = frame[p].toInt() and 0xFF
            val len = frame[p + 1].toInt() and 0xFF
            val vStart = p + 2
            if (vStart + len > end) break
            if (type == 0x01 && len >= 4) {
                order = ByteBuffer.wrap(frame, vStart, 4).order(ByteOrder.LITTLE_ENDIAN).int
            } else if (type == 0x02 && len >= 16) {
                val bb = ByteBuffer.wrap(frame, vStart, 16).order(ByteOrder.LITTLE_ENDIAN)
                q = floatArrayOf(bb.float, bb.float, bb.float, bb.float)
            }
            p = vStart + len
        }
        val finalOrder = order ?: return null
        val finalQ = q ?: return null
        return HvsImuReport(finalOrder, finalQ[0], finalQ[1], finalQ[2], finalQ[3])
    }

    /** `AA:BB:CC:DD:EE:FF` -> `[0xAA, 0xBB, ...]`（显示顺序，与 `pack_addr` 一致）。 */
    fun macToBytes(mac: String?): ByteArray? {
        val normalized = mac?.trim() ?: return null
        val parts = normalized.split(':')
        if (parts.size != 6) return null
        val out = ByteArray(6)
        return runCatching {
            for (i in 0 until 6) {
                val part = parts[i]
                if (part.length != 2) return null
                out[i] = part.toInt(16).toByte()
            }
            out
        }.getOrNull()
    }

    private fun extractFrames(stream: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var offset = 0
        while (offset + 8 <= stream.size) {
            if ((stream[offset].toInt() and 0xFF) != SOF) {
                offset++
                continue
            }
            // 同时兼容 5A 00 lenLo 00 (小端 16 位) 与 5A lenHi lenLo 00 (大端 16 位)，长度 <256 时等价。
            val b1 = stream[offset + 1].toInt() and 0xFF
            val b2 = stream[offset + 2].toInt() and 0xFF
            val b3 = stream[offset + 3].toInt() and 0xFF
            val payloadLen = if (b1 == 0 && b3 != 0) b2 or (b3 shl 8) else (b1 shl 8) or b2
            val frameSize = 5 + payloadLen
            if (frameSize < 8 || offset + frameSize > stream.size) {
                offset++
                continue
            }
            val candidate = stream.copyOfRange(offset, offset + frameSize)
            if (verifyCrc(candidate)) {
                out.add(candidate)
                offset += frameSize
            } else {
                offset++
            }
        }
        return out
    }
}
