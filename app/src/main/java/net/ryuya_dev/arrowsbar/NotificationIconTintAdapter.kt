package net.ryuya_dev.arrowsbar

import android.os.Looper
import android.view.View
import android.widget.ImageView
import dev.ryuya.xposedkit.snapshotKeys
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredField
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.HookCallback.MethodHookParam
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect
import java.util.WeakHashMap

/** 通知ドットはアイコン本体と別の描画色を使用する。 */
internal object NotificationIconTintAdapter {
    private const val OWNER = "com.android.systemui.statusbar.StatusBarIconView"
    private val colors = WeakHashMap<View, IconDecorTint>()
    @Volatile private var type: Class<*>? = null
    private var painting = false

    fun install(loader: ClassLoader?) {
        try {
            val owner = Reflect.findClass(OWNER, loader)
            check(ImageView::class.java.isAssignableFrom(owner))
            check(owner.compatibleDeclaredField("mDecorColor").type == Int::class.javaPrimitiveType)
            check(
                owner.compatibleDeclaredMethod("getVisibleState").returnType ==
                    Int::class.javaPrimitiveType
            )
            check(
                owner
                    .compatibleDeclaredMethod("setDecorColor", Int::class.javaPrimitiveType)
                    .returnType == Void.TYPE
            )
            HookRegistry.hook(
                owner,
                "setDecorColor",
                Int::class.javaPrimitiveType,
                object : HookCallback() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (Looper.myLooper() !== Looper.getMainLooper()) return
                        if (painting) return
                        val state = colors[param.thisObject] ?: return
                        val native = param.args.firstOrNull() as? Int ?: return
                        param.args[0] = state.nativeChanged(native)
                    }
                },
            )
            type = owner
        } catch (error: Exception) {
            type = null
            Hooks.log("ArrowsBar: notification decoration unavailable: $error")
        }
    }

    fun supports(view: View): Boolean = type?.isInstance(view) == true

    fun hidden(view: View): Boolean =
        supports(view) && Reflect.callMethod(view, "getVisibleState") == 2

    fun apply(view: View, color: Int) {
        if (!supports(view)) return
        val state =
            colors.getOrPut(view) { IconDecorTint(Reflect.getIntField(view, "mDecorColor")) }
        val before = state.current()
        val after = state.apply(color)
        if (before != after) paint(view, after)
    }

    fun restore(view: View) {
        val state = colors.remove(view) ?: return
        paint(view, state.restore())
    }

    private fun paint(view: View, color: Int) {
        painting = true
        try {
            Reflect.callMethod(view, "setDecorColor", color)
        } finally {
            painting = false
        }
    }

    fun reset() {
        try {
            colors.snapshotKeys().forEach { view -> runCatching { restore(view) }.onFailure(Hooks::log) }
        } finally {
            type = null
            colors.clear()
        }
    }
}
