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
}
