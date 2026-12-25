package net.ryuya_dev.arrowsbar

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.view.InputEvent
import android.view.MotionEvent
import io.github.libxposed.api.XposedInterface
import android.database.ContentObserver
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.SurfaceControl
import dev.ryuya.xposedkit.AutoDeoptSession
import dev.ryuya.xposedkit.HookTransaction
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.RejectedExecutionException
import net.ryuya_dev.arrowsbar.dex.ArrowsBarDexResolvers as Names
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.HookCallback.MethodHookParam
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect
import net.ryuya_dev.arrowsbar.hook.hook

/** 同一描画内ではホームの確定した座標を直接のサーフェス操作より優先する。 */
internal enum class MotionSource { SURFACE, SIMULATOR, OVERVIEW, APPLIER }

private class EndpointDisconnectedException : IllegalStateException("Motion endpoint disconnected")

internal fun isEndpointDisconnect(error: Throwable): Boolean =
    error is DeadObjectException || error is EndpointDisconnectedException

internal fun checkEndpointTransaction(accepted: Boolean) {
    if (!accepted) throw EndpointDisconnectedException()
}

/** 新規フレームの受付と、送信済みセッションの終了通知を独立して管理する。 */
internal class MotionDelivery {
    @Volatile var retired = false
        private set
    var last: MotionFrame? = null
        private set

    fun sent(frame: MotionFrame) {
        if (!retired) last = frame
    }

    fun retire() {
        retired = true
    }

    fun takeEnd(now: Long): MotionFrame? {
        val frame = last ?: return null
        last = null
        return frame.copy(time = now, end = true)
    }
}

