package moe.chenxy.huaweipods.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorOsAudioRoutePolicyTest {
    @Test
    fun `smart wear detection switches to speaker when both earbuds removed`() {
        val tracker = ColorOsAudioRoutePolicyTracker()

        val initial = tracker.evaluate(
            AudioRouteGateInput(
                wearDetectionEnabled = true,
                wornCount = 2,
                lockedToOtherDevice = false,
                wearRemoveAction = WearRemoveMediaAction.SWITCH_TO_SPEAKER,
            ),
            isMusicActive = true,
        )
        assertEquals(AudioRouteDecision.ROUTE_TO_EARBUDS, initial.decision)
        assertFalse(initial.decisionChanged)
        assertEquals(WearMediaCommand.NONE, initial.mediaCommand)

        val single = tracker.evaluate(
            AudioRouteGateInput(true, 1, false, WearRemoveMediaAction.SWITCH_TO_SPEAKER),
            isMusicActive = true,
        )
        assertEquals(AudioRouteDecision.ROUTE_TO_EARBUDS, single.decision)
        assertEquals(WearMediaCommand.NONE, single.mediaCommand)

        val removed = tracker.evaluate(
            AudioRouteGateInput(true, 0, false, WearRemoveMediaAction.SWITCH_TO_SPEAKER),
            isMusicActive = true,
        )
        assertEquals(AudioRouteDecision.ROUTE_TO_PHONE_SEAMLESS, removed.decision)
        assertTrue(removed.decisionChanged)
        assertEquals(WearMediaCommand.NONE, removed.mediaCommand)

        val wornAgain = tracker.evaluate(
            AudioRouteGateInput(true, 1, false, WearRemoveMediaAction.SWITCH_TO_SPEAKER),
            isMusicActive = true,
        )
        assertEquals(AudioRouteDecision.ROUTE_TO_EARBUDS, wornAgain.decision)
        assertTrue(wornAgain.decisionChanged)
        assertEquals(WearMediaCommand.NONE, wornAgain.mediaCommand)
    }

    @Test
    fun `disabling wear detection restores earbuds route`() {
        val tracker = ColorOsAudioRoutePolicyTracker()
        tracker.evaluate(AudioRouteGateInput(true, 0, false, WearRemoveMediaAction.SWITCH_TO_SPEAKER), false)

        val disabled = tracker.evaluate(
            AudioRouteGateInput(false, 0, false, WearRemoveMediaAction.SWITCH_TO_SPEAKER),
            isMusicActive = false,
        )
        assertEquals(AudioRouteDecision.ROUTE_TO_EARBUDS, disabled.decision)
        assertTrue(disabled.decisionChanged)
    }

    @Test
    fun `remote connection lock overrides wear state and preserves unworn state after unlock`() {
        val tracker = ColorOsAudioRoutePolicyTracker()

        val lockedWhileWorn = tracker.evaluate(
            AudioRouteGateInput(true, 2, lockedToOtherDevice = true, WearRemoveMediaAction.PAUSE_MEDIA),
            isMusicActive = true,
        )
        assertEquals(AudioRouteDecision.ROUTE_TO_PHONE_SEAMLESS, lockedWhileWorn.decision)
        assertTrue(lockedWhileWorn.decisionChanged)
        assertEquals(WearMediaCommand.NONE, lockedWhileWorn.mediaCommand)

        val unlockWhileWorn = tracker.evaluate(
            AudioRouteGateInput(true, 2, lockedToOtherDevice = false, WearRemoveMediaAction.PAUSE_MEDIA),
            isMusicActive = false,
        )
        assertEquals(AudioRouteDecision.ROUTE_TO_EARBUDS, unlockWhileWorn.decision)
        assertTrue(unlockWhileWorn.decisionChanged)

        // Lock again and remove earbuds, then unlock: must stay routed to phone.
        tracker.evaluate(AudioRouteGateInput(true, 0, lockedToOtherDevice = true, WearRemoveMediaAction.SWITCH_TO_SPEAKER), false)
        val unlockWhileUnworn = tracker.evaluate(
            AudioRouteGateInput(true, 0, lockedToOtherDevice = false, WearRemoveMediaAction.SWITCH_TO_SPEAKER),
            isMusicActive = false,
        )
        assertEquals(AudioRouteDecision.ROUTE_TO_PHONE_SEAMLESS, unlockWhileUnworn.decision)
        assertFalse(unlockWhileUnworn.decisionChanged)
    }

    @Test
    fun `single-ear pause and resume only fire on strict wornCount transitions`() {
        val tracker = ColorOsAudioRoutePolicyTracker()

        // Initial null -> 2 never emits play.
        assertEquals(
            WearMediaCommand.NONE,
            tracker.evaluate(AudioRouteGateInput(true, 2, false, WearRemoveMediaAction.PAUSE_MEDIA), false).mediaCommand,
        )
        // 2 -> 1 while playing emits PAUSE.
        assertEquals(
            WearMediaCommand.PAUSE,
            tracker.evaluate(AudioRouteGateInput(true, 1, false, WearRemoveMediaAction.PAUSE_MEDIA), true).mediaCommand,
        )
        // Repeated 1 -> 1 frames must NOT emit RESUME.
        assertEquals(
            WearMediaCommand.NONE,
            tracker.evaluate(AudioRouteGateInput(true, 1, false, WearRemoveMediaAction.PAUSE_MEDIA), false).mediaCommand,
        )
        assertEquals(
            WearMediaCommand.NONE,
            tracker.evaluate(AudioRouteGateInput(true, 1, false, WearRemoveMediaAction.PAUSE_MEDIA), false).mediaCommand,
        )
        // 1 -> 2 resumes once.
        assertEquals(
            WearMediaCommand.RESUME,
            tracker.evaluate(AudioRouteGateInput(true, 2, false, WearRemoveMediaAction.PAUSE_MEDIA), false).mediaCommand,
        )
        // Repeated 2 -> 2 never resumes again.
        assertEquals(
            WearMediaCommand.NONE,
            tracker.evaluate(AudioRouteGateInput(true, 2, false, WearRemoveMediaAction.PAUSE_MEDIA), false).mediaCommand,
        )
        // 2 -> 0 while NOT playing does not latch resume.
        assertEquals(
            WearMediaCommand.NONE,
            tracker.evaluate(AudioRouteGateInput(true, 0, false, WearRemoveMediaAction.PAUSE_MEDIA), false).mediaCommand,
        )
        assertEquals(
            WearMediaCommand.NONE,
            tracker.evaluate(AudioRouteGateInput(true, 2, false, WearRemoveMediaAction.PAUSE_MEDIA), false).mediaCommand,
        )
        // 2 -> 0 while playing pauses and switches to phone; 0 -> 1 resumes and restores earbuds.
        val pauseBoth = tracker.evaluate(AudioRouteGateInput(true, 0, false, WearRemoveMediaAction.PAUSE_MEDIA), true)
        assertEquals(AudioRouteDecision.ROUTE_TO_PHONE_AND_PAUSE, pauseBoth.decision)
        assertEquals(WearMediaCommand.PAUSE, pauseBoth.mediaCommand)
        val resumeOne = tracker.evaluate(AudioRouteGateInput(true, 1, false, WearRemoveMediaAction.PAUSE_MEDIA), false)
        assertEquals(AudioRouteDecision.ROUTE_TO_EARBUDS, resumeOne.decision)
        assertEquals(WearMediaCommand.RESUME, resumeOne.mediaCommand)
    }

    @Test
    fun `reset clears sticky pause and suppression decision`() {
        val tracker = ColorOsAudioRoutePolicyTracker()
        tracker.evaluate(AudioRouteGateInput(true, 2, false, WearRemoveMediaAction.PAUSE_MEDIA), true)
        tracker.evaluate(AudioRouteGateInput(true, 0, false, WearRemoveMediaAction.PAUSE_MEDIA), true)

        tracker.reset()

        val next = tracker.evaluate(AudioRouteGateInput(true, 1, false, WearRemoveMediaAction.PAUSE_MEDIA), false)
        assertEquals(AudioRouteDecision.ROUTE_TO_EARBUDS, next.decision)
        assertFalse(next.decisionChanged)
        assertEquals(WearMediaCommand.NONE, next.mediaCommand)
    }
}
