package net.ryuya_dev.arrowsbar

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.Path.Direction
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Parcel
import android.os.PowerManager
import android.os.SystemClock
import android.view.Choreographer
import android.view.Choreographer.FrameCallback
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceControl
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.ImageView
import android.widget.TextView
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect
import java.lang.ref.WeakReference
import java.util.ArrayList
import java.util.List
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BinaryOperator
import java.util.function.Consumer
import kotlin.concurrent.Volatile
import kotlin.jvm.JvmField
import kotlin.jvm.JvmRecord
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log
import kotlin.math.round

// 入力チャネルは標準のまま作成させ、非タッチ・非フォーカスはウィンドウのフラグで指定する。
internal const val MOTION_WINDOW_FLAGS =
    LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
        LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS or
        LayoutParams.FLAG_HARDWARE_ACCELERATED

/** SystemUI 内で本物のバーと操作を受け付けない一時描画を管理する。 */
class StatusBarMotion(
    root: View,
    main: Handler,
    private val keyguardChanged: (Boolean) -> Unit,
    motionChanged: Consumer<Boolean?>,
) {
    private val root: View
    private val main: Handler
    private val motionChanged: Consumer<Boolean?>
    private val generation = SystemClock.elapsedRealtimeNanos()
    private val pending: AtomicReference<MotionFrame?> = AtomicReference<MotionFrame?>()
    private val posted: AtomicBoolean = AtomicBoolean()
    private val drain: Runnable = Runnable { this.drain() }
    private var watchdogDeadline = 0L
    private val watchdog = Runnable { checkWatchdog() }
    private val track: MotionTrack = MotionTrack()
    private var terminalPending = false
    private val terminal = Runnable {
        terminalPending = false
        complete()
    }
    private val context: Context
    private val windows: WindowManager
    private val power: PowerManager?
    private val keyguard: KeyguardManager?
    private var observingKeyguard = false
    private val keyguardListener = KeyguardManager.KeyguardLockedStateListener { locked ->
        if (!closed) {
            if (locked) cancel("keyguard")
            keyguardChanged(locked)
        }
    }
    @Volatile private var overlay: Overlay? = null
    private var preparingOverlay = false
    private var prepareFailed = false
    private val prepareOverlay = Runnable {
        preparingOverlay = false
        if (enabled && !active && !closed && !RuntimeHealthGuard.bypassed && !failed && overlay == null &&
            root.isAttachedToWindow && root.isShown && root.display?.state == Display.STATE_ON
        ) {
            runCatching {
                if (keyguard?.isKeyguardLocked == false) addOverlay(View.GONE)
            }.onFailure {
                prepareFailed = true
                Hooks.log("ArrowsBar: motion window preparation: " + it)
            }
        }
    }

    @JvmRecord
    private data class Leaf(
        val view: View?,
        val transform: Matrix?,
        val bounds: Rect?,
        val clip: Rect?,
    ) {
        override fun toString(): String =
            "Leaf[view=$view, transform=$transform, bounds=$bounds, clip=$clip]"
    }

    private var leaves: MutableList<StatusBarMotion.Leaf?>? =
        java.util.List.of<StatusBarMotion.Leaf?>()
    private val nativeAreas = java.util.IdentityHashMap<View, Rect>()
    private var layoutChanged = true
    private var collectedAt = 0L
    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        layoutChanged = true
    }
    private val origin: IntArray = IntArray(2)
    private var timing: MotionTiming? = null
    @Volatile private var opacityScheduled: Boolean = false
    @Volatile private var colorSource: MotionPalette.Source? = MotionPalette.Source.SCREEN
    private val opacityFrame: FrameCallback = FrameCallback { frameTime: Long ->
        this.animateOpacity(frameTime)
    }
    private var originalAlpha: Float = 0f
    @Volatile private var active: Boolean = false
    private var enabled: Boolean = false
    @Volatile private var closed: Boolean = false
    private var failed: Boolean = false
    @Volatile private var updates: Long = 0
    @Volatile private var handoffs: Long = 0
    @Volatile private var completed: Long = 0
    @Volatile private var draws: Long = 0
    @Volatile private var colorSpans: Int = 0
    @Volatile private var textPalette: Int = 0
    @Volatile private var reason: String = "waiting for FjHome"
    private val relay = MotionRelay(this)
    private val endpoint: MotionEndpoint

    internal fun receive(data: Parcel) {
        if (closed || RuntimeHealthGuard.bypassed) return
        val frame = MotionFrame.read(data)
        pending.accumulateAndGet(
            frame, BinaryOperator { a: MotionFrame?, b: MotionFrame -> MotionTrack.newer(a, b) },
        )
        postDrain()
    }

    init {
        this.root = root
        val display = checkNotNull(root.display) { "Display unavailable" }
        this.main = main
        this.motionChanged = motionChanged
        val windowType =
            Reflect.getStaticIntField(LayoutParams::class.java, "TYPE_STATUS_BAR_SUB_PANEL")
        context = root.getContext().createWindowContext(display, windowType, null)
        power = context.getSystemService(PowerManager::class.java)
        keyguard = context.getSystemService(KeyguardManager::class.java)
        val launcherUid = runCatching { context.packageManager.getPackageUid("com.fujitsu.mobile_phone.fjhome", 0) }.getOrDefault(-1)
        endpoint = MotionEndpoint(launcherUid, relay)
        windows =
            checkNotNull(context.getSystemService<WindowManager?>(WindowManager::class.java)) {
                "WindowManager unavailable"
            }
        try {
            root.addOnLayoutChangeListener(layoutListener)
        } catch (error: Throwable) {
            runCatching { root.removeOnLayoutChangeListener(layoutListener) }
            throw error
        }
    }

    fun registration(): Bundle {
        val bundle = Bundle()
        bundle.putLong("motion_generation", generation)
        if (!closed) bundle.putBinder("motion_endpoint", endpoint)
        return bundle
    }

    fun active(): Boolean {
        return active
    }

    @SuppressLint("MissingPermission")
    fun configure(enabled: Boolean) {
        if (closed || this.enabled == enabled) return
        this.enabled = enabled
        failed = false
        prepareFailed = false
        if (!enabled) {
            stopObservingKeyguard()
            cancel("disabled")
            return
        }
        val manager = keyguard
        observingKeyguard = manager != null && runCatching {
            manager.addKeyguardLockedStateListener(Executor { main.post(it) }, keyguardListener)
        }.isSuccess
        if (observingKeyguard) Hooks.log("ArrowsBar: motion observing keyguard")
        reason = "waiting for FjHome"
    }

    @SuppressLint("MissingPermission")
    private fun stopObservingKeyguard() {
        if (!observingKeyguard) return
        observingKeyguard = false
        runCatching { keyguard?.removeKeyguardLockedStateListener(keyguardListener) }
            .onFailure { Hooks.log("ArrowsBar: motion listener cleanup: " + it) }
    }

    private fun complete() {
        if (!track.endDue(SystemClock.uptimeMillis())) return
        if (timing != null && timing!!.running(SystemClock.uptimeMillis())) {
            scheduleTerminal(16)
        } else finish("finished")
    }

    private fun scheduleTerminal(delay: Long) {
        cancelTerminal()
        terminalPending = main.postDelayed(terminal, delay)
    }

    private fun cancelTerminal() {
        if (!terminalPending) return
        terminalPending = false
        main.removeCallbacks(terminal)
    }

    private fun postDrain() {
        if (closed || RuntimeHealthGuard.bypassed) return
        if (posted.compareAndSet(false, true) && !main.post(drain)) posted.set(false)
    }

    private fun drain() {
        try {
            val frame = pending.getAndSet(null)
            if (closed || RuntimeHealthGuard.bypassed || frame == null) return
            update(frame)
        } catch (error: Throwable) {
            failed = true
            cancel("unavailable")
            Hooks.log("ArrowsBar: motion disabled: " + error)
        } finally {
            posted.set(false)
            if (!closed && pending.get() != null) postDrain()
        }
    }

    private fun update(frame: MotionFrame) {
        val now = SystemClock.uptimeMillis()
        val width = root.getResources().getDisplayMetrics().widthPixels
        val height = root.getResources().getDisplayMetrics().heightPixels
        val change = track.accept(frame, width, height, now)
        if (change == MotionTrack.Change.IGNORE) return
        if (change == MotionTrack.Change.END) {
            stopWatchdog()
            scheduleTerminal(MotionTrack.END_GRACE_MS.toLong())
            return
        }
        val starting = !active || change == MotionTrack.Change.START
        val display = root.display
        if (
            !enabled ||
                failed ||
                !ValueAnimator.areAnimatorsEnabled() ||
                !root.isAttachedToWindow() ||
                (!root.isShown() && leaves!!.isEmpty()) ||
                display == null ||
                display.displayId != Display.DEFAULT_DISPLAY ||
                display.rotation != Surface.ROTATION_0 ||
                display.state != Display.STATE_ON ||
                ((starting || !observingKeyguard) &&
                    (power?.isInteractive != true || keyguard?.isKeyguardLocked != false))
        ) {
            cancel("paused")
            return
        }
        cancelTerminal()
        if (starting) {
            cancelPreparation()
            if (active) releaseDrawing()
            originalAlpha = root.getAlpha()
            timing = MotionTiming(ValueAnimator.getDurationScale())
            active = true
            colorSource = MotionPalette.Source.FROZEN
            motionChanged.accept(true)
            collectLeaves(SystemClock.elapsedRealtime())
            if (leaves!!.isEmpty()) {
                cancel("no visible status bar content")
                return
            }
            Hooks.log("ArrowsBar: motion begin " + (if (frame.opening) "open" else "close"))
        }
        updates++
        val opacity =
            timing!!.update(
                frame.opening,
                frame.width / width,
                frame.remainingMs,
                now,
                frame.overview,
                frame.interactive,
            )
        if (timing!!.handedOff() && visibleOverlay() == null) {
            val drawing = overlay?.takeUnless { it.removing } ?: addOverlay(View.VISIBLE)
            drawing.visibility = View.VISIBLE
            handoffs++
            Hooks.log(
                "ArrowsBar: motion handoff x=" + frame.x + " y=" + frame.y + " w=" + frame.width,
            )
        }
        applyOpacity(opacity!!, frame)
        scheduleOpacity()
        reason = if (frame.overview) "overview" else if (frame.opening) "opening" else "closing"
        val firstWatch = watchdogDeadline == 0L
        watchdogDeadline = SystemClock.uptimeMillis() + WATCHDOG_MS
        if (firstWatch) main.postAtTime(watchdog, watchdogDeadline)
    }

    private fun visibleOverlay(): Overlay? = overlay?.takeIf { !it.removing && it.visibility == View.VISIBLE }

    private fun addOverlay(visibility: Int): Overlay {
        val drawing = Overlay(context, this).apply { this.visibility = visibility }
        val p =
            LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.MATCH_PARENT,
                Reflect.getStaticIntField(
                    LayoutParams::class.java,
                    "TYPE_STATUS_BAR_SUB_PANEL",
                ),
                MOTION_WINDOW_FLAGS,
                PixelFormat.TRANSLUCENT,
            )
        p.gravity = Gravity.TOP or Gravity.LEFT
        p.setFitInsetsTypes(0)
        p.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        p.setTitle("arrows Adaptive Bar transition")
        p.packageName = "com.android.systemui"
        Reflect.callMethod(p, "setTrustedOverlay")
        // Android 16 では入力チャネルを省略すると追加結果の読み戻しで例外になる。
        overlay = drawing
        try {
            windows.addView(drawing, p)
        } catch (error: Throwable) {
            removeOverlay()
            throw error
        }
        return drawing
    }

    private fun cancelPreparation() {
        if (!preparingOverlay) return
        preparingOverlay = false
        main.removeCallbacks(prepareOverlay)
    }

    private fun checkWatchdog() {
        if (watchdogDeadline == 0L) return
        if (SystemClock.uptimeMillis() < watchdogDeadline) {
            main.postAtTime(watchdog, watchdogDeadline)
        } else {
            watchdogDeadline = 0L
            finish("timeout")
        }
    }

    private fun stopWatchdog() {
        if (watchdogDeadline == 0L) return
        watchdogDeadline = 0L
        main.removeCallbacks(watchdog)
    }

    private fun applyOpacity(opacity: MotionTiming.Opacity, frame: MotionFrame) {
        val drawing = visibleOverlay() ?: return
        drawing.opacity = opacity.moving * frame.alpha
        drawing.invalidate()
        root.setAlpha(originalAlpha * opacity.fixed)
        val next = MotionPalette.choose(timing!!.handedOff(), timing!!.openingLeg(), opacity)
        if (next != colorSource) {
            colorSource = next
            motionChanged.accept(true)
        }
    }

    private fun scheduleOpacity() {
        if (
            !opacityScheduled &&
                active &&
                visibleOverlay() != null &&
                timing!!.running(SystemClock.uptimeMillis())
        ) {
            opacityScheduled = true
            Choreographer.getInstance().postFrameCallback(opacityFrame)
        }
    }

    private fun animateOpacity(frameTime: Long) {
        opacityScheduled = false
        if (!active || visibleOverlay() == null || timing == null || track.current() == null) return
        try {
            applyOpacity(timing!!.opacity(SystemClock.uptimeMillis())!!, track.current()!!)
            scheduleOpacity()
        } catch (error: Throwable) {
            cancel("fade unavailable")
            HookEntry.stopHooks(error)
        }
    }

    fun prepare(now: Long) {
        if (!enabled || active || closed || failed || root.getAlpha() < .99f || !root.isShown())
            return
        if (layoutChanged || now - collectedAt >= 1000L) collectLeaves(now)
        if (overlay == null && !preparingOverlay && !prepareFailed) {
            preparingOverlay = main.postDelayed(prepareOverlay, PREPARE_WINDOW_DELAY_MS)
        }
    }

    private fun collectLeaves(now: Long) {
        layoutChanged = false
        collectedAt = now
        nativeAreas.clear()
        root.getLocationOnScreen(origin)
        val next = ArrayList<StatusBarMotion.Leaf?>()
        collectLeaf(root, next)
        leaves = List.copyOf<StatusBarMotion.Leaf?>(next)
    }

    private fun collectLeaf(view: View, result: MutableList<StatusBarMotion.Leaf?>) {
        if (
            !view.isShown() || view.getAlpha() <= 0 || view.getWidth() <= 0 || view.getHeight() <= 0
        )
            return
        val name = view.javaClass.name
        var resource: String = ""
        val rawId = view.getId()
        if (rawId != View.NO_ID && (rawId ushr 24) != 0 && (rawId ushr 24) != 0xff) {
            try {
                resource = view.getResources().getResourceEntryName(rawId)
            } catch (ignored: Exception) {}
        }
        val capsule = StatusBarElements.isCompoundIndicator(name, resource)
        if (
            capsule ||
                BatteryAdapter.supports(view) ||
                ModernTintAdapter.supports(view) ||
                view is TextView ||
                view is ImageView ||
                (view !is ViewGroup)
        ) {
            val clip = Rect()
            if (!view.getGlobalVisibleRect(clip)) return
            val transform = Matrix()
            view.transformMatrixToGlobal(transform)
            val bounds = RectF(0f, 0f, view.getWidth().toFloat(), view.getHeight().toFloat())
            transform.mapRect(bounds)
            val area = Rect()
            bounds.roundOut(area)
            transform.postTranslate(-origin[0].toFloat(), -origin[1].toFloat())
            clip.offset(-origin[0], -origin[1])
            nativeAreas[view] = area
            // メーター全体を一度だけ描画し、配色にはアイコンと残量の独立した座標を使う。
            if (BatteryAdapter.supports(view)) {
                saveChildArea(BatteryAdapter.icon(view))
                saveChildArea(BatteryAdapter.percent(view))
            }
            result.add(StatusBarMotion.Leaf(view, transform, area, clip))
        } else {
            val group: ViewGroup? = view as ViewGroup?
            for (i in 0 until group!!.getChildCount()) collectLeaf(group!!.getChildAt(i), result)
        }
    }

    private fun saveChildArea(child: View?) {
        if (child == null || !child.isShown) return
        val area = Rect()
        if (child.getGlobalVisibleRect(area)) nativeAreas[child] = area
    }

    fun forEachSource(action: (View) -> Unit) {
        for (leaf in leaves!!) {
            val view = leaf?.view ?: continue
            if (view.isAttachedToWindow) action(view)
        }
    }

    fun nativeArea(view: View): Rect? = nativeAreas[view]

    fun mappedArea(area: Rect): Rect? {
        if (root.width <= 0 || root.height <= 0) return null
        val f = track.current()
        if (!active || f == null) return Rect(area)
        val bounds =
            MotionGeometry.map(
                f,
                root.getWidth().toFloat(),
                origin[0].toFloat(),
                origin[1].toFloat(),
                area.left.toFloat(),
                area.top.toFloat(),
                area.right.toFloat(),
                area.bottom.toFloat(),
            )
        return Rect(
            (floor(bounds!!.left)).toInt(),
            (floor(bounds!!.top)).toInt(),
            (ceil(bounds!!.right)).toInt(),
            (ceil(bounds!!.bottom)).toInt(),
        )
    }

    fun colorSource(): MotionPalette.Source? {
        return colorSource
    }

    /** 現在の配色元を画面内に切り詰める。 */
    fun sampleCrop(out: Rect): Boolean {
        val frame = track.current()
        if (!active || frame == null) return false
        val width = root.width
        val height = root.height
        if (width <= 0 || height <= 0) return false
        if (colorSource == MotionPalette.Source.SCREEN) {
            out.set(origin[0], origin[1], origin[0] + width, origin[1] + height)
            return true
        }
        val scale = frame.width / width
        val left = floor(frame.x).toInt()
        val top = floor(frame.y).toInt()
        out.set(left, top, ceil(frame.x + width * scale).toInt(), ceil(frame.y + height * scale).toInt())
        val windowRight = ceil(frame.x + frame.width).toInt()
        val windowBottom = ceil(frame.y + frame.height).toInt()
        if (!out.intersect(left, top, windowRight, windowBottom)) return false
        val display = root.resources.displayMetrics
        return out.intersect(0, 0, display.widthPixels, display.heightPixels)
    }

    fun overlaySurface(): SurfaceControl? {
        val drawing = visibleOverlay() ?: return null
        return runCatching {
            val viewRoot = Reflect.callMethod(drawing, "getViewRootImpl") ?: return@runCatching null
            Reflect.callMethod(viewRoot, "getSurfaceControl") as? SurfaceControl
        }.getOrNull()
    }

    fun waitingForSurface(): Boolean {
        if (visibleOverlay() == null) return false
        val surface = overlaySurface()
        return surface == null || !surface.isValid()
    }

    fun colorsChanged() {
        visibleOverlay()?.invalidate()
    }

    fun colorState(spans: Int, palette: Int) {
        colorSpans = spans
        textPalette = palette
    }

    fun cancel(reason: String) {
        val waiting = pending.getAndSet(null)
        if (waiting != null)
            track.accept(
                waiting,
                root.getResources().getDisplayMetrics().widthPixels,
                root.getResources().getDisplayMetrics().heightPixels,
                SystemClock.uptimeMillis(),
            )
        cancelPreparation()
        finish(reason)
        removeOverlay()
        nativeAreas.clear()
        layoutChanged = true
        leaves = java.util.List.of<StatusBarMotion.Leaf?>()
    }

    private fun finish(reason: String) {
        if (active)
            Hooks.log(
                ("ArrowsBar: motion restore " +
                    reason +
                    " overview=" +
                    (track.current() != null && track.current()!!.overview)),
            )
        stopWatchdog()
        cancelTerminal()
        track.clear()
        releaseDrawing()
        this.reason = reason
    }

    private fun releaseDrawing() {
        runCatching { Choreographer.getInstance().removeFrameCallback(opacityFrame) }.onFailure(Hooks::log)
        opacityScheduled = false
        val changed: Boolean = active
        if (active) {
            runCatching { root.setAlpha(originalAlpha) }.onFailure(Hooks::log)
            completed++
        }
        active = false
        colorSource = MotionPalette.Source.SCREEN
        visibleOverlay()?.let { drawing ->
            drawing.opacity = 0f
            runCatching { drawing.visibility = View.GONE }.onFailure(Hooks::log)
        }
        // 古い座標の結果だけを捨て、色の遷移と判定履歴は引き継ぐ。
        if (changed && !closed) runCatching { motionChanged.accept(false) }.onFailure(Hooks::log)
    }

    private fun removeOverlay() {
        val drawing = overlay ?: return
        if (!drawing.removing) drawing.remove(windows)
    }

    fun status(): String? {
        val currentOverlay = overlay
        return ("Motion: " +
            reason +
            "; frames=" +
            updates +
            "; handoffs=" +
            handoffs +
            "; restored=" +
            completed +
            "; live draws=" +
            draws +
            "; opacity callbacks=" +
            (if (opacityScheduled) 1 else 0) +
            "; moving opacity=" +
            (currentOverlay?.opacity ?: 0f) +
            "; palette=" +
            colorSource +
            "; color spans=" +
            colorSpans +
            "; text palette=" +
            textPalette)
    }

    fun close() {
        closed = true
        relay.close()
        pending.set(null)
        runCatching { root.removeOnLayoutChangeListener(layoutListener) }.onFailure(Hooks::log)
        stopObservingKeyguard()
        cancel("closed")
        main.removeCallbacks(drain)
    }

    private companion object {
        const val WATCHDOG_MS = 220L
        const val PREPARE_WINDOW_DELAY_MS = 700L
    }

    // 除去を再試行する間もウィンドウから旧エンジンを保持しない。
    private class Overlay(context: Context, owner: StatusBarMotion) : View(context) {
        private val owner = WeakReference(owner)
        @Volatile @JvmField var opacity: Float = 0f
        private val clip = Path()
        var removing = false
            private set

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun remove(windows: WindowManager, attempt: Int = 0) {
            removing = true
            opacity = 0f
            runCatching { visibility = GONE }
            try {
                windows.removeViewImmediate(this)
            } catch (error: Throwable) {
                if (error !is IllegalArgumentException || parent != null || isAttachedToWindow) {
                    Hooks.log("ArrowsBar: motion cleanup: " + error)
                    if (attempt < 3 && Handler(context.mainLooper).postDelayed(
                            { remove(windows, attempt + 1) }, 100L,
                        )) return
                    runCatching { windows.removeView(this) }.onFailure {
                        removing = false
                        Hooks.log(it)
                        return
                    }
                }
            }
            owner.get()?.let { if (it.overlay === this) it.overlay = null }
            owner.clear()
        }

        override fun onDraw(canvas: Canvas) {
            val motion = owner.get() ?: return
            if (removing || motion.closed || RuntimeHealthGuard.bypassed) return
            try {
                motion.drawBar(canvas, clip, opacity)
            } catch (error: Throwable) {
                motion.failed = true
                motion.main.post { if (!motion.closed) motion.cancel("drawing unavailable") }
                Hooks.log("ArrowsBar: motion draw: " + error)
            }
        }
    }

    private fun drawBar(canvas: Canvas, clip: Path, opacity: Float) {
        if (root.width <= 0 || root.height <= 0) return
        check(canvas.isHardwareAccelerated()) { "Hardware canvas required" }
        val alpha = Math.round(255 * opacity)
        val frame = track.current() ?: return
        val content = leaves ?: return
        if (!active || content.isEmpty() || alpha <= 0) return
        draws++
        val scale = frame.width / root.width
        val save = canvas.save()
        try {
            clip.reset()
            clip.addRoundRect(
                frame.x, frame.y, frame.x + frame.width, frame.y + frame.height,
                frame.radius, frame.radius, Direction.CW,
            )
            canvas.clipPath(clip)
            canvas.translate(frame.x, frame.y)
            canvas.scale(scale, scale)
            canvas.saveLayerAlpha(0f, 0f, root.width.toFloat(), root.height.toFloat(), alpha)
            for (leaf in content) {
                val view = leaf?.view ?: continue
                if (!view.isAttachedToWindow) continue
                val bounds = leaf.clip ?: continue
                val child = canvas.save()
                canvas.clipRect(bounds)
                canvas.concat(leaf.transform)
                view.draw(canvas)
                canvas.restoreToCount(child)
            }
        } finally {
            canvas.restoreToCount(save)
        }
    }
}
