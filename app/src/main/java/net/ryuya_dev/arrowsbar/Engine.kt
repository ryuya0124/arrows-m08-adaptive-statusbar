package net.ryuya_dev.arrowsbar

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap.CompressFormat
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PorterDuff.Mode
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Choreographer
import android.view.Choreographer.FrameCallback
import android.view.Surface
import android.view.SurfaceControl
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import net.ryuya_dev.arrowsbar.dex.DexSymbols
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayList
import java.util.Collections
import java.util.HashMap
import java.util.HashSet
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ThreadFactory
import java.util.function.Consumer
import kotlin.concurrent.Volatile
import kotlin.jvm.JvmRecord
import kotlin.jvm.JvmStatic
import kotlin.math.log
import kotlin.math.max

/* UIスレッドで座標を取得し、単一のワーカーでキャプチャと解析を行い、UIスレッドで配色する。 */
class Engine(root: View) {
    private val root: View
    private val context: Context
    private val motion: StatusBarMotion
    private val main: Handler = Handler(Looper.getMainLooper())
    private val wakeups =
        CaptureWakeups(
            { callback, delay -> main.postDelayed(callback, delay) },
            { main.removeCallbacks(it) },
            { tick() },
        )
    private val capturePacing = CapturePacing()
    private val fadeGeometry = Rect()
    private val currentArea = Rect()
    private val textArea = Rect()
    private val textPosition = IntArray(2)
    private val sampleArea = Rect()
    private val sampleBuffers = BackgroundSamples.Buffers()
    private var analysisNumber = 0L
    @Volatile private var settled: SettledFrame<Rect, Target?>? = null

    private data class DisplayAvailability(val canSample: Boolean, val powerSave: Boolean)

