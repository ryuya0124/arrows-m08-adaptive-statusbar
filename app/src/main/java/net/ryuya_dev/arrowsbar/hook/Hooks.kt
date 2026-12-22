package net.ryuya_dev.arrowsbar.hook

import dev.ryuya.xposedkit.AutoDeoptSession
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import net.ryuya_dev.arrowsbar.RuntimeHealthGuard
import net.ryuya_dev.arrowsbar.dex.DexSymbols

/** 現在接続中の API 102 インスタンスでフックを管理する。 */
object Hooks {
    @Volatile private var framework: XposedInterface? = null
    private val deoptSession = ThreadLocal<AutoDeoptSession?>()
    private val ids = AtomicLong()
    private val calls = ReentrantReadWriteLock()
    @Volatile private var retiresInPlace = false
    @Volatile internal var retired = false
        private set

    fun enableRetirement() { retiresInPlace = true }

    fun stopDispatch(save: () -> Unit): Boolean {
        val lock = calls.writeLock()
        if (!lock.tryLock()) return false
        try {
            save()
            retired = true
            return true
        } finally {
            lock.unlock()
        }
    }

    @JvmStatic
    fun attach(api: XposedInterface) {
        check(api.apiVersion >= 102) { "libxposed API 102 required" }
        framework = api
        api.log(4, "ArrowsModule", "libxposed API 102 attached")
    }

    internal fun apiOrNull(): XposedInterface? = framework

    @kotlin.jvm.JvmStatic
    private fun api(): XposedInterface =
        checkNotNull(apiOrNull()) { "Modern hook framework not attached" }

    /** 登録中に別のフック群を有効化した場合も、終了時に元のセッションへ戻す。 */
    internal fun <T> withDeoptSession(session: AutoDeoptSession?, block: () -> T): T {
        val previous = deoptSession.get()
        deoptSession.set(session)
        return try {
            block()
        } finally {
            if (previous == null) deoptSession.remove() else deoptSession.set(previous)
        }
    }

    @JvmStatic
    fun hook(method: Executable, callback: HookCallback, priority: Int? = null): HookCallback.Unhook {
        val handle =
            api()
                .hook(method)
                .apply { if (priority != null) setPriority(priority) }
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .setId("arrows-${ids.incrementAndGet()}")
                .intercept { chain ->
                    if (retired || RuntimeHealthGuard.bypassed) chain.proceed()
                    else if (!retiresInPlace) callback.intercept(chain)
                    else {
                        val lock = calls.readLock()
                        lock.lock()
                        try {
                            if (retired || RuntimeHealthGuard.bypassed) chain.proceed() else callback.intercept(chain)
                        } finally {
                            lock.unlock()
                        }
                    }
                }
        val session = deoptSession.get()
        if (session != null) {
            // 最適化の解除に失敗しても、登録済みのフックは呼び出し元で解除できるようにする。
            runCatching {
                if (method is Method) session.record(method)
                val owner = method.declaringClass
                val name = owner.name
                if (name.startsWith("android.") || name.startsWith("java.") || name.startsWith("javax.")) {
                    session.deoptimizeSync(listOf(method))
                } else {
                    session.deoptimizeClassesSync(owner)
                }
            }.onFailure(::log)
        }
        return HookCallback.Unhook(handle)
    }

    @JvmStatic
    fun hookAllMethods(
        type: Class<*>,
        name: String?,
        callback: HookCallback,
    ): MutableSet<HookCallback.Unhook> {
        val installed = linkedSetOf<HookCallback.Unhook>()
        try {
            for (method in type.declaredMethods) if (method.name == DexSymbols.member(type, name!!, method.parameterTypes))
                installed += hook(method, callback)
            return installed
        } catch (error: Throwable) {
            installed.forEach { it.unhook() }
            throw error
        }
    }

    @JvmStatic
    fun hookAllConstructors(
        type: Class<*>,
        callback: HookCallback,
    ): MutableSet<HookCallback.Unhook> {
        val installed = linkedSetOf<HookCallback.Unhook>()
        try {
            for (constructor in type.declaredConstructors) installed += hook(constructor, callback)
            return installed
        } catch (error: Throwable) {
            installed.forEach { it.unhook() }
            throw error
        }
    }

    @JvmStatic
    fun deoptimize(method: Executable) {
        check(api().deoptimize(method)) { "Could not deoptimize $method" }
    }

    @JvmStatic
    fun log(message: String) {
        framework?.log(4, "ArrowsModule", message)
    }

    @JvmStatic
    fun log(error: Throwable) {
        framework?.log(6, "ArrowsModule", error.toString(), error)
    }
}
