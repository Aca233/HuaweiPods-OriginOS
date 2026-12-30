package moe.chenxy.huaweipods.l2hc

import org.junit.Assert.*
import org.junit.Test

class SmartAudioSppLeaseTest {
    private val mac = "AA:BB:CC:DD:EE:FF"
    @Test fun connectingReservesChannelWithoutPretendingReady() {
        val s = SmartAudioSppLease()
        assertTrue(s.observe(mac, "one", 1000, 1000, false, true))
        assertTrue(s.reserved(mac, 1000)); assertFalse(s.available(mac, 1000))
    }
    @Test fun realReadyMakesTransportUsable() {
        val s = SmartAudioSppLease(); s.observe(mac, "one", 1000, 1000, true, false)
        assertTrue(s.reserved(mac, 1000)); assertTrue(s.available(mac, 1000))
    }
    @Test fun failedConnectionStillYieldsWhileOfficialRetries() {
        val s = SmartAudioSppLease(); s.observe(mac, "one", 1000, 1000, true, true)
        s.observe(mac, "one", 2000, 2000, false, true)
        assertTrue(s.reserved(mac, 2000)); assertFalse(s.available(mac, 2000))
    }
    @Test fun explicitDisconnectReleasesChannel() {
        val s = SmartAudioSppLease(); s.observe(mac, "one", 1000, 1000, true, true)
        s.observe(mac, "one", 2000, 2000, false, false)
        assertFalse(s.reserved(mac, 2000)); assertFalse(s.available(mac, 2000))
    }
    @Test fun deadAppExpiresOwnershipAndAllowsFallback() {
        val s = SmartAudioSppLease(); s.observe(mac, "one", 1000, 1000, true, true)
        assertTrue(s.reserved(mac, 9000)); assertFalse(s.reserved(mac, 9001)); assertFalse(s.available(mac, 9001))
    }
    @Test fun anotherDeviceDoesNotInheritClaim() {
        val s = SmartAudioSppLease(); s.observe(mac, "one", 1000, 1000, true, true)
        assertFalse(s.reserved("AA:BB:CC:DD:EE:FE", 1000)); assertFalse(s.available(null, 1000))
    }
    @Test fun staleOrFutureHeartbeatCannotOverwriteCurrentEpoch() {
        val s = SmartAudioSppLease(); s.observe(mac, "two", 2000, 2000, true, true)
        assertFalse(s.observe(mac, "one", 1000, 2000, false, false))
        assertFalse(s.observe(mac, "three", 3000, 2000, false, false))
        assertFalse(s.observe(mac, "one", 2000, 2000, false, false))
        assertEquals("two", s.epoch); assertTrue(s.available(mac, 2000))
    }
    @Test fun malformedClaimIsIgnored() {
        val s = SmartAudioSppLease()
        assertFalse(s.observe("not-a-mac", "one", 1000, 1000, true, true))
        assertFalse(s.observe(mac, "", 1000, 1000, true, true))
        assertFalse(s.observe(mac, "a".repeat(65), 1000, 1000, true, true))
        assertFalse(s.reserved(mac, 1000))
    }
    @Test fun reloadClearsEverything() {
        val s = SmartAudioSppLease(); s.observe(mac, "one", 1000, 1000, true, true); s.clear()
        assertNull(s.epoch); assertFalse(s.reserved(mac, 1000)); assertFalse(s.available(mac, 1000))
    }

    @Test fun repeatedUnreadyHeartbeatsCannotExtendPreReadyCap() {
        val s = SmartAudioSppLease()
        assertTrue(s.observe(mac, "one", 1_000, 1_000, false, true))
        assertTrue(s.reserved(mac, 4_000))
        assertTrue(s.observe(mac, "one", 4_000, 4_000, false, true))
        assertTrue(s.reserved(mac, 7_000))
        assertTrue(s.observe(mac, "one", 7_000, 7_000, false, true))
        assertTrue(s.reserved(mac, 11_000))
        // Even if a fresh unready heartbeat arrives at 10s, total unready cap (10s since 1_000) expires at 11_001.
        assertTrue(s.observe(mac, "one", 10_000, 10_000, false, true))
        assertFalse(s.reserved(mac, 11_001))
        assertFalse(s.available(mac, 11_001))
    }

    @Test fun becomingReadyBeforeCapKeepsLeaseAliveIndefinitelyAcrossHeartbeats() {
        val s = SmartAudioSppLease()
        assertTrue(s.observe(mac, "one", 1_000, 1_000, false, true))
        assertTrue(s.observe(mac, "one", 5_000, 5_000, true, true))
        assertTrue(s.observe(mac, "one", 15_000, 15_000, true, true))
        assertTrue(s.reserved(mac, 20_000))
        assertTrue(s.available(mac, 20_000))
    }

    @Test fun preReadyPolicyClearsImmediatelyOnBrokenSppAndExpiresWithoutHeartbeatExtension() {
        val deadline = moe.chenxy.huaweipods.hook.SmartAudioPreReadyReservationPolicy.onConnectRequested(1_000L)
        assertEquals(9_000L, deadline)
        assertTrue(moe.chenxy.huaweipods.hook.SmartAudioPreReadyReservationPolicy.isWanted(false, deadline, 4_000L))
        assertTrue(moe.chenxy.huaweipods.hook.SmartAudioPreReadyReservationPolicy.isWanted(false, deadline, 8_999L))
        // Timeout expires cleanly at deadline without being extended by heartbeats.
        assertFalse(moe.chenxy.huaweipods.hook.SmartAudioPreReadyReservationPolicy.isWanted(false, deadline, 9_000L))
        // r0(0) / broken(SPP) clears reservation immediately so direct 0x1101 fallback resumes right away.
        val cleared = moe.chenxy.huaweipods.hook.SmartAudioPreReadyReservationPolicy.onStateChanged(0, 4_000L)
        assertEquals(0L, cleared)
        assertFalse(moe.chenxy.huaweipods.hook.SmartAudioPreReadyReservationPolicy.isWanted(false, cleared, 4_000L))
        // Connecting state (r0 > 0) refreshes bounded deadline, and ready=true stays wanted regardless.
        val refreshed = moe.chenxy.huaweipods.hook.SmartAudioPreReadyReservationPolicy.onStateChanged(2, 4_000L)
        assertEquals(12_000L, refreshed)
        assertTrue(moe.chenxy.huaweipods.hook.SmartAudioPreReadyReservationPolicy.isWanted(false, refreshed, 11_999L))
        assertTrue(moe.chenxy.huaweipods.hook.SmartAudioPreReadyReservationPolicy.isWanted(true, 0L, 50_000L))
    }
}
