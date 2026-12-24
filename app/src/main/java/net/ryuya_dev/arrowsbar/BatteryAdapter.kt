package net.ryuya_dev.arrowsbar

import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.ryuya.xposedkit.snapshotKeys
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import net.ryuya_dev.arrowsbar.dex.ArrowsBarDexResolvers
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredField
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect

internal object DarkDispatcher {
    fun refresh(view: View) = runCatching {
        val loader = view.javaClass.classLoader
        val dependency = Reflect.findClass("com.android.systemui.Dependency", loader)
        val dispatcher = Reflect.findClass("com.android.systemui.plugins.DarkIconDispatcher", loader)
        val owner = Reflect.getStaticObjectField(dependency, "sDependency") ?: return@runCatching
        val source = Reflect.callMethod(owner, "getDependencyInner", dispatcher) ?: return@runCatching
        val receivers = Reflect.getObjectField(source, "mReceivers") as? Map<*, *>
        if (receivers?.containsKey(view) == true) Reflect.callMethod(source, "applyDark", view)
    }
}

internal object BatteryAdapter {
    private val standard = WeakHashMap<View, IntArray>()
    private val applied = WeakHashMap<View, Int>()
    private var applying = false
    private data class Contract(val type: Class<*>, val update: Method, val iconField: Field, val percentField: Field)
    @Volatile private var contract: Contract? = null

    fun install(loader: ClassLoader) {
        val meter = Reflect.findClass(ArrowsBarDexResolvers.BATTERY, loader).asSubclass(LinearLayout::class.java)
        val iconField = meter.compatibleDeclaredField("mBatteryIconView").apply {
            check(ImageView::class.java.isAssignableFrom(type))
            isAccessible = true
        }
        val percentField = meter.compatibleDeclaredField("mBatteryPercentView").apply {
            check(TextView::class.java.isAssignableFrom(type))
            isAccessible = true
        }
        val update = meter.compatibleDeclaredMethod("updateColors", Integer.TYPE, Integer.TYPE, Integer.TYPE)
            .apply { check(returnType == Void.TYPE); isAccessible = true }
        val resolved = Contract(meter, update, iconField, percentField)
        HookRegistry.hook(update, object : HookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (Looper.myLooper() !== Looper.getMainLooper()) return
                if (contract !== resolved || applying) return
                val view = param.thisObject as? View ?: return
                val original = IntArray(3) { param.args[it] as Int }
                standard[view] = original
                val adaptive = applied[view] ?: return
                param.args[0] = adaptive
                param.args[1] = background(adaptive, original[1])
                param.args[2] = adaptive
            }
        })
        contract = resolved
    }

    fun supports(view: View?) = contract?.type?.isInstance(view) == true
    fun icon(view: View) = contract?.takeIf { it.type.isInstance(view) }?.iconField?.get(view) as? ImageView
    fun percent(view: View) = contract?.takeIf { it.type.isInstance(view) }?.percentField?.get(view) as? TextView
    fun health() = if (contract != null) "ready" else "inactive"

    internal fun background(color: Int, original: Int) =
        (color and 0x00ffffff) or (original and -0x1000000)

    /** 静的な色のビューではディスパッチャーに登録されないため、描画中の値を保存する。 */
    private fun baseline(view: View): IntArray? {
        standard[view]?.let { return it }
        DarkDispatcher.refresh(view)
        standard[view]?.let { return it }
        return runCatching {
            val wrapper = Reflect.getObjectField(view, "mDrawable") as Drawable
            val drawable = Reflect.callMethod(wrapper, "getDrawable") ?: wrapper
            val fill = Reflect.getIntField(drawable, "fillColor")
            val paint = Reflect.getObjectField(drawable, "dualToneBackgroundFill") as Paint
            intArrayOf(fill, paint.color, Reflect.getIntField(view, "mTextColor")).also { standard[view] = it }
        }.getOrNull()
    }

    private fun paint(view: View, fill: Int, background: Int, single: Int): Boolean {
        val update = contract?.update ?: return false
        applying = true
        return try {
            runCatching { update.invoke(view, fill, background, single) }.onFailure(Hooks::log).isSuccess
        } finally {
            applying = false
        }
    }

    fun apply(view: View, color: Int) {
        if (applied[view] == color) return
        val original = baseline(view) ?: return
        if (paint(view, color, background(color, original[1]), color)) applied[view] = color
    }

    fun restore(view: View) {
        if (applied.remove(view) == null) return
        val original = standard.remove(view) ?: return
        paint(view, original[0], original[1], original[2])
    }

    fun reset() {
        try {
            applied.snapshotKeys().forEach { runCatching { restore(it) }.onFailure(Hooks::log) }
        } finally {
            applied.clear()
            standard.clear()
            contract = null
        }
    }
}