/** FjHome の変換結果だけを読み取り、対象アプリの画像や名前は送信しない。 */
internal class LauncherMotion(
    private val context: Context,
    private val loader: ClassLoader,
    private val guard: CrashGuard,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = BackgroundExecutors.hostSerial("ArrowsBarMotionConfig")
    private val handles = mutableListOf<HookCallback.Unhook>()
    private var deopt: AutoDeoptSession? = null
    @Volatile private var endpoint: IBinder? = null
    @Volatile private var revision = 0
    private val refreshRequest = LatestRequest()
    private val backoff = EndpointBackoff()
    private val delivery = MotionDelivery()
    private val retired get() = delivery.retired
    private val last get() = delivery.last
    private var lastSource = MotionSource.SURFACE
    private var session = 0L
    private val surfaces = LauncherSurfaces(main, this)
    private var overview: LauncherOverview? = null
    private var touching = false
    private var deadline = 0L
    private val timeout = Runnable { checkTimeout() }
    private val heartbeat = Runnable { runHeartbeat() }
    private val pendingRect = RectF()
    private var pendingTask = -1
    private var pendingSource = MotionSource.SURFACE
    private var pendingLayer = 0
    private var pendingAlpha = 0f
    private var pendingRadius = 0f
    private var pendingOpening = false
    private val flush = Runnable { runCatching { publish() }.onFailure(::handleTransmissionFailure) }
    private val retry = Runnable { refresh() }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (uri?.lastPathSegment in listOf(null, "enabled", "motion", "motion_endpoint")) refresh()
        }
    }

    init {
        try {
            context.contentResolver.registerContentObserver(ConfigProvider.URI!!, true, observer)
            refresh()
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    private fun submitWorker(task: Runnable): Boolean {
        if (retired || RuntimeHealthGuard.bypassed || worker.isShutdown) return false
        return try {
            worker.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    private fun refresh() {
        if (retired || RuntimeHealthGuard.bypassed) return
        main.removeCallbacks(retry)
        revision++
        if (!refreshRequest.reserve()) return
        val submitted = submitWorker {
            refreshRequest.started()
            if (retired || RuntimeHealthGuard.bypassed) return@submitWorker
            val request = revision
            var wanted = false
            var resolved = false
            val binder = runCatching {
                context.contentResolver.acquireUnstableContentProviderClient(ConfigProvider.URI!!)?.use {
                    if (retired || RuntimeHealthGuard.bypassed) return@use null
                    val config = it.call("config", null, null) ?: return@use null
                    wanted = config.getBoolean("enabled") && config.getBoolean("motion", true)
                    if (!wanted) {
                        resolved = true
                        return@use null
                    }
                    if (retired || RuntimeHealthGuard.bypassed) return@use null
                    val response = it.call("motion_endpoint", null, null) ?: return@use null
                    val current = response.getBinder("motion_endpoint")
                    resolved = true
                    current
                }
            }.getOrNull()?.takeIf { it.isBinderAlive }
            main.post {
                if (retired || RuntimeHealthGuard.bypassed || request != revision) return@post
                // 設定の一時的な取得失敗で、動作中の追従フックを解除しない。
                if (!resolved) {
                    if (endpoint?.isBinderAlive == false) disable()
                    main.postDelayed(retry, backoff.next())
                    return@post
                }
                if (binder !== endpoint) {
                    if (endpoint != null) disable()
                    if (binder != null) {
                        guard.arm(main) { result ->
                            if (retired || RuntimeHealthGuard.bypassed || request != revision) return@arm
                            runCatching {
                                check(result.getOrThrow()) { "Crash protection is latched" }
                                endpoint = binder
                                installMotion()
                            }.onFailure(::fail)
                        }
                    }
                }
                if (retired) return@post
                if (binder == null && !RuntimeHealthGuard.bypassed) guard.disarm()
                if (wanted && binder == null) main.postDelayed(retry, backoff.next())
                else backoff.reset()
            }
        }
        if (!submitted) refreshRequest.started()
    }

    private fun installMotion() {
        val session = HookEntry.createDeoptSession(context, "arrowsbar_fjhome")
        deopt = session
        Hooks.withDeoptSession(session) {
            optional(::installSimulator)
            optional(::installTransactions)
            optional { surfaces.install(targetType, it) }
            optional { tx ->
                val cards = LauncherOverview(loader, this)
                tx.addHook(cards.install().rawHandle)
                overview = cards
            }
            check(handles.isNotEmpty()) { "No FjHome motion path" }
            optional(::installGesture)
        }
        session?.scheduleCallGraph(context)
    }

    private fun optional(install: (HookTransaction) -> Unit) {
        runCatching { HookRegistry.registerTransaction(handles, install) }.onFailure(Hooks::log)
    }

    private fun HookTransaction.observe(method: Method, action: (MethodHookParam) -> Unit) {
        check(!Modifier.isStatic(method.modifiers))
        hook(method, object : HookCallback() {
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

    fun connected() = endpoint != null && !retired && !RuntimeHealthGuard.bypassed

    private val activityType = runCatching {
        ActivityManager.RunningTaskInfo::class.java.getField("topActivityType")
    }.getOrNull()

    fun task(target: Any): Int? {
        val id = Reflect.getIntField(target, "taskId")
        if (id < 0) return null
        val config = Reflect.getObjectField(target, "windowConfiguration") ?: return null
        if (Reflect.callMethod(config, "getActivityType") == 2) return null
        val info = Reflect.getObjectField(target, "taskInfo") as? ActivityManager.RunningTaskInfo
        if (info != null) {
            val type = activityType?.getInt(info) ?: 0
            if (type == 2 || (type == 0 && info.baseIntent?.hasCategory(Intent.CATEGORY_HOME) == true)) return null
        }
        return id
    }

    /** 割り込みで入力が消費される前に接触の有無だけを記録する。 */
    private fun installGesture(registration: HookTransaction) {
        val service = type("com.android.quickstep.TouchInteractionService")
        val input = service.getDeclaredMethod("onInputEvent", InputEvent::class.java)
        registration.hook(input, object : HookCallback() {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (Looper.myLooper() === main.looper && connected()) {
                    when ((chain.getArg(0) as? MotionEvent)?.actionMasked) {
                        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> touching = true
                        MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                            touching = false
                            if (last?.interactive == true && last?.overview == false) arm(false)
                        }
                    }
                }
                return chain.proceed()
            }
        }, priority = 10000)
    }

    private fun installSimulator(registration: HookTransaction) {
        val simulator = type(Names.SIMULATOR)
        val params = type(Names.TRANSFORM)
        val bounds = simulator.checked("getCurrentRect", RectF::class.java)
        val matrix = runCatching { simulator.checked("getCurrentMatrix", Matrix::class.java) }.getOrNull()
        val radius = simulator.checked("getCurrentCornerRadius", java.lang.Float.TYPE)
        val alpha = params.checked("getTargetAlpha", java.lang.Float.TYPE)
        val build = simulator.checked("onBuildTargetParams", Void.TYPE, type(Names.PROPERTIES), targetType, params)
        registration.observe(build) { call ->
            val target = call.args[1] ?: return@observe
            val id = task(target) ?: return@observe
            val opening = Reflect.getIntField(target, "mode") == 0
            val rect = bounds.invoke(call.thisObject) as? RectF ?: return@observe
            val opacity = alpha.invoke(call.args[2]) as Float
            val localRadius = radius.invoke(call.thisObject) as Float
            val corner = (matrix?.invoke(call.thisObject) as? Matrix)?.mapRadius(localRadius) ?: localRadius
            offer(id, opening, rect, opacity, corner, MotionSource.SIMULATOR)
        }
    }

    private class Transform {
        var task = -1
        var layer = 0
        val matrix = Matrix()
        val crop = RectF()
        var alpha = 1f
        var radius = 0f
        var hasMatrix = false
        var retired = false
    }

    private val openingTasks = WeakHashMap<SurfaceControl, Int>()
    private val transactions = WeakHashMap<Any, ArrayList<Transform>>()
    private val properties = WeakHashMap<Any, Transform>()

    /** 各アニメーションの対象配列からアプリのレイヤーだけを対応付ける。 */
    private fun installTransactions(registration: HookTransaction) {
        val targets = type(Names.TARGETS)
        val tx = type(Names.TRANSACTION)
        val props = type(Names.PROPERTIES)
        val targetArray = java.lang.reflect.Array.newInstance(targetType, 0).javaClass
        val constructors = targets.declaredConstructors.filter { it.parameterTypes.firstOrNull() == targetArray }
        check(constructors.isNotEmpty())
        for (constructor in constructors) {
            registration.hook(constructor, object : HookCallback() {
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
        registration.observe(tx.checked("forSurface", props, SurfaceControl::class.java)) { call ->
            val leash = call.args[0] as? SurfaceControl ?: return@observe
            val id = openingTasks[leash] ?: return@observe
            val owner = call.thisObject ?: return@observe
            val surface = call.getResult() ?: return@observe
            val transforms = transactions.getOrPut(owner) { ArrayList(2) }
            val transform = transforms.firstOrNull { it.task == id }
                ?: Transform().also {
                    it.task = id
                    it.layer = surfaces.layer(leash)
                    transforms.add(it)
                }
            properties[surface] = transform
        }
        registration.observe(props.checked("setMatrix", props, Matrix::class.java)) {
            val transform = properties[it.thisObject]?.takeUnless { it.retired } ?: return@observe
            transform.matrix.set(it.args[0] as? Matrix ?: return@observe)
            transform.hasMatrix = true
        }
        registration.observe(props.checked("setWindowCrop", props, Rect::class.java)) {
            val transform = properties[it.thisObject]?.takeUnless { it.retired } ?: return@observe
            val crop = it.args[0] as? Rect
            if (crop == null) transform.crop.setEmpty() else transform.crop.set(crop)
        }
        registration.observe(props.checked("setAlpha", props, java.lang.Float.TYPE)) {
            properties[it.thisObject]?.takeUnless { it.retired }?.alpha = it.args[0] as Float
        }
        registration.observe(props.checked("setCornerRadius", props, java.lang.Float.TYPE)) {
            properties[it.thisObject]?.takeUnless { it.retired }?.radius = it.args[0] as Float
        }
        registration.observe(type(Names.APPLIER).checked("scheduleApply", Void.TYPE, tx)) {
            val transforms = transactions.remove(it.args[0]) ?: return@observe
            for (transform in transforms) {
                // 旧プロパティから後続の変換へ書き込ませない。
                transform.retired = true
                if (!transform.hasMatrix || transform.crop.isEmpty) continue
                transform.matrix.mapRect(transform.crop)
                offer(transform.task, true, transform.crop, transform.alpha,
                    transform.matrix.mapRadius(transform.radius), MotionSource.APPLIER, transform.layer)
            }
        }
    }

    fun follows(task: Int) = if (pendingTask >= 0) pendingTask == task else last?.taskId == task

    fun hidden() {
        if (pendingTask >= 0 && pendingSource == MotionSource.OVERVIEW) return
        if (pendingTask >= 0 || last?.overview != true) finish()
    }

    fun endOverview() {
        if (pendingTask < 0 && last?.overview == true) finish()
    }

    /** 同じメインループの描画処理をまとめ、低優先度の二重通知を防ぐ。 */
    fun offer(id: Int, opening: Boolean, rect: RectF, alpha: Float, radius: Float,
              source: MotionSource, layer: Int? = null) {
        if (!connected() || id < 0 || rect.isEmpty || alpha <= .01f) return
        val known = if (pendingTask >= 0) pendingTask else last?.taskId
        val nextLayer = MotionProgress.mergeLayer(known, pendingLayer, id, layer)
        // 低優先度の座標を捨てる場合も、同じタスクのレイヤー通知は反映する。
        if (known == id) pendingLayer = nextLayer
        // 別のメッセージで同時刻に到着した下位の通知も破棄する。
        if (source == MotionSource.SURFACE && lastSource > source &&
            last?.taskId == id && last?.time == SystemClock.uptimeMillis()) return
        if (pendingTask >= 0) {
            if (!MotionProgress.replaces(pendingTask, pendingSource, pendingLayer, id, source, nextLayer)) return
        } else main.post(flush)
        pendingTask = id
        pendingSource = source
        pendingLayer = nextLayer
        pendingOpening = opening
        pendingRect.set(rect)
        pendingAlpha = alpha
        pendingRadius = radius
    }

    private fun publish() {
        val id = pendingTask
        pendingTask = -1
        if (!connected() || id < 0) return
        val now = SystemClock.uptimeMillis()
        val display = context.resources.displayMetrics
        val width = display.widthPixels.toFloat()
        val ratio = pendingRect.width() / width
        val previous = last?.takeIf { it.taskId == id }
        val card = pendingSource == MotionSource.OVERVIEW
        val priorRatio = previous?.width?.div(width) ?: Float.NaN
        val opening = !card && MotionProgress.direction(priorRatio, ratio,
            previous?.takeUnless { it.overview }?.opening ?: pendingOpening)
        val reversed = previous != null && !previous.overview && previous.opening != opening
        val interactive = card || touching || reversed
        val remaining = if (opening && previous != null && !previous.overview)
            MotionProgress.remainingMs(priorRatio, ratio, now - previous.time) else -1f
        if (previous == null) session = maxOf(session + 1, SystemClock.elapsedRealtimeNanos())
        val frame = MotionFrame(session, now, opening, id, interactive, card, pendingRect.left, pendingRect.top,
            pendingRect.width(), pendingRect.height(), pendingAlpha.coerceIn(0f, 1f),
            remaining, pendingRadius.coerceAtLeast(0f), false)
        if (!frame.valid(display.widthPixels, display.heightPixels, now)) return
        transmit(frame)
        delivery.sent(frame)
        lastSource = pendingSource
        arm(card || touching)
    }

    private fun arm(hold: Boolean) {
        main.removeCallbacks(heartbeat)
        if (hold) {
            main.removeCallbacks(timeout)
            deadline = 0L
            main.postDelayed(heartbeat, 75)
        } else {
            val first = deadline == 0L
            deadline = SystemClock.uptimeMillis() + 120
            if (first) main.postAtTime(timeout, deadline)
        }
    }

    private fun checkTimeout() {
        if (deadline == 0L) return
        if (SystemClock.uptimeMillis() < deadline) main.postAtTime(timeout, deadline)
        else finish()
    }

    private fun runHeartbeat() {
        val frame = last ?: return
        if (!connected() || !frame.interactive) return
        submitWorker {
            val available = runCatching {
                context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
                    context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
            }.getOrDefault(false)
            main.post {
                if (frame !== last || !connected() || pendingTask >= 0 || deadline != 0L) return@post
                if (!available) {
                    touching = false
                    finish()
                } else if (frame.overview) {
                    if (overview?.refresh() != true) finish()
                } else if (touching) {
                    runCatching {
                        val pulse = frame.copy(time = SystemClock.uptimeMillis(), remainingMs = -1f)
                        transmit(pulse)
                        delivery.sent(pulse)
                        arm(true)
                    }.onFailure(::handleTransmissionFailure)
                } else finish()
            }
        }
    }

    private fun transmit(frame: MotionFrame) {
        val binder = endpoint ?: throw EndpointDisconnectedException()
        if (!binder.isBinderAlive) throw EndpointDisconnectedException()
        val parcel = Parcel.obtain()
        try {
            frame.write(parcel)
            checkEndpointTransaction(
                binder.transact(IBinder.FIRST_CALL_TRANSACTION, parcel, null, IBinder.FLAG_ONEWAY),
            )
        } catch (_: DeadObjectException) {
            throw EndpointDisconnectedException()
        } finally {
            parcel.recycle()
        }
    }

    private fun handleTransmissionFailure(error: Throwable) {
        if (isEndpointDisconnect(error)) handleDisconnect() else fail(error)
    }

    private fun handleDisconnect() {
        if (retired) return
        endpoint = null
        disable()
        refresh()
    }

    private fun finish(reconnect: Boolean = true) {
        pendingTask = -1
        deadline = 0L
        main.removeCallbacks(flush)
        main.removeCallbacks(heartbeat)
        main.removeCallbacks(timeout)
        val end = delivery.takeEnd(SystemClock.uptimeMillis()) ?: return
        if (endpoint == null) return
        runCatching { transmit(end) }.onFailure {
            if (reconnect && isEndpointDisconnect(it)) handleDisconnect() else Hooks.log(it)
        }
    }

    private fun disable() {
        BackgroundExecutors.host.retire(deopt)
        deopt = null
        finish(reconnect = false)
        endpoint = null
        handles.asReversed().forEach { runCatching(it::unhook).onFailure(Hooks::log) }
        handles.clear()
        transactions.clear()
        properties.clear()
        openingTasks.clear()
        surfaces.clear()
        overview = null
        touching = false
        if (!RuntimeHealthGuard.bypassed) guard.disarm()
    }

    private fun fail(error: Throwable) {
        if (!retired && !RuntimeHealthGuard.bypassed) HookEntry.stopHooks(error)
    }

    fun close() {
        if (retired) return
        delivery.retire()
        main.removeCallbacksAndMessages(null)
        disable()
        BackgroundExecutors.shutdownAfter(worker) {
            runCatching { context.contentResolver.unregisterContentObserver(observer) }.onFailure(Hooks::log)
            main.removeCallbacksAndMessages(null)
        }
    }
}
