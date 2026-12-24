package net.ryuya_dev.arrowsbar.hook

import dev.ryuya.xposedkit.AutoDeoptSession
import dev.ryuya.xposedkit.CancelHandle
import dev.ryuya.xposedkit.HookTransaction
import dev.ryuya.xposedkit.HotReloadGate
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong
import net.ryuya_dev.arrowsbar.RuntimeHealthGuard
import net.ryuya_dev.arrowsbar.dex.DexSymbols

/** 現在接続中の API 102 インスタンスでフックを管理する。 */
object Hooks {
    @Volatile private var framework: XposedInterface? = null
    private val deoptSession = ThreadLocal<AutoDeoptSession?>()
    private val ids = AtomicLong()
    @Volatile private var gate = HotReloadGate(onError = ::log)
    internal val retired: Boolean get() = gate.isRetired

    fun enableRetirement() = gate.track()

    fun stopDispatch(save: () -> Unit): Boolean = gate.tryRetire(save)

    fun addRetireAction(action: CancelHandle): CancelHandle = gate.addRetireAction(action)

    fun addRetireAction(action: () -> Unit): CancelHandle = gate.addRetireAction(action)

    @JvmStatic
    fun attach(api: XposedInterface) {
        check(api.apiVersion >= 102) { "libxposed API 102 required" }
        framework = api
        gate = HotReloadGate(onError = ::log)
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
        val currentGate = gate
        val handle =
            api()
                .hook(method)
                .apply { if (priority != null) setPriority(priority) }
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .setId("arrows-${ids.incrementAndGet()}")
                .intercept { chain ->
                    currentGate.invoke(chain) {
                        if (RuntimeHealthGuard.bypassed) chain.proceed() else callback.intercept(chain)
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
        val methodName = requireNotNull(name)
        val methods = type.declaredMethods.filter {
            it.name == DexSymbols.member(type, methodName, it.parameterTypes)
        }
        return hookAll(methods, callback)
    }

    @JvmStatic
    fun hookAllConstructors(
        type: Class<*>,
        callback: HookCallback,
    ): MutableSet<HookCallback.Unhook> = hookAll(type.declaredConstructors.asIterable(), callback)

    private fun hookAll(members: Iterable<Executable>, callback: HookCallback): MutableSet<HookCallback.Unhook> {
        val tx = HookTransaction(onError = ::log)
        val installed = linkedSetOf<HookCallback.Unhook>()
        try {
            for (member in members) {
                val handle = hook(member, callback)
                tx.addHook(handle.rawHandle)
                installed += handle
            }
            tx.commit()
            return installed
        } finally {
            tx.rollback()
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

/** 登録が成功した時点で、同じトランザクションの巻き戻し対象に加える。 */
internal fun HookTransaction.hook(method: Executable, callback: HookCallback, priority: Int? = null) {
    addHook(Hooks.hook(method, callback, priority).rawHandle)
}
