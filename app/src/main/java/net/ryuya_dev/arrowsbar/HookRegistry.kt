package net.ryuya_dev.arrowsbar

import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.HookCallback.Unhook
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect
import java.lang.reflect.Method
import java.util.ArrayList
import kotlin.jvm.JvmStatic
import kotlin.math.log

/** このモジュールが登録したフックのみを管理する。 */
object HookRegistry {
    internal fun constructors(type: Class<*>, callback: HookCallback) {
        lifecycle.addAll(Hooks.hookAllConstructors(type, callback))
    }

    internal fun hook(method: Method, callback: HookCallback) {
        hooks.add(Hooks.hook(method, callback))
    }

    private val hooks: MutableList<Unhook?> = ArrayList<Unhook?>()
    private val lifecycle: MutableList<Unhook?> = ArrayList<Unhook?>()

    @JvmStatic
    fun hook(owner: Class<*>?, name: String?, vararg parameters: Any?) {
        HookRegistry.hooks.add(Reflect.findAndHookMethod(owner!!, name!!, *parameters))
    }

    @JvmStatic
    fun lifecycle(owner: Class<*>?, name: String?, callback: HookCallback?) {
        HookRegistry.lifecycle.addAll(Hooks.hookAllMethods(owner!!, name, callback!!))
    }

    /** 一部の登録に失敗した場合は同じ機能のフックだけを巻き戻す。 */
    internal fun lifecycle(vararg callbacks: Pair<Method, HookCallback>) = register(lifecycle, callbacks)

    internal fun hooks(vararg callbacks: Pair<Method, HookCallback>) = register(hooks, callbacks)

    private fun register(destination: MutableList<Unhook?>, callbacks: Array<out Pair<Method, HookCallback>>) {
        val installed = mutableListOf<Unhook?>()
        try {
            for ((method, callback) in callbacks) installed.add(Hooks.hook(method, callback))
            destination.addAll(installed)
        } catch (error: Throwable) {
            clear(installed)
            throw error
        }
    }

    @JvmStatic
    fun colorCount(): Int {
        return HookRegistry.hooks.size
    }

    @JvmStatic
    private fun clear(handles: MutableList<Unhook?>) {
        for (hook in handles) {
            try {
                hook!!.unhook()
            } catch (error: Throwable) {
                Hooks.log(error)
            }
        }
        handles.clear()
    }

    @JvmStatic
    fun clearColors() {
        HookRegistry.clear(HookRegistry.hooks)
    }

    @JvmStatic
    fun clear() {
        HookRegistry.clearColors()
        HookRegistry.clear(HookRegistry.lifecycle)
    }
}