    @Volatile private var displayAvailability: DisplayAvailability? = null
    @Volatile private var displayGeneration = 0
    private var displayCheckPending = false
    private val settingsObserver: ContentObserver =
        object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val key = uri?.lastPathSegment
                if (closed || key == "motion_endpoint" || key == "ui_theme") return
                try {
                    configRevision++
                    if (key == "motion") motion.configure(false)
                    // ワーカーが設定を読む前に旧セッションを無効化する。
                    // キャプチャや設定取得より短い間隔でオフからオンに戻した場合も対象になる。
                    if (key == null || uri == ConfigProvider.URI || "enabled" == key)
                        suspendColors()
                    else if (
                        java.util.Set.of<String?>(
                                "clock",
                                "notifications",
                                "signals",
                                "battery",
                                "fixed",
                                ColorGrouping.KEY,
                            )
                            .contains(key)
                    )
                        pendingTargetReset = true
                    val revision: Int = configRevision
                    submitWorker { refreshConfig(revision) }
                } catch (error: Throwable) {
                    HookEntry.stopHooks(error)
                }
            }
        }
    private val screenState: BroadcastReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ignored: Context?, intent: Intent) {
                if (closed) return
                displayGeneration++
                if (Intent.ACTION_SCREEN_OFF == intent.getAction()) {
                    displayAvailability = DisplayAvailability(false, false)
                    motion.cancel("screen off")
                    epoch++
                    restore()
                    submitWorker(::releaseCapture)
                } else displayAvailability = null
                wakeups.request()
            }
        }
    private val worker = ThreadPoolExecutor(
        1, 1, 15, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
        ThreadFactory { task -> Thread(task, "ArrowsBarCapture").apply { priority = Thread.MIN_PRIORITY } },
    ).apply { allowCoreThreadTimeOut(true) }
    private val originals: IdentityHashMap<ImageView?, ColorFilter?> =
        IdentityHashMap<ImageView?, ColorFilter?>()
    private val appliedColors: IdentityHashMap<ImageView?, Int?> =
        IdentityHashMap<ImageView?, Int?>()
    private val modern: MutableSet<View?>? =
        Collections.newSetFromMap<View?>(IdentityHashMap<View?, Boolean?>())
    private val batteries: MutableSet<View?>? =
        Collections.newSetFromMap<View?>(IdentityHashMap<View?, Boolean?>())
    private val texts: MutableSet<TextView?>? =
        Collections.newSetFromMap<TextView?>(IdentityHashMap<TextView?, Boolean?>())
    private val previous: MutableMap<String?, Int?> = ConcurrentHashMap<String?, Int?>()
    // キャプチャ用ワーカーだけが使用し、解析世代の変更時にリセットする。
    private val automaticStates = HashMap<String, AutomaticColorGrouping.State>()
    private val automaticPartColors = HashMap<String, Int>()
    private val fades: MutableMap<String?, ColorFade?> = HashMap<String?, ColorFade?>()
    private val choreographer: Choreographer? = Choreographer.getInstance()
    private val fadeFrame: FrameCallback = FrameCallback { ignored: Long ->
        fadeScheduled = false
        renderFade()
    }
    private var fadeScheduled: Boolean = false
    private var fadeTargets: MutableList<Engine.Target?>? =
        java.util.Collections.emptyList<Engine.Target?>()
    private val fadeCrop: Rect = Rect()
    private var fadeEpoch: Int = 0
    private var fadeRotation: Int = 0
    private var fadeColors: IntArray = IntArray(0)
    @Volatile private var config: Bundle = Bundle()
    @Volatile private var busy: Boolean = false
    @Volatile private var protectedContent: Boolean = false
    @Volatile private var unchangedFrames: Int = 0
    private var framePixels: IntArray = IntArray(0)
    private var frameHash: Int = 0
    private var capturedRotation: Int = -1
    private var lastConfig: Long = 0
    @Volatile private var configurationLoaded = false
    private var configReads = 0
    private var lastStatus: Long = 0
    private var lastDebug: Long = 0
    private var errors: Int = 0
    private var epoch: Int = 0
    private var configRevision: Int = 0
    private var paletteEpoch: Int = 0
    private var analysisEpoch: Int = -1
    @Volatile private var immediateCapture: Boolean = false
    @Volatile private var renderState: String = "Color hooks: 0; fade callbacks: 0; fade targets: 0"
    private var stopped: Boolean = false
    private var wasEnabled: Boolean = false
    @Volatile private var closed: Boolean = false
    private var applying: Boolean = false
    private var pendingTargetReset: Boolean = false
    private var capture: LayerCapture? = null
    private var state: String = "Hook active; module disabled"
    private var lastError: String = ""
    private var lastMs: Double = 0.0
    private var frames: Long = 0
    private var started: Long = SystemClock.elapsedRealtime()

    private class BarSpan(c: Int) : ForegroundColorSpan(c)

    private data class AutoPart(val area: Rect, val start: Int, val end: Int, val key: String)

    private data class AutoPlan(
        val targets: MutableList<Target?>,
        val colors: Map<String, Int>,
    )

    @JvmRecord
    private data class Target(
        val view: View?,
        val area: Rect?,
        val start: Int,
        val end: Int,
        val text: String?,
        val key: String?,
        val autoPart: AutoPart? = null,
        val dateAndTime: Boolean = false,
    )

    init {
        this.root = root
        context = root.getContext()
        motion =
            StatusBarMotion(
                root,
                main,
                Consumer { newBackground: Boolean? ->
                    epoch++
                    settled = null
                    // 画面の切り替えは不透明度のフェードで行い、初回の配色に前の画面の色を混ぜない。
                    choreographer!!.removeFrameCallback(fadeFrame)
                    fadeScheduled = false
                    fadeTargets = java.util.Collections.emptyList<Engine.Target?>()
                    if (newBackground!!) {
                        fades.clear()
                        paletteEpoch++
                    }
                    immediateCapture = true
                    if (!closed) {
                        wakeups.request()
                    }
                },
            )
        context
            .getContentResolver()
            .registerContentObserver(ConfigProvider.URI!!, true, settingsObserver)
        val filter = IntentFilter()
        filter.addAction(Intent.ACTION_SCREEN_OFF)
        filter.addAction(Intent.ACTION_SCREEN_ON)
        filter.addAction(Intent.ACTION_USER_PRESENT)
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        context.registerReceiver(screenState, filter, Context.RECEIVER_NOT_EXPORTED)
        Hooks.log(
            ("ArrowsBar: engine root=" +
                root.javaClass.name +
                " " +
                root.getWidth() +
                "x" +
                root.getHeight()),
        )
        wakeups.request()
    }

    private fun submitWorker(task: Runnable): Boolean {
        if (closed || worker.isShutdown) return false
        return try {
            worker.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    private fun tick() {
        if (closed) return
        val availability = displayAvailability
        if (availability == null) {
            checkDisplayAvailability()
            return
        }
        val asleep = !availability.canSample
        var hz = config.getInt("hz", 10)
        if (hz != 5 && hz != 10 && hz != 15 && hz != 30) hz = 10
        if (availability.powerSave || unchangedFrames >= 20 || protectedContent) hz = 5
        val requestedIntervalMs = max(33, 1000 / hz).toLong()
        // 無効化やスリープ時は直ちに停止する。描画負荷が高い場合は配色の変更や
        // FjHome からの連続通知でもキャプチャ間隔を守る。
        if (!busy && !asleep && config.getBoolean("enabled") && !stopped) {
            val wait = capturePacing.delayMs(SystemClock.elapsedRealtime(), requestedIntervalMs)
            if (wait > 0L) {
                wakeups.schedule(wait)
                return
            }
        }
        if (busy && immediateCapture) {
            wakeups.awaitWorker()
            return
        }
        try {
            if (!busy) {
                immediateCapture = false
                busy = true
                val now = SystemClock.elapsedRealtime()
                val enabled = config.getBoolean("enabled")
                val crop = Rect()
                val moving = motion.active()
                val source = motion.colorSource()
                val sampleWindow: Boolean = moving && source == MotionPalette.Source.WINDOW
                var visible: Boolean =
                    root.isAttachedToWindow() && root.isShown() && root.getGlobalVisibleRect(crop)
                if (moving) {
                    visible = root.isAttachedToWindow && motion.sampleCrop(crop) && !motion.waitingForSurface()
                }
                var allowed: Boolean =
                    enabled &&
                        !stopped &&
                        visible &&
                        !asleep &&
                        (moving || crop.top == 0) &&
                        crop.height() < root.getResources().getDisplayMetrics().heightPixels / 4
                // 座標の対応を確認していない画面の向きでは純正色を維持する。
                val currentDisplay = root.display
                allowed = allowed && currentDisplay != null &&
                    currentDisplay.displayId == 0 && currentDisplay.rotation == Surface.ROTATION_0
                val holdCapture: Boolean =
                    allowed && moving && source == MotionPalette.Source.FROZEN
                allowed = allowed && !holdCapture
                if (allowed) motion.prepare(now)
                if (closed) {
                    busy = false
                    return
                }
                if (
                    !allowed &&
                        !moving &&
                        (!originals.isEmpty() ||
                            !texts!!.isEmpty() ||
                            !modern!!.isEmpty() ||
                            !batteries!!.isEmpty())
                ) {
                    epoch++
                    restore("capture ineligible")
                }
                var targets = ArrayList<Engine.Target?>()
                var surfaces = arrayOfNulls<SurfaceControl>(0)
                if (allowed) {
                    if (moving) {
                        motion.forEachSource { collect(it, targets) }
                        val mapped = ArrayList<Engine.Target?>()
                        for (target in targets) {
                            val area: Rect? =
                                if (sampleWindow) motion.mappedArea(target!!.area!!)
                                else target!!.area
                            if (area != null && Rect.intersects(area, crop))
                                mapped.add(
                                    Engine.Target(
                                        target!!.view,
                                        area,
                                        target!!.start,
                                        target!!.end,
                                        target!!.text,
                                        target!!.key,
                                        target.autoPart?.let { part ->
                                            val mappedPart =
                                                if (sampleWindow) motion.mappedArea(part.area)
                                                else part.area
                                            mappedPart?.let { part.copy(area = it) }
                                        },
                                        target.dateAndTime,
                                    ),
                                )
                        }
                        targets = mapped
                    } else {
                        collect(root, targets)
                        targets.removeAll { target ->
                            target?.area == null || !Rect.intersects(target.area, crop)
                        }
                    }
                    val vr = Reflect.callMethod(root, "getViewRootImpl")
                    val surface = vr?.let { Reflect.callMethod(it, "getSurfaceControl") as? SurfaceControl }
                    if (surface == null || !surface.isValid) allowed = false
                    val movingSurface: SurfaceControl? =
                        if (moving) motion.overlaySurface() else null
                    surfaces =
                        if (movingSurface == null) arrayOf<SurfaceControl?>(surface)
                        else arrayOf<SurfaceControl?>(surface, movingSurface)
                }
                val excluded = surfaces
                val selectedTargets = targets
                val generation: Int = epoch
                val paletteGeneration: Int = paletteEpoch
                val run: Boolean = allowed
                val display = if (run) checkNotNull(currentDisplay).displayId else 0
                val rotation = if (run) checkNotNull(currentDisplay).rotation else 0
                val settings = config
                val revision: Int = configRevision
                val submitted = submitWorker {
                    process(
                        now,
                        run,
                        moving,
                        holdCapture,
                        crop,
                        excluded,
                        display,
                        rotation,
                        selectedTargets,
                        generation,
                        paletteGeneration,
                        settings,
                        revision,
                    )
                }
                if (!submitted) busy = false
            }
        } catch (t: Throwable) {
            busy = false
            fail(t)
        }
        // 画面状態・ロック解除・設定変更の通知で処理を再開する。
        // 設定取得の再試行は画面を使える間に限り、スリープ中はタイマーを使わない。
        wakeups.afterTurn(
            !asleep,
            configurationLoaded,
            config.getBoolean("enabled"),
            stopped,
            requestedIntervalMs,
        )
    }

    private fun refreshConfig(revision: Int) {
        if (
            (context.getSystemService<UserManager?>(UserManager::class.java)?.isUserUnlocked() !=
                true)
        )
            return
        lastConfig = SystemClock.elapsedRealtime()
        try {
            configReads++
            val fresh =
                checkNotNull(
                    ConfigProviderClient.call(context, "config"),
                ) {
                    "Settings unavailable"
                }
            main.post(Runnable { acceptConfig(fresh, revision) })
        } catch (error: Throwable) {
            main.post(
                Runnable {
                    if (!closed && revision == configRevision) {
                        configurationLoaded = false
                        suspendColors()
                        // 設定取得の一時的な失敗は画面表示中に再試行する。
                        state = "Waiting for settings"
                        wakeups.request()
                    }
                },
            )
        }
    }

    private fun acceptConfig(fresh: Bundle, revision: Int) {
        if (closed || revision != configRevision) return
        val groupingChanged =
            ColorGrouping.fromPreference(config.getString(ColorGrouping.KEY)) !=
                ColorGrouping.fromPreference(fresh.getString(ColorGrouping.KEY))
        settled = null
        config = fresh
        configurationLoaded = true
        val enabled = fresh.getBoolean("enabled")
        val statusBarIconOnly = enabled && fresh.getBoolean(BatteryIconOnly.KEY, false)
        val quickPanelIconOnly = enabled && fresh.getBoolean(BatteryIconOnly.QUICK_PANEL_KEY, false)
        if (BatteryIconOnly.configure(statusBarIconOnly, quickPanelIconOnly)) {
            pendingTargetReset = true
            immediateCapture = true
        }
        if (pendingTargetReset || groupingChanged) {
            paletteEpoch++
            epoch++
            restore()
            pendingTargetReset = false
        }
        NotificationIconRepair.configure(NotificationIconStyle.fromPreference(fresh.getString(NotificationIconStyle.KEY)))
        if (enabled != wasEnabled) {
            epoch++
            restore()
            stopped = false
            protectedContent = false
            errors = 0
            wasEnabled = enabled
            if (enabled) {
                try {
                    HookEntry.enableColors()
                } catch (error: Throwable) {
                    HookEntry.stopHooks(error)
                    return
                }
            } else HookEntry.disableColors()
        }
        motion.configure(
            enabled && fresh.getBoolean("motion", true) && !stopped && !protectedContent,
        )
        updateRenderState()
        wakeups.request()
    }

    private fun suspendColors() {
        epoch++
        val disabled = Bundle(config)
        disabled.putBoolean("enabled", false)
        config = disabled
        wasEnabled = false
        if (BatteryIconOnly.configure(false, false)) pendingTargetReset = true
        motion.configure(false)
        // フック解除と基準値の消去より前に、稼働中のアダプターで表示を復元する。
        restore()
        HookEntry.disableColors()
        updateRenderState()
        if (!closed) submitWorker(::releaseCapture)
    }

    private fun updateRenderState() {
        renderState =
            ("Color hooks: " +
                HookRegistry.colorCount() +
                "; fade callbacks: " +
                (if (fadeScheduled) 1 else 0) +
                "; fade targets: " +
                fadeTargets!!.size +
                "; applied views: " +
                (originals.size +
                    texts!!.size +
                    modern!!.size +
                    batteries!!.size))
    }

    private fun canSampleDisplay(power: PowerManager?): Boolean =
        power?.isInteractive == true &&
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    private fun checkDisplayAvailability() {
        if (closed || displayCheckPending) return
        displayCheckPending = true
        val generation = displayGeneration
        val submitted = submitWorker {
            val next = runCatching {
                val power = context.getSystemService(PowerManager::class.java)
                val canSample = canSampleDisplay(power)
                DisplayAvailability(canSample, canSample && power?.isPowerSaveMode == true)
            }.getOrDefault(DisplayAvailability(false, false))
            main.post {
                displayCheckPending = false
                if (closed) return@post
                if (displayGeneration != generation) {
                    if (displayAvailability == null) checkDisplayAvailability()
                    return@post
                }
                val previous = displayAvailability
                displayAvailability = next
                if (next != previous) wakeups.request()
            }
        }
        if (!submitted) displayCheckPending = false
    }

    private fun process(
        now: Long,
        run: Boolean,
        moving: Boolean,
        holdCapture: Boolean,
        crop: Rect,
        excluded: Array<SurfaceControl?>,
        display: Int,
        rotation: Int,
        targets: MutableList<Engine.Target?>,
        generation: Int,
        paletteGeneration: Int,
        settings: Bundle,
        revision: Int,
    ) {
        var run: Boolean = run
        var holdCapture: Boolean = holdCapture
        try {
            if (!configurationLoaded && now - lastConfig > 750) {
                refreshConfig(revision)
            }
            // 予約時の状態だけに頼らず、キャプチャや配色の受け渡しの直前に
            // ワーカー側でも電源とロック状態を確認する。
            val displayCheckGeneration = displayGeneration
            val shouldCheckDisplay = displayAvailability?.canSample == true && config.getBoolean("enabled")
            val canUseDisplay = shouldCheckDisplay &&
                canSampleDisplay(context.getSystemService(PowerManager::class.java))
            if (shouldCheckDisplay && !canUseDisplay) {
                main.post {
                    if (!closed && epoch == generation && displayGeneration == displayCheckGeneration) {
                        displayGeneration++
                        displayAvailability = DisplayAvailability(false, false)
                        epoch++
                        motion.cancel("display unavailable")
                        restore("display unavailable")
                        wakeups.schedule(null)
                    }
                }
            }
            run = run && canUseDisplay
            holdCapture = holdCapture && canUseDisplay
            if (run && !targets.isEmpty()) {
                if (analysisEpoch != paletteGeneration) {
                    previous.clear()
                    automaticStates.clear()
                    automaticPartColors.clear()
                    analysisEpoch = paletteGeneration
                }
                if (capturedRotation != rotation) {
                    if (capture != null) capture!!.close()
                    capture = null
                    capturedRotation = rotation
                    unchangedFrames = 0
                    previous.clear()
                }
                if (capture == null) capture = LayerCapture()
                val start = SystemClock.elapsedRealtimeNanos()
                val currentCapture = capture!!
                var captureSucceeded = false
                val bmp =
                    try {
                        currentCapture.capture(display, crop, excluded).also {
                            captureSucceeded = true
                        }
                    } finally {
                        capturePacing.completed(
                            SystemClock.elapsedRealtime(),
                            currentCapture.lastCaptureCostMs,
                            captureSucceeded,
                        )
                    }
                try {
                    val size: Int = bmp.getWidth() * bmp.getHeight()
                    if (framePixels.size != size) framePixels = IntArray(size)
                    bmp.getPixels(
                        framePixels,
                        0,
                        bmp.getWidth(),
                        0,
                        0,
                        bmp.getWidth(),
                        bmp.getHeight(),
                    )
                    val hash = framePixels.contentHashCode()
                    unchangedFrames = if (hash == frameHash) unchangedFrames + 1 else 0
                    frameHash = hash
                    val prior = settled
                    if (!protectedContent && prior?.matches(analysisNumber, hash, crop, targets,
                            generation, paletteGeneration, revision, rotation) == true
                    ) {
                        lastMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                        frames++
                        errors = 0
                        return
                    }
                    val number = ++analysisNumber
                    val plan = automaticPlan(targets, bmp.width, bmp.height, crop, settings, now)
                    val pendingGrouping = automaticStates.values.any { it.pending }
                    val frameWidth = bmp.width
                    val frameHeight = bmp.height
                    val debug = settings.getBoolean("debug")
                    val algorithm = settings.getString("algorithm", "robust")
                    val hysteresis = settings.getDouble("hysteresis", .15)
                    val fixed = settings.getBoolean("fixed")
                    val activeTargets = plan.targets
                    val colors = IntArray(activeTargets.size)
                    val details = if (debug) StringBuilder() else null
                    val nextPrevious = HashMap<String?, Int?>()
                    for (i in activeTargets.indices) {
                        val t = activeTargets.get(i)
                        val planned = plan.colors[t!!.key]
                        val values = if (planned == null || debug) {
                            samples(framePixels, frameWidth, frameHeight, t.area, crop, i)
                        } else null
                        var color = planned ?: Contrast.choose(
                            values!!, previous.getOrDefault(t.key, 0)!!, algorithm, hysteresis,
                        )
                        if (fixed && t.start >= 0 && t.dateAndTime)
                            color = if (t.start % 2 == 0) Color.WHITE else Color.BLACK
                        nextPrevious.put(t!!.key, color)
                        colors[i] = color
                        if (debug) {
                            var avg: Double = 0.0
                            for (value in values!!) avg += value
                            details!!
                                .append(t!!.key)
                                .append(" L=")
                                .append(String.format(Locale.US, "%.3f", avg / values!!.size))
                                .append(if (color == Color.BLACK) " black" else " white")
                                .append('\n')
                        }
                    }
                    previous.clear()
                    previous.putAll(nextPrevious)
                    lastMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                    frames++
                    errors = 0
                    state =
                        ("Capture OK: " +
                            bmp.getWidth() +
                            "×" +
                            bmp.getHeight() +
                            "; targets=" +
                            activeTargets.size)
                    main.post(
                        Runnable {
                            val current = currentArea
                            if (
                                !closed &&
                                    epoch == generation && configRevision == revision && config === settings &&
                                    config.getBoolean("enabled") &&
                                    !stopped &&
                                    ((moving && motion.active()) ||
                                        (!moving &&
                                            !motion.active() &&
                                            root.getGlobalVisibleRect(current) &&
                                            current == crop)) &&
                                    root.display?.rotation == rotation &&
                                    (context
                                        .getSystemService<PowerManager?>(PowerManager::class.java)
                                        ?.isInteractive() == true) &&
                                    (context
                                        .getSystemService<KeyguardManager?>(
                                            KeyguardManager::class.java,
                                        )
                                        ?.isKeyguardLocked() == false)
                            )
                                try {
                                    if (protectedContent) {
                                        protectedContent = false
                                        motion.configure(config.getBoolean("motion", true))
                                    }
                                    settled = null
                                    transition(
                                        activeTargets,
                                        colors,
                                        crop,
                                        generation,
                                        rotation,
                                    )
                                    if (SettledFrame.canReuse(fadeTargets === activeTargets, fadeScheduled, pendingGrouping)) {
                                        settled = SettledFrame(number, hash, crop, targets, generation,
                                            paletteGeneration, revision, rotation)
                                    }
                                } catch (e: Throwable) {
                                    fail(e)
                                }
                        },
                    )
                    if (settings.getBoolean("debug") && now - lastDebug > 3000) {
                        val sample = File(context.getCacheDir(), "arrowsbar-background.png")
                        FileOutputStream(sample).use { out ->
                            bmp.compress(CompressFormat.PNG, 100, out)
                        }
                        Hooks.log("ArrowsBar: " + state + " ms=" + lastMs + "\n" + details)
                        lastDebug = now
                    }
                } finally {
                    bmp.recycle()
                }
            } else if (!settings.getBoolean("enabled")) state = "Hook active; module disabled"
            else if (stopped) state = "Stopped after consecutive errors; toggle module to retry"
            else
                state =
                    "Paused: screen off/locked, status bar hidden, or unsupported display/rotation"
            if (!run && !holdCapture) releaseCapture()
        } catch (t: Throwable) {
            settled = null
            if (t is LayerCapture.ProtectedContentException) {
                errors = 0
                state = "Paused: protected content; standard status bar"
                main.post(
                    Runnable {
                        if (!closed && epoch == generation && !protectedContent) {
                            protectedContent = true
                            epoch++
                            motion.configure(false)
                            restore("protected content")
                        }
                    },
                )
            } else if (t is BackgroundSamples.Unavailable) {
                errors = 0
                unchangedFrames = 0
                state = "Waiting for an opaque background; standard status bar"
                main.post(
                    Runnable {
                        if (!closed && epoch == generation) restore("background not yet opaque")
                    },
                )
            } else if (t is LayerCapture.UnavailableException) {
                errors = 0
                state = "Capture temporarily unavailable (secure, protected, or surface transition)"
                main.post(
                    Runnable {
                        if (!closed && epoch == generation) restore("capture unavailable")
                    },
                )
            } else main.post(Runnable { fail(t) })
            if (
                capture != null &&
                    (t !is LayerCapture.UnavailableException) &&
                    (t !is BackgroundSamples.Unavailable)
            ) {
                capture!!.close()
                capture = null
            }
        } finally {
            try {
                publishStatus(now, force = !run && !holdCapture)
            } catch (error: Throwable) {
                Hooks.log("ArrowsBar: status publish unavailable: $error")
            }
            busy = false
            // キャプチャ中の配色要求は定期確認を行わず、処理の完了を待つ。
            if (immediateCapture) main.post { wakeups.workerFinished() }
        }
    }

    private fun publishStatus(now: Long, force: Boolean = false) {
        if (closed) return
        if (force || now - lastStatus > 2000) {
            val text: String =
                (state +
                    "\nFrame " +
                    frames +
                    "; capture+analysis " +
                    String.format(Locale.US, "%.1f", lastMs) +
                    " ms\nSession rate " +
                    String.format(Locale.US, "%.1f", frames * 1000.0 / max(1L, now - started)) +
                    " Hz" +
                    "\nConfiguration reads: " +
                    configReads +
                    "\nCapture rest: " +
                    capturePacing.minimumRestMs() +
                    " ms" +
                    "\nBattery: " + BatteryAdapter.health() + "; iconOnly=" + BatteryIconOnly.statusSummary() +
                    "\nFade: " +
                    config.getInt("fade_ms", ColorFade.DEFAULT_DURATION_MS) +
                    " ms" +
                    "\n" +
                    renderState +
                    "\n" +
                    motion.status() +
                    "\nLast error: " +
                    lastError)
            checkNotNull(ConfigProviderClient.call(context, "status", text, motion.registration())) {
                "Status provider unavailable"
            }
            lastStatus = now
        }
    }

    private fun collect(view: View, out: MutableList<Engine.Target?>) {
        val virtual: Boolean = motion.active() && motion.nativeArea(view) != null
        if (!virtual && (!view.isShown() || view.getAlpha() <= 0)) return
        val name = view.javaClass.name
        val id = Engine.id(view)
        if (StatusBarElements.isCompoundIndicator(name, id!!)) return
        if (BatteryAdapter.supports(view)) {
            if (!config.getBoolean("battery", true)) return
            val icon = BatteryAdapter.icon(view)
            val bounds = Rect()
            if (icon != null && icon.isShown && icon.alpha > 0 && area(icon, bounds) && !bounds.isEmpty) {
                out.add(Target(view, bounds, -1, -1, "", key(view) + ":battery"))
            }
            val percent = BatteryAdapter.percent(view)
            if (percent != null && percent.isShown && percent.alpha > 0 && percent.text.isNotBlank()) {
                addText(percent, out, dateAndTime = false)
            }
            return
        }
        if (ModernTintAdapter.supports(view)) {
            val area = Rect()
            if (
                config.getBoolean("signals", true) &&
                    ModernTintAdapter.canRestore(view) &&
                    area(view, area) &&
                    !area.isEmpty()
            )
                out.add(Engine.Target(view, area, -1, -1, "", Engine.key(view) + ":modern"))
            return
        }
        if (NotificationIconTintAdapter.hidden(view)) return

        if (
            view is TextView &&
                view.getLayout() != null &&
                !TextCompatibility.isBlank(view.getText().toString())
        ) {
            val clock = Engine.isClock(view)
            val battery = Engine.ancestor(view, "battery")
            if (
                if (clock) config.getBoolean("clock", true)
                else if (battery) config.getBoolean("battery", true)
                else config.getBoolean("signals", true)
            )
                addText(view, out, clock)
        }
        if (
            view is ImageView &&
                (view.getDrawable() != null || NotificationIconTintAdapter.supports(view))
        ) {
            val battery = Engine.ancestor(view, "battery")
            val notification = Engine.ancestor(view, "notification_icon")
            val selected: Boolean =
                !battery &&
                    (if (notification) config.getBoolean("notifications", true)
                    else config.getBoolean("signals", true))
            val r = Rect()
            if (selected && area(view, r) && r.width() > 0 && r.height() > 0)
                out.add(Engine.Target(view, r, -1, -1, "", Engine.key(view) + ":image"))
        }
        if (view is ViewGroup)
            for (i in 0 until view.getChildCount()) collect(view.getChildAt(i), out)
    }

    private fun addText(text: TextView, out: MutableList<Engine.Target?>, dateAndTime: Boolean) {
        val value = text.text.toString()
        val layout = text.layout ?: return
        val visible = textArea
        if (!area(text, visible)) return
        if (settled != null) {
            val styled = text.text as? Spanned
            if (styled == null || styled.nextSpanTransition(-1, styled.length, BarSpan::class.java) == styled.length)
                settled = null
        }
        val xy = textPosition
        if (motion.active()) {
            xy[0] = visible.left
            xy[1] = visible.top
        } else text.getLocationOnScreen(xy)
        val grouping = ColorGrouping.fromPreference(config.getString(ColorGrouping.KEY))
        val x = xy[0] + text.totalPaddingLeft - text.scrollX
        val y = xy[1] + text.totalPaddingTop - text.scrollY
        val automatic = grouping == ColorGrouping.AUTO && dateAndTime
        val parts =
            if (automatic)
                TextColorUnits.ranges(value, ColorGrouping.PARTS, true, text.textLocale).map { range
                    ->
                    val bounds = TextUnitBounds.measure(value, range, layout, text.paint)
                    bounds.offset(x, y)
                    if (!bounds.intersect(visible)) bounds.setEmpty()
                    AutoPart(bounds, range.start, range.end, "${key(text)}:part:${range.start}")
                }
            else emptyList()
        val units =
            TextColorUnits.ranges(
                value,
                if (automatic) ColorGrouping.CHARACTERS else grouping,
                dateAndTime,
                text.textLocale,
            )
        for (range in units) {
            val bounds = TextUnitBounds.measure(value, range, layout, text.paint)
            bounds.offset(x, y)
            if (bounds.intersect(visible) && !bounds.isEmpty) {
                val unitKey =
                    if (grouping == ColorGrouping.PARTS) "part:${range.start}"
                    else "character:${range.start}:${value.substring(range.start, range.end)}"
                val part = parts.firstOrNull {
                    range.start >= it.start && range.end <= it.end && !it.area.isEmpty
                }
                out.add(
                    Target(
                        text,
                        bounds,
                        range.start,
                        range.end,
                        value,
                        "${key(text)}:$unitKey",
                        part,
                        dateAndTime,
                    ),
                )
            }
        }
    }

    private fun automaticPlan(
        targets: MutableList<Target?>,
        width: Int,
        height: Int,
        crop: Rect,
        settings: Bundle,
        now: Long,
    ): AutoPlan {
        if (
            ColorGrouping.fromPreference(settings.getString(ColorGrouping.KEY)) !=
                ColorGrouping.AUTO
        )
            return AutoPlan(targets, emptyMap())
        val selected = ArrayList<Target?>()
        val palette = HashMap<String, Int>()
        val groups =
            targets.filterNotNull().filter { it.autoPart != null }.groupBy { it.autoPart!!.key }
        val emitted = HashSet<String>()
        for (target in targets) {
            val part = target?.autoPart
            if (part == null) {
                selected.add(target)
                continue
            }
            if (!emitted.add(part.key)) continue
            val glyphs = groups.getValue(part.key)
            val backgrounds = glyphs.mapIndexed { index, glyph ->
                samples(framePixels, width, height, glyph.area, crop, index)
            }
            val analysis =
                AutomaticColorGrouping.analyze(
                    backgrounds,
                    automaticPartColors[part.key] ?: previous[part.key] ?: 0,
                    IntArray(glyphs.size) {
                        previous[glyphs[it].key] ?: automaticPartColors[part.key] ?: 0
                    },
                    settings.getString("algorithm", "robust")!!,
                    settings.getDouble("hysteresis", .15),
                )
            automaticPartColors[part.key] = analysis.partColor
            val split =
                automaticStates
                    .getOrPut(part.key) { AutomaticColorGrouping.State() }
                    .select(analysis, now)
            if (split) {
                val characterColors = analysis.characterPhaseColors()
                for ((i, glyph) in glyphs.withIndex()) {
                    selected.add(glyph)
                    palette[glyph.key!!] = characterColors[i]
                }
            } else {
                selected.add(
                    target.copy(
                        area = part.area,
                        start = part.start,
                        end = part.end,
                        key = part.key,
                    ),
                )
                palette[part.key] = analysis.partColor
            }
        }
        automaticStates.keys.retainAll(emitted)
        automaticPartColors.keys.retainAll(emitted)
        return AutoPlan(selected, palette)
    }

    private fun area(view: View, result: Rect): Boolean {
        if (motion.active()) {
            val saved = motion.nativeArea(view)
            if (saved == null) return false
            result.set(saved)
            return !result.isEmpty()
        }
        return view.getGlobalVisibleRect(result)
    }

    private fun transition(
        targets: MutableList<Engine.Target?>,
        colors: IntArray,
        crop: Rect?,
        generation: Int,
        rotation: Int,
    ) {
        val now = SystemClock.uptimeMillis()
        val live = HashSet<String?>()
        for (i in targets.indices) {
            val target = targets.get(i)
            if (target?.autoPart != null && !fades.containsKey(target.key)) {
                val old =
                    fadeTargets!!.filterNotNull().firstOrNull {
                        it.view === target.view && it.start < target.end && it.end > target.start
                    }
                val seed = old?.let { fades[it.key]?.color(now) }
                if (seed != null) fades[target.key] = ColorFade(seed)
            }
            retarget(target!!.key, colors[i], now, live)
        }
        fades.keys.retainAll(live)
        fadeTargets = targets
        fadeCrop.set(crop!!)
        fadeEpoch = generation
        fadeRotation = rotation
        if (fadeColors.size != targets.size) {
            fadeColors = IntArray(targets.size)
        }
        choreographer!!.removeFrameCallback(fadeFrame)
        fadeScheduled = false
        renderFade()
    }

    private fun retarget(key: String?, color: Int, now: Long, live: MutableSet<String?>) {
        live.add(key)
        val fade = fades.computeIfAbsent(key) { ignored: String? -> ColorFade(color) }
        fade!!.setDuration(config.getInt("fade_ms", ColorFade.DEFAULT_DURATION_MS), now)
        fade!!.setTarget(color, now)
    }

    private fun renderFade() {
        if (fadeTargets!!.isEmpty()) return
        val display = root.display
        if (
            closed ||
                stopped ||
                epoch != fadeEpoch ||
                !config.getBoolean("enabled") ||
                (if (motion.active()) !motion.sampleCrop(fadeGeometry)
                else
                    (!root.isShown() ||
                        !root.getGlobalVisibleRect(fadeGeometry) ||
                        (fadeGeometry != fadeCrop))) ||
                display?.rotation != fadeRotation ||
                (context
                    .getSystemService<PowerManager?>(PowerManager::class.java)
                    ?.isInteractive() != true) ||
                (context
                    .getSystemService<KeyguardManager?>(KeyguardManager::class.java)
                    ?.isKeyguardLocked() != false)
        ) {
            restore("fade state invalid")
            return
        }
        try {
            val now = SystemClock.uptimeMillis()
            val animate = ValueAnimator.areAnimatorsEnabled()
            var running: Boolean = false
            for (i in fadeTargets!!.indices) {
                val target = fadeTargets!!.get(i)
                val body = fades.get(target!!.key)
                if (!animate) body!!.finish()
                fadeColors[i] = body!!.color(now)
                running = running or body!!.running(now)
            }
            apply(fadeTargets!!, fadeColors)
            if (running && !fadeScheduled) {
                fadeScheduled = true
                choreographer!!.postFrameCallback(fadeFrame)
            }
            updateRenderState()
        } catch (error: Throwable) {
            fail(error)
        }
    }

    private fun apply(
        targets: MutableList<Engine.Target?>,
        colors: IntArray,
    ) {
        var colorSpans: Int = 0
        val textPalette = HashSet<Int?>()
        applying = true
        try {
            val spans = IdentityHashMap<TextView?, SpannableString?>()
            val live =
                Collections.newSetFromMap<ImageView?>(IdentityHashMap<ImageView?, Boolean?>())
            val liveModern = Collections.newSetFromMap<View?>(IdentityHashMap<View?, Boolean?>())
            val liveBattery =
                Collections.newSetFromMap<View?>(IdentityHashMap<View?, Boolean?>())
            for (i in targets.indices) {
                val t = targets.get(i)
                if (!t!!.view!!.isAttachedToWindow()) continue
                if (BatteryAdapter.supports(t.view)) {
                    liveBattery.add(t.view)
                    batteries!!.add(t.view)
                    BatteryAdapter.apply(t.view, colors[i])
                } else if (ModernTintAdapter.supports(t!!.view)) {
                    liveModern.add(t!!.view)
                    modern!!.add(t!!.view)
                    ModernTintAdapter.apply(t!!.view, colors[i])
                } else if (t!!.view is TextView) {
                    val text = t!!.view as TextView
                    if (text.getText().toString() != t!!.text) continue
                    colorSpans++
                    textPalette.add(colors[i])
                    val s =
                        spans.computeIfAbsent(text) { v: TextView? ->
                            val a = SpannableString(v!!.getText())
                            for (span in
                                a.getSpans<Engine.BarSpan?>(
                                    0,
                                    a.length,
                                    Engine.BarSpan::class.java,
                                )) a.removeSpan(span)
                            a
                        }
                    s!!.setSpan(
                        Engine.BarSpan(colors[i]),
                        t!!.start,
                        t!!.end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                } else
                    run {
                        val image = t!!.view as? ImageView
                        if (image != null) {
                            live.add(image)
                            if (!originals.containsKey(image))
                                originals.put(image, image.getColorFilter())
                            if (appliedColors.get(image) != colors[i]) {
                                image.setColorFilter(colors[i], Mode.SRC_IN)
                                appliedColors.put(image, colors[i])
                            }
                            NotificationIconTintAdapter.apply(image, colors[i])
                        }
                    }
            }
            run {
                val it = modern!!.iterator()
                while (it.hasNext()) {
                    val view = it.next()
                    if (!liveModern.contains(view)) {
                        ModernTintAdapter.restore(view)
                        it.remove()
                    }
                }
            }
            val it = batteries!!.iterator()
            while (it.hasNext()) {
                val meter = it.next()
                if (!liveBattery.contains(meter)) {
                    BatteryAdapter.restore(meter!!)
                    it.remove()
                }
            }
            for (e in spans.entries) {
                val view = e.key
                val s = e.value
                if (!Engine.sameSpans(view!!.getText(), s!!)) view!!.setText(s)
                texts!!.add(view)
            }
            val images = originals.keys.iterator()
            while (images.hasNext()) {
                val image = images.next()
                if (!live.contains(image)) {
                    image!!.setColorFilter(originals.get(image))
                    NotificationIconTintAdapter.restore(image)
                    appliedColors.remove(image)
                    images.remove()
                }
            }
            val textIterator = texts!!.iterator()
            while (textIterator.hasNext()) {
                val text = textIterator.next()
                if (!spans.containsKey(text)) {
                    Engine.clear(text!!)
                    textIterator.remove()
                }
            }
        } finally {
            applying = false
        }
        updateRenderState()
        motion.colorState(colorSpans, textPalette.size)
        motion.colorsChanged()
    }

    private fun restore(reason: String? = "configuration or lifecycle") {
        settled = null
        if (
            !originals.isEmpty() ||
                !texts!!.isEmpty() ||
                !modern!!.isEmpty() ||
                !batteries!!.isEmpty()
        )
            Hooks.log("ArrowsBar: colors restored: " + reason + "; moving=" + motion.active())
        motion.colorState(0, 0)
        choreographer!!.removeFrameCallback(fadeFrame)
        fadeScheduled = false
        fadeTargets = java.util.Collections.emptyList<Engine.Target?>()
        fades.clear()
        fadeColors = IntArray(0)
        applying = true
        try {
            for (e in originals.entries) {
                e.key!!.setColorFilter(e.value)
                NotificationIconTintAdapter.restore(e.key!!)
            }
            originals.clear()
            appliedColors.clear()
            for (view in modern!!) ModernTintAdapter.restore(view)
            modern!!.clear()
            for (meter in batteries!!) BatteryAdapter.restore(meter!!)
            batteries!!.clear()
            for (t in texts!!) Engine.clear(t!!)
            texts!!.clear()
            previous.clear()
        } finally {
            applying = false
        }
        updateRenderState()
    }

    fun standardFilter(view: ImageView?, filter: ColorFilter?): ColorFilter? {
        if (
            !applying && Looper.myLooper() == Looper.getMainLooper() && originals.containsKey(view)
        ) {
            originals.put(view, filter)
            val color = appliedColors.get(view)
            if (color != null) return PorterDuffColorFilter(color, Mode.SRC_IN)
        }
        return filter
    }

    fun standardDrawable(view: ImageView) {
        if (
            !applying && Looper.myLooper() == Looper.getMainLooper() && originals.containsKey(view)
        ) {
            val color = appliedColors.get(view)
            if (color == null) return
            applying = true
            try {
                view.setColorFilter(color, Mode.SRC_IN)
            } finally {
                applying = false
            }
        }
    }

    private fun fail(t: Throwable) {
        epoch++
        restore("error: " + t.javaClass.getSimpleName())
        errors++
        lastError = t.toString()
        state = "Capture unavailable; standard colors restored"
        if (errors >= 5) {
            stopped = true
            motion.configure(false)
        }
        Hooks.log("ArrowsBar: " + lastError)
    }

    /** 通知を伴わない純正のロック解除も、ステータスバーのレイアウト変更で検出する。 */
    fun availabilityChanged() {
        if (displayAvailability?.canSample == false) checkDisplayAvailability()
    }

    fun isAttached(): Boolean {
        return root.isAttachedToWindow()
    }

    private fun releaseCapture() {
        settled = null
        if (capture != null) capture!!.close()
        capture = null
        framePixels = IntArray(0)
        unchangedFrames = 0
    }

    internal fun readyForHotReload() =
        !busy && !motion.active() && worker.activeCount == 0 && worker.queue.isEmpty()

    internal fun liveRoot(): View? = root.takeIf(View::isAttachedToWindow)

    fun close() = closeInternal(deferRelease = true)

    internal fun closeForHotReload() = closeInternal(deferRelease = false)

    private fun closeInternal(deferRelease: Boolean) {
        if (closed) return
        // 受付を閉じる前に、実行中のキャプチャの後ろへ解放処理を並べる。
        if (deferRelease) submitWorker(::releaseCapture) else releaseCapture()
        closed = true
        motion.close()
        wakeups.close()
        runCatching { context.unregisterReceiver(screenState) }.onFailure(Hooks::log)
        runCatching { context.contentResolver.unregisterContentObserver(settingsObserver) }.onFailure(Hooks::log)
        epoch++
        try {
            suspendColors()
        } finally {
            main.removeCallbacksAndMessages(null)
            worker.shutdown()
        }
    }

    private fun samples(pixels: IntArray, width: Int, height: Int, area: Rect?, crop: Rect, slot: Int): DoubleArray {
        val r = sampleArea
        r.set(requireNotNull(area))
        val cropWidth = crop.width()
        val cropHeight = crop.height()
        if (cropWidth <= 0 || cropHeight <= 0 || !r.intersect(crop)) {
            throw BackgroundSamples.Unavailable("Target outside crop")
        }
        val x0 = scaledSampleEdge(r.left - crop.left, cropWidth, width, roundUp = false)
        val y0 = scaledSampleEdge(r.top - crop.top, cropHeight, height, roundUp = false)
        val x1 = scaledSampleEdge(r.right - crop.left, cropWidth, width, roundUp = true)
        val y1 = scaledSampleEdge(r.bottom - crop.top, cropHeight, height, roundUp = true)
        return BackgroundSamples.read(pixels, width, height, x0, y0, x1, y1, sampleBuffers, slot)
    }

    companion object {
        @JvmStatic
        private fun id(v: View): String? {
            val rawId = v.getId()
            // 未設定ID（View.NO_ID=0xffffffff）や動的IDのJNIログ出力・NotFoundException多発を防ぐ。
            if (rawId == View.NO_ID || (rawId ushr 24) == 0 || (rawId ushr 24) == 0xff) {
                return v.javaClass.getSimpleName()
            }
            try {
                return v.getResources().getResourceEntryName(rawId)
            } catch (e: Exception) {
                return v.javaClass.getSimpleName()
            }
        }

        @JvmStatic
        private fun isClock(view: View): Boolean {
            return DexSymbols.isClock(view.javaClass) ||
                TextColorUnits.isDateAndTime(view.javaClass.name, id(view).orEmpty())
        }

        @JvmStatic
        private fun ancestor(v: View?, needle: String): Boolean {
            var v: View? = v
            var needle: String = needle
            needle = needle.replace("_", "")
            var i: Int = 0
            while (v != null && i < 12) {
                if (Engine.id(v)!!.lowercase().replace("_", "").contains(needle)) return true
                v = run {
                    val p = v.getParent() as? View
                    if (p != null) p else null
                }
                i++
            }
            return false
        }

        @JvmStatic
        private fun key(v: View): String? {
            return Engine.id(v) + "@" + System.identityHashCode(v)
        }

        @JvmStatic
        private fun sameSpans(a: CharSequence, b: SpannableString): Boolean {
            if (a !is Spanned) return false
            val x = a.getSpans<Engine.BarSpan?>(0, a.length, Engine.BarSpan::class.java)
            val y = b.getSpans<Engine.BarSpan?>(0, b.length, Engine.BarSpan::class.java)
            if (x.size != y.size) return false
            for (i in x.indices) if (
                x[i]?.getForegroundColor() != y[i]?.getForegroundColor() ||
                    a.getSpanStart(x[i]) != b.getSpanStart(y[i]) ||
                    a.getSpanEnd(x[i]) != b.getSpanEnd(y[i])
            )
                return false
            return true
        }

        @JvmStatic
        private fun clear(text: TextView) {
            val s = SpannableString(text.getText())
            for (span in s.getSpans<Engine.BarSpan?>(0, s.length, Engine.BarSpan::class.java)) s
                .removeSpan(span)
            text.setText(s)
        }
    }
}
