package moe.chenxy.huaweipods.l2hc

import moe.chenxy.huaweipods.hook.SmartAudioFreeClip2BridgeHook
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginOsL2hcIntegrationTest {

    @Test
    fun `matchesRaw handles MTK slot 5 and rejects real LC3`() {
        val mtkIdx = L2hcConstants.CODEC_INDEX_ORIGINOS_MTK
        assertTrue(L2hcConstants.matchesRaw(mtkIdx, L2hcConstants.CODEC_ID, "L2HC", mtkIdx))
        assertTrue(
            L2hcConstants.matchesRaw(
                mtkIdx,
                L2hcConstants.CODEC_ID and 0xFFFFFFFFL,
                "L2HC",
                mtkIdx,
            ),
        )
        assertTrue(
            L2hcConstants.matchesRaw(
                mtkIdx,
                L2hcConstants.AUDIO_SW_ROUTING_CODEC_ID,
                "L2HC",
                mtkIdx,
            ),
        )
        assertTrue(L2hcConstants.matchesRaw(mtkIdx, 0L, null, mtkIdx))

        // Must reject real LC3 on slot 5, genuine Opus on slot 6, and AAC on slot 1.
        assertFalse(L2hcConstants.matchesRaw(mtkIdx, 0x00000002L, "LC3", mtkIdx))
        assertFalse(
            L2hcConstants.matchesRaw(
                6,
                L2hcConstants.AUDIO_SW_ROUTING_CODEC_ID,
                "Opus",
                mtkIdx,
            ),
        )
        assertFalse(L2hcConstants.matchesRaw(1, 0x00000001L, "AAC", mtkIdx))
    }

    @Test
    fun `matchesRaw preserves ColorOS slot 17 behavior`() {
        val colorIdx = L2hcConstants.CODEC_INDEX
        assertTrue(L2hcConstants.matchesRaw(colorIdx, L2hcConstants.CODEC_ID, "L2HC", colorIdx))
        assertTrue(
            L2hcConstants.matchesRaw(
                colorIdx,
                L2hcConstants.AUDIO_SW_ROUTING_CODEC_ID,
                "L2HC",
                colorIdx,
            ),
        )
        assertTrue(L2hcConstants.matchesRaw(colorIdx, 0L, null, colorIdx))
        assertFalse(L2hcConstants.matchesRaw(5, 0x00000002L, "LC3", colorIdx))
    }

    @Test
    fun `L2hcHidGuard resolves mInputDevices by name on vivo 3-Map HidHostService`() {
        class FakeVivoHidHostService {
            @Suppress("unused")
            val mHidHostConnectTimes: MutableMap<Any, Any> = mutableMapOf()

            @Suppress("unused")
            val mRetryMap: MutableMap<Any, Any> = mutableMapOf()

            @Suppress("unused")
            val mInputDevices: MutableMap<Any, Any> = mutableMapOf()
        }

        val fake = FakeVivoHidHostService()
        val field = L2hcHidGuard.resolveInputDevicesField(fake, fake.javaClass)
        assertNotNull(field)
        assertEquals("mInputDevices", field?.name)
    }

    @Test
    fun `L2hcSettingsHook builds localized quality labels for adaptive and ladder pairs`() {
        val fallbackZh = L2hcSettingsHook.buildQualityEntries(IntArray(0), chinese = true)
        assertEquals(1, fallbackZh.size)
        assertTrue(fallbackZh[0].toString().contains("自适应"))

        val fallbackEn = L2hcSettingsHook.buildQualityEntries(IntArray(0), chinese = false)
        assertEquals(1, fallbackEn.size)
        assertTrue(fallbackEn[0].toString().contains("Adaptive"))

        val ladder = intArrayOf(
            0, 0, // adaptive
            1, 320, // connection
            2, 640, // balanced
            3, 960, // quality
            4, 1500, // overclock
        )
        val entriesEn = L2hcSettingsHook.buildQualityEntries(ladder, chinese = false)
            .map { it.toString() }
            .toTypedArray()
        assertArrayEquals(
            arrayOf(
                "Best Effort (Adaptive Bitrate)",
                "Optimized for Connection (320 kbps)",
                "Balanced Audio and Connection (640 kbps)",
                "Optimized for Audio Quality (960 kbps)",
                "Overclock (1500 kbps)",
            ),
            entriesEn,
        )
    }

    private interface FakeCurrentDeviceBus {
        fun getDeviceInfo(): Any?
    }

    private class FakeZxingClass {
        @Suppress("unused")
        fun decode(): String = "qr"
    }

    @Test
    fun `SmartAudio bridge validates CurrentDeviceBus interface and rejects non-bus classes`() {
        assertTrue(SmartAudioFreeClip2BridgeHook.isCompatibleCurrentDeviceBusClass(FakeCurrentDeviceBus::class.java))
        assertFalse(SmartAudioFreeClip2BridgeHook.isCompatibleCurrentDeviceBusClass(FakeZxingClass::class.java))
    }

    @Test
    fun `L2hcHvsController HID guard never blocks unrelated Bluetooth HID peripherals`() {
        val freeClipAddr = "AA:BB:CC:DD:EE:FF"
        val keyboardAddr = "11:22:33:44:55:66"

        // Exact target FreeClip MAC matches even when name is null or customized.
        assertTrue(
            L2hcHvsController.isHidGuardTarget(
                candidateAddress = freeClipAddr.lowercase(),
                candidateName = "My Earbuds",
                activeTargetAddress = freeClipAddr,
                hvsEnabled = true,
            ),
        )
        // Named FreeClip 2 matches while HVS is enabled even before targetAddr is bound.
        assertTrue(
            L2hcHvsController.isHidGuardTarget(
                candidateAddress = "22:33:44:55:66:77",
                candidateName = "HUAWEI FreeClip 2",
                activeTargetAddress = freeClipAddr,
                hvsEnabled = true,
            ),
        )
        // Unrelated Bluetooth keyboard / mouse / gamepad MUST NOT be blocked even with HVS active.
        assertFalse(
            L2hcHvsController.isHidGuardTarget(
                candidateAddress = keyboardAddr,
                candidateName = "Logitech MX Keys",
                activeTargetAddress = freeClipAddr,
                hvsEnabled = true,
            ),
        )
        assertFalse(
            L2hcHvsController.isHidGuardTarget(
                candidateAddress = keyboardAddr,
                candidateName = null,
                activeTargetAddress = freeClipAddr,
                hvsEnabled = true,
            ),
        )
        // Non-target FreeClip does not match when HVS is disabled.
        assertFalse(
            L2hcHvsController.isHidGuardTarget(
                candidateAddress = "22:33:44:55:66:77",
                candidateName = "HUAWEI FreeClip 2",
                activeTargetAddress = freeClipAddr,
                hvsEnabled = false,
            ),
        )
    }
}
