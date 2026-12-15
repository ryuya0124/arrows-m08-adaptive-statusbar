package net.ryuya_dev.arrowsbar

import android.view.View
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredField
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.HookCallback.MethodHookParam
import net.ryuya_dev.arrowsbar.hook.Reflect
import java.lang.reflect.Modifier
import java.util.ArrayList
import java.util.WeakHashMap
import kotlin.jvm.JvmStatic

/** 通信アイコンの純正色を保持し、テーマ変更後も適応色を再適用する。 */
object ModernTintAdapter {
    private val standard: MutableMap<View?, IntArray?> = WeakHashMap<View?, IntArray?>()
    private val applied: MutableMap<View?, Int?> = WeakHashMap<View?, Int?>()
    private var applying: Boolean = false
    private var type: Class<*>? = null
    private var dispatcher: Class<*>? = null
    private var dependency: Class<*>? = null

    internal fun hasBindingContract(loader: ClassLoader?): Boolean = runCatching {
        val view = Reflect.findClass(
            "com.android.systemui.statusbar.pipeline.shared.ui.view.ModernStatusBarView", loader,
        ).asSubclass(View::class.java)
        val dispatcher = Reflect.findClass("com.android.systemui.plugins.DarkIconDispatcher", loader)
        val receiver = Reflect.findClass("com.android.systemui.plugins.DarkIconDispatcher\$DarkReceiver", loader)
        val implementation = Reflect.findClass(
            "com.android.systemui.statusbar.phone.DarkIconDispatcherImpl", loader,
        ).asSubclass(dispatcher)
        val dependency = Reflect.findClass("com.android.systemui.Dependency", loader)
        val int = Int::class.javaPrimitiveType!!
        check(receiver.isAssignableFrom(view))
        view.checkMethod("onDarkChangedWithContrast", Void.TYPE, false, ArrayList::class.java, int, int)
        view.checkMethod("setStaticDrawableColor", Void.TYPE, false, int, int)
        view.checkMethod("setDecorColor", Void.TYPE, false, int)
        dispatcher.checkMethod("getTint", int, true, Collection::class.java, View::class.java, int)
        dispatcher.checkMethod("getInverseTint", int, true, Collection::class.java, View::class.java, int)
        dependency.checkMethod("getDependencyInner", Any::class.java, false, Any::class.java)
        val singleton = dependency.compatibleDeclaredField("sDependency")
        check(singleton.type == dependency && Modifier.isStatic(singleton.modifiers))
        val receivers = implementation.compatibleDeclaredField("mReceivers")
        check(Map::class.java.isAssignableFrom(receivers.type) && !Modifier.isStatic(receivers.modifiers))
        implementation.checkMethod("applyDark", Void.TYPE, false, receiver)
    }.isSuccess

    private fun Class<*>.checkMethod(
        name: String, result: Class<*>, static: Boolean, vararg params: Class<*>,
    ) {
        val method = compatibleDeclaredMethod(name, *params)
        check(method.returnType == result && Modifier.isStatic(method.modifiers) == static)
    }

    @JvmStatic
    fun install(loader: ClassLoader?) {
        ModernTintAdapter.type =
            Reflect.findClass(
                "com.android.systemui.statusbar.pipeline.shared.ui.view.ModernStatusBarView",
                loader,
            )
        ModernTintAdapter.dispatcher =
            Reflect.findClass("com.android.systemui.plugins.DarkIconDispatcher", loader)
        ModernTintAdapter.dependency = Reflect.findClass("com.android.systemui.Dependency", loader)
        HookRegistry.hook(
            ModernTintAdapter.type,
            "onDarkChangedWithContrast",
            ArrayList::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            object : HookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (ModernTintAdapter.applying) return
                    val view: View? = param.thisObject as View?
                    val color: Int =
                        Reflect.callStaticMethod(
                            ModernTintAdapter.dispatcher!!,
                            "getTint",
                            param!!.args!![0],
                            view,
                            param!!.args!![1],
                        ) as Int
                    val inverse: Int =
                        Reflect.callStaticMethod(
                            ModernTintAdapter.dispatcher!!,
                            "getInverseTint",
                            param!!.args!![0],
                            view,
                            param!!.args!![2],
                        ) as Int
                    ModernTintAdapter.standard.put(view, intArrayOf(color, inverse))
                    // 純正側は直接バインディングを更新するので、描画前に適応色を戻す。
                    val adaptive = ModernTintAdapter.applied.get(view)
                    if (adaptive != null) ModernTintAdapter.paint(view, adaptive)
                }
            },
        )
        HookRegistry.hook(
            ModernTintAdapter.type,
            "setStaticDrawableColor",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            object : HookCallback() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ModernTintAdapter.applying) {
                        val view: View? = param.thisObject as View?
                        ModernTintAdapter.standard.put(
                            view,
                            intArrayOf(param!!.args!![0] as Int, param!!.args!![1] as Int),
                        )
                        val adaptive = ModernTintAdapter.applied.get(view)
                        if (adaptive != null) {
                            param!!.args!![0] = adaptive
                            param!!.args!![1] = adaptive xor 0x00ffffff
                        }
                    }
                }
            },
        )
    }

    @JvmStatic
    fun supports(view: View?): Boolean {
        return ModernTintAdapter.type != null && ModernTintAdapter.type!!.isInstance(view)
    }

    @JvmStatic
    fun canRestore(view: View?): Boolean {
        if (!ModernTintAdapter.standard.containsKey(view)) {
            DarkDispatcher.refresh(view ?: return false)
        }
        return ModernTintAdapter.standard.containsKey(view)
    }

    @JvmStatic
    fun reset() {
        ModernTintAdapter.standard.clear()
        ModernTintAdapter.applied.clear()
        ModernTintAdapter.type = null
    }

    @JvmStatic
    fun apply(view: View?, color: Int) {
        if (!ModernTintAdapter.canRestore(view) || ModernTintAdapter.applied.get(view) == color)
            return
        ModernTintAdapter.paint(view, color)
        ModernTintAdapter.applied.put(view, color)
    }

    @JvmStatic
    private fun paint(view: View?, color: Int) {
        ModernTintAdapter.applying = true
        try {
            Reflect.callMethod(view!!, "setStaticDrawableColor", color, color xor 0x00ffffff)
            Reflect.callMethod(view!!, "setDecorColor", color)
        } finally {
            ModernTintAdapter.applying = false
        }
    }

    @JvmStatic
    fun restore(view: View?) {
        ModernTintAdapter.applied.remove(view)
        val colors = ModernTintAdapter.standard.get(view)
        if (colors == null) return
        ModernTintAdapter.applying = true
        try {
            Reflect.callMethod(view!!, "setStaticDrawableColor", colors[0], colors[1])
            Reflect.callMethod(view!!, "setDecorColor", colors[0])
        } finally {
            ModernTintAdapter.applying = false
        }
    }
}
