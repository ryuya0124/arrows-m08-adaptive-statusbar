package net.ryuya_dev.arrowsbar.hook

import dev.ryuya.xposedkit.AutoDeoptSession
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoDeoptWiringTest {
    private val framework = RegistrationTest.Framework()
    private val deoptimized = mutableListOf<Executable>()
    private val api = object : XposedInterface by framework.api(102) {
        override fun deoptimize(executable: Executable): Boolean {
            deoptimized += executable
            return true
        }
    }
    private val callback = object : HookCallback() {}

    @Test fun onlyScopedHooksRecordMethodsAndDeoptimizeTheHostClass() {
        Hooks.attach(api)
        val session = AutoDeoptSession(api, javaClass.classLoader!!)
        val owner = RegistrationTest.Sample::class.java
        val target = owner.getDeclaredMethod("selected")

        Hooks.hook(target, callback).unhook()
        assertTrue(deoptimized.isEmpty())

        Hooks.withDeoptSession(session) {
            Hooks.hook(target, callback).unhook()
            assertEquals(1, session.recordedMethodCount)
            assertTrue(target in deoptimized)
            assertTrue(owner.getDeclaredMethod("untouched") in deoptimized)
        }

        val count = deoptimized.size
        Hooks.hook(ArrayList::class.java.getDeclaredMethod("size"), callback).unhook()
        assertEquals(count, deoptimized.size)
        assertEquals(1, session.recordedMethodCount)
    }

    @Test fun nestedFailureRestoresOuterSessionAndLimitsPlatformDeoptToHookedMembers() {
        Hooks.attach(api)
        val outer = AutoDeoptSession(api, javaClass.classLoader!!)
        val inner = AutoDeoptSession(api, javaClass.classLoader!!)
        val owner = ArrayList::class.java
        val size = owner.getDeclaredMethod("size")
        val empty = owner.getDeclaredMethod("isEmpty")
        val constructor = owner.getDeclaredConstructor()

        Hooks.withDeoptSession(outer) {
            assertThrows(IllegalStateException::class.java) {
                Hooks.withDeoptSession(inner) {
                    Hooks.hook(size, callback).unhook()
                    framework.failAt = 1
                    Hooks.hook(empty, callback).unhook()
                }
            }
            assertEquals(listOf(size), deoptimized)
            assertEquals(1, inner.recordedMethodCount)
            framework.failAt = -1
            Hooks.hook(constructor, callback).unhook()
            assertEquals(0, outer.recordedMethodCount)
            Hooks.hook(empty, callback).unhook()
        }
        assertEquals(listOf(size, constructor, empty), deoptimized)
        assertEquals(1, outer.recordedMethodCount)
        assertEquals(1, inner.recordedMethodCount)
    }
}
