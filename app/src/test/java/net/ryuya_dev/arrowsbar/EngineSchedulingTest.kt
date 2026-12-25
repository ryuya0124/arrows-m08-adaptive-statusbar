package net.ryuya_dev.arrowsbar

import android.app.ApplicationExitInfo
import org.junit.Assert.*
import org.junit.Test

class EngineSchedulingTest {
    private fun reason(
        state: DisplayAvailability = DisplayAvailability(true, false),
        display: Int? = 0, rotation: Int? = 0, attached: Boolean = true, shown: Boolean = true,
        alpha: Float = 1f, visible: Boolean = true, top: Int = 0, height: Int = 112,
        moving: Boolean = false, waiting: Boolean = false,
    ) = capturePauseReason(state, display, rotation, attached, shown, alpha, visible,
        top, height, 2670, moving, waiting)

    @Test fun unlockedM08CanSampleAndEveryPauseIdentifiesTheGate() {
        assertNull(reason())
        assertEquals("screen=off", reason(DisplayAvailability(false, null)))
        assertEquals("screen=unknown", reason(DisplayAvailability(null, null)))
        assertEquals("locked=true", reason(DisplayAvailability(true, true)))
        assertEquals("locked=unknown", reason(DisplayAvailability(true, null)))
        assertEquals("barHidden=detached", reason(attached = false))
        assertEquals("barHidden=notShown", reason(shown = false))
        assertEquals("barHidden=transparent", reason(alpha = 0f))
        assertEquals("barHidden=emptyCrop", reason(visible = false))
        assertEquals("barHidden=offset(top=9)", reason(top = 9))
        assertEquals("barHidden=oversize(height=2670)", reason(height = 2670))
        assertEquals("display=missing", reason(display = null))
        assertEquals("display=1", reason(display = 1))
        assertEquals("rotation=3", reason(rotation = 3))
        assertEquals("surface=waitingForOverlay", reason(moving = true, waiting = true))
        assertNull(reason(moving = true, alpha = 0f, top = 74))
    }

    @Test fun missedUnlockIsRetriedOnlyOnLitDisplayAndSamplingResumes() {
        for (paused in listOf(DisplayAvailability(true, true), DisplayAvailability(false, null),
            DisplayAvailability(null, null), DisplayAvailability(true, null))) {
            assertNotNull(reason(paused))
            assertFalse(paused.needsRecheck(false, true, true, false))
            assertFalse(paused.needsRecheck(true, true, false, false))
            assertFalse(paused.needsRecheck(true, true, true, true))
            assertTrue(paused.needsRecheck(true, false, false, false))
            assertTrue(paused.needsRecheck(true, true, true, false))
            val unlocked = DisplayAvailability(true, false)
            assertNull(reason(unlocked))
            assertFalse(unlocked.needsRecheck(true, true, true, false))
        }
    }

    @Test fun repeatedPauseAtThirtyHertzDoesNotForceEveryFrame() {
        val limit = StatusRateLimit()
        assertTrue(limit.allow(0, "paused", true, false))
        for (time in 1L..1999L step 33) assertFalse(limit.allow(time, "paused", true, false))
        assertTrue(limit.allow(2000, "paused", true, false))
        assertFalse(limit.allow(2001, "capturing", false, false))
        assertTrue(limit.allow(2002, "disabled", true, false))
        assertFalse(limit.allow(4002, "disabled", true, true))
        assertFalse(limit.allow(4003, "paused", true, true))
        assertTrue(limit.allow(4004, "disabled", false, false))
    }

    @Test fun fiveRenderFailuresStopEvenWhenEveryCaptureSucceeded() {
        val errors = EngineErrors()
        repeat(5) { index ->
            errors.captured()
            assertEquals(index == 4, errors.failed(capturing = false))
        }
        errors.rendered()
        assertFalse(errors.failed(capturing = false))
        repeat(5) { index ->
            errors.rendered()
            assertEquals(index == 4, errors.failed(capturing = true))
        }
    }

    @Test fun statusMetricsOnlyPersistOncePerMinuteOrOnStateChange() {
        val writes = StatusPersistence()
        assertTrue(writes.shouldWrite(0, "running"))
        for (time in 2_000L until 60_000 step 2_000) assertFalse(writes.shouldWrite(time, "running"))
        assertTrue(writes.shouldWrite(60_000, "running"))
        assertTrue(writes.shouldWrite(60_001, "paused"))
    }

    @Test fun settingsQueueKeepsOnlyOnePendingRequest() {
        val requests = LatestRequest()
        assertTrue(requests.reserve())
        repeat(10_000) { assertFalse(requests.reserve()) }
        requests.started()
        assertTrue(requests.reserve())
        assertFalse(requests.reserve())
    }

    @Test fun absentEndpointRetriesAreCappedAndResetAfterConnection() {
        val backoff = EndpointBackoff()
        assertEquals(listOf(3000L, 6000L, 12000L, 30000L, 60000L, 60000L), List(6) { backoff.next() })
        backoff.reset()
        assertEquals(3000L, backoff.next())
    }

    @Test fun reloadingOnlyDiscardsHistoryForTheLiveProcess() {
        val state = CrashLoopState()
        state.boot = 1
        state.arm(11, 1000)
        state.arm(22, 1000)
        state.observe(3000, 1, "", mutableListOf(
            CrashLoopState.Exit(11, 2000, ApplicationExitInfo.REASON_CRASH, 0),
            CrashLoopState.Exit(22, 2200, ApplicationExitInfo.REASON_CRASH, 0),
        ), continuingPid = 11)
        state.arm(11, 3000)
        assertEquals(setOf(2200L), state.crashes)
        assertEquals(3000L, state.launches[11])
    }
}
