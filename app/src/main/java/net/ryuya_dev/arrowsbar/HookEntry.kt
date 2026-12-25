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
import dev.ryuya.xposedkit.CallbackDeoptCacheStore
import dev.ryuya.xposedkit.CancelHandle
import dev.ryuya.xposedkit.FileDeoptCacheStore
import dev.ryuya.xposedkit.PendingOldHooks
import dev.ryuya.xposedkit.ProcessGuards
import dev.ryuya.xposedkit.UnlockGate
import dev.ryuya.xposedkit.snapshotPairs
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
        if (!isEligibleHostProcess(name, processName, param.isFirstPackage)) {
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

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        // 同期応答のため、メインスレッド自身からの要求は何も停止せずに見送る。
        if (Looper.myLooper() === main.looper) return false
        val gate = vector ?: return false
        val request = generation
        if (!ArrowsBarDexResolvers.readyForHotReload()) return false
        val verified = gate.checkedRevision() ?: return false
        val committed = MainThreadReload.run(main, prepare = {
            vector === gate && gate.isCurrent(verified) && generation == request &&
                host != null && !waitingForUnlock && openingGuardFor == null && !Hooks.retired
        }) {
            val context = host ?: return@run false
            if (!Hooks.stopDispatch { param.setSavedInstanceState(arrayOf(context, loader)) }) return@run false
            gate.close()
            vector = null
            health?.close()
            health = null
            teardown()
            optional { guard?.retire() }
            guard = null
            host = null
            moduleRef = null
            BackgroundExecutors.host.shutdownForReload()
            true
        }
        if (!committed) return false
        BackgroundExecutors.host.awaitShutdown()
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        pendingOldHooks.track(param.oldHookHandles)
        val state = param.savedInstanceState as? Array<*>
        val context = state?.getOrNull(0) as? Context
        val savedLoader = state?.getOrNull(1) as? ClassLoader
        if (context == null || savedLoader == null || !runCatching {
                isEligibleHostProcess(context.packageName, param.processName, isFirstPackage = true)
            }.getOrDefault(false)) {
            pendingOldHooks.unhookAll()
            log(5, "ArrowsModule", "ArrowsBar: invalid hot reload state or host")
            return
        }
        val initialized = runCatching {
            MainThreadReload.run(main) {
                onModuleLoaded(param)
                Hooks.addRetireAction { pendingOldHooks.unhookAll() }
                initialize(context, savedLoader, reloading = true)
                true
            }
        }.onFailure { log(6, "ArrowsModule", "ArrowsBar: hot reload failed", it) }.getOrDefault(false)
        if (!initialized) {
            pendingOldHooks.unhookAll()
            log(5, "ArrowsModule", "ArrowsBar: main thread reload timed out")
        }
    }

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        private const val LAUNCHER = "com.fujitsu.mobile_phone.fjhome"
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private val pendingOldHooks = PendingOldHooks(onError = Hooks::log)
        private val unlockHandle = AtomicReference<CancelHandle?>()
        private val clockWatches = WeakHashMap<View, ClockWatch>()
        @Volatile private var moduleRef: HookEntry? = null
        private var host: Context? = null
        private lateinit var loader: ClassLoader
        private var lifecycleDeopt: AutoDeoptSession? = null
        private var colorDeopt: AutoDeoptSession? = null
        private var guard: CrashGuard? = null
        private var openingGuardFor: Long? = null
        @Volatile private var engine: Engine? = null
        private var launcher: LauncherMotion? = null
        private var health: RuntimeHealthGuard? = null
        @Volatile private var vector: VectorHostGate? = null
        private var waitingForUnlock = false
        @Volatile private var generation = 0L
        private val bootstrap = AtomicReference<HookCallback.Unhook?>()
        private val bootstrapHandled = AtomicBoolean()

        internal fun isEligibleHostProcess(
            packageName: String,
            processName: String?,
            isFirstPackage: Boolean,
            isolated: Boolean = ProcessGuards.isIsolatedProcess(),
        ): Boolean = ProcessGuards.isEligibleAppProcess(
            packageName = packageName,
            processName = processName,
            isFirstPackage = isFirstPackage,
            requireMainProcess = true,
            isolated = isolated,
        ) && (packageName == SYSTEM_UI || packageName == LAUNCHER)

        internal fun createDeoptSession(context: Context, feature: String): AutoDeoptSession? {
            val module = moduleRef ?: return null
            // ディレクトリの作成を伴う初回参照も解析ワーカーまで遅らせる。
            val store by lazy {
                FileDeoptCacheStore(
                    context.createDeviceProtectedStorageContext().codeCacheDir,
                    "arrowsbar_deopt_cache.properties",
                )
            }
            return AutoDeoptSession(
                module = module,
                loader = loader,
                moduleInfo = runCatching { module.moduleApplicationInfo }.getOrNull(),
                moduleVersion = BuildConfig.VERSION_CODE,
                feature = feature,
                logTag = "ArrowsModule",
                cacheStore = CallbackDeoptCacheStore(
                    reader = { key -> store.read(key) },
                    writer = { key, bindings -> store.write(key, bindings) },
                ),
                onDiagnostic = { _, msg -> Hooks.log("ArrowsBar: deopt $msg") },
                onError = { msg, err -> Hooks.log("ArrowsBar: deopt $msg: $err") },
            )
        }

        private fun clearBootstrap() {
            bootstrap.getAndSet(null)?.let { optional(it::unhook) }
        }

        private fun clearUnlockWait() {
            unlockHandle.getAndSet(null)?.let { optional(it::cancel) }
        }

        private fun initialize(context: Context, classLoader: ClassLoader, reloading: Boolean = false) {
            if (Looper.myLooper() !== main.looper) {
                main.post { initialize(context, classLoader, reloading) }
                return
            }
            if (host != null || Hooks.retired) {
                if (reloading) pendingOldHooks.unhookAll()
                return
            }
            host = context
            loader = classLoader
            waitingForUnlock = true
            runCatching {
                vector = VectorHostGate(context).also { it.start() }
                Hooks.addRetireAction(::clearUnlockWait)
                fun startMonitoring() {
                    if (Hooks.retired || host !== context || !waitingForUnlock) return
                    waitingForUnlock = false
                    clearUnlockWait()
                    runCatching {
                        val monitor = RuntimeHealthGuard(context, main, ::teardown) {
                            vector?.refresh()
                            prepare(context, reloading)
                        }
                        health = monitor
                        monitor.start()
                    }.onFailure(::stopHooks)
                }
                val handle = UnlockGate.whenUnlocked(context) {
                    if (Looper.myLooper() === main.looper) startMonitoring()
                    else if (!main.post { startMonitoring() }) pendingOldHooks.unhookAll()
                }
                unlockHandle.set(handle)
                // 登録から戻る前に初回解除や終了処理が完了する場合がある。
                if (!waitingForUnlock || Hooks.retired || host !== context) clearUnlockWait()
            }.onFailure(::stopHooks)
        }

        private fun prepare(context: Context, reloading: Boolean) {
            val preparation = ++generation
            runCatching {
                val protection = guard
                if (protection == null) {
                    // 取得中に監視が停止・再開した場合は最新の再開要求だけを引き継ぐ。
                    val alreadyOpening = openingGuardFor != null
                    openingGuardFor = preparation
                    if (alreadyOpening) return
                    // 保護履歴の取得には設定プロバイダーとシステムサービスへの問い合わせが必要。
                    CrashGuard.openAsync(context, reloading) { opened ->
                        val posted = main.post {
                            val request = openingGuardFor
                            openingGuardFor = null
                            opened.onSuccess { openedGuard ->
                                if (Hooks.retired || host !== context) {
                                    optional { openedGuard.retire() }
                                    pendingOldHooks.unhookAll()
                                    return@onSuccess
                                }
                                guard = openedGuard
                                if (generation == request && !RuntimeHealthGuard.bypassed) prepare(context, reloading)
                            }.onFailure { error ->
                                if (!Hooks.retired && host === context) stopHooks(error) else pendingOldHooks.unhookAll()
                            }
                        }
                        if (!posted) {
                            opened.onSuccess { optional { it.retire() } }
                            pendingOldHooks.unhookAll()
                        }
                    }
                    return
                }
                fun current() = generation == preparation && !Hooks.retired && !RuntimeHealthGuard.bypassed
                protection.arm(main) { result ->
                    if (!current()) return@arm
                    val allowed = result.getOrElse { return@arm stopHooks(it) }
                    if (!allowed) {
                        pendingOldHooks.unhookAll()
                        health?.close()
                        health = null
                        return@arm
                    }
                    ArrowsBarDexResolvers.prepare(
                        context, current = ::current,
                        onAborted = { pendingOldHooks.unhookAll() },
                    ) {
                        pendingOldHooks.unhookAfter {
                            runCatching {
                                Hooks.enableRetirement()
                                if (context.packageName == LAUNCHER) {
                                    launcher = LauncherMotion(context, loader, protection)
                                } else {
                                    installSystemUi()
                                }
                            }.onFailure(::stopHooks)
                        }
                    }
                }
            }.onFailure(::stopHooks)
        }

        private fun optional(block: () -> Unit) {
            runCatching(block).onFailure(Hooks::log)
        }

        private fun installSystemUi() {
            BackgroundExecutors.host.retire(lifecycleDeopt)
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
                    HookRegistry.lifecycle(attached to object : HookCallback() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!param.hasThrowable()) watch(param.thisObject as View)
                        }
                    })
                    owners += type
                }
            }
            check(owners.isNotEmpty()) { "No status bar lifecycle found" }
            // 遅延解決とホットリロードでは接続イベントが既に終了していることがある。
            fun visit(view: View) {
                if (owners.any { it.isInstance(view) }) watch(view)
                else if (view is ViewGroup) for (i in 0 until view.childCount) view.getChildAt(i)?.let(::visit)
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
            waitingForUnlock = false
            clearUnlockWait()
            pendingOldHooks.unhookAll()
            BackgroundExecutors.host.retire(lifecycleDeopt)
            lifecycleDeopt = null
            bootstrapHandled.set(true)
            clearBootstrap()
            for ((view, watch) in clockWatches.snapshotPairs()) optional { watch.detach(view) }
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
            pendingOldHooks.unhookAll()
            if (RuntimeHealthGuard.bypassed || host == null) return
            health?.close()
            health = null
            teardown()
            guard?.initializationFailed(error) ?: host?.let { CrashGuard.failClosed(it, error) }
            Hooks.log(error)
        }

        internal fun enableColors(owner: Engine, current: () -> Boolean, ready: () -> Unit) {
            val protection = checkNotNull(guard)
            protection.arm(main) { result ->
                if (engine !== owner || !current() || Hooks.retired || RuntimeHealthGuard.bypassed) return@arm
                runCatching {
                    check(result.getOrThrow()) { "Crash protection is latched" }
                    installColors()
                    ready()
                }.onFailure(::stopHooks)
            }
        }

        private fun installColors() {
            if (HookRegistry.colorCount() != 0) return
            BackgroundExecutors.host.retire(colorDeopt)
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
            val filterChange =
                object : HookCallback() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val current = engine ?: return
                        val view = param.thisObject as? ImageView ?: return
                        param.args[0] = current.standardFilter(view, param.args[0] as? ColorFilter)
                    }
                }
            val tintChange: HookCallback =
                object : HookCallback() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val current = engine ?: return
                        val view = param.thisObject as? ImageView ?: return
                        current.standardDrawable(view)
                    }
                }
            val image = ImageView::class.java
            HookRegistry.hooks(
                image.compatibleDeclaredMethod("setColorFilter", ColorFilter::class.java) to filterChange,
                image.compatibleDeclaredMethod("setImageTintList", ColorStateList::class.java) to tintChange,
                image.compatibleDeclaredMethod("setImageDrawable", Drawable::class.java) to tintChange,
            )
        }

        fun disableColors() {
            BackgroundExecutors.host.retire(colorDeopt)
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
            if (engine == null && root.isAttachedToWindow) engine = Engine(root)
            engine?.availabilityChanged()
            return true
        }

        internal fun rootDetached(owner: Engine) {
            // 切断コールバック中はまだ接続済みと判定される。再接続や世代交代を次のループで識別する。
            closeAfterDetach(main::post, owner, { engine }, Engine::isAttached) {
                engine = null
                it.close()
            }
        }

        internal fun <T : Any> closeAfterDetach(
            post: (Runnable) -> Boolean,
            owner: T,
            current: () -> T?,
            attached: (T) -> Boolean,
            close: (T) -> Unit,
        ) {
            post(Runnable {
                if (current() === owner && !attached(owner)) close(owner)
            })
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
