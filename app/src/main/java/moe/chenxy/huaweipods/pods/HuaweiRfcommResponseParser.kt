package moe.chenxy.huaweipods.pods

import moe.chenxy.huaweipods.utils.miuiStrongToast.data.BatteryParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.PodParams
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.normalizedEarbudAvailability

internal data class HuaweiInEarStatus(
    val wornCount: Int,
    val fromLive2B25: Boolean,
) {
    val inEar: Boolean
        get() = wornCount > 0
}

internal object HuaweiRfcommResponseParser {
    private const val HEADER_SIZE = 5
    private const val CHECKSUM_SIZE = 2
    private const val BATTERY_SERVICE = 0x01
    private val BATTERY_COMMANDS = setOf(0x08, 0x27)
    private const val BATTERY_LEVELS = 0x02
    private const val CHARGING_STATES = 0x03
    private const val EARBUD_CONNECTION_STATES = 0x05
    private const val ANC_SERVICE = 0x2B
    private const val ANC_STATE_COMMAND = 0x2A
    private const val ANC_STATE = 0x01
    private const val GESTURE_SERVICE = 0x01
    private const val DOUBLE_TAP_STATE_COMMAND = 0x20
    private const val TRIPLE_TAP_STATE_COMMAND = 0x26
    private const val SWIPE_SERVICE = 0x2B
    private const val SWIPE_STATE_COMMAND = 0x1F
    private const val LONG_PRESS_SERVICE = 0x2B
    private const val LONG_PRESS_STATE_COMMAND = 0x17
    private const val IN_EAR_SERVICE = 0x2B
    private const val IN_EAR_COMMAND = 0x03
    private val IN_EAR_FIELDS = listOf(0x08, 0x09)
    private const val LIVE_IN_EAR_COMMAND = 0x25
    private const val LIVE_IN_EAR_FIRST = 0x01
    private const val LIVE_IN_EAR_SECOND = 0x02
    private const val LEFT_GESTURE = 0x01
    private const val RIGHT_GESTURE = 0x02

    /** Returns true if [stream] contains at least one Huawei MBB (`0x5A 0x00`) frame passing CRC16-XMODEM. */
    fun hasValidMbbFrame(stream: ByteArray): Boolean = verifiedFrames(stream).any()

    /**
     * Wraps a raw SmartAudio MBB `appData` buffer (`[serviceId, commandId, TLV...]`) into a
     * locally framed Huawei MBB packet (the official transport has already decoded the input) so every parser in this object can decode it directly.
     */
    fun wrapMbbAppData(appData: ByteArray): ByteArray? {
        if (appData.size < 2 || appData.size > 0xFFFE) return null
        val payloadLength = appData.size + 1
        val body = ByteArray(4 + appData.size)
        body[0] = 0x5A
        body[1] = 0x00
        body[2] = (payloadLength and 0xFF).toByte()
        body[3] = ((payloadLength ushr 8) and 0xFF).toByte()
        appData.copyInto(body, destinationOffset = 4)
        val crc = body.crc16Xmodem()
        return body + byteArrayOf(((crc ushr 8) and 0xFF).toByte(), (crc and 0xFF).toByte())
    }

    fun parseBattery(
        stream: ByteArray,
        includeCase: Boolean = true,
        useReportedEarbudAvailability: Boolean = false,
    ): BatteryParams? {
        var latestBattery: BatteryParams? = null
        frames(stream).forEach { frame ->
            if (frame.u8(4) != BATTERY_SERVICE || frame.u8(5) !in BATTERY_COMMANDS) return@forEach
            val fields = parseFields(frame, start = 6, endExclusive = frame.size - CHECKSUM_SIZE)
            val levels = fields[BATTERY_LEVELS] ?: return@forEach
            if (levels.size < 2) return@forEach
            val charging = fields[CHARGING_STATES] ?: byteArrayOf()
            val reportedStates = fields[EARBUD_CONNECTION_STATES]
                .takeIf { useReportedEarbudAvailability }
            val parsed = BatteryParams(
                left = levels.podAt(
                    index = 0,
                    charging = charging,
                    reportedConnected = reportedStates?.reportedConnectedAt(0),
                ),
                right = levels.podAt(
                    index = 1,
                    charging = charging,
                    reportedConnected = reportedStates?.reportedConnectedAt(1),
                ),
                case = levels.podAt(
                    index = 2,
                    charging = charging,
                    inferAvailabilityFromBattery = false,
                ).takeIf { includeCase },
            )
            latestBattery = if (reportedStates == null) {
                parsed.normalizedEarbudAvailability()
            } else {
                parsed
            }
        }
        return latestBattery
    }

