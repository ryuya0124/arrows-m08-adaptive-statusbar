package net.ryuya_dev.arrowsbar

import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class MotionProgressTest {
    @Test
    fun launchFrameCropAndRootOffsetsRoundTrip() {
        // FjHomeTweaks の mapToSurface と同じ丸め順序で、縦横それぞれのクロップを作る。
        for ((w, h) in listOf(1080f to 2400f, 113f to 115f, 374f to 1013f, 632f to 1100f)) {
            val scale = maxOf(w / 1080, h / 2400, .01f)
            val cropWidth = (w / scale).roundToInt().coerceIn(1, 1080)
            val cropHeight = (h / scale).roundToInt().coerceIn(1, 2400)
            val cropLeft = ((1080 - cropWidth) * .5f).roundToInt()
            val rootX = 83 - 12
            val rootY = 15 - 53
            val center = 432.5f
            val top = 123.25f
            val x = center - (cropLeft + cropWidth * .5f) * scale - rootX
            val y = top - rootY
            MotionProgress.mapSurface(x, y, rootX, rootY, cropLeft, 0, cropLeft + cropWidth,
                cropHeight, scale, scale, 32f / scale) { left, mappedTop, right, bottom, radius ->
                assertEquals(center, (left + right) / 2, .001f)
                assertEquals(top, mappedTop, .001f)
                assertEquals(w, right - left, scale / 2 + .001f)
                assertEquals(h, bottom - mappedTop, scale / 2 + .001f)
                assertEquals(32f, radius, .001f)
            }
        }
    }

    @Test
    fun scaledCropUsesIndependentAxesAndLocalRadius() {
        MotionProgress.mapSurface(2f, 4f, -8, 12, 20, 40, 100, 240, .5f, .25f, 48f) { l, t, r, b, radius ->
            assertArrayEquals(floatArrayOf(4f, 26f, 44f, 76f, 24f), floatArrayOf(l, t, r, b, radius), 0f)
        }
    }

    @Test
    fun topVisibleLayerWinsInEitherDrawOrder() {
        for (order in listOf(listOf(99, 100), listOf(100, 99))) {
            var selected = Int.MIN_VALUE
            for (layer in order) if (MotionProgress.inFront(true, 1f, layer, selected)) selected = layer
            assertEquals(100, selected)
            assertFalse(MotionProgress.inFront(false, 1f, 101, selected))
            assertFalse(MotionProgress.inFront(true, .01f, 101, selected))
            assertTrue(MotionProgress.inFront(true, .011f, 101, selected))
        }
    }

    @Test
    fun higherPriorityNativeGeometryWinsAndNewTaskKeepsItsLayer() {
        assertFalse(MotionProgress.replaces(4, MotionSource.APPLIER, 0, 4, MotionSource.SURFACE, 100))
        assertTrue(MotionProgress.replaces(4, MotionSource.SURFACE, 100, 4, MotionSource.SIMULATOR, 0))
        assertFalse(MotionProgress.replaces(4, MotionSource.APPLIER, 100, 3, MotionSource.APPLIER, 99))
        assertTrue(MotionProgress.replaces(3, MotionSource.SIMULATOR, 0, 4, MotionSource.SURFACE, 100))
    }

    @Test
    fun simulatorGeometryKeepsTheKnownFrontLayer() {
        val layer = MotionProgress.mergeLayer(4, 100, 4, null)
        assertEquals(100, layer)
        assertFalse(MotionProgress.replaces(4, MotionSource.SIMULATOR, layer, 3, MotionSource.APPLIER, 99))
        assertEquals(0, MotionProgress.mergeLayer(4, 100, 3, null))
        assertEquals(0, MotionProgress.mergeLayer(4, 100, 4, 0))
    }

    @Test
    fun surfaceCommitsOnlyMergeTheModifiedProperties() {
        val state = LauncherSurfaces.Transform()
        val first = LauncherSurfaces.Transform().apply {
            changes = LauncherSurfaces.Transform.ALPHA or LauncherSurfaces.Transform.LAYER
            alpha = .45f
            layer = 80
        }
        val second = LauncherSurfaces.Transform().apply {
            changes = LauncherSurfaces.Transform.POSITION or LauncherSurfaces.Transform.RADIUS
            x = 90f
            radius = 15f
        }
        val values = FloatArray(9)
        state.merge(first, values)
        state.merge(second, values)
        assertEquals(.45f, state.alpha, 0f)
        assertEquals(80, state.layer)
        state.merge(first, values)
        assertEquals(90f, state.x, 0f)
        assertEquals(15f, state.radius, 0f)
        assertTrue(state.positioned)
    }

    @Test
    fun remainingTimeOnlyUsesRecentExpansionAndTriggersEarlyFade() {
        assertEquals(-1f, MotionProgress.remainingMs(.5f, .6f, 0), 0f)
        assertEquals(-1f, MotionProgress.remainingMs(.5f, .6f, 121), 0f)
        assertEquals(-1f, MotionProgress.remainingMs(.5f, .4f, 16), 0f)
        assertEquals(-1f, MotionProgress.remainingMs(.5f, .5f, 16), 0f)
        assertEquals(600f, MotionProgress.remainingMs(.5f, .501f, 16), 0f)
        assertEquals(0f, MotionProgress.remainingMs(.99f, 1.01f, 16), 0f)
        val estimate = MotionProgress.remainingMs(.4f, .5f, 16)
        assertEquals(80f, estimate, .001f)
        val timing = MotionTiming()
        timing.update(true, .44f, estimate, 100)
        assertFalse(timing.handedOff())
        timing.update(true, .5f, estimate, 116)
        assertTrue(timing.handedOff())
        assertTrue(timing.opacity(180).moving > 0f)
    }

    @Test
    fun bothInteractiveReversalsKeepSessionAndInstantaneousOpacity() {
        val timing = MotionTiming()
        val track = MotionTrack()
        var previous = Float.NaN
        var opening = true
        for ((index, width) in listOf(.98f, .94f, .941f, .99f).withIndex()) {
            val now = 100L + 16L * index
            opening = MotionProgress.direction(previous, width, opening)
            val frame = MotionFrame(22, now, opening, 45, true, false, 0f, 0f,
                width * 1080, 2000f, 1f, -1f, 28f, false)
            assertEquals(if (index == 0) MotionTrack.Change.START else MotionTrack.Change.CONTINUE,
                track.accept(frame, 1080, 2400, now))
            val before = timing.opacity(now)
            val after = timing.update(opening, width, -1f, now, interactive = true)
            if (index > 0) assertEquals(before, after)
            assertEquals(index == 0 || index == 3, timing.openingLeg())
            previous = width
        }
    }

    @Test
    fun samplingSlotsReuseStorageWithoutOverwritingAdjacentGlyphs() {
        val buffers = BackgroundSamples.Buffers()
        val pixels = intArrayOf(-1, -0x1000000)
        val first = BackgroundSamples.read(pixels, 2, 1, 0, 0, 1, 1, buffers, 0)
        val second = BackgroundSamples.read(pixels, 2, 1, 1, 0, 2, 1, buffers, 1)
        assertNotSame(first, second)
        assertEquals(1.0, first[0], 0.0)
        assertSame(first, BackgroundSamples.read(pixels, 2, 1, 1, 0, 2, 1, buffers, 0))
        assertEquals(0.0, first[0], 0.0)
    }
}
