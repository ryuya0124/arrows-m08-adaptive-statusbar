package net.ryuya_dev.arrowsbar

import android.view.WindowManager.LayoutParams
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class MotionLifecycleTest {
    @Test fun windowRemainsNonInteractive() {
        assertEquals(LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
            LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            LayoutParams.FLAG_HARDWARE_ACCELERATED, MOTION_WINDOW_FLAGS)
    }

    @Test fun windowLeavesInputChannelCreationToTheFramework() {
        // フラグだけでは検知できない非公開入力属性への反射書き込みの再混入を防ぐ。
        val code = checkNotNull(StatusBarMotion::class.java.getResourceAsStream("StatusBarMotion.class"))
            .use { it.readBytes().toString(Charsets.ISO_8859_1) }
        assertFalse(code.contains("INPUT_FEATURE_NO_INPUT_CHANNEL"))
        assertFalse(code.contains("inputFeatures"))
    }

    @Test fun retirementStillDeliversExactlyOneEndForTheLastSentSession() {
        val delivery = MotionDelivery()
        val start = MotionFrame(17, 101, true, 2, false, false, 0f, 0f, 500f, 900f, 1f, -1f, 12f, false)
        assertNull(delivery.takeEnd(100))
        delivery.sent(start)
        delivery.retire()
        delivery.sent(start.copy(session = 18))
        val end = delivery.takeEnd(102)
        assertEquals(start.copy(time = 102, end = true), end)
        assertNull(delivery.takeEnd(103))
        val track = MotionTrack()
        assertEquals(MotionTrack.Change.START, track.accept(start, 1080, 2400, 101))
        assertEquals(MotionTrack.Change.END, track.accept(end!!, 1080, 2400, 102))
        assertTrue(track.endDue(102L + MotionTrack.END_GRACE_MS))
    }

    @Test fun retiredBinderCannotQueueAnotherFrame() {
        val target = mutableListOf<Int>()
        val relay = MotionRelay(target)
        assertTrue(relay.dispatch { it.add(1) })
        relay.close()
        relay.close()
        assertFalse(relay.dispatch { it.add(2) })
        assertEquals(listOf(1), target)
    }

    @Test fun closeSerializesWithInFlightDelivery() {
        val target = mutableListOf<Int>()
        val relay = MotionRelay(target)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivery = thread {
            relay.dispatch {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                it.add(1)
            }
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val closing = thread { relay.close(); target.clear() }
        release.countDown()
        delivery.join(2000)
        closing.join(2000)
        assertFalse(delivery.isAlive || closing.isAlive)
        assertTrue(target.isEmpty())
        assertFalse(relay.dispatch { fail() })
    }

    @Test fun lateRegistrationAndReleaseCannotReplaceCurrentEndpoint() {
        val registry = EndpointRegistry<Any>()
        val first = Any()
        val second = Any()
        assertFalse(registry.update(0, first))
        assertTrue(registry.update(1, first))
        assertFalse(registry.update(1, first))
        assertTrue(registry.update(2, second))
        assertFalse(registry.update(1, first))
        assertFalse(registry.update(1, null))
        assertSame(second, registry.current)
        assertFalse(registry.removeDead(1, first) { false })
        assertFalse(registry.removeDead(2, first) { false })
        assertSame(second, registry.current)
        assertTrue(registry.update(2, null))
        assertFalse(registry.update(2, second))
        assertNull(registry.current)
    }

    @Test fun quietLiveEndpointSurvivesWithoutAnyStatusReportsUntilBinderDeath() {
        val registry = EndpointRegistry<Any>()
        val binder = Any()
        assertTrue(registry.update(1, binder))
        // 管理画面を開かず、何度生存確認しても同じ接続を返す。
        repeat(24 * 60 * 4) {
            assertFalse(registry.removeDead(1, binder) { true })
            assertSame(binder, registry.current)
        }
        assertTrue(registry.removeDead(1, binder) { false })
        assertNull(registry.current)
        assertFalse(registry.update(1, binder))
        assertTrue(registry.update(2, Any()))
    }

    @Test fun restartInvalidatesCachedLauncherReferenceEvenWhenProviderIsEmpty() {
        val registry = EndpointRegistry<Any>()
        assertTrue(registry.update(10, null))
        assertFalse(registry.update(10, null))
        assertFalse(registry.update(9, Any()))
        assertTrue(registry.update(11, Any()))
        assertFalse(registry.update(10, null))
    }

    @Test fun rootDetachOnlyClosesTheSameStillDisconnectedEngineAfterDispatch() {
        val original = Any()
        var current: Any? = original
        var attached = true
        var closes = 0
        lateinit var next: Runnable
        fun detach() = HookEntry.closeAfterDetach({ next = it; true }, original, { current }, { attached }) {
            closes++
            current = null
        }
        detach()
        next.run()
        assertEquals(0, closes)
        detach()
        attached = false
        current = Any()
        next.run()
        assertEquals(0, closes)
        current = original
        attached = true
        detach()
        assertEquals(0, closes)
        attached = false
        next.run()
        next.run()
        assertEquals(1, closes)
    }

    @Test fun timedOutReloadCannotStartLater() {
        lateinit var pending: Runnable
        var calls = 0
        assertFalse(MainThreadReload.await({ pending = it; true }, 1) { calls++; true })
        pending.run()
        assertEquals(0, calls)
    }

    @Test fun timeoutDuringPreparationPreventsRetirement() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var stopped = false
        lateinit var worker: Thread
        val result = MainThreadReload.await({ action ->
            worker = thread { action.run() }
            entered.await(2, TimeUnit.SECONDS)
        }, 5, prepare = {
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
            true
        }) {
            stopped = true
            true
        }
        release.countDown()
        worker.join(2000)
        assertFalse(worker.isAlive)
        assertFalse(result)
        assertFalse(stopped)
    }

    @Test fun onceStartedRetirementReturnsItsActualResultDespiteTimeoutOrInterrupt() {
        for (interrupt in listOf(false, true)) for (expected in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val replied = CountDownLatch(1)
            var answer: Boolean? = null
            var interrupted = false
            val caller = thread {
                answer = MainThreadReload.await({ action ->
                    thread { action.run() }
                    try {
                        entered.await(2, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        true
                    }
                }, 5) {
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    expected
                }
                interrupted = Thread.currentThread().isInterrupted
                replied.countDown()
            }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                if (interrupt) caller.interrupt()
                assertFalse(replied.await(50, TimeUnit.MILLISECONDS))
            } finally {
                release.countDown()
                caller.join(2000)
            }
            assertEquals(expected, answer)
            assertEquals(interrupt, interrupted)
        }
    }
}
