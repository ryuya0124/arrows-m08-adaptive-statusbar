package net.ryuya_dev.arrowsbar

import org.junit.Assert.*
import org.junit.Test

class SettledFrameTest {
    private data class Target(val key: String, val x: Int, val text: String)
    private val clock = Target("clock", 30, "15:00")
    private val frame = SettledFrame(4L, 123, 80, listOf(clock), 9, 7, 5, 0)

    @Test
    fun unchangedInputsOnlyMatchTheLastAppliedAnalysis() {
        assertTrue(frame.matches(4, 123, 80, listOf(clock.copy()), 9, 7, 5, 0))
        assertFalse(frame.matches(5, 123, 80, listOf(clock), 9, 7, 5, 0))
        assertFalse(frame.matches(4, 456, 80, listOf(clock), 9, 7, 5, 0))
        assertFalse(frame.matches(4, 123, 81, listOf(clock), 9, 7, 5, 0))
        assertFalse(frame.matches(4, 123, 80, listOf(clock), 10, 7, 5, 0))
        assertFalse(frame.matches(4, 123, 80, listOf(clock), 9, 8, 5, 0))
        assertFalse(frame.matches(4, 123, 80, listOf(clock), 9, 7, 6, 0))
        assertFalse(frame.matches(4, 123, 80, listOf(clock), 9, 7, 5, 1))
    }

    @Test
    fun sameBackgroundWithMovedOrChangedTargetsIsAnalyzedAgain() {
        for (target in listOf(clock.copy(x = 31), clock.copy(key = "battery"), clock.copy(text = "15:01"))) {
            assertFalse(frame.matches(4, 123, 80, listOf(target), 9, 7, 5, 0))
        }
        assertFalse(frame.matches(4, 123, 80, emptyList(), 9, 7, 5, 0))
    }

    @Test
    fun fadesAndGroupingDwellPreventEarlyReuse() {
        assertTrue(SettledFrame.canReuse(true, false, false))
        assertFalse(SettledFrame.canReuse(false, false, false))
        assertFalse(SettledFrame.canReuse(true, true, false))
        assertFalse(SettledFrame.canReuse(true, false, true))
    }
}
