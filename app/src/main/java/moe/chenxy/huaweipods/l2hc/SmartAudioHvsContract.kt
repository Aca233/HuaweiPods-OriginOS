package moe.chenxy.huaweipods.l2hc

/** Private, address/epoch-bound IPC. Every receiver also authenticates Android's sending package. */
internal object SmartAudioHvsContract {
    const val BT = "com.android.bluetooth"
    const val APP = "com.huawei.smartaudio"
    private const val PREFIX = "io.github.artifical0.huaweipods.coloros.hvs."
    const val QUERY = PREFIX + "query"
    const val CONTROL = PREFIX + "control"
    const val STATUS = PREFIX + "status"
    const val LINK = PREFIX + "link"
    const val TX = PREFIX + "tx"
    const val RESULT = PREFIX + "result"
    const val RX = PREFIX + "rx"
    const val LEASE_MS = 8_000L
    fun address(value: String?): String? = value?.uppercase()?.takeIf {
        it.matches(Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}"))
    }
    fun fresh(at: Long, now: Long): Boolean = at > 0 && at <= now && now - at <= LEASE_MS
    fun matches(a: String?, b: String?): Boolean = address(a)?.let { it == address(b) } == true
    fun validMode(mode: Int) = mode in 0..2
    fun validRoom(room: Int) = room in 0..3
}

/** Bounded streaming splitter; accepts CRC-checked MBB plus the actual 26-byte raw IMU format. */
internal class HvsFrameStream {
    private var pending = byteArrayOf()
    @Synchronized fun reset() { pending = byteArrayOf() }
    @Synchronized fun feed(chunk: ByteArray): List<ByteArray> {
        if (chunk.isEmpty() || chunk.size > 8192) return emptyList()
        val data = pending + chunk
        val out = mutableListOf<ByteArray>()
        var i = 0
        while (i < data.size) {
            if (i + 4 <= data.size && data[i] == 0x2B.toByte() && data[i+1] == 0x59.toByte() &&
                data[i+2] == 1.toByte() && data[i+3] == 4.toByte()) {
                if (i + 26 > data.size) break
                if (data[i+8] == 2.toByte() && data[i+9] == 16.toByte()) {
                    out += HvsMbbPackets.buildFrame(0x59, data.copyOfRange(i+2, i+26)); i += 26; continue
                }
            }
            if (data[i] != 0x5A.toByte()) { i++; continue }
            if (i + 3 > data.size) break
            val size = (((data[i+1].toInt() and 255) shl 8) or (data[i+2].toInt() and 255)) + 5
            if (size !in 8..8192) { i++; continue }
            if (i + size > data.size) break
            val frame = data.copyOfRange(i, i+size)
            if (HvsMbbPackets.verifyCrc(frame)) { out += frame; i += size } else i++
        }
        pending = data.copyOfRange(i, data.size).takeIf { it.size <= 8192 } ?: byteArrayOf()
        return out
    }
}
