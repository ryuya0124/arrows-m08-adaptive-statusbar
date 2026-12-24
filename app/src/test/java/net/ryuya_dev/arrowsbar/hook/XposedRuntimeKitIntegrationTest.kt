package net.ryuya_dev.arrowsbar.hook

import dev.ryuya.xposedkit.CancelHandle
import dev.ryuya.xposedkit.PendingOldHooks
import dev.ryuya.xposedkit.snapshotKeys
import dev.ryuya.xposedkit.snapshotPairs
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.HookBuilder
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.WeakHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowsbar.HealthSample
import net.ryuya_dev.arrowsbar.HookEntry
import net.ryuya_dev.arrowsbar.HookRegistry
import net.ryuya_dev.arrowsbar.RuntimeHealthGuard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class XposedRuntimeKitIntegrationTest {
    private class Sample @JvmOverloads constructor(val value: Int = 0, val label: String = "", val flag: Boolean = true) {
        @JvmOverloads
        fun target(number: Int = value, text: String = label, enabled: Boolean = flag) =
            if (enabled) number + text.length else 0
    }

    private val owner = Sample::class.java
    private val target = owner.getDeclaredMethod("target")
    private val callback = object : HookCallback() {
        override fun intercept(chain: Chain) = "hooked"
    }
    private val registered = mutableListOf<Hooker>()
    private val released = mutableListOf<Int>()
    private val installFailure = IllegalStateException("登録失敗")
    private val releaseFailure = IllegalStateException("解除失敗")
    private var failInstallAt = -1
    private var failReleaseAt = -1

    private inline fun <reified T> proxy(handler: InvocationHandler): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), handler) as T

    private fun handle(index: Int): HookHandle = proxy { _, method, _ ->
        check(method.name == "unhook")
        released += index
        if (index == failReleaseAt) throw releaseFailure
        null
    }

    // 反射で列挙される順番に依存せず、登録された順に番号を振る。
    private val api = proxy<XposedInterface> { _, method, _ ->
        when (method.name) {
            "getApiVersion" -> 102
            "log" -> null
            "hook" -> proxy<HookBuilder> { builder, operation, args ->
                if (operation.name == "intercept") {
                    val index = registered.size
                    if (index == failInstallAt) throw installFailure
                    registered += requireNotNull(args).single() as Hooker
                    handle(index)
                } else builder
            }
            else -> error(method.name)
        }
    }

    private val chain = proxy<Chain> { _, method, args ->
        check(method.name == "proceed" && args == null)
        "original"
    }

    @Before
    fun attach() {
        Hooks.attach(api)
    }

    @After
    fun reset() {
        HookRegistry.clear()
        Hooks.attach(RegistrationTest.Framework().api(102))
    }

    @Test
    fun snapshotKeysVisitsEveryKeyOnceWhileRemovingEntries() {
        // GC のタイミングに左右されないよう、検証が終わるまでキーを強参照で保持する。
        val expected = setOf(Any(), Any(), Any())
        val map = WeakHashMap<Any, Unit>()
        for (key in expected) map[key] = Unit

        val visited = mutableSetOf<Any>()
        for (key in map.snapshotKeys()) {
            assertEquals(Unit, map.remove(key))
            visited.add(key)
        }
        assertEquals(expected, visited)
        assertTrue(map.isEmpty())
    }

    @Test
    fun snapshotPairsPreservesOriginalValuesWhileRemovingEntries() {
        val expected = mapOf(Any() to 1, Any() to 2, Any() to 3)
        val map = WeakHashMap(expected)
        val snapshot = map.snapshotPairs()
        // 元の値を上書きしても、スナップショットには取得時の値が残る。
        for (key in expected.keys) map[key] = 0

        val visited = mutableMapOf<Any, Int>()
        for ((key, value) in snapshot) {
            assertEquals(0, map.remove(key))
            visited[key] = value
        }
        assertEquals(expected, visited)
        assertTrue(map.isEmpty())
    }

    @Test
    fun onlyFirstNonIsolatedMainProcessesOfBothHostsAreEligible() {
        for (host in listOf("com.android.systemui", "com.fujitsu.mobile_phone.fjhome")) {
            assertTrue(HookEntry.isEligibleHostProcess(host, host, isFirstPackage = true, isolated = false))
            assertFalse(HookEntry.isEligibleHostProcess(host, host, isFirstPackage = false, isolated = false))
            assertFalse(HookEntry.isEligibleHostProcess(host, host, isFirstPackage = true, isolated = true))
            for (other in listOf(null, "system_server", "system", "$host:sub")) {
                assertFalse(HookEntry.isEligibleHostProcess(host, other, isFirstPackage = true, isolated = false))
            }
        }
        assertFalse(HookEntry.isEligibleHostProcess("other", "other", isFirstPackage = true, isolated = false))
    }

    @Test
    fun retirementBypassesOldHooksEvenAfterReattaching() {
        Hooks.enableRetirement()
        Hooks.hook(target, callback)
        val old = registered.single()
        assertEquals("hooked", old.intercept(chain))
        val events = mutableListOf<String>()
        Hooks.addRetireAction(CancelHandle { events.add("first") })
        Hooks.addRetireAction { events.add("second") }
        assertTrue(Hooks.stopDispatch { events.add("saved") })
        assertTrue(Hooks.retired)
        assertEquals(listOf("saved", "second", "first"), events)
        assertEquals("original", old.intercept(chain))

        Hooks.attach(api)
        assertFalse(Hooks.retired)
        Hooks.hook(target, callback)
        assertEquals("hooked", registered.last().intercept(chain))
        assertEquals("original", old.intercept(chain))
    }

    @Test
    fun failedSaveKeepsHooksAndRetirementActionsForRetry() {
        Hooks.enableRetirement()
        Hooks.hook(target, callback)
        var cleaned = false
        Hooks.addRetireAction { cleaned = true }
        val failure = IllegalStateException("保存失敗")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            Hooks.stopDispatch { throw failure }
        })
        assertFalse(Hooks.retired)
        assertFalse(cleaned)
        assertEquals("hooked", registered.single().intercept(chain))
        assertTrue(Hooks.stopDispatch {})
        assertTrue(cleaned)
    }

    @Test
    fun trackedCallbackRejectsRetirementWhileRunning() {
        Hooks.enableRetirement()
        Hooks.hook(target, object : HookCallback() {
            override fun intercept(chain: Chain) = Hooks.stopDispatch { error("実行中に保存されました") }
        })
        assertEquals(false, registered.single().intercept(chain))
        assertFalse(Hooks.retired)
        assertTrue(Hooks.stopDispatch {})
    }

    @Test
    fun invalidReloadStateReleasesOldHooksWithoutStartingAndroid() {
        val entry = HookEntry()
        entry.attachFramework(api) {}
        for (state in listOf(null, "invalid", emptyArray<Any>(), arrayOf("wrong type"))) {
            val index = released.size
            entry.onHotReloaded(proxy<HotReloadedParam> { _, method, _ ->
                when (method.name) {
                    "getSavedInstanceState" -> state
                    "getOldHookHandles" -> listOf(handle(index))
                    else -> error(method.name)
                }
            })
            assertEquals(index + 1, released.size)
            assertEquals(index, released.last())
        }
    }

    @Test
    fun pendingHooksAreReleasedOnceDespiteUnhookFailure() {
        val errors = mutableListOf<Throwable>()
        val pending = PendingOldHooks { errors.add(it) }
        failReleaseAt = 0
        pending.track(listOf(handle(0), handle(1), handle(2)))
        assertEquals(3, pending.pendingCount)
        assertEquals(3, pending.unhookAll())
        assertEquals(0, pending.unhookAll())
        assertEquals(0, pending.pendingCount)
        assertEquals(listOf(0, 1, 2), released)
        assertSame(releaseFailure, errors.single())
    }

    @Test
    fun unhookAfterReleasesOnExceptionAndNonLocalReturn() {
        val pending = PendingOldHooks()
        pending.track(listOf(handle(0)))
        assertSame(installFailure, assertThrows(IllegalStateException::class.java) {
            pending.unhookAfter { throw installFailure }
        })
        fun abort() {
            pending.unhookAfter { return }
        }
        pending.track(listOf(handle(1)))
        abort()
        assertEquals(listOf(0, 1), released)
        assertEquals(0, pending.pendingCount)
    }

    private fun assertRollback(install: () -> Unit) {
        failInstallAt = 3
        failReleaseAt = 2
        assertSame(installFailure, assertThrows(IllegalStateException::class.java) { install() })
        assertEquals(listOf(2, 1, 0), released)
        assertEquals(0, HookRegistry.colorCount())
        HookRegistry.clear()
        assertEquals(listOf(2, 1, 0), released)
    }

    @Test
    fun colorGroupRollsBackAllRegistrationsInReverse() = assertRollback {
        val methods = owner.declaredMethods.filter { it.name == "target" }
        HookRegistry.hooks(*methods.map { it to callback }.toTypedArray())
    }

    @Test
    fun lifecycleRollsBackMethodAndConstructorsTogether() = assertRollback {
        HookRegistry.registerLifecycleTransaction { tx ->
            tx.hook(target, callback)
            for (constructor in owner.declaredConstructors) tx.hook(constructor, callback)
        }
    }

    @Test
    fun methodOverloadsRollBackInReverse() = assertRollback {
        Hooks.hookAllMethods(owner, "target", callback)
    }

    @Test
    fun constructorsRollBackInReverse() = assertRollback {
        Hooks.hookAllConstructors(owner, callback)
    }

    @Test
    fun clearReleasesCommittedHooksOnceInReverseDespiteFailure() {
        failReleaseAt = 2
        HookRegistry.hooks(target to callback, target to callback, target to callback)
        assertEquals(3, HookRegistry.colorCount())
        HookRegistry.clearColors()
        HookRegistry.clearColors()
        assertEquals(0, HookRegistry.colorCount())
        assertEquals(listOf(2, 1, 0), released)
    }

    @Test
    fun closingHealthMonitorClearsBypassAndPressureAndIgnoresQueuedPause() {
        Hooks.hook(target, callback)
        val queued = LinkedBlockingQueue<Runnable>()
        val monitor = RuntimeHealthGuard(
            readSample = { HealthSample(lowMemory = true) },
            elapsedRealtime = { 0L },
            post = { queued.offer(it) },
            pause = { error("停止後の一時停止処理") },
            resume = { error("停止後の再開処理") },
        )
        val update = try {
            monitor.start()
            val posted = checkNotNull(queued.poll(5, TimeUnit.SECONDS))
            assertTrue(RuntimeHealthGuard.bypassed)
            assertTrue(RuntimeHealthGuard.suppressStatus)
            assertEquals("original", registered.single().intercept(chain))
            posted
        } finally {
            monitor.close()
        }
        update.run()
        assertFalse(RuntimeHealthGuard.bypassed)
        assertFalse(RuntimeHealthGuard.suppressStatus)
        assertEquals("hooked", registered.single().intercept(chain))
    }
}
