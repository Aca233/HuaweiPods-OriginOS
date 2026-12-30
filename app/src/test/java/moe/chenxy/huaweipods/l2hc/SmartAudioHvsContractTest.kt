package moe.chenxy.huaweipods.l2hc

import org.junit.Assert.*
import org.junit.Test

class SmartAudioHvsContractTest {
    @Test fun leaseRejectsStaleFutureAndZero() {
        assertFalse(SmartAudioHvsContract.fresh(0, 100))
        assertFalse(SmartAudioHvsContract.fresh(101, 100))
        assertFalse(SmartAudioHvsContract.fresh(1, 9000))
        assertTrue(SmartAudioHvsContract.fresh(1000, 9000))
    }
    @Test fun onlyFullMatchingDeviceAddressesAllowed() {
        assertTrue(SmartAudioHvsContract.matches("ab:cd:ef:01:23:45", "AB:CD:EF:01:23:45"))
        assertFalse(SmartAudioHvsContract.matches(null, null))
        assertFalse(SmartAudioHvsContract.matches("a", "a"))
        assertFalse(SmartAudioHvsContract.matches("AB:CD:EF:01:23:45", "AB:CD:EF:01:23:46"))
    }
    @Test fun onlySupportedModesAndFourUserRooms() {
        (-2..6).forEach { assertEquals(it in 0..2, SmartAudioHvsContract.validMode(it)) }
        (-2..6).forEach { assertEquals(it in 0..3, SmartAudioHvsContract.validRoom(it)) }
    }
    @Test fun fragmentedMbbFramesAndMultipleFramesArePreserved() {
        val a = HvsMbbPackets.imuReport(true); val b = HvsMbbPackets.spatialStatusSync(2)
        val p = HvsFrameStream()
        assertTrue(p.feed(a.copyOfRange(0, 3)).isEmpty())
        val out = p.feed(a.copyOfRange(3, a.size) + b)
        assertEquals(2, out.size); assertArrayEquals(a, out[0]); assertArrayEquals(b, out[1])
    }
    @Test fun corruptCrcNotRelayedAndParserResynchronizes() {
        val valid = HvsMbbPackets.imuReport(true)
        val invalid = valid.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        val frames = HvsFrameStream().feed(byteArrayOf(1,2,3) + invalid + valid)
        assertEquals(1, frames.size); assertArrayEquals(valid, frames[0])
    }
    @Test fun resetDropsPreviousSessionPartialFrame() {
        val a = HvsMbbPackets.imuReport(true); val p = HvsFrameStream()
        p.feed(a.copyOfRange(0, 5)); p.reset()
        assertTrue(p.feed(a.copyOfRange(5, a.size)).isEmpty())
        assertEquals(1, p.feed(a).size)
    }
    @Test fun rawImuOnlyWrapsExactTlvLayout() {
        val raw = byteArrayOf(0x2B,0x59,1,4,1,0,0,0,2,16) + ByteArray(16)
        val p = HvsFrameStream()
        assertTrue(p.feed(raw.copyOfRange(0, 10)).isEmpty())
        val out = p.feed(raw.copyOfRange(10, raw.size))
        assertEquals(1, out.size); assertTrue(HvsMbbPackets.verifyCrc(out[0]))
        assertEquals(1, HvsMbbPackets.parseImuReport(out[0])!!.order)
    }
    @Test fun oversizedChunkRejectedWithoutUnboundedBuffer() {
        val p = HvsFrameStream(); assertTrue(p.feed(ByteArray(8193)).isEmpty())
        assertEquals(1, p.feed(HvsMbbPackets.imuReport(true)).size)
    }
}
