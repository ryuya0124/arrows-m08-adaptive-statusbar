package net.ryuya_dev.arrowsbar

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.Bitmap.Config
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.ImageView
import dev.ryuya.xposedkit.snapshotKeys
import net.ryuya_dev.arrowsbar.dex.DexSymbols
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredField
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import net.ryuya_dev.arrowsbar.hook.HookCallback
import net.ryuya_dev.arrowsbar.hook.HookCallback.MethodHookParam
import net.ryuya_dev.arrowsbar.hook.Hooks
import net.ryuya_dev.arrowsbar.hook.Reflect
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

internal object NotificationIconRepair {
    private const val OWNER = "com.android.systemui.statusbar.StatusBarIconView"

    private data class Contract(
        val view: Class<*>,
        val notification: Field,
        val boundIcon: Field,
        val smallIcon: Field,
        val refresh: Method,
        val drawable: Method,
    )

    private data class Key(
        val path: String,
        val icon: Int,
        val width: Int,
        val height: Int,
        val density: Int,
        val locale: String,
        val style: NotificationIconStyle,
    )

    private class Decision(val mask: Bitmap?)
    private class ReplacementDrawable(resources: Resources, bitmap: Bitmap) : BitmapDrawable(resources, bitmap)

    private val cache = LruCache<Key, Decision>(48)
    private val repaired = Collections.synchronizedMap(WeakHashMap<ImageView, Unit>())
    @Volatile private var contract: Contract? = null
    @Volatile private var mode = NotificationIconStyle.LETTERS

