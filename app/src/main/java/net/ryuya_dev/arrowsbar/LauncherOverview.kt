package net.ryuya_dev.arrowsbar

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Looper
import android.view.View
import java.lang.ref.WeakReference
import net.ryuya_dev.arrowsbar.dex.ArrowsBarDexResolvers as Names
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredField
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect

/** 履歴の描画後に、現在中央にある単独カードのプレビュー領域だけを取得する。 */
internal class LauncherOverview(loader: ClassLoader, private val owner: LauncherMotion) {
    private val recents = Reflect.findClass(Names.RECENTS, loader).asSubclass(View::class.java)
    private val task = Reflect.findClass(Names.TASK_VIEW, loader).asSubclass(View::class.java)
    private val enabled = recents.compatibleDeclaredField("mOverviewStateEnabled").apply { isAccessible = true }
    private val current = recents.compatibleDeclaredMethod("getCurrentPageTaskView")
    private val nearest = runCatching { recents.compatibleDeclaredMethod("getTaskViewNearestToCenterOfScreen") }.getOrNull()
    private val containers = runCatching { task.compatibleDeclaredMethod("getTaskContainers") }.getOrNull()
    private var boundContainer = WeakReference<Any>(null)
    private var boundPreview = WeakReference<View>(null)
    private var boundId = -1
    private val ids = task.compatibleDeclaredMethod("getTaskIds")
    private val snapshots = task.compatibleDeclaredMethod("getSnapshotViews")
    private val params = task.compatibleDeclaredField("thumbnailFullscreenParams").apply { isAccessible = true }
    private val corner = params.type.compatibleDeclaredMethod("getCurrentCornerRadius")
    private val matrix = Matrix()
    private val bounds = RectF()
    private var host = WeakReference<View>(null)
    private var failed = false

    fun install(): HookCallback.Unhook = Hooks.hook(
        recents.getDeclaredMethod("dispatchDraw", Canvas::class.java),
        object : HookCallback() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (failed || !owner.connected() || param.hasThrowable() ||
                    Looper.myLooper() !== Looper.getMainLooper()) return
                val view = param.thisObject as? View ?: return
                if (host.get() !== view) host = WeakReference(view)
                if (!refresh()) owner.endOverview()
            }
        },
    )

    fun refresh(): Boolean {
        val view = host.get() ?: return false
        if (failed || !view.isAttachedToWindow || !view.isShown || view.windowVisibility != View.VISIBLE) return false
        return try {
            if (!enabled.getBoolean(view)) return false
            val card = nearest?.invoke(view) ?: current.invoke(view) ?: return false
            if (!task.isInstance(card)) return false
            // 再バインド時に入れ替わるコンテナを目印に、配列を作る取得処理を初回に限定する。
            val container = (containers?.invoke(card) as? List<*>)?.singleOrNull()
            var image = boundPreview.get()
            if (container == null || boundContainer.get() !== container || image == null) {
                val id = (ids.invoke(card) as? IntArray)?.singleOrNull() ?: return false
                image = (snapshots.invoke(card) as? Array<*>)?.singleOrNull() as? View ?: return false
                boundId = id
                boundContainer = WeakReference(container)
                boundPreview = WeakReference(image)
            }
            if (!image.isShown || image.width <= 0 || image.height <= 0) return false
            var alpha = image.alpha
            var parent = image.parent
            while (parent is View) {
                alpha *= parent.alpha
                parent = parent.parent
            }
            if (alpha <= .01f) return false
            matrix.reset()
            image.transformMatrixToGlobal(matrix)
            bounds.set(0f, 0f, image.width.toFloat(), image.height.toFloat())
            matrix.mapRect(bounds)
            val drawParams = params.get(card) ?: return false
            val rawRadius = corner.invoke(drawParams) as? Float ?: return false
            val radius = matrix.mapRadius(rawRadius)
            owner.offer(boundId, false, bounds, alpha, radius, MotionSource.OVERVIEW)
            true
        } catch (error: Throwable) {
            // ROM 差異で履歴だけが非対応の場合も起動・終了の監視は続ける。
            failed = true
            Hooks.log(error)
            false
        }
    }
}
