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

    @Test fun timedOutReloadCannotStartLater() {
        lateinit var pending: Runnable
        var calls = 0
        assertFalse(MainThreadReload.await({ pending = it; true }, 1) { calls++; true })
        pending.run()
        assertEquals(0, calls)
    }

    @Test fun timeoutDuringRetirementRefusesHandover() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var worker: Thread
        try {
            val result = MainThreadReload.await({ action ->
                worker = thread { action.run() }
                entered.await(2, TimeUnit.SECONDS)
            }, 5) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                true
            }
            assertFalse(result)
        } finally {
            release.countDown()
            worker.join(2000)
        }
    }
}