    private fun resolve(loader: ClassLoader?): Contract {
        val owner = Reflect.findClass(OWNER, loader)
        check(ImageView::class.java.isAssignableFrom(owner))
        val bound = owner.compatibleDeclaredField("mIcon").apply { isAccessible = true }
        val notification = owner.compatibleDeclaredField("mNotification").apply { isAccessible = true }
        val small = bound.type.getDeclaredField("icon").apply { isAccessible = true }
        val refresh = owner.compatibleDeclaredMethod("updateDrawable", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val parameters = DexSymbols.iconParameters(loader)
        val cached = parameters?.takeIf { it.lastOrNull() == bound.type }?.let {
            runCatching { owner.compatibleDeclaredMethod("getIcon", *it) }.getOrNull()
        }
        val drawable = cached ?: run {
            // 解析できない端末では、戻り値と引数を検証できる既知の形式だけを許可する。
            try {
                owner.compatibleDeclaredMethod("getIcon", Context::class.java, Context::class.java, bound.type)
            } catch (_: NoSuchMethodException) {
                owner.compatibleDeclaredMethod("getIcon", bound.type)
            }
        }
        check(notification.type == StatusBarNotification::class.java)
        check(bound.type.name == "com.android.internal.statusbar.StatusBarIcon")
        check(small.type == Icon::class.java && refresh.returnType == Boolean::class.javaPrimitiveType)
        check(Drawable::class.java.isAssignableFrom(drawable.returnType))
        check(listOf(bound, notification, small, refresh, drawable).none { Modifier.isStatic(it.modifiers) })
        return Contract(owner, notification, bound, small, refresh, drawable)
    }

    fun install(loader: ClassLoader?): Boolean {
        return try {
            val fields = resolve(loader)
            HookRegistry.hook(fields.drawable, object : HookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    val view = param.thisObject as? ImageView ?: return
                    val result = param.getResult() as? Drawable ?: return
                    val icon = param.args.lastOrNull() ?: return
                    val app = launcherIcon(view, icon, fields) ?: return
                    val mask = mask(view, app, result) ?: return
                    repaired[view] = Unit
                    param.setResult(ReplacementDrawable(view.resources, mask))
                }
            })
            contract = fields
            true
        } catch (failure: Exception) {
            Hooks.log("ArrowsBar: notification icon repair unavailable: " + failure.javaClass.simpleName)
            false
        }
    }

    private fun launcherIcon(view: ImageView, icon: Any, fields: Contract): ApplicationInfo? {
        val resource = fields.smallIcon.get(icon) as? Icon ?: return null
        if (resource.type != Icon.TYPE_RESOURCE) return null
        val notification = fields.notification.get(view) as? StatusBarNotification ?: return null
        if (notification.packageName != resource.resPackage) return null
        val app = notification.notification.extras
            ?.getParcelable("android.appInfo", ApplicationInfo::class.java) ?: return null
        return app.takeIf {
            it.packageName == notification.packageName && it.uid == notification.uid && it.icon == resource.resId
        }
    }

    private fun mask(view: ImageView, app: ApplicationInfo, drawable: Drawable): Bitmap? {
        val resources = view.resources
        val width = drawable.intrinsicWidth
        val height = drawable.intrinsicHeight
        if (width !in 12..160 || height !in 12..160 || width * 5 !in (height * 4)..(height * 6))
            return null
        val style = mode
        val key = Key(
            app.sourceDir ?: app.packageName, app.icon, width, height, resources.displayMetrics.densityDpi,
            resources.configuration.locales.toLanguageTags(), style,
        )
        cache.get(key)?.let { return it.mask }
        val side = NotificationIconMask.SAMPLE_SIZE
        val result = if (NotificationIconMask.needsReplacement(pixels(drawable, side, side))) {
            when (style) {
                NotificationIconStyle.LETTERS -> {
                    val label = runCatching { app.loadLabel(view.context.packageManager) }.getOrNull()
                        ?: app.packageName.substringAfterLast('.')
                    NotificationIconMask.glyph(label)?.let { drawGlyph(resources, it, width, height) }
                }
                NotificationIconStyle.MONOCHROME -> {
                    val artwork = pixels(drawable, width, height)
                    if (!NotificationIconMask.monochrome(artwork)) null
                    else Bitmap.createBitmap(artwork, width, height, Config.ARGB_8888).apply {
                        density = resources.displayMetrics.densityDpi
                    }
                }
            }
        } else null
        cache.put(key, Decision(result))
        return result
    }

    private fun pixels(drawable: Drawable, width: Int, height: Int): IntArray {
        val bitmap = Bitmap.createBitmap(width, height, Config.ARGB_8888)
        val bounds = Rect(drawable.bounds)
        return try {
            drawable.setBounds(0, 0, width, height)
            drawable.draw(Canvas(bitmap))
            IntArray(width * height).also {
                bitmap.getPixels(it, 0, width, 0, 0, width, height)
            }
        } finally {
            drawable.bounds = bounds
            bitmap.recycle()
        }
    }

    private fun drawGlyph(resources: Resources, glyph: String, width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            density = resources.displayMetrics.densityDpi
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                textAlign = Paint.Align.CENTER
                textSize = height * 0.80f
                val advance = measureText(glyph)
                if (advance > width * 0.86f) textSize *= width * 0.86f / advance
            }
            val bounds = Rect()
            paint.getTextBounds(glyph, 0, glyph.length, bounds)
            Canvas(this).drawText(glyph, width * 0.5f, (height - bounds.top - bounds.bottom) * 0.5f, paint)
        }

    fun refreshVisible() {
        val fields = contract ?: return
        fun visit(view: View) {
            if (fields.view.isInstance(view) && view is ImageView) {
                runCatching {
                    val icon = fields.boundIcon.get(view) ?: return@runCatching
                    if (launcherIcon(view, icon, fields) != null) fields.refresh.invoke(view, false)
                }
            } else if (view is ViewGroup) {
                for (index in 0 until view.childCount) view.getChildAt(index)?.let(::visit)
            }
        }
        runCatching { WindowInspector.getGlobalWindowViews().forEach(::visit) }.onFailure(Hooks::log)
    }

    fun configure(style: NotificationIconStyle) {
        if (mode == style) return
        mode = style
        contract?.let(::refreshRepaired)
        refreshVisible()
    }

    private fun refreshRepaired(fields: Contract) {
        val views = synchronized(repaired) { repaired.snapshotKeys() }
        for (view in views) {
            if (view.drawable is ReplacementDrawable) runCatching { fields.refresh.invoke(view, false) }
        }
    }

    fun reset() {
        val fields = contract
        contract = null
        if (fields != null) refreshRepaired(fields)
        repaired.clear()
        cache.evictAll()
    }
}
