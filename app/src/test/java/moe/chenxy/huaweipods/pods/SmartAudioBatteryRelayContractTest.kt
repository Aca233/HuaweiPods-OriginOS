package moe.chenxy.huaweipods.pods

import org.junit.Assert.*
import org.junit.Test

class SmartAudioBatteryRelayContractTest {
    private val mac = "AA:BB:CC:DD:EE:01"
    private fun accepts(sender: String? = SmartAudioBatteryRelayContract.SENDER_PACKAGE,
        address: String? = mac, active: String? = mac, connected: Boolean = true,
        observed: Long = 15_000, now: Long = 16_000, started: Long = 10_000, last: Long = 14_000,
    ) = SmartAudioBatteryRelayContract.shouldAccept(sender, address, active, connected,
        observed, now, started, last)

    @Test fun currentAddressBoundOfficialStateIsAccepted() { assertTrue(accepts()) }
    @Test fun addressComparisonIsCaseInsensitive() { assertTrue(accepts(address = mac.lowercase())) }
    @Test fun unknownSenderRejected() { assertFalse(accepts(sender = null)); assertFalse(accepts(sender = "evil.app")) }
    @Test fun generalBluetoothProcessCannotImpersonateOfficialState() { assertFalse(accepts(sender = "com.android.bluetooth")) }
    @Test fun wrongDeviceRejected() { assertFalse(accepts(address = "AA:BB:CC:DD:EE:02")) }
    @Test fun noActiveDeviceRejected() { assertFalse(accepts(active = null)) }
    @Test fun malformedMacRejected() { assertFalse(accepts(address = "bad", active = "bad")) }
    @Test fun disconnectedRouteCannotBeResurrected() { assertFalse(accepts(connected = false)) }
    @Test fun stalePriorSessionAndFutureEventsRejected() {
        assertFalse(accepts(observed = 1, last = 0, started = 0))
        assertFalse(accepts(observed = 9_999, last = 0))
        assertFalse(accepts(observed = 16_001))
        assertFalse(accepts(observed = 13_999))
    }
    @Test fun batteryWearAndAncOnly() {
        listOf(1 to 8, 1 to 0x27, 0x2B to 3, 0x2B to 0x25, 0x2B to 0x2A).forEach { (s,c) ->
            assertTrue(SmartAudioBatteryRelayContract.isStatePayload(byteArrayOf(s.toByte(),c.toByte(),1,1,0)))
        }
        assertFalse(SmartAudioBatteryRelayContract.isStatePayload(byteArrayOf(0x2B,4,1,1,0)))
        assertFalse(SmartAudioBatteryRelayContract.isStatePayload(byteArrayOf(1,0x20,1,1,0)))
    }
    @Test fun emptyTruncatedOversizedAndIncompleteTlvRejected() {
        listOf(byteArrayOf(), byteArrayOf(1,8), byteArrayOf(1,8,2,3,90),
            ByteArray(1025), byteArrayOf(1,8,1)).forEach {
            assertFalse(SmartAudioBatteryRelayContract.isStatePayload(it))
        }
    }
    @Test fun rawOfficialBatteryRoundTripsThroughExistingParser() {
        val payload = byteArrayOf(1,0x27,2,3,88,76,54,3,3,0,1,0)
        val framed = HuaweiRfcommResponseParser.wrapMbbAppData(payload)!!
        assertTrue(HuaweiRfcommResponseParser.hasValidMbbFrame(framed))
        val battery = HuaweiRfcommResponseParser.parseBattery(framed)!!
        assertEquals(88,battery.left!!.battery); assertEquals(76,battery.right!!.battery)
        assertEquals(54,battery.case!!.battery); assertTrue(battery.right!!.isCharging)
    }
    @Test fun unknownLevelsAreNeverClampedToFakeFullBattery() {
        val framed = HuaweiRfcommResponseParser.wrapMbbAppData(byteArrayOf(1,0x27,2,3,-1,76,-1))!!
        val battery = HuaweiRfcommResponseParser.parseBattery(framed)!!
        assertNull(battery.left); assertEquals(76,battery.right!!.battery); assertNull(battery.case)
    }
    @Test fun appDataWrapperRejectsInvalidSizesAndPreservesLargeLength() {
        assertNull(HuaweiRfcommResponseParser.wrapMbbAppData(byteArrayOf(1)))
        assertNull(HuaweiRfcommResponseParser.wrapMbbAppData(ByteArray(65535)))
        val framed = HuaweiRfcommResponseParser.wrapMbbAppData(ByteArray(300))!!
        assertEquals(0,framed[1].toInt()); assertEquals(45,framed[2].toInt() and 255)
        assertEquals(1,framed[3].toInt()); assertTrue(HuaweiRfcommResponseParser.hasValidMbbFrame(framed))
    }

    @Test fun officialArrayFallbackKeepsThreeIndependentValuesNotSimplifiedFourth() {
        val raw = SmartAudioBatteryRelayContract.batteryPayload(intArrayOf(80,75,62,75),intArrayOf(0,1,0,0))!!
        assertTrue(SmartAudioBatteryRelayContract.isStatePayload(raw))
        val battery = HuaweiRfcommResponseParser.parseBattery(HuaweiRfcommResponseParser.wrapMbbAppData(raw)!!)!!
        assertEquals(80,battery.left!!.battery); assertEquals(75,battery.right!!.battery)
        assertEquals(62,battery.case!!.battery); assertTrue(battery.right!!.isCharging)
    }
    @Test fun unknownArrayLevelsStayUnknownAndUnknownChargingIsNotSet() {
        assertNull(SmartAudioBatteryRelayContract.batteryPayload(intArrayOf(-1,255),null))
        val raw = SmartAudioBatteryRelayContract.batteryPayload(intArrayOf(-1,75,255),intArrayOf(-1,-1,-1))!!
        val battery = HuaweiRfcommResponseParser.parseBattery(HuaweiRfcommResponseParser.wrapMbbAppData(raw)!!)!!
        assertNull(battery.left); assertNull(battery.case); assertFalse(battery.right!!.isCharging)
    }
}
