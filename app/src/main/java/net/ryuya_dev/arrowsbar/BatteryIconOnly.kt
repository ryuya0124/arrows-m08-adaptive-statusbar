package net.ryuya_dev.arrowsbar

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.LinearLayout
import java.lang.reflect.Field
import java.lang.reflect.Method
import net.ryuya_dev.arrowsbar.BatteryIconOnlyPolicy.Surface
import net.ryuya_dev.arrowsbar.dex.ArrowsBarDexResolvers
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredField
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect

internal object BatteryIconOnly {
    const val KEY = "battery_icon_only"
    const val QUICK_PANEL_KEY = "battery_icon_only_quick_panel"
    private const val MODE_OFF = 2
    private val watched = java.util.WeakHashMap<View, Unit>()
    private val listener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            if (bar || panel) refresh(view)
        }

        override fun onViewDetachedFromWindow(view: View) = Unit
    }
    private var meter: Class<*>? = null
    private lateinit var mode: Field
    private lateinit var update: Method
    @Volatile private var bar = false
    @Volatile private var panel = false

    private fun selected(view: View): Boolean {
        val hierarchy = generateSequence(view) { it.parent as? View }.toList()
        val ids = hierarchy.map { node ->
            val rawId = node.id
            if ((rawId ushr 24) == 0 || (rawId ushr 24) == 0xff) ""
            else runCatching { node.resources.getResourceEntryName(rawId) }.getOrDefault("")
        }
        return when (BatteryIconOnlyPolicy.classifySurface(ids, hierarchy.map { it.javaClass.name })) {
            Surface.STATUS_BAR -> bar
            Surface.QUICK_PANEL -> panel
            Surface.EXCLUDED -> false
        }
    }

    fun install(loader: ClassLoader) {
        val type = Reflect.findClass(ArrowsBarDexResolvers.BATTERY, loader).asSubclass(LinearLayout::class.java)
        mode = type.compatibleDeclaredField("mShowPercentMode").apply {
            check(this.type == Integer.TYPE)
            isAccessible = true
        }
        update = type.compatibleDeclaredMethod("updateShowPercent").apply {
            check(returnType == Void.TYPE)
            isAccessible = true
        }
        HookRegistry.lifecycle(update to object : HookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!bar && !panel) return
                val view = param.thisObject as? View ?: return
                if (!selected(view)) return
                // 呼び出しごとに保存するため、再入時も外側の一時値が維持される。
                param.setObjectExtra(KEY, mode.getInt(view))
                mode.setInt(view, MODE_OFF)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val original = param.getObjectExtra(KEY) as? Int ?: return
                mode.setInt(param.thisObject, original)
            }
        })
        synchronized(watched) { meter = type }
        // コンストラクタ内では親階層が未確定なので、接続時にも再判定する。
        HookRegistry.constructors(type, object : HookCallback() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                if (!param.hasThrowable()) watch(view)
            }
        })
    }

    private fun watch(view: View) {
        synchronized(watched) {
            if (meter != null && watched.put(view, Unit) == null) view.addOnAttachStateChangeListener(listener)
        }
    }

    private fun refresh(view: View) {
        runCatching {
            update.invoke(view)
            view.requestLayout()
            view.invalidate()
        }.onFailure(Hooks::log)
    }

    fun configure(statusBar: Boolean, quickPanel: Boolean): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (bar == statusBar && panel == quickPanel) return false
        bar = statusBar
        panel = quickPanel
        val type = meter ?: return false
        fun visit(view: View) {
            if (type.isInstance(view)) {
                watch(view)
                refresh(view)
            }
            else if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        runCatching { WindowInspector.getGlobalWindowViews().forEach(::visit) }.onFailure(Hooks::log)
        return true
    }

    fun statusSummary() = "statusBar=$bar, quickPanel=$panel"
    fun reset() {
        configure(false, false)
        synchronized(watched) {
            meter = null
            watched.keys.toList().forEach { view ->
                runCatching { view.removeOnAttachStateChangeListener(listener) }.onFailure(Hooks::log)
            }
            watched.clear()
        }
    }
}
