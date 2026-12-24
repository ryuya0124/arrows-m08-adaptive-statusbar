package net.ryuya_dev.arrowsbar.dex

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.lang.reflect.Modifier
import java.util.concurrent.RejectedExecutionException
import net.ryuya_dev.arrowsbar.BackgroundExecutors
import net.ryuya_dev.arrowsbar.hook.Hooks
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.FieldData
import org.luckypray.dexkit.result.FieldUsingType
import org.luckypray.dexkit.result.MethodData

internal object ArrowsBarDexResolvers {
    const val CLOCK = "com.android.systemui.statusbar.policy.Clock"
    const val PHONE = "com.android.systemui.statusbar.phone.PhoneStatusBarView"
    const val BATTERY = "com.android.systemui.battery.BatteryMeterView"
    const val TRANSFORM = "com.android.quickstep.util.TransformParams"
    const val SIMULATOR = "com.android.quickstep.util.TaskViewSimulator"
    const val TRANSACTION = "com.android.quickstep.util.SurfaceTransaction"
    const val PROPERTIES = "$TRANSACTION\$SurfaceProperties"
    const val APPLIER = "com.android.quickstep.util.SurfaceTransactionApplier"
    const val RECENTS = "com.android.quickstep.views.RecentsView"
    const val TASK_VIEW = "com.android.quickstep.views.TaskView"
    const val TARGETS = "com.android.quickstep.RemoteAnimationTargets"
    private const val FRAME = "android.widget.FrameLayout"
    private const val LIST = "java.util.ArrayList"
    private const val VIEW = "android.view.View"
    private const val ICON = "com.android.internal.statusbar.StatusBarIcon"
    private const val TARGET = "android.view.RemoteAnimationTarget"
    private const val DISPATCHER = "com.android.systemui.plugins.DarkIconDispatcher"
    private const val MODERN = "com.android.systemui.statusbar.pipeline.shared.ui.view.ModernStatusBarView"
    private val worker = BackgroundExecutors.serial("ArrowsBarDex")

    // 解析中は即座に見送り、空き状態を確認する場合だけワーカーと同期する。
    fun readyForHotReload(): Boolean =
        worker.activeCount == 0 && worker.queue.isEmpty() && BackgroundExecutors.awaitIdle(worker)

    fun prepare(context: Context, current: () -> Boolean, ready: () -> Unit) =
        prepare(context, current, onAborted = {}, ready = ready)

