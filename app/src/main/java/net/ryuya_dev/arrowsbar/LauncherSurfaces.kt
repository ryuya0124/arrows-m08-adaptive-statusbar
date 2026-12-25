package net.ryuya_dev.arrowsbar

import android.graphics.Matrix
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.SurfaceControl
import dev.ryuya.xposedkit.HookTransaction
import dev.ryuya.xposedkit.snapshotPairs
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect
import net.ryuya_dev.arrowsbar.hook.hook

/** 受信したアプリのサーフェスだけをメインスレッドで追跡する。弱参照のキーを値に持たせない。 */
internal class LauncherSurfaces(
    private val main: Handler,
    private val owner: LauncherMotion,
) {
    private class TrackedTarget(
        val taskId: Int, val mode: Int, val bounds: Rect, localX: Int, localY: Int,
    ) {
        val rootOffsetX = bounds.left - localX
        val rootOffsetY = bounds.top - localY
        var lastDraw = -1L
        val state = Transform().apply {
            x = localX.toFloat()
            y = localY.toFloat()
            crop.set(0, 0, bounds.width(), bounds.height())
        }
    }

    internal class Transform {
        private var cropValue: Rect? = null
        private var matrixValue: Matrix? = null
        val crop get() = cropValue ?: Rect().also { cropValue = it }
        val matrix get() = matrixValue ?: Matrix().also { matrixValue = it }
        var changes = 0
        var useMatrix = false
        var scaleX = 1f
        var scaleY = 1f
        var x = 0f
        var y = 0f
        var radius = 0f
        var alpha = 1f
        var visible = true
        var layer = 0
        var positioned = false

        /** 適用時点の値に差分だけを重ね、別のトランザクションが更新した項目は維持する。 */
        fun merge(change: Transform, values: FloatArray) {
            val flags = change.changes
            if (flags and CROP != 0) crop.set(change.crop)
            if (flags and MATRIX != 0) {
                useMatrix = change.useMatrix
                if (useMatrix) matrix.set(change.matrix)
                scaleX = change.scaleX
                scaleY = change.scaleY
                positioned = true
            }
            if (flags and POSITION != 0) {
                x = change.x
                y = change.y
                if (useMatrix) {
                    matrix.getValues(values)
                    values[Matrix.MTRANS_X] = x
                    values[Matrix.MTRANS_Y] = y
                    matrix.setValues(values)
                }
                positioned = true
            }
            if (flags and RADIUS != 0) radius = change.radius
            if (flags and ALPHA != 0) alpha = change.alpha
            if (flags and VISIBILITY != 0) visible = change.visible
            if (flags and LAYER != 0) layer = change.layer
        }

        companion object {
            const val POSITION = 1
            const val MATRIX = 2
            const val CROP = 4
            const val RADIUS = 8
            const val ALPHA = 16
            const val VISIBILITY = 32
            const val LAYER = 64
        }
    }

    /** 再利用時は前回の変更フラグのみを消去する。 */
    private class Batch {
        val targets = ArrayList<TrackedTarget>(2)
        val changes = ArrayList<Transform>(2)
        fun edit(target: TrackedTarget): Transform {
            val index = targets.indexOf(target)
            if (index >= 0) return changes[index]
            if (changes.size == targets.size) changes.add(Transform())
            val change = changes[targets.size]
            change.changes = 0
            targets.add(target)
            return change
        }
    }

    private val trackedTargets = WeakHashMap<SurfaceControl, TrackedTarget>()
    private val batches = WeakHashMap<Any, Batch>()
    private val screen = RectF()
    private val values = FloatArray(9)
    private val float = java.lang.Float.TYPE
    private val surface = SurfaceControl::class.java
    private val transaction = SurfaceControl.Transaction::class.java

    fun clear() {
        trackedTargets.clear()
        batches.clear()
    }

    fun layer(leash: SurfaceControl) = trackedTargets[leash]?.state?.layer ?: 0

    private fun register(target: Any) {
        if (!owner.connected()) return
        val leash = Reflect.getObjectField(target, "leash") as? SurfaceControl ?: return
        val id = owner.task(target) ?: return
        val bounds = Reflect.getObjectField(target, "screenSpaceBounds") as? Rect ?: return
        if (bounds.isEmpty) return
        val local = runCatching { Reflect.getObjectField(target, "localBounds") }.getOrNull() as? Rect
        val position = runCatching { Reflect.getObjectField(target, "position") }.getOrNull() as? Point
        if (trackedTargets[leash]?.taskId == id) return
        trackedTargets[leash] = TrackedTarget(id, Reflect.getIntField(target, "mode"), Rect(bounds),
            local?.left ?: position?.x ?: bounds.left, local?.top ?: position?.y ?: bounds.top)
    }

    fun install(type: Class<*>, handles: MutableList<HookCallback.Unhook>) {
        HookRegistry.registerTransaction(handles) { install(type, it) }
    }

    fun install(type: Class<*>, tx: HookTransaction) {
        val registration = object : HookCallback() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.hasThrowable() || !owner.connected()) return
                val target = param.thisObject ?: return
                if (Looper.myLooper() === main.looper) register(target)
                else main.post { runCatching { register(target) }.onFailure(Hooks::log) }
            }
        }
        tx.hook(type.getDeclaredConstructor(Parcel::class.java), registration)
        // 一部の遷移はホーム側で対象を組み立てるため、通常のコンストラクタも拾う。
        for (constructor in type.declaredConstructors) {
            if (constructor.parameterTypes.firstOrNull() == Integer.TYPE) tx.hook(constructor, registration)
        }

        fun observe(name: String, vararg params: Class<*>, ownerType: Class<*> = transaction) {
            val method = try {
                ownerType.getDeclaredMethod(name, *params)
            } catch (_: NoSuchMethodException) {
                return
            }
            val matrixObject = name == "setMatrix" && params.size == 3
            val argumentCount = params.size
            tx.hook(method, object : HookCallback() {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    // 通常時には引数の配列化もフック用オブジェクトの生成も行わない。
                    if (Looper.myLooper() !== main.looper || trackedTargets.isEmpty() || !owner.connected())
                        return chain.proceed()
                    val result = chain.proceed()
                    try {
                        val receiver = chain.thisObject ?: return result
                        when (name) {
                            "apply" -> commit(receiver)
                            "applyTransactionOnDraw" -> if (result == true) chain.args.firstOrNull()?.let(::commit)
                            else -> {
                                val args = chain.args
                                if (args.size == argumentCount) update(receiver, name, matrixObject, args)
                            }
                        }
                    } catch (error: Throwable) {
                        clear()
                        Hooks.log(error)
                    }
                    return result
                }
            })
        }
        observe("setPosition", surface, float, float)
        observe("setMatrix", surface, float, float, float, float)
        observe("setMatrix", surface, Matrix::class.java, FloatArray::class.java)
        observe("setScale", surface, float, float)
        observe("setCrop", surface, Rect::class.java)
        observe("setWindowCrop", surface, Rect::class.java)
        observe("setAlpha", surface, float)
        observe("setCornerRadius", surface, float)
        observe("setVisibility", surface, java.lang.Boolean.TYPE)
        observe("setLayer", surface, Integer.TYPE)
        observe("apply")
        observe("apply", java.lang.Boolean.TYPE)
        val viewRoot = runCatching { Class.forName("android.view.ViewRootImpl") }.onFailure(Hooks::log).getOrNull()
        if (viewRoot != null) observe("applyTransactionOnDraw", transaction, ownerType = viewRoot)
    }

    private fun update(tx: Any, name: String, matrixObject: Boolean, args: List<*>) {
        val target = trackedTargets[args.firstOrNull()] ?: return
        val change = batches.getOrPut(tx) { Batch() }.edit(target)
        when (name) {
            "setPosition" -> {
                change.x = args[1] as Float
                change.y = args[2] as Float
                change.changes = change.changes or Transform.POSITION
            }
            "setMatrix", "setScale" -> {
                if (matrixObject) {
                    val matrix = args[1] as? Matrix ?: return
                    change.useMatrix = true
                    change.matrix.set(matrix)
                    change.matrix.getValues(values)
                    change.x = values[Matrix.MTRANS_X]
                    change.y = values[Matrix.MTRANS_Y]
                    change.changes = change.changes or Transform.POSITION
                } else {
                    change.useMatrix = false
                    change.scaleX = args[1] as Float
                    change.scaleY = args.last() as Float
                }
                change.changes = change.changes or Transform.MATRIX
            }
            "setCrop", "setWindowCrop" -> {
                val crop = args[1] as? Rect
                if (crop == null) change.crop.set(0, 0, target.bounds.width(), target.bounds.height())
                else change.crop.set(crop)
                change.changes = change.changes or Transform.CROP
            }
            "setCornerRadius" -> {
                change.radius = args[1] as Float
                change.changes = change.changes or Transform.RADIUS
            }
            "setAlpha" -> {
                change.alpha = args[1] as Float
                change.changes = change.changes or Transform.ALPHA
            }
            "setVisibility" -> {
                change.visible = args[1] as Boolean
                change.changes = change.changes or Transform.VISIBILITY
            }
            "setLayer" -> {
                change.layer = args[1] as Int
                change.changes = change.changes or Transform.LAYER
            }
        }
    }

    private fun commit(tx: Any) {
        val batch = batches[tx] ?: return
        if (batch.targets.isEmpty()) return
        var front: TrackedTarget? = null
        var hidden = false
        val now = SystemClock.uptimeMillis()
        for (i in batch.targets.indices) {
            val target = batch.targets[i]
            val state = target.state
            state.merge(batch.changes[i], values)
            target.lastDraw = now
            if (!state.visible || state.alpha <= .001f) {
                if (owner.follows(target.taskId)) hidden = true
            } else if (state.positioned && !state.crop.isEmpty &&
                MotionProgress.inFront(state.visible, state.alpha, state.layer, front?.state?.layer ?: Int.MIN_VALUE)
            ) front = target
        }
        batch.targets.clear()
        // 前面だけを隠した場合は、直前まで描画されていた背面へ引き継ぐ。
        if (front == null && hidden) {
            for ((leash, other) in trackedTargets.snapshotPairs()) {
                val state = other.state
                if (leash.isValid && now - other.lastDraw in 0..120 && state.positioned &&
                    !state.crop.isEmpty && MotionProgress.inFront(state.visible, state.alpha, state.layer,
                        front?.state?.layer ?: Int.MIN_VALUE)
                ) front = other
            }
            if (front == null) owner.hidden()
        }
        val selected = front ?: return
        val state = selected.state
        val crop = state.crop
        var radius = 0f
        if (state.useMatrix) {
            screen.set(crop)
            state.matrix.mapRect(screen)
            screen.offset(selected.rootOffsetX.toFloat(), selected.rootOffsetY.toFloat())
            radius = state.matrix.mapRadius(state.radius)
        } else {
            MotionProgress.mapSurface(state.x, state.y, selected.rootOffsetX, selected.rootOffsetY,
                crop.left, crop.top, crop.right, crop.bottom, state.scaleX, state.scaleY, state.radius
            ) { left, top, right, bottom, screenRadius ->
                screen.set(left, top, right, bottom)
                radius = screenRadius
            }
        }
        owner.offer(selected.taskId, selected.mode == 0, screen, state.alpha, radius, MotionSource.SURFACE, state.layer)
    }
}
