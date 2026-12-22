package net.ryuya_dev.arrowsbar

import android.app.Application
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.ColorFilter
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.view.View.OnAttachStateChangeListener
import android.view.ViewGroup
import android.view.ViewTreeObserver.OnGlobalLayoutListener
import android.view.inspector.WindowInspector
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import dev.ryuya.xposedkit.AutoDeoptSession
import dev.ryuya.xposedkit.FileDeoptCacheStore
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import net.ryuya_dev.arrowsbar.dex.ArrowsBarDexResolvers
import net.ryuya_dev.arrowsbar.dex.DexFeatureCache
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.HookCallback.MethodHookParam
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect
import net.ryuya_dev.arrowsbar.startup.FirstUnlockGate

class HookEntry : XposedModule() {
    private var processName: String? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        Hooks.attach(this)
        moduleRef = this
        DexFeatureCache.configureModule(moduleApplicationInfo)
        processName = param.processName
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return
        val name = param.packageName
        if (processName != name || (name != SYSTEM_UI && name != LAUNCHER)) {
            detach()
            return
        }
        val loader = param.classLoader
        val current = runCatching {
            Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Application
        }.getOrNull()
        if (current?.packageName == name) {
            main.post { initialize(current, loader) }
            return
        }
        val handle = Reflect.findAndHookMethod(Application::class.java, "attach", Context::class.java,
            object : HookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val context = param.args.firstOrNull() as? Context ?: return
                    if (context.packageName != name || param.hasThrowable()) return
                    if (!bootstrapHandled.compareAndSet(false, true)) return
                    clearBootstrap()
                    initialize(context, loader)
                }
            })
        if (!bootstrap.compareAndSet(null, handle)) {
            optional { handle.unhook() }
        } else if (bootstrapHandled.get()) {
            // 登録が戻る前にコールバックが発火した場合も解除する。
            clearBootstrap()
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean = MainThreadReload.run(main) {
        if (vector?.allowsHotReload() != true) return@run false
        val context = host ?: return@run false
        // 初回解除の待機中は受信登録を引き継げない。実行中のワーカーは完了後に更新する。
        if (waitingForUnlock || openingGuard || engine?.readyForHotReload() == false || guard?.readyForHotReload() == false ||
            launcher?.readyForHotReload() == false) return@run false
        // ワーカー待機中に世代や検査結果が変わっていないことを解除直前にも確認する。
        if (vector?.allowsHotReload() != true) return@run false
        if (!Hooks.stopDispatch { param.setSavedInstanceState(arrayOf(context, loader)) }) return@run false
        vector?.close()
        vector = null
        health?.close()
        health = null
        teardown()
        optional { guard?.retire() }
        guard = null
        host = null
        true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        val state = requireNotNull(param.savedInstanceState as? Array<*>)
        val context = state[0] as Context
        check(context.packageName == param.processName && param.processName in setOf(SYSTEM_UI, LAUNCHER))
        val initialized = MainThreadReload.run(main) {
            param.oldHookHandles.forEach { it.unhook() }
            onModuleLoaded(param)
            initialize(context, state[1] as ClassLoader, reloading = true)
            true
        }
        if (!initialized) log(5, "ArrowsModule", "ArrowsBar: main thread reload timed out")
    }

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        private const val LAUNCHER = "com.fujitsu.mobile_phone.fjhome"
        private val main = Handler(Looper.getMainLooper())
        private val clockWatches = WeakHashMap<View, ClockWatch>()
        @Volatile private var moduleRef: HookEntry? = null
        private var host: Context? = null
        private lateinit var loader: ClassLoader
        private var lifecycleDeopt: AutoDeoptSession? = null
        private var colorDeopt: AutoDeoptSession? = null
        private var guard: CrashGuard? = null
        private var openingGuard = false
        @Volatile private var engine: Engine? = null
        private var launcher: LauncherMotion? = null
        private var health: RuntimeHealthGuard? = null
        private var vector: VectorHostGate? = null
        private var waitingForUnlock = false
        @Volatile private var generation = 0L
        private val bootstrap = AtomicReference<HookCallback.Unhook?>()
        private val bootstrapHandled = AtomicBoolean()

        internal fun createDeoptSession(context: Context, feature: String): AutoDeoptSession? {
            val module = moduleRef ?: return null
            val store = FileDeoptCacheStore(
                context.createDeviceProtectedStorageContext().codeCacheDir,
                "arrowsbar_deopt_cache.properties",
            )
            return AutoDeoptSession(
                module = module,
                loader = loader,
                moduleInfo = runCatching { module.moduleApplicationInfo }.getOrNull(),
                moduleVersion = BuildConfig.VERSION_CODE,
                feature = feature,
                logTag = "ArrowsModule",
                cacheStore = store,
                onDiagnostic = { _, msg -> Hooks.log("ArrowsBar: deopt $msg") },
                onError = { msg, err -> Hooks.log("ArrowsBar: deopt $msg: $err") },
            )
        }

        private fun clearBootstrap() {
            bootstrap.getAndSet(null)?.let { optional(it::unhook) }
        }

        private fun initialize(context: Context, classLoader: ClassLoader, reloading: Boolean = false) {
            if (Looper.myLooper() !== main.looper) {
                main.post { initialize(context, classLoader, reloading) }
                return
            }
            if (host != null || Hooks.retired) return
            host = context
            loader = classLoader
            waitingForUnlock = true
            runCatching {
                vector = VectorHostGate(context).also { it.start() }
                FirstUnlockGate().run(context) {
                    waitingForUnlock = false
                    runCatching {
                        val monitor = RuntimeHealthGuard(context, main, ::teardown) {
                            vector?.refresh()
                            prepare(context, reloading)
                        }
                        health = monitor
                        monitor.start()
                    }.onFailure(::stopHooks)
                }
            }.onFailure(::stopHooks)
        }

        private fun prepare(context: Context, reloading: Boolean) {
            val request = ++generation
            runCatching {
                val protection = guard
                if (protection == null) {
                    if (openingGuard) return
                    openingGuard = true
                    // 保護履歴の取得には設定プロバイダーとシステムサービスへの問い合わせが必要。
                    Thread({
                        val opened = runCatching { CrashGuard.open(context, reloading = reloading) }
                        main.post {
                            openingGuard = false
                            opened.onSuccess {
                                guard = it
                                if (!RuntimeHealthGuard.bypassed && !Hooks.retired) prepare(context, reloading)
                            }.onFailure(::stopHooks)
                        }
                    }, "ArrowsBarGuardOpen").start()
                    return
                }
                if (!protection.allowsHooks()) {
                    health?.close()
                    health = null
                    return
                }
                protection.arm()
                ArrowsBarDexResolvers.prepare(context, {
                    generation == request && !Hooks.retired && !RuntimeHealthGuard.bypassed
                }) {
                    runCatching {
                        Hooks.enableRetirement()
                        if (context.packageName == LAUNCHER) {
                            launcher = LauncherMotion(context, loader, protection)
                        } else {
                            installSystemUi()
                        }
                    }.onFailure(::stopHooks)
                }
            }.onFailure(::stopHooks)
        }

        private fun optional(block: () -> Unit) {
            runCatching(block).onFailure(Hooks::log)
        }

        private fun installSystemUi() {
            lifecycleDeopt?.retire()
            val session = host?.let { createDeoptSession(it, "arrowsbar_sysui_lifecycle") }
            lifecycleDeopt = session
            Hooks.withDeoptSession(session) { installLifecycleHooks() }
            host?.let { session?.scheduleCallGraph(it) }
        }

        private fun installLifecycleHooks() {
            optional { BatteryIconOnly.install(loader) }
            val owners = mutableListOf<Class<*>>()
            for ((name, base) in listOf(ArrowsBarDexResolvers.CLOCK to TextView::class.java,
                ArrowsBarDexResolvers.PHONE to FrameLayout::class.java)) {
                optional {
                    val type = Reflect.findClass(name, loader).asSubclass(base)
                    val attached = type.compatibleDeclaredMethod("onAttachedToWindow")
                    check(attached.returnType == Void.TYPE && !Modifier.isStatic(attached.modifiers))
                    owners += type
                    HookRegistry.lifecycle(attached to object : HookCallback() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!param.hasThrowable()) watch(param.thisObject as View)
                        }
                    })
                }
            }
            check(owners.isNotEmpty()) { "No status bar lifecycle found" }
            // 遅延解決とホットリロードでは接続イベントが既に終了していることがある。
            fun visit(view: View) {
                if (owners.any { it.isInstance(view) }) watch(view)
                else if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
            }
            WindowInspector.getGlobalWindowViews().filter { it.isAttachedToWindow }.forEach(::visit)
            Hooks.log("ArrowsBar: lifecycle installed for $owners")
        }

        private fun watch(view: View) {
            if (RuntimeHealthGuard.bypassed || clockWatches.containsKey(view)) return
            val watch = ClockWatch(view)
            clockWatches[view] = watch
            view.addOnAttachStateChangeListener(watch)
            view.viewTreeObserver.addOnGlobalLayoutListener(watch)
            watch.onGlobalLayout()
        }

        private fun teardown() {
            generation++
            lifecycleDeopt?.retire()
            lifecycleDeopt = null
            bootstrapHandled.set(true)
            clearBootstrap()
            waitingForUnlock = false
            for ((view, watch) in clockWatches.toMap()) optional { watch.detach(view) }
            clockWatches.clear()
            optional { launcher?.close() }
            launcher = null
            val current = engine
            engine = null
            optional { current?.close() }
            disableColors()
            optional { BatteryIconOnly.reset() }
            HookRegistry.clear()
        }

        fun stopHooks(error: Throwable) {
            if (RuntimeHealthGuard.bypassed || host == null) return
            health?.close()
            health = null
            teardown()
            guard?.initializationFailed(error) ?: host?.let { CrashGuard.failClosed(it, error) }
            Hooks.log(error)
        }

        fun enableColors() {
            if (HookRegistry.colorCount() != 0) return
            guard?.arm()
            colorDeopt?.retire()
            val session = host?.let { createDeoptSession(it, "arrowsbar_sysui_colors") }
            colorDeopt = session
            Hooks.withDeoptSession(session) { installColorHooks() }
            host?.let { session?.scheduleCallGraph(it) }
            NotificationIconRepair.refreshVisible()
            Hooks.log("ArrowsBar: color hooks enabled count=" + HookRegistry.colorCount())
        }

        private fun installColorHooks() {
            optional { if (ModernTintAdapter.hasBindingContract(loader)) ModernTintAdapter.install(loader) }
            optional { NotificationIconTintAdapter.install(loader) }
            optional { NotificationIconRepair.install(loader) }
            optional { BatteryAdapter.install(loader) }
            HookRegistry.hook(
                ImageView::class.java,
                "setColorFilter",
                ColorFilter::class.java,
                object : HookCallback() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val current = engine ?: return
                        val view = param.thisObject as? ImageView ?: return
                        param.args[0] = current.standardFilter(view, param.args[0] as? ColorFilter)
                    }
                },
            )
            val tintChange: HookCallback =
                object : HookCallback() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val current = engine ?: return
                        val view = param.thisObject as? ImageView ?: return
                        current.standardDrawable(view)
                    }
                }
            HookRegistry.hook(
                ImageView::class.java,
                "setImageTintList",
                ColorStateList::class.java,
                tintChange,
            )
            HookRegistry.hook(
                ImageView::class.java,
                "setImageDrawable",
                Drawable::class.java,
                tintChange,
            )
        }

        fun disableColors() {
            colorDeopt?.retire()
            colorDeopt = null
            HookRegistry.clearColors()
            optional { NotificationIconRepair.reset() }
            optional { NotificationIconTintAdapter.reset() }
            optional { ModernTintAdapter.reset() }
            optional { BatteryAdapter.reset() }
            if (!RuntimeHealthGuard.bypassed) guard?.disarm()
        }

        private fun attachRoot(root: View): Boolean {
            val display = root.display
            if (display == null || display.displayId != Display.DEFAULT_DISPLAY) return false
            if (root.height <= 0 || root.height >= root.resources.displayMetrics.heightPixels / 4) {
                return false
            }
            if (engine?.isAttached() == false) {
                engine?.close()
                engine = null
            }
            if (engine == null) engine = Engine(root)
            engine?.availabilityChanged()
            return true
        }

        private class ClockWatch(view: View) : OnGlobalLayoutListener, OnAttachStateChangeListener {
            private val view = WeakReference(view)
            private var detached = false

            override fun onGlobalLayout() {
                val owner = view.get() ?: return
                if (detached || RuntimeHealthGuard.bypassed) return
                try {
                    val root = owner.rootView
                    val current = engine
                    // 初回接続後も同じバーのレイアウト変更でロック解除を再確認する。
                    if (current != null && current.liveRoot() === root) current.availabilityChanged()
                    else if (attachRoot(root) && engine?.liveRoot() !== root)
                        owner.viewTreeObserver.removeOnGlobalLayoutListener(this)
                } catch (error: Throwable) {
                    detach(owner)
                    stopHooks(error)
                }
            }

            override fun onViewAttachedToWindow(view: View) = Unit

            override fun onViewDetachedFromWindow(view: View) {
                detach(view)
                if (engine?.isAttached() == false) {
                    engine?.close()
                    engine = null
                }
            }

            fun detach(view: View) {
                detached = true
                optional { if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnGlobalLayoutListener(this) }
                optional { view.removeOnAttachStateChangeListener(this) }
                clockWatches.remove(view)
            }
        }
    }
}
