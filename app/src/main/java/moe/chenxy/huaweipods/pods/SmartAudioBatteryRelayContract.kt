package moe.chenxy.huaweipods.pods

/** Only already-decoded, state-only MBB packets from the official SmartAudio process. */
internal object SmartAudioBatteryRelayContract {
    const val ACTION = "io.github.artifical0.huaweipods.coloros.action.SMART_AUDIO_BATTERY_RELAY"
    const val EXTRA_ADDRESS = "address"
    const val EXTRA_APP_DATA = "mbb_app_data"
    const val EXTRA_OBSERVED_AT = "observed_at"
    const val SENDER_PACKAGE = "com.huawei.smartaudio"
    const val RECEIVER_PACKAGE = "com.android.bluetooth"
    const val MAX_PAYLOAD_BYTES = 1024
    const val MAX_AGE_MS = 10_000L

    fun isStatePayload(data: ByteArray): Boolean {
        if (data.size !in 4..MAX_PAYLOAD_BYTES) return false
        var offset = 2
        while (offset < data.size) {
            if (offset + 2 > data.size) return false
            val length = data[offset + 1].toInt() and 255
            offset += 2 + length
            if (offset > data.size) return false
        }
        val service = data[0].toInt() and 255
        val command = data[1].toInt() and 255
        return (service == 1 && command in setOf(0x08, 0x27)) ||
            (service == 0x2B && command in setOf(0x03, 0x25, 0x2A))
    }

    /** Official arrays are left/right/case; optional fourth entry is its simplified aggregate. */
    fun batteryPayload(levels: IntArray, charging: IntArray?): ByteArray? {
        if (levels.size < 2 || levels.take(3).none { it in 0..100 }) return null
        val count = minOf(levels.size, 3)
        val data = mutableListOf<Byte>(1, 0x27, 2, count.toByte())
        levels.take(count).forEach { data += if (it in 0..100) it.toByte() else 0xFF.toByte() }
        if (charging != null && charging.size >= count && charging.take(count).all { it in 0..1 }) {
            data += 3.toByte()
            data += count.toByte()
            charging.take(count).forEach { data += it.toByte() }
        }
        return data.toByteArray()
    }

    fun shouldAccept(
        sender: String?, address: String?, activeAddress: String?, connected: Boolean,
        observedAt: Long, now: Long, sessionStartedAt: Long, lastObservedAt: Long,
    ): Boolean = sender == SENDER_PACKAGE && connected &&
        address != null && activeAddress != null &&
        address.matches(Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) &&
        address.equals(activeAddress, ignoreCase = true) &&
        observedAt > 0L && observedAt <= now && now - observedAt <= MAX_AGE_MS &&
        observedAt >= sessionStartedAt && observedAt >= lastObservedAt
}