    /** キャッシュが揃えばすぐ適用し、未解析分のみを単一のワーカーで処理する。 */
    fun prepare(context: Context, current: () -> Boolean, onAborted: () -> Unit = {}, ready: () -> Unit) {
        val info = context.applicationInfo
        val target = DexFeatureCache.TargetInfo(
            info.sourceDir, context.createDeviceProtectedStorageContext().dataDir.path,
            context.packageName,
            hostVersionCode = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
            }.getOrDefault(0L),
            splitSourceDirs = info.splitSourceDirs?.toList().orEmpty(),
        )
        val scanners = if (context.packageName == "com.android.systemui") mapOf(
            "sysui_core" to ::core, "sysui_notification_icons" to ::icons, "sysui_battery" to ::battery,
        ) else mapOf("fjhome_motion" to ::motion, "fjhome_overview" to ::overview)
        val cached = scanners.keys.associateWith { DexFeatureCache.readCachedFeature(it, target) }
        val misses = scanners.filterKeys { cached[it] == null }
        val known = cached.values.mapNotNull { it?.bindings }
        if (misses.isEmpty()) {
            if (!current()) return onAborted()
            DexSymbols.install(known)
            ready()
            return
        }
        val main = Handler(Looper.getMainLooper())
        try {
            worker.execute {
                val resolved = runCatching { DexFeatureCache.resolveFeaturesBatch(misses, target, current) }
                    .onFailure(Hooks::log).getOrDefault(emptyMap())
                // キューが終了している場合だけ、ワーカー側で直接後始末する。
                val valid = current()
                val posted = main.post {
                    if (!valid || !current()) return@post onAborted()
                    DexSymbols.install(known + resolved.values)
                    ready()
                }
                if (!posted) onAborted()
            }
        } catch (error: RejectedExecutionException) {
            onAborted()
            Hooks.log(error)
        }
    }

    internal class Bindings : LinkedHashMap<String, String>() {
        private var lastError: Throwable? = null

        fun result(): Map<String, String> {
            // 例外による空の結果を「未検出」として保存させない。
            if (isEmpty()) lastError?.let { throw it }
            return this
        }

        fun bind(key: String, standard: String, type: ClassData?) {
            if (type == null) return
            put(key, type.name)
            put("class:$standard", type.name)
        }

        fun method(alias: String, method: MethodData?) {
            if (method == null) return
            val signature = method.paramTypeNames.joinToString(",", "(", ")") {
                DexSymbols.jvmTypeName(it)
            }
            put("${method.className}#$alias$signature", method.name)
        }

        fun field(alias: String, field: FieldData?) {
            if (field != null) put("${field.className}#$alias", field.name)
        }

        fun optional(block: () -> Unit) {
            runCatching(block).onFailure {
                lastError = it
                Hooks.log(it)
            }
        }
    }

    private fun ClassData.candidates(result: String, vararg args: String) = methods.filter {
        it.isMethod && it.returnTypeName == result && it.paramTypeNames == args.toList()
    }

    private fun MethodData.writes(owner: ClassData, type: String) = usingFields.filter {
        it.usingType == FieldUsingType.Write && it.field.className == owner.name && it.field.typeName == type
    }.map { it.field }.distinctBy { it.name }

    private fun MethodData.calls(name: String) = invokes.any { it.name == name }

    private fun core(bridge: DexKitBridge) = Bindings().apply {
        optional {
            val clock = bridge.findClass { matcher {
                superClass("android.widget.TextView")
                usingStrings("clock_seconds", "icon_blacklist")
            } }.singleOrNull() ?: return@optional
            bind("clock_class", CLOCK, clock)
            method("onAttachedToWindow", clock.candidates("void").singleOrNull { it.calls("onAttachedToWindow") })
            method("onDarkChanged", clock.candidates("void", LIST, "float", "int").singleOrNull())
        }
        optional {
            val phone = bridge.findClass { matcher {
                superClass(FRAME)
                usingStrings("PhoneStatusBarView")
            } }.singleOrNull() ?: return@optional
            bind("phone_status_bar_class", PHONE, phone)
            method("onAttachedToWindow", phone.candidates("void").singleOrNull { it.calls("onAttachedToWindow") })
        }
        optional {
            val dependency = bridge.findClass { matcher { usingStrings("background_looper") } }
                .singleOrNull { c -> c.fields.any { it.typeName == c.name && Modifier.isStatic(it.modifiers) } }
                ?: return@optional
            bind("dependency_class", "com.android.systemui.Dependency", dependency)
            field("sDependency", dependency.fields.singleOrNull { it.typeName == dependency.name && Modifier.isStatic(it.modifiers) })
            method("getDependencyInner", dependency.candidates("java.lang.Object", "java.lang.Object").singleOrNull {
                !Modifier.isStatic(it.modifiers)
            })
        }
        optional {
            val impl = bridge.findClass { matcher { usingStrings("DarkIconDispatcher: ") } }.singleOrNull()
                ?: return@optional
            bind("dark_dispatcher_impl_class", "com.android.systemui.statusbar.phone.DarkIconDispatcherImpl", impl)
            field("mReceivers", impl.fields.singleOrNull { it.typeName in setOf("android.util.ArrayMap", "java.util.Map") })
            val apply = impl.methods.singleOrNull {
                it.paramCount == 1 && it.returnTypeName == "void" && it.calls("get") &&
                    it.paramTypes.singleOrNull()?.let { type -> Modifier.isInterface(type.modifiers) } == true &&
                    it.invokes.any { call -> call.paramTypeNames == listOf(LIST, "float", "int") }
            }
            method("applyDark", apply)
            bind("dark_receiver_class", "$DISPATCHER\$DarkReceiver", apply?.paramTypes?.singleOrNull())
            val dispatcher = impl.interfaces.singleOrNull {
                it.candidates("int", "java.util.Collection", VIEW, "int").size >= 2
            }
            bind("dark_dispatcher_class", DISPATCHER, dispatcher)
        }
        optional {
            val modern = bridge.findClass { matcher {
                superClass(FRAME)
                addMethod { paramTypes(LIST, "int", "int"); returnType("void") }
                addMethod { paramTypes("int", "int"); returnType("void") }
                addMethod { paramTypes("int"); returnType("void") }
            } }.singleOrNull { Modifier.isAbstract(it.modifiers) } ?: return@optional
            bind("modern_view_class", MODERN, modern)
            val contrast = modern.candidates("void", LIST, "int", "int").singleOrNull()
            method("onDarkChangedWithContrast", contrast)
            method("setStaticDrawableColor", modern.candidates("void", "int", "int").singleOrNull())
            val singles = modern.candidates("void", "int")
            method("setDecorColor", singles.singleOrNull { m -> m.invokes.any { it.paramTypeNames == listOf("int") } })
            val tints = contrast?.invokes.orEmpty().filter {
                it.paramTypeNames == listOf("java.util.Collection", VIEW, "int") && it.returnTypeName == "int"
            }
            if (tints.size == 2 && tints[0].className == tints[1].className) {
                bind("dark_dispatcher_class", DISPATCHER, tints[0].declaredClass)
                method("getTint", tints[0])
                method("getInverseTint", tints[1])
            }
        }
    }.result()

    private fun icons(bridge: DexKitBridge) = Bindings().apply {
        val view = bridge.findClass { matcher { usingStrings("StatusBarIconView") } }.singleOrNull { c ->
            c.fields.any { it.typeName == ICON } && c.fields.any { it.typeName == "android.service.notification.StatusBarNotification" }
        } ?: return@apply
        bind("icon_view_class", "com.android.systemui.statusbar.StatusBarIconView", view)
        field("mNotification", view.fields.singleOrNull { it.typeName == "android.service.notification.StatusBarNotification" })
        field("mIcon", view.fields.singleOrNull { it.typeName == ICON })
        val drawable = view.methods.singleOrNull {
            it.returnTypeName == "android.graphics.drawable.Drawable" && it.paramTypeNames.lastOrNull() == ICON
        }
        method("getIcon", drawable)
        if (drawable != null) put("icon_parameters", drawable.paramTypeNames.joinToString(","))
        method("updateDrawable", view.candidates("boolean", "boolean").singleOrNull { it.calls(drawable?.name ?: "getIcon") })
        val decor = view.candidates("void", "int").singleOrNull { setter ->
            val color = setter.writes(view, "int").singleOrNull() ?: return@singleOrNull false
            setter.invokes.any { update ->
                update.className == view.name && update.paramCount == 0 &&
                    update.usingFields.any { it.field.name == color.name } &&
                    update.invokes.any { it.name == "setColor" || it.name == "setTint" }
            }
        }
        method("setDecorColor", decor)
        field("mDecorColor", decor?.writes(view, "int")?.singleOrNull())
        val visible = view.methods.filter { it.paramTypeNames.take(2) == listOf("int", "boolean") }
            .flatMap { it.writes(view, "int") }.map { it.name }.toSet()
        method("getVisibleState", view.candidates("int").singleOrNull { m ->
            m.usingFields.singleOrNull()?.field?.name in visible
        })
    }

    private fun battery(bridge: DexKitBridge) = Bindings().apply {
        // 設定キーを保持するラムダのキャプチャ先も追う。インライン化後は型の組み合わせで判定する。
        val owners = bridge.findClass { matcher { usingStrings("status_bar_show_battery_percent") } }
            .flatMap { c -> listOf(c.name) + c.fields.map { it.typeName } }.toSet()
        val meters = bridge.findClass { matcher {
            superClass("android.widget.LinearLayout")
            addMethod { paramTypes("int", "int", "int"); returnType("void") }
            addMethod { paramTypes(LIST, "float", "int"); returnType("void") }
        } }.filter { c -> c.fields.any { it.typeName == "android.widget.ImageView" } && c.fields.any { it.typeName == "android.widget.TextView" } }
        val meter = meters.singleOrNull { it.name in owners }
            ?: meters.singleOrNull { it.name.startsWith("com.android.systemui.battery.") } ?: return@apply
        bind("battery_meter_class", BATTERY, meter)
        field("mBatteryIconView", meter.fields.singleOrNull { it.typeName == "android.widget.ImageView" })
        field("mBatteryPercentView", meter.fields.singleOrNull { it.typeName == "android.widget.TextView" })
        val colors = meter.candidates("void", "int", "int", "int").singleOrNull()
        method("updateColors", colors)
        method("onDarkChanged", meter.candidates("void", LIST, "float", "int").singleOrNull())
        field("mTextColor", colors?.writes(meter, "int")?.singleOrNull())
        field("mDrawable", colors?.usingFields?.map { it.field }?.firstOrNull {
            it.className == meter.name && Modifier.isFinal(it.modifiers) && !Modifier.isStatic(it.modifiers)
        })
        val percent = meter.candidates("void").singleOrNull { it.calls("addView") && it.calls("removeView") }
        method("updateShowPercent", percent)
        val mode = meter.candidates("void", "int").singleOrNull { it.calls(percent?.name ?: "updateShowPercent") }
        method("setPercentShowMode", mode)
        field("mShowPercentMode", mode?.writes(meter, "int")?.singleOrNull())
        val level = meter.candidates("void", "int", "boolean").singleOrNull()
        field("mLevel", level?.writes(meter, "int")?.singleOrNull())
        field("mPluggedIn", level?.writes(meter, "boolean")?.singleOrNull())
    }

    /** 履歴のページ取得と単一タスクの画像・識別子の組を別の機能として解決する。 */
    private fun overview(bridge: DexKitBridge) = Bindings().apply {
        val task = bridge.findClass { matcher {
            superClass(FRAME)
            addMethod { paramCount(0); returnType("int[]") }
            addMethod { paramCount(0); returnType("$VIEW[]") }
            addMethod { paramTypes("android.graphics.Rect"); returnType("void") }
        } }.singleOrNull() ?: return@apply
        bind("task_view_class", TASK_VIEW, task)
        method("getTaskIds", task.candidates("int[]").singleOrNull())
        method("getSnapshotViews", task.candidates("$VIEW[]").singleOrNull())
        val recents = bridge.findClass { matcher {
            addMethod { name("dispatchDraw"); paramTypes("android.graphics.Canvas"); returnType("void") }
            addMethod { paramCount(0); returnType(task.name) }
            addMethod { paramTypes("int"); returnType(task.name) }
        } }.singleOrNull() ?: return@apply
        bind("recents_view_class", RECENTS, recents)
        val getters = recents.candidates(task.name)
        method("getCurrentPageTaskView", getters.singleOrNull { it.calls("getCurrentPage") &&
            it.invokes.any { call -> call.returnTypeName == task.name && call.paramTypeNames == listOf("int") }
        })
        method("getTaskViewNearestToCenterOfScreen", getters.singleOrNull { it.calls("getPageNearestToCenterOfScreen") })
        val enabled = recents.candidates("void", "boolean").singleOrNull {
            it.calls("setRotationWatcherEnabled") && it.calls("updateTaskStackListenerState")
        }
        field("mOverviewStateEnabled", enabled?.writes(recents, "boolean")?.singleOrNull())
        val params = task.fields.singleOrNull { it.typeName == "com.android.quickstep.FullscreenDrawParams" }
        field("thumbnailFullscreenParams", params)
    }

    private fun motion(bridge: DexKitBridge) = Bindings().apply {
        val params = bridge.findClass { matcher { usingStrings("targetAlpha") } }.singleOrNull { c ->
            c.candidates("float").size >= 2 && c.methods.any { it.paramCount == 1 && it.returnTypeName != "void" }
        } ?: return@apply
        bind("transform_params_class", TRANSFORM, params)
        val create = params.methods.singleOrNull { m ->
            m.isMethod && m.paramCount == 1 && m.returnTypeName != params.name &&
                m.invokes.any { it.paramTypeNames == listOf("android.view.SurfaceControl") }
        } ?: return@apply
        val transaction = create.returnType ?: return@apply
        bind("surface_tx_class", TRANSACTION, transaction)
        method("createSurfaceParams", create)
        val apply = params.candidates("void", transaction.name).singleOrNull()
        method("applySurfaceParams", apply)
        val schedule = apply?.invokes?.singleOrNull { it.paramTypeNames == listOf(transaction.name) }
        bind("surface_applier_class", APPLIER, schedule?.declaredClass)
        method("scheduleApply", schedule)
        val targetGetter = params.methods.singleOrNull { m ->
            m.isMethod && m.paramCount == 0 && m.returnTypeName != "void" &&
                m.returnType?.fields?.any { it.typeName == "$TARGET[]" } == true
        }
        bind("remote_targets_class", TARGETS, targetGetter?.returnType)
        method("getTargetSet", targetGetter)
        method("getTargetAlpha", create.invokes.singleOrNull { it.className == params.name && it.returnTypeName == "float" })
        val forSurface = transaction.methods.singleOrNull { it.paramTypeNames == listOf("android.view.SurfaceControl") }
            ?: return@apply
        method("forSurface", forSurface)
        val props = forSurface.returnType ?: return@apply
        bind("surface_props_class", PROPERTIES, props)
        method("setMatrix", props.candidates(props.name, "android.graphics.Matrix").singleOrNull())
        method("setWindowCrop", props.candidates(props.name, "android.graphics.Rect").singleOrNull())
        val floats = props.candidates(props.name, "float")
        method("setAlpha", floats.singleOrNull { it.calls("setAlpha") })
        method("setCornerRadius", floats.singleOrNull { it.calls("setCornerRadius") })
        val proxy = create.paramTypeNames.single()
        val simulator = bridge.findClass { matcher {
            addInterface(proxy)
            addMethod { paramTypes(props.name, TARGET, params.name); returnType("void") }
            addMethod { paramCount(0); returnType("android.graphics.RectF") }
        } }.singleOrNull() ?: return@apply
        bind("task_view_simulator_class", SIMULATOR, simulator)
        val build = simulator.candidates("void", props.name, TARGET, params.name).singleOrNull()
        method("onBuildTargetParams", build)
        // 切り抜き矩形も mapRect を使うため、別の矩形取得を呼び出す画面座標側を選ぶ。
        method("getCurrentRect", simulator.candidates("android.graphics.RectF").singleOrNull { getter ->
            getter.calls("mapRect") && getter.invokes.any {
                it.className == simulator.name && it.returnTypeName == "android.graphics.RectF"
            }
        })
        method("getCurrentMatrix", simulator.candidates("android.graphics.Matrix").singleOrNull())
        val radius = simulator.candidates("float").singleOrNull { build?.calls(it.name) == true }
        method("getCurrentCornerRadius", radius)
        // 進捗とアルファは FloatProperty のアクセサーから参照される。残る取得メソッドが角丸。
        val getters = params.candidates("float")
        val corner = getters.singleOrNull { getter ->
            getter.callers.none { caller -> caller.className.startsWith(params.name + "$") }
        }
        method("getCornerRadius", corner)
    }
}