    fun parseAncState(stream: ByteArray): HuaweiAncState? {
        var latestState: HuaweiAncState? = null
        frames(stream).forEach { frame ->
            if (frame.u8(4) != ANC_SERVICE || frame.u8(5) != ANC_STATE_COMMAND) return@forEach
            val fields = parseFields(frame, start = 6, endExclusive = frame.size - CHECKSUM_SIZE)
            val state = fields[ANC_STATE]?.takeIf { it.size == 2 } ?: return@forEach
            val mode = when (state.u8(1)) {
                0x00 -> NoiseControlMode.OFF
                0x01 -> NoiseControlMode.NOISE_CANCELLATION
                0x02 -> NoiseControlMode.TRANSPARENCY
                else -> return@forEach
            }
            latestState = HuaweiAncState(
                mode = mode,
                subMode = state.u8(0).takeUnless { mode == NoiseControlMode.OFF },
            )
        }
        return latestState
    }

    /**
     * 耳机主动上报的入耳状态（服务 2B、命令 03，字段 08 或 09 为单字节，1 表示佩戴中）。
     * 协议只给出整体是否入耳，不区分左右耳；与 OpenFreebuds 的 tws_in_ear 处理一致。
     */
    fun parseInEarState(stream: ByteArray): Boolean? {
        var latestState: Boolean? = null
        frames(stream).forEach { frame ->
            if (frame.u8(4) != IN_EAR_SERVICE || frame.u8(5) != IN_EAR_COMMAND) return@forEach
            val fields = parseFields(frame, start = 6, endExclusive = frame.size - CHECKSUM_SIZE)
            val value = IN_EAR_FIELDS.firstNotNullOfOrNull { fields[it]?.singleOrNull() }
                ?: return@forEach
            when (value.toInt() and 0xFF) {
                0 -> latestState = false
                1 -> latestState = true
                // Unknown values are not evidence that the earbuds were removed.
            }
        }
        return latestState
    }

    /**
     * 实时双逻辑耳入耳状态（服务 2B、命令 25，字段 01/02 为单字节 0/1，严格校验 CRC16-XMODEM）。
     * FreeClip 2 等支持左右自适应的耳机 01/02 会动态互换，因此只相加得到 0/1/2 只佩戴数量。
     */
    fun parseLiveInEarStatus(stream: ByteArray): HuaweiInEarStatus? {
        var latestStatus: HuaweiInEarStatus? = null
        verifiedFrames(stream).forEach { frame ->
            if (frame.u8(4) != IN_EAR_SERVICE || frame.u8(5) != LIVE_IN_EAR_COMMAND) return@forEach
            val fields = parseFieldsStrict(frame, start = 6, endExclusive = frame.size - CHECKSUM_SIZE)
                ?: return@forEach
            val firstRaw = fields[LIVE_IN_EAR_FIRST]
            val secondRaw = fields[LIVE_IN_EAR_SECOND]
            if (firstRaw == null && secondRaw == null) return@forEach
            val first = if (firstRaw != null) {
                firstRaw.singleOrNull()?.toInt()?.and(0xFF)?.takeIf { it in 0..1 } ?: return@forEach
            } else {
                0
            }
            val second = if (secondRaw != null) {
                secondRaw.singleOrNull()?.toInt()?.and(0xFF)?.takeIf { it in 0..1 } ?: return@forEach
            } else {
                0
            }
            latestStatus = HuaweiInEarStatus(
                wornCount = first + second,
                fromLive2B25 = true,
            )
        }
        return latestStatus
    }

    /** 兼容仍使用广播整数状态的系统 Hook。 */
    fun parseAncStatus(
        stream: ByteArray,
        distinguishTransparency: Boolean = false,
    ): Int? {
        val mode = parseAncState(stream)?.mode ?: return null
        return when {
            mode == NoiseControlMode.TRANSPARENCY && !distinguishTransparency ->
                NoiseControlMode.OFF.broadcastStatus
            else -> mode.broadcastStatus
        }
    }

