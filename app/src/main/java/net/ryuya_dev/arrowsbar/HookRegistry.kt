package net.ryuya_dev.arrowsbar

import dev.ryuya.xposedkit.HookTransaction
import java.lang.reflect.Method
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.HookCallback.Unhook
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect
import net.ryuya_dev.arrowsbar.hook.hook

/** このモジュールが登録したフックのみを管理する。 */
object HookRegistry {
    private val lock = Any()
    private val hooks = mutableListOf<Unhook>()
    private val lifecycle = mutableListOf<Unhook>()

    internal fun constructors(type: Class<*>, callback: HookCallback) {
        val installed = Hooks.hookAllConstructors(type, callback)
        synchronized(lock) { lifecycle.addAll(installed) }
    }

    internal fun hook(method: Method, callback: HookCallback) {
        val installed = Hooks.hook(method, callback)
        synchronized(lock) { hooks.add(installed) }
    }

    @JvmStatic
    fun hook(owner: Class<*>?, name: String?, vararg parameters: Any?) {
        val installed = Reflect.findAndHookMethod(requireNotNull(owner), requireNotNull(name), *parameters)
        synchronized(lock) { hooks.add(installed) }
    }

    @JvmStatic
    fun lifecycle(owner: Class<*>?, name: String?, callback: HookCallback?) {
        val installed = Hooks.hookAllMethods(requireNotNull(owner), name, requireNotNull(callback))
        synchronized(lock) { lifecycle.addAll(installed) }
    }

    internal fun lifecycle(vararg callbacks: Pair<Method, HookCallback>) = register(lifecycle, callbacks)

    internal fun hooks(vararg callbacks: Pair<Method, HookCallback>) = register(hooks, callbacks)

    internal fun registerLifecycleTransaction(install: (HookTransaction) -> Unit) =
        registerTransaction(lifecycle, install)

    private fun register(destination: MutableList<Unhook>, callbacks: Array<out Pair<Method, HookCallback>>) {
        registerTransaction(destination) { tx ->
            for ((method, callback) in callbacks) tx.hook(method, callback)
        }
    }

    /** 一部の登録に失敗した場合は同じ機能のフックだけを巻き戻す。 */
    internal fun registerTransaction(destination: MutableList<Unhook>, install: (HookTransaction) -> Unit) {
        val tx = HookTransaction(onError = Hooks::log)
        try {
            install(tx)
            val installed = tx.commit().map(::Unhook)
            synchronized(lock) { destination.addAll(installed) }
        } finally {
            tx.rollback()
        }
    }

    @JvmStatic
    fun colorCount(): Int = synchronized(lock) { hooks.size }

    private fun clear(handles: MutableList<Unhook>) {
        val snapshot = synchronized(lock) { handles.toList().also { handles.clear() } }
        for (hook in snapshot.asReversed()) {
            runCatching { hook.unhook() }.onFailure(Hooks::log)
        }
    }

    @JvmStatic
    fun clearColors() = clear(hooks)

    @JvmStatic
    fun clear() {
        clearColors()
        clear(lifecycle)
    }
}
