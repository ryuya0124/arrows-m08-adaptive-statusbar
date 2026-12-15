package net.ryuya_dev.arrowsbar

import android.content.Context
import android.database.ContentObserver
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.SurfaceControl
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import net.ryuya_dev.arrowsbar.dex.ArrowsBarDexResolvers as Names
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.HookCallback.MethodHookParam
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect

/** FjHome の変換結果だけを読み取り、対象アプリの画像や名前は送信しない。 */
internal class LauncherMotion(
    private val context: Context,
    private val loader: ClassLoader,
    private val guard: CrashGuard,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = BackgroundExecutors.serial("ArrowsBarMotionConfig")
    private val handles = mutableListOf<HookCallback.Unhook>()
    private var endpoint: IBinder? = null
    private var revision = 0
    private var retired = false
    private var last: MotionFrame? = null
    private var session = 0L
    private val timeout = Runnable { finish() }
    private val retry = Runnable { refresh() }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (uri?.lastPathSegment in listOf(null, "enabled", "motion", "motion_endpoint")) refresh()
        }
    }

    init {
        context.contentResolver.registerContentObserver(ConfigProvider.URI!!, true, observer)
        refresh()
    }

    private fun refresh() {
        if (retired) return
        main.removeCallbacks(retry)
        val request = ++revision
        worker.execute {
            var wanted = true
            val binder = runCatching {
                context.contentResolver.acquireUnstableContentProviderClient(ConfigProvider.URI!!)?.use {
                    val config = it.call("config", null, null) ?: return@use null
                    wanted = config.getBoolean("enabled") && config.getBoolean("motion", true)
                    if (wanted) it.call("motion_endpoint", null, null)?.getBinder("motion_endpoint") else null
                }
            }.getOrNull()?.takeIf { it.isBinderAlive }
            main.post {
                if (retired || request != revision) return@post
                if (binder !== endpoint) {
                    disable()
                    if (binder != null) {
                        endpoint = binder
                        runCatching {
                            guard.arm()
                            optional(::installSimulator)
                            optional(::installTransactions)
                            check(handles.isNotEmpty()) { "No FjHome motion path" }
                        }.onFailure(::fail)
                    }
                }
                if (wanted && binder == null) main.postDelayed(retry, 3000)
            }
        }
    }

    private fun optional(install: () -> Unit) {
        val start = handles.size
        runCatching(install).onFailure {
            while (handles.size > start) handles.removeAt(handles.lastIndex).unhook()
            Hooks.log(it)
        }
    }

    private fun observe(method: Method, action: (MethodHookParam) -> Unit) {
        check(!Modifier.isStatic(method.modifiers))
        handles += Hooks.hook(method, object : HookCallback() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.hasThrowable() || Looper.myLooper() !== main.looper || retired || endpoint == null) return
                runCatching { action(param) }.onFailure(::fail)
            }
        })
    }

    private fun type(name: String) = Reflect.findClass(name, loader)
    private fun Class<*>.checked(name: String, result: Class<*>, vararg params: Class<*>) =
        compatibleDeclaredMethod(name, *params).apply {
            check(returnType == result && !Modifier.isStatic(modifiers))
            isAccessible = true
        }

    private val targetType by lazy { type("android.view.RemoteAnimationTarget") }

    private fun task(target: Any): Int? {
        val id = Reflect.getIntField(target, "taskId")
        if (id < 0) return null
        val config = Reflect.getObjectField(target, "windowConfiguration") ?: return null
        return id.takeUnless { Reflect.callMethod(config, "getActivityType") == 2 }
    }

    private fun installSimulator() {
        val simulator = type(Names.SIMULATOR)
        val params = type(Names.TRANSFORM)
        val bounds = simulator.checked("getCurrentRect", RectF::class.java)
        val radius = simulator.checked("getCurrentCornerRadius", java.lang.Float.TYPE)
        val alpha = params.checked("getTargetAlpha", java.lang.Float.TYPE)
        val build = simulator.checked("onBuildTargetParams", Void.TYPE, type(Names.PROPERTIES), targetType, params)
        observe(build) { call ->
            val target = call.args[1] ?: return@observe
            val id = task(target) ?: return@observe
            val opening = Reflect.getIntField(target, "mode") == 0
            val rect = bounds.invoke(call.thisObject) as? RectF ?: return@observe
            val opacity = alpha.invoke(call.args[2]) as Float
            val corner = radius.invoke(call.thisObject) as Float
            send(id, opening, rect, opacity, corner, interactive = !opening)
        }
    }

    private class Transform(val task: Int) {
        val matrix = Matrix()
        val crop = RectF()
        var alpha = 1f
        var radius = 0f
        var hasMatrix = false
    }

    private val openingTasks = WeakHashMap<SurfaceControl, Int>()
    private val transactions = WeakHashMap<Any, Transform>()
    private val properties = WeakHashMap<Any, Transform>()

    /** 各アニメーションの対象配列からアプリのレイヤーだけを対応付ける。 */
    private fun installTransactions() {
        val targets = type(Names.TARGETS)
        val tx = type(Names.TRANSACTION)
        val props = type(Names.PROPERTIES)
        val targetArray = java.lang.reflect.Array.newInstance(targetType, 0).javaClass
        val constructors = targets.declaredConstructors.filter { it.parameterTypes.firstOrNull() == targetArray }
        check(constructors.isNotEmpty())
        for (constructor in constructors) {
            handles += Hooks.hook(constructor, object : HookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (Looper.myLooper() !== main.looper || retired || endpoint == null || param.hasThrowable()) return
                    val apps = param.args.firstOrNull() as? Array<*> ?: return
                    runCatching {
                        for (target in apps) {
                            if (target == null) continue
                            val leash = Reflect.getObjectField(target, "leash") as? SurfaceControl ?: continue
                            openingTasks.remove(leash)
                            if (Reflect.getIntField(target, "mode") != 0) continue
                            val id = task(target) ?: continue
                            openingTasks[leash] = id
                        }
                    }.onFailure(::fail)
                }
            })
        }
        observe(tx.checked("forSurface", props, SurfaceControl::class.java)) { call ->
            val id = openingTasks[call.args[0]] ?: return@observe
            val owner = call.thisObject ?: return@observe
            val surface = call.getResult() ?: return@observe
            val transform = transactions[owner]?.takeIf { it.task == id } ?: Transform(id)
            transactions[owner] = transform
            properties[surface] = transform
        }
        observe(props.checked("setMatrix", props, Matrix::class.java)) {
            val transform = properties[it.thisObject] ?: return@observe
            transform.matrix.set(it.args[0] as Matrix)
            transform.hasMatrix = true
        }
        observe(props.checked("setWindowCrop", props, Rect::class.java)) {
            val transform = properties[it.thisObject] ?: return@observe
            val crop = it.args[0] as? Rect
            if (crop == null) transform.crop.setEmpty() else transform.crop.set(crop)
        }
        observe(props.checked("setAlpha", props, java.lang.Float.TYPE)) {
            properties[it.thisObject]?.alpha = it.args[0] as Float
        }
        observe(props.checked("setCornerRadius", props, java.lang.Float.TYPE)) {
            properties[it.thisObject]?.radius = it.args[0] as Float
        }
        observe(type(Names.APPLIER).checked("scheduleApply", Void.TYPE, tx)) {
            val transform = transactions.remove(it.args[0]) ?: return@observe
            if (transform.hasMatrix && !transform.crop.isEmpty) {
                transform.matrix.mapRect(transform.crop)
                send(transform.task, true, transform.crop, transform.alpha,
                    transform.matrix.mapRadius(transform.radius), interactive = false)
            }
        }
    }

    private fun send(id: Int, opening: Boolean, rect: RectF, alpha: Float, radius: Float, interactive: Boolean) {
        val now = SystemClock.uptimeMillis()
        val previous = last
        if (previous == null || previous.taskId != id || previous.opening != opening) {
            session = maxOf(session + 1, SystemClock.elapsedRealtimeNanos())
        }
        val frame = MotionFrame(session, now, opening, id, interactive, false, rect.left, rect.top,
            rect.width(), rect.height(), alpha.coerceIn(0f, 1f), -1f, radius.coerceAtLeast(0f), false)
        val display = context.resources.displayMetrics
        if (!frame.valid(display.widthPixels, display.heightPixels, now)) return
        transmit(frame)
        last = frame
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 120)
    }

    private fun transmit(frame: MotionFrame) {
        val binder = endpoint ?: return
        val parcel = Parcel.obtain()
        try {
            frame.write(parcel)
            check(binder.transact(IBinder.FIRST_CALL_TRANSACTION, parcel, null, IBinder.FLAG_ONEWAY))
        } finally {
            parcel.recycle()
        }
    }

    private fun finish() {
        main.removeCallbacks(timeout)
        val frame = last ?: return
        last = null
        runCatching { transmit(frame.copy(time = SystemClock.uptimeMillis(), end = true)) }.onFailure(Hooks::log)
    }

    private fun disable() {
        finish()
        endpoint = null
        handles.forEach { runCatching(it::unhook).onFailure(Hooks::log) }
        handles.clear()
        transactions.clear()
        properties.clear()
        openingTasks.clear()
        guard.disarm()
    }

    private fun fail(error: Throwable) {
        close()
        guard.initializationFailed(error)
    }

    fun readyForHotReload() = worker.activeCount == 0 && worker.queue.isEmpty()

    fun close() {
        if (retired) return
        retired = true
        main.removeCallbacksAndMessages(null)
        disable()
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        worker.shutdown()
    }
}
