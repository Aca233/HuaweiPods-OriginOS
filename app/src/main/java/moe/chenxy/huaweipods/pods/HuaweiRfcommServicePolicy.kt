package moe.chenxy.huaweipods.pods

import java.util.UUID

/** Ported from upstream 59d5fa8: audio and non-MBB vendor services do not accept Huawei AAM frames. */
internal object HuaweiRfcommServicePolicy {
    /** ByteDance/Doubao AI voice SPP service advertised on FreeClip 2 (scn:3) — not Huawei MBB. */
    internal val BYTEDANCE_AI_UUID: UUID =
        UUID.fromString("00101020-4c42-0065-636e-614465747942")

    private val audioServiceIds = setOf(0x1108, 0x110A, 0x110B, 0x110C, 0x110D, 0x110E, 0x110F,
        0x1112, 0x111E, 0x111F)

    private val excludedVendorUuids = setOf(
        BYTEDANCE_AI_UUID,
    )

    fun isControlCandidate(uuid: UUID): Boolean {
        if (uuid in excludedVendorUuids) return false
        val value = uuid.toString()
        if (!value.endsWith("-0000-1000-8000-00805f9b34fb") || !value.startsWith("0000")) return true
        val serviceId = value.substring(4, 8).toIntOrNull(16) ?: return true
        return serviceId !in audioServiceIds
    }

    fun isRawChannelFallbackLabel(label: String?): Boolean =
        label != null && (label.startsWith("secure-channel-") || label.startsWith("insecure-channel-"))

    fun companionRejectionLabels(label: String): Set<String> = when {
        label.startsWith("secure-") -> setOf(label, "insecure-" + label.removePrefix("secure-"))
        label.startsWith("insecure-") -> setOf(label, "secure-" + label.removePrefix("insecure-"))
        else -> setOf(label)
    }

    /**
     * Evict a cached RFCOMM socket whenever a response read returns non-MBB bytes (e.g. a non-Huawei
     * vendor RFCOMM channel such as ByteDance scn:3) or when an unverified raw-channel fallback
     * times out silently without any MBB frame.
     */
    fun shouldEvictRfcommSocket(
        socketLabel: String?,
        response: ByteArray,
        responseWindowMs: Long,
        socketVerifiedMbb: Boolean,
    ): Boolean {
        if (responseWindowMs <= 0L) return false
        if (response.isEmpty()) return !socketVerifiedMbb && isRawChannelFallbackLabel(socketLabel)
        return !HuaweiRfcommResponseParser.hasValidMbbFrame(response)
    }
}
