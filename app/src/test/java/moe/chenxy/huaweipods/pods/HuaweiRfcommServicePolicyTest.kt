package moe.chenxy.huaweipods.pods

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class HuaweiRfcommServicePolicyTest {
    private fun standard(id: Int): UUID = UUID.fromString("%08x-0000-1000-8000-00805f9b34fb".format(id))

    @Test fun audioAndRemoteControlServicesAreNeverHuaweiControlCandidates() {
        listOf(0x1108, 0x110A, 0x110B, 0x110C, 0x110D, 0x110E, 0x110F, 0x1112, 0x111E, 0x111F)
            .forEach { assertFalse(it.toString(16), HuaweiRfcommServicePolicy.isControlCandidate(standard(it))) }
    }

    @Test fun serialPortServiceRemainsAvailable() {
        assertTrue(HuaweiRfcommServicePolicy.isControlCandidate(standard(0x1101)))
    }

    @Test fun unknownStandardServicesAreNotBlockedByGuessing() {
        assertTrue(HuaweiRfcommServicePolicy.isControlCandidate(standard(0xFE01)))
    }

    @Test fun vendorServicesWithSimilarAudioPrefixRemainAvailable() {
        assertTrue(HuaweiRfcommServicePolicy.isControlCandidate(UUID.fromString("0000111e-1234-1000-8000-00805f9b34fb")))
        assertTrue(HuaweiRfcommServicePolicy.isControlCandidate(UUID.fromString("f000111e-0000-1000-8000-00805f9b34fb")))
    }

    @Test fun filteringPreservesOriginalControlCandidateOrder() {
        val spp = standard(0x1101)
        val vendor = UUID.fromString("0000fe01-1234-1000-8000-00805f9b34fb")
        assertEquals(listOf(spp, vendor), listOf(standard(0x111E), spp, standard(0x110B), vendor)
            .filter(HuaweiRfcommServicePolicy::isControlCandidate))
    }

    @Test fun byteDanceAiIsNeverHuaweiControl() {
        assertFalse(HuaweiRfcommServicePolicy.isControlCandidate(HuaweiRfcommServicePolicy.BYTEDANCE_AI_UUID))
    }
    @Test fun invalidResponseEvictsEvenPreviouslyVerifiedSocket() {
        assertTrue(HuaweiRfcommServicePolicy.shouldEvictRfcommSocket("secure-spp", byteArrayOf(1,2,3),1000,true))
    }
    @Test fun noReadWindowDoesNotEvictWriteOnlySocket() {
        assertFalse(HuaweiRfcommServicePolicy.shouldEvictRfcommSocket("secure-channel-3", byteArrayOf(1),0,false))
    }
    @Test fun silentVerifiedSocketAndKnownSppAreKept() {
        assertFalse(HuaweiRfcommServicePolicy.shouldEvictRfcommSocket("secure-channel-1",byteArrayOf(),1000,true))
        assertFalse(HuaweiRfcommServicePolicy.shouldEvictRfcommSocket("secure-spp",byteArrayOf(),1000,false))
    }
    @Test fun silentUnverifiedRawFallbackIsEvicted() {
        assertTrue(HuaweiRfcommServicePolicy.shouldEvictRfcommSocket("insecure-channel-3",byteArrayOf(),1000,false))
    }
    @Test fun validResponseRetainsTransport() {
        val frame = HuaweiRfcommResponseParser.wrapMbbAppData(byteArrayOf(1,0x27,2,3,80,75,50))!!
        assertFalse(HuaweiRfcommServicePolicy.shouldEvictRfcommSocket("secure-spp",frame,1000,false))
    }
    @Test fun rejectionPairsSecureAndInsecureChannelOnly() {
        assertEquals(setOf("secure-channel-3","insecure-channel-3"),
            HuaweiRfcommServicePolicy.companionRejectionLabels("secure-channel-3"))
        assertFalse(HuaweiRfcommServicePolicy.isRawChannelFallbackLabel("secure-spp-test"))
    }
}
