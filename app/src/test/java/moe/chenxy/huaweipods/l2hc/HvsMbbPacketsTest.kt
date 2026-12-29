package moe.chenxy.huaweipods.l2hc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HvsMbbPacketsTest {
    @Test
    fun buildsValidCrcFrames() {
        val on = HvsMbbPackets.imuReport(true)
        assertTrue(HvsMbbPackets.verifyCrc(on))
        assertEquals(0x2B, on[4].toInt() and 0xFF)
        assertEquals(0x58, on[5].toInt() and 0xFF)
        assertEquals(1, on[8].toInt() and 0xFF)

        val off = HvsMbbPackets.independentSpatialOff()
        assertTrue(HvsMbbPackets.verifyCrc(off))
        assertEquals(0xB4, off[5].toInt() and 0xFF)
        assertEquals(0x18, off[8].toInt() and 0xFF)
        assertEquals(0x00, off[11].toInt() and 0xFF)

        val sync = HvsMbbPackets.spatialStatusSync(2)
        assertTrue(HvsMbbPackets.verifyCrc(sync))
        assertEquals(0xA7, sync[5].toInt() and 0xFF)
        assertEquals(2, sync[8].toInt() and 0xFF)
    }

    @Test
    fun parsesImuFollowAckFromStreamWithNoise() {
        val ack = HvsMbbPackets.buildFrame(HvsMbbPackets.CMD_IMU_REPORT, byteArrayOf(0x02, 0x01, 0x00))
        val stream = byteArrayOf(0x01, 0x02, 0x5A, 0x00) + ack + byteArrayOf(0xFF.toByte())
        assertEquals(0, HvsMbbPackets.parseImuFollowAck(stream))

        val busy = HvsMbbPackets.buildFrame(HvsMbbPackets.CMD_IMU_REPORT, byteArrayOf(0x02, 0x01, 0x02))
        assertEquals(2, HvsMbbPackets.parseImuFollowAck(busy))
    }

    @Test
    fun parsesImuReportAndMapsQuaternion() {
        val tlv = ByteBuffer.allocate(2 + 4 + 2 + 16).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x01)
            put(0x04)
            putInt(42)
            put(0x02)
            put(0x10)
            putFloat(1.0f)
            putFloat(2.0f)
            putFloat(3.0f)
            putFloat(4.0f)
        }.array()
        val frame = HvsMbbPackets.buildFrame(HvsMbbPackets.CMD_IMU_DATA, tlv)
        val parsed = HvsMbbPackets.parseImuReport(frame)
        assertNotNull(parsed)
        assertEquals(42, parsed!!.order)
        assertFalse(parsed.isAbnormal)
        assertArrayEquals(floatArrayOf(1.0f, 3.0f, -4.0f, -2.0f), parsed.toHvsQuaternion(), 1e-6f)
    }

    @Test
    fun parsesMacAddressesStrictly() {
        assertArrayEquals(
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x11, 0x22, 0x33),
            HvsMbbPackets.macToBytes("AA:BB:CC:11:22:33"),
        )
        assertNull(HvsMbbPackets.macToBytes("AA:BB:CC"))
        assertNull(HvsMbbPackets.macToBytes("ZZ:BB:CC:11:22:33"))
    }
}
