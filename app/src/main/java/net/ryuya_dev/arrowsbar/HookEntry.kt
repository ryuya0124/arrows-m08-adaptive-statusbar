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
        val context = host ?: return@run false
        if (preparing || engine?.readyForHotReload() == false || guard?.readyForHotReload() == false ||
            launcher?.readyForHotReload() == false) return@run false
        if (!Hooks.stopDispatch { param.setSavedInstanceState(arrayOf(context, loader)) }) return@run false
        teardown(true)
        guard?.retire()
        guard = null
        host = null
        true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        val state = requireNotNull(param.savedInstanceState as? Array<*>)
        val context = state[0] as Context
        check(context.packageName == param.processName && param.processName in setOf(SYSTEM_UI, LAUNCHER))
        onModuleLoaded(param)
        check(MainThreadReload.run(main) {
            param.oldHookHandles.forEach { it.unhook() }
            initialize(context, state[1] as ClassLoader)
            true
        })
    }

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        private const val LAUNCHER = "com.fujitsu.mobile_phone.fjhome"
        private val main = Handler(Looper.getMainLooper())
        private val clockWatches = WeakHashMap<View, ClockWatch>()
        private var host: Context? = null
        private lateinit var loader: ClassLoader
        private var guard: CrashGuard? = null
        @Volatile private var engine: Engine? = null
        private var launcher: LauncherMotion? = null
        private var preparing = false
        private val bootstrap = AtomicReference<HookCallback.Unhook?>()
        private val bootstrapHandled = AtomicBoolean()

        private fun clearBootstrap() {
            bootstrap.getAndSet(null)?.let { optional(it::unhook) }
        }

        private fun initialize(context: Context, classLoader: ClassLoader) {
            if (Looper.myLooper() !== main.looper) {
                main.post { initialize(context, classLoader) }
                return
            }
            if (host != null) return
            host = context
            loader = classLoader
            preparing = true
            runCatching {
                FirstUnlockGate().run(context) {
                    runCatching prepare@{
                        val protection = CrashGuard.open(context, false)
                        guard = protection
                        if (!protection.allowsHooks()) {
                            preparing = false
                            return@prepare
                        }
                        ArrowsBarDexResolvers.prepare(context) {
                            preparing = false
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
            }.onFailure(::stopHooks)
        }

        private fun optional(block: () -> Unit) {
            runCatching(block).onFailure(Hooks::log)
        }

        private fun installSystemUi() {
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
            if (clockWatches.containsKey(view)) return
            val watch = ClockWatch(view)
            clockWatches[view] = watch
            view.addOnAttachStateChangeListener(watch)
            view.viewTreeObserver.addOnGlobalLayoutListener(watch)
            watch.onGlobalLayout()
        }

        private fun teardown(reload: Boolean) {
            bootstrapHandled.set(true)
            clearBootstrap()
            preparing = false
            for ((view, watch) in clockWatches.entries.toList()) watch.detach(view)
            optional { launcher?.close() }
            launcher = null
            optional { if (reload) engine?.closeForHotReload() else engine?.close() }
            engine = null
            disableColors()
            BatteryIconOnly.reset()
            HookRegistry.clear()
        }

        fun stopHooks(error: Throwable) {
            teardown(false)
            guard?.initializationFailed(error) ?: host?.let { CrashGuard.failClosed(it, error) }
            Hooks.log(error)
        }

        fun enableColors() {
            if (HookRegistry.colorCount() != 0) return
            guard?.arm()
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
            NotificationIconRepair.refreshVisible()
            Hooks.log("ArrowsBar: color hooks enabled count=" + HookRegistry.colorCount())
        }

        fun disableColors() {
            HookRegistry.clearColors()
            optional { NotificationIconRepair.reset() }
            optional { NotificationIconTintAdapter.reset() }
            optional { ModernTintAdapter.reset() }
            optional { BatteryAdapter.reset() }
            guard?.disarm()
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
                if (detached) return
                try {
                    if (attachRoot(owner.rootView)) owner.viewTreeObserver.removeOnGlobalLayoutListener(this)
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
                if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnGlobalLayoutListener(this)
                view.removeOnAttachStateChangeListener(this)
                clockWatches.remove(view)
            }
        }
    }
}
