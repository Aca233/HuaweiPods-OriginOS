package moe.chenxy.huaweipods.l2hc

import android.bluetooth.BluetoothCodecConfig
import moe.chenxy.huaweipods.broadcast.HuaweiPodsBroadcastTrustPolicy
import moe.chenxy.huaweipods.config.ConfigManager
import moe.chenxy.huaweipods.config.ConfigManager.normalizedL2hcRuntimeCodecMode
import moe.chenxy.huaweipods.hook.SmartAudioFreeClip2BridgeHook
import moe.chenxy.huaweipods.pods.FreeClip2AudioState
import moe.chenxy.huaweipods.pods.FreeClip2AudioStateTracker
import moe.chenxy.huaweipods.pods.FreeClip2SpatialAudioMode
import moe.chenxy.huaweipods.pods.FreeClip2SpatialScene
import moe.chenxy.huaweipods.pods.HuaweiDeviceRoute
import moe.chenxy.huaweipods.utils.miuiStrongToast.data.HuaweiPodsAction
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

    @Test
    fun `AAC is strictly isolated from L2HC matches and Opus SW routing spoof`() {
        val mtkIdx = L2hcConstants.CODEC_INDEX_ORIGINOS_MTK
        assertTrue(
            L2hcConstants.isAacRaw(
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC,
                0x00000001L,
                "AAC",
                mtkIdx,
            ),
        )
        assertFalse(
            L2hcConstants.matchesRaw(
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC,
                0x00000001L,
                "AAC",
                mtkIdx,
            ),
        )
        assertFalse(
            L2hcConstants.isAacRaw(
                mtkIdx,
                L2hcConstants.CODEC_ID,
                "L2HC",
                mtkIdx,
            ),
        )
        assertFalse(
            L2hcConstants.isAacRaw(
                mtkIdx,
                L2hcConstants.AUDIO_SW_ROUTING_CODEC_ID,
                "L2HC",
                mtkIdx,
            ),
        )
    }

    @Test
    fun `L2hcAutoSelectPolicy supports repeatable L2HC-AAC-L2HC switching without bounce-back`() {
        val policy = L2hcAutoSelectPolicy()
        val addr = "AA:BB:CC:DD:EE:01"

        // Default: L2HC auto-select allowed.
        assertFalse(policy.isSuppressed(addr))
        assertFalse(policy.isRuntimePreferAac())

        // In-app runtime switch to original AAC: suppressed across disconnect/reconnect.
        policy.setRuntimePreferAac(true)
        assertTrue(policy.isRuntimePreferAac())
        assertTrue(policy.isSuppressed(addr))
        policy.onDisconnected(addr)
        assertTrue(policy.isRuntimePreferAac())
        assertTrue(policy.isSuppressed(addr))

        // User switches back to L2HC in Developer Options: clears runtimePreferAac and suppression.
        policy.onExternalCodecPreference(
            address = addr,
            codecType = L2hcConstants.CODEC_INDEX_ORIGINOS_MTK,
            hasExtendedCodecType = true,
            isL2hc = true,
        )
        assertFalse(policy.isRuntimePreferAac())
        assertFalse(policy.isSuppressed(addr))

        // Repeat switch to AAC via Developer Options -> suppressed -> switch back via app -> allowed.
        policy.onExternalCodecPreference(
            address = addr,
            codecType = BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC,
            hasExtendedCodecType = true,
            isL2hc = false,
        )
        assertTrue(policy.isSuppressed(addr))
        policy.setRuntimePreferAac(false)
        assertFalse(policy.isSuppressed(addr))
    }

    @Test
    fun `runtime codec switch IPC and ConfigManager normalization are fail-closed`() {
        assertEquals(L2hcConstants.CODEC_MODE_L2HC, 0.normalizedL2hcRuntimeCodecMode())
        assertEquals(L2hcConstants.CODEC_MODE_AAC, 1.normalizedL2hcRuntimeCodecMode())
        assertEquals(L2hcConstants.CODEC_MODE_L2HC, 99.normalizedL2hcRuntimeCodecMode())

        assertTrue(
            HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(
                HuaweiPodsAction.ACTION_L2HC_CODEC_SWITCH_REQUEST,
                HuaweiPodsBroadcastTrustPolicy.PACKAGE_APP,
            ),
        )
        assertFalse(
            HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(
                HuaweiPodsAction.ACTION_L2HC_CODEC_SWITCH_REQUEST,
                HuaweiPodsBroadcastTrustPolicy.PACKAGE_SMART_AUDIO,
            ),
        )
        assertFalse(
            HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(
                HuaweiPodsAction.ACTION_L2HC_CODEC_SWITCH_REQUEST,
                HuaweiPodsBroadcastTrustPolicy.PACKAGE_SYSTEMUI,
            ),
        )
        assertTrue(
            HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(
                HuaweiPodsAction.ACTION_L2HC_CODEC_STATE_QUERY,
                HuaweiPodsBroadcastTrustPolicy.PACKAGE_APP,
            ),
        )
        assertTrue(
            HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(
                HuaweiPodsAction.ACTION_L2HC_CODEC_STATE_CHANGED,
                HuaweiPodsBroadcastTrustPolicy.PACKAGE_BLUETOOTH,
            ),
        )
        assertFalse(
            HuaweiPodsBroadcastTrustPolicy.shouldAcceptBroadcast(
                HuaweiPodsAction.ACTION_L2HC_CODEC_STATE_CHANGED,
                HuaweiPodsBroadcastTrustPolicy.PACKAGE_APP,
            ),
        )
    }

    @Test
    fun `HEAD_TRACKING completes write immediately when paused or single-ear and awaits IMU only when active`() {
        // FIXED mode always completes immediately after earbud independent-OFF verification.
        assertTrue(
            L2hcHvsController.shouldCompletePendingWriteAfterVerify(
                hvsMode = 2,
                streamActive = true,
                canStartFollow = true,
            ),
        )
        // HEAD_TRACKING when paused (streamActive = false) must NOT hang pending write.
        assertTrue(
            L2hcHvsController.shouldCompletePendingWriteAfterVerify(
                hvsMode = 1,
                streamActive = false,
                canStartFollow = true,
            ),
        )
        // HEAD_TRACKING when only 1 bud worn (canStartFollow = false) must NOT hang pending write.
        assertTrue(
            L2hcHvsController.shouldCompletePendingWriteAfterVerify(
                hvsMode = 1,
                streamActive = true,
                canStartFollow = false,
            ),
        )
        // HEAD_TRACKING while playing AND both buds worn defers completion to IMU follow verification.
        assertFalse(
            L2hcHvsController.shouldCompletePendingWriteAfterVerify(
                hvsMode = 1,
                streamActive = true,
                canStartFollow = true,
            ),
        )
    }

    @Test
    fun `UI spatial mode keeps HEAD_TRACKING in standby while SmartAudio renderer mode stays honest`() {
        // Active HVS in HEAD_TRACKING standby (trackingReady = false):
        // App/Control Center/Atomic Island UI sees HEAD_TRACKING; SmartAudio renderer telemetry sees FIXED.
        assertEquals(
            FreeClip2SpatialAudioMode.HEAD_TRACKING,
            L2hcHvsController.resolveSpatialModeForUi(
                hvsEnabled = true,
                nativeActive = true,
                hvsMode = 1,
            ),
        )
        assertEquals(
            FreeClip2SpatialAudioMode.FIXED,
            L2hcHvsController.resolveConfirmedRendererSpatialMode(
                hvsEnabled = true,
                nativeActive = true,
                hvsMode = 1,
                trackingReady = false,
            ),
        )
        // Once IMU motion confirms trackingReady = true, both report HEAD_TRACKING.
        assertEquals(
            FreeClip2SpatialAudioMode.HEAD_TRACKING,
            L2hcHvsController.resolveConfirmedRendererSpatialMode(
                hvsEnabled = true,
                nativeActive = true,
                hvsMode = 1,
                trackingReady = true,
            ),
        )
        // When suspended for AAC switch or disconnected (nativeActive = false), both report OFF.
        assertEquals(
            FreeClip2SpatialAudioMode.OFF,
            L2hcHvsController.resolveSpatialModeForUi(
                hvsEnabled = true,
                nativeActive = false,
                hvsMode = 1,
            ),
        )
        assertEquals(
            FreeClip2SpatialAudioMode.OFF,
            L2hcHvsController.resolveConfirmedRendererSpatialMode(
                hvsEnabled = true,
                nativeActive = false,
                hvsMode = 1,
                trackingReady = false,
            ),
        )
    }

    @Test
    fun `onL2hcCodecState candidate check rejects unrelated L2HC devices even with FreeClip target set`() {
        val freeClipAddr = "AA:BB:CC:DD:EE:01"
        val freeBudsAddr = "11:22:33:44:55:66"

        // Unrelated FreeBuds Pro 5 L2HC device MUST be rejected and never hijack targetAddr.
        assertFalse(
            L2hcHvsController.isHvsCodecStateCandidate(
                candidateAddress = freeBudsAddr,
                candidateRoute = HuaweiDeviceRoute.HUAWEI_FREEBUDS_PRO5,
                candidateName = "HUAWEI FreeBuds Pro 5",
                activeTargetAddress = freeClipAddr,
            ),
        )
        // Unrelated unknown L2HC device MUST be rejected.
        assertFalse(
            L2hcHvsController.isHvsCodecStateCandidate(
                candidateAddress = freeBudsAddr,
                candidateRoute = HuaweiDeviceRoute.UNSUPPORTED,
                candidateName = "Sony WH-1000XM5",
                activeTargetAddress = freeClipAddr,
            ),
        )
        // Exact FreeClip 2 MAC matches even if user customized Bluetooth device name.
        assertTrue(
            L2hcHvsController.isHvsCodecStateCandidate(
                candidateAddress = freeClipAddr.lowercase(),
                candidateRoute = HuaweiDeviceRoute.UNSUPPORTED,
                candidateName = "My Custom Earbuds",
                activeTargetAddress = freeClipAddr,
            ),
        )
        // Newly connected FreeClip 2 matches by its own verified route/name.
        assertTrue(
            L2hcHvsController.isHvsCodecStateCandidate(
                candidateAddress = "AA:BB:CC:DD:EE:FF",
                candidateRoute = HuaweiDeviceRoute.HUAWEI_FREECLIP2,
                candidateName = "HUAWEI FreeClip 2",
                activeTargetAddress = freeClipAddr,
            ),
        )
    }

    @Test
    fun `FreeClip2AudioStateTracker syncs cleanly across L2HC-AAC suspend and L2HC auto-restore`() {
        val tracker = FreeClip2AudioStateTracker()
        // 1. User enables HVS HEAD_TRACKING while on L2HC.
        val token = tracker.beginWrite(
            FreeClip2AudioState(mode = FreeClip2SpatialAudioMode.HEAD_TRACKING),
            nowMs = 1_000L,
        )
        assertNotNull(token)
        val confirmedHvs = tracker.acceptWriteConfirmation(
            token!!,
            FreeClip2AudioState(
                mode = FreeClip2SpatialAudioMode.HEAD_TRACKING,
                scene = FreeClip2SpatialScene.CINEMA,
            ),
        )
        assertEquals(FreeClip2SpatialAudioMode.HEAD_TRACKING, confirmedHvs?.mode)

        // 2. User switches L2HC -> Original AAC: onHvsSpatialSuspended clears stale HVS mode immediately
        //    and issues a fresh query for real AAC onboard state.
        val suspended = tracker.acceptExternalConfirmation(
            FreeClip2AudioState(
                mode = FreeClip2SpatialAudioMode.OFF,
                scene = FreeClip2SpatialScene.CINEMA,
            ),
        )
        assertEquals(FreeClip2SpatialAudioMode.OFF, suspended?.mode)
        val aacQuery = tracker.beginQuery()
        val aacReadback = tracker.acceptQuery(
            aacQuery,
            FreeClip2AudioState(mode = FreeClip2SpatialAudioMode.FIXED),
        )
        assertEquals(FreeClip2SpatialAudioMode.FIXED, aacReadback?.mode)

        // 3. User switches AAC -> L2HC: reconnect auto-restore calls publishHvsSpatialState()
        //    which publishes the restored HVS mode back into tracker + UI.
        val restored = tracker.acceptExternalConfirmation(
            FreeClip2AudioState(
                mode = FreeClip2SpatialAudioMode.HEAD_TRACKING,
                scene = FreeClip2SpatialScene.CINEMA,
            ),
        )
        assertEquals(FreeClip2SpatialAudioMode.HEAD_TRACKING, restored?.mode)
        assertEquals(FreeClip2SpatialScene.CINEMA, restored?.scene)
    }
}