    fun parseDoubleTapState(
        stream: ByteArray,
        route: HuaweiDeviceRoute,
    ): HuaweiTapState? = parseTapState(
        stream = stream,
        route = route,
        kind = HuaweiGestureKind.DOUBLE_TAP,
        command = DOUBLE_TAP_STATE_COMMAND,
    )

    fun parseTripleTapState(
        stream: ByteArray,
        route: HuaweiDeviceRoute,
    ): HuaweiTapState? = parseTapState(
        stream = stream,
        route = route,
        kind = HuaweiGestureKind.TRIPLE_TAP,
        command = TRIPLE_TAP_STATE_COMMAND,
    )

    fun parseSwipeState(
        stream: ByteArray,
        route: HuaweiDeviceRoute = HuaweiDeviceRoute.HUAWEI_FREECLIP2,
    ): HuaweiSwipeState? {
        var latestState: HuaweiSwipeState? = null
        frames(stream).forEach { frame ->
            if (frame.u8(4) != SWIPE_SERVICE || frame.u8(5) != SWIPE_STATE_COMMAND) return@forEach
            val fields = parseFields(frame, start = 6, endExclusive = frame.size - CHECKSUM_SIZE)
            val leftValue = fields[LEFT_GESTURE]?.singleOrNull()?.toInt()?.and(0xFF) ?: return@forEach
            val rightValue = fields[RIGHT_GESTURE]?.singleOrNull()?.toInt()?.and(0xFF) ?: return@forEach
            val left = HuaweiSwipeAction.fromProtocolValue(route, leftValue) ?: return@forEach
            val right = HuaweiSwipeAction.fromProtocolValue(route, rightValue) ?: return@forEach
            latestState = HuaweiSwipeState(left = left, right = right)
        }
        return latestState
    }

    fun parseGestureState(
        stream: ByteArray,
        route: HuaweiDeviceRoute,
    ): HuaweiGestureState = HuaweiGestureState(
        doubleTap = parseDoubleTapState(stream, route),
        tripleTap = parseTripleTapState(stream, route),
        swipe = parseSwipeState(stream, route),
        longPress = parseLongPressState(stream, route),
    )

    fun parseLongPressState(
        stream: ByteArray,
        route: HuaweiDeviceRoute,
    ): HuaweiLongPressState? {
        var latestState: HuaweiLongPressState? = null
        frames(stream).forEach { frame ->
            if (frame.u8(4) != LONG_PRESS_SERVICE || frame.u8(5) != LONG_PRESS_STATE_COMMAND) return@forEach
            val fields = parseFields(frame, start = 6, endExclusive = frame.size - CHECKSUM_SIZE)
            val leftValue = fields[LEFT_GESTURE]?.singleOrNull()?.toInt()?.and(0xFF) ?: return@forEach
            val rightValue = fields[RIGHT_GESTURE]?.singleOrNull()?.toInt()?.and(0xFF) ?: return@forEach
            val left = FreeBudsPro3LongPressAction.fromProtocolValue(route, leftValue) ?: return@forEach
            val right = FreeBudsPro3LongPressAction.fromProtocolValue(route, rightValue) ?: return@forEach
            latestState = HuaweiLongPressState(left = left, right = right)
        }
        return latestState
    }

    private fun parseTapState(
        stream: ByteArray,
        route: HuaweiDeviceRoute,
        kind: HuaweiGestureKind,
        command: Int,
    ): HuaweiTapState? {
        var latestState: HuaweiTapState? = null
        frames(stream).forEach { frame ->
            if (frame.u8(4) != GESTURE_SERVICE || frame.u8(5) != command) return@forEach
            val fields = parseFields(frame, start = 6, endExclusive = frame.size - CHECKSUM_SIZE)
            val leftValue = fields[LEFT_GESTURE]?.singleOrNull()?.toInt()?.and(0xFF) ?: return@forEach
            val rightValue = fields[RIGHT_GESTURE]?.singleOrNull()?.toInt()?.and(0xFF) ?: return@forEach
            val left = HuaweiTapAction.fromProtocolValue(route, kind, leftValue) ?: return@forEach
            val right = HuaweiTapAction.fromProtocolValue(route, kind, rightValue) ?: return@forEach
            latestState = HuaweiTapState(left = left, right = right)
        }
        return latestState
    }

    private fun frames(stream: ByteArray): Sequence<ByteArray> = sequence {
        var offset = 0
        while (offset + HEADER_SIZE <= stream.size) {
            if (stream.u8(offset) != 0x5A || stream.u8(offset + 1) != 0x00) {
                offset++
                continue
            }
            val payloadLength = stream.u8(offset + 2) or (stream.u8(offset + 3) shl 8)
            val frameSize = HEADER_SIZE + payloadLength
            if (frameSize <= HEADER_SIZE || offset + frameSize > stream.size) {
                offset++
                continue
            }
            yield(stream.copyOfRange(offset, offset + frameSize))
            offset += frameSize
        }
    }

    private fun verifiedFrames(stream: ByteArray): Sequence<ByteArray> = sequence {
        var offset = 0
        while (offset + HEADER_SIZE <= stream.size) {
            if (stream.u8(offset) != 0x5A || stream.u8(offset + 1) != 0x00) {
                offset++
                continue
            }
            val payloadLength = stream.u8(offset + 2) or (stream.u8(offset + 3) shl 8)
            val frameSize = HEADER_SIZE + payloadLength
            if (frameSize < HEADER_SIZE + CHECKSUM_SIZE || offset + frameSize > stream.size) {
                offset++
                continue
            }
            val frame = stream.copyOfRange(offset, offset + frameSize)
            if (frame.hasValidCrc16Xmodem()) {
                yield(frame)
                offset += frameSize
            } else {
                offset++
            }
        }
    }

    private fun ByteArray.hasValidCrc16Xmodem(): Boolean {
        if (size < HEADER_SIZE + CHECKSUM_SIZE) return false
        val crc = copyOf(size - CHECKSUM_SIZE).crc16Xmodem()
        return u8(size - 2) == (crc shr 8) && u8(size - 1) == (crc and 0xFF)
    }

    private fun ByteArray.crc16Xmodem(): Int {
        var crc = 0
        for (index in indices) {
            crc = crc xor (u8(index) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) (crc shl 1) xor 0x1021 else crc shl 1
                crc = crc and 0xFFFF
            }
        }
        return crc
    }

    private fun parseFieldsStrict(
        frame: ByteArray,
        start: Int,
        endExclusive: Int,
    ): Map<Int, ByteArray>? {
        val fields = linkedMapOf<Int, ByteArray>()
        var offset = start
        while (offset < endExclusive) {
            if (offset + 2 > endExclusive) return null
            val type = frame.u8(offset)
            val length = frame.u8(offset + 1)
            val valueStart = offset + 2
            val valueEnd = valueStart + length
            if (valueEnd > endExclusive) return null
            if (fields.put(type, frame.copyOfRange(valueStart, valueEnd)) != null) return null
            offset = valueEnd
        }
        return if (offset == endExclusive) fields else null
    }

    private fun parseFields(
        frame: ByteArray,
        start: Int,
        endExclusive: Int,
    ): Map<Int, ByteArray> {
        val fields = linkedMapOf<Int, ByteArray>()
        var offset = start
        while (offset + 2 <= endExclusive) {
            val type = frame.u8(offset)
            val length = frame.u8(offset + 1)
            val valueStart = offset + 2
            val valueEnd = valueStart + length
            if (valueEnd > endExclusive) break
            fields[type] = frame.copyOfRange(valueStart, valueEnd)
            offset = valueEnd
        }
        return fields
    }

    private fun ByteArray.podAt(
        index: Int,
        charging: ByteArray,
        reportedConnected: Boolean? = null,
        inferAvailabilityFromBattery: Boolean = true,
    ): PodParams? {
        val level = getOrNull(index)?.toInt()?.and(0xFF)?.takeIf { it in 0..100 } ?: return null
        val chargingValue = charging.getOrNull(index)?.toInt()?.and(0xFF) ?: 0
        val isConnected = reportedConnected
            ?: if (inferAvailabilityFromBattery) level > 0 else true
        return PodParams(
            battery = level,
            isCharging = isConnected && chargingValue != 0,
            isConnected = isConnected,
            rawStatus = chargingValue,
        )
    }

    /** Pro 5 抓包里的 0x05 字段：0 为已出盒，1 为已收纳入盒。 */
    private fun ByteArray.reportedConnectedAt(index: Int): Boolean? =
        when (getOrNull(index)?.toInt()?.and(0xFF)) {
            0 -> true
            1 -> false
            else -> null
        }

    private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF
}
