package net.ryuya_dev.arrowsbar

import android.R.color as SystemColor
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.WindowInsets.Type
import android.view.WindowInsetsController
import android.widget.Toolbar
import kotlin.math.roundToInt

internal inline fun SharedPreferences.edit(change: SharedPreferences.Editor.() -> Unit) =
    edit().apply(change).apply()

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

/** 既存のテーマ設定値を維持し、画面生成時に端末の配色と夜間モードを解決する。 */
internal class ThemePalette(private val context: Context) {
    val dark = when (context.getSharedPreferences("config", Context.MODE_PRIVATE).getInt("ui_theme", -1)) {
        1 -> false
        2 -> true
        else -> context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }
    val dynamic = context.getSharedPreferences("app_ui", Context.MODE_PRIVATE).getBoolean("dynamic", true)

    private fun tone(day: Int, night: Int, blueDay: Long, blueNight: Long): Int =
        if (dynamic) context.getColor(if (dark) night else day)
        else (if (dark) blueNight else blueDay).toInt()

    val surface = tone(SystemColor.system_surface_light, SystemColor.system_surface_dark, 0xfff8f9fc, 0xff111318)
    val surfaceContainerLow = tone(SystemColor.system_surface_container_low_light, SystemColor.system_surface_container_low_dark, 0xfff2f4f9, 0xff191c22)
    val surfaceContainerHigh = tone(SystemColor.system_surface_container_high_light, SystemColor.system_surface_container_high_dark, 0xffe6e9f1, 0xff282a31)
    val primary = tone(SystemColor.system_accent1_600, SystemColor.system_accent1_200, 0xff245bc7, 0xffadc6ff)
    val onPrimary = tone(SystemColor.system_accent1_0, SystemColor.system_accent1_800, 0xffffffff, 0xff002d6f)
    val primaryContainer = tone(SystemColor.system_accent1_100, SystemColor.system_accent1_700, 0xffdce6ff, 0xff0b44a3)
    val onPrimaryContainer = tone(SystemColor.system_accent1_900, SystemColor.system_accent1_100, 0xff001a4d, 0xffdce6ff)
    val secondaryContainer = tone(SystemColor.system_accent2_100, SystemColor.system_accent2_700, 0xffd7e2ff, 0xff3b4760)
    val onSecondaryContainer = tone(SystemColor.system_accent2_900, SystemColor.system_accent2_100, 0xff101b32, 0xffd7e2ff)
    val onSurface = tone(SystemColor.system_neutral1_900, SystemColor.system_neutral1_100, 0xff191c22, 0xffe2e2e9)
    val onSurfaceVariant = tone(SystemColor.system_neutral2_700, SystemColor.system_neutral2_200, 0xff444752, 0xffc4c6d2)
    val outline = tone(SystemColor.system_neutral2_500, SystemColor.system_neutral2_400, 0xff747782, 0xff8e909c)
    val outlineVariant = tone(SystemColor.system_neutral2_200, SystemColor.system_neutral2_700, 0xffc4c6d2, 0xff444752)
    val errorContainer = tone(SystemColor.system_error_100, SystemColor.system_error_700, 0xffffdad6, 0xff93000a)
    val onErrorContainer = tone(SystemColor.system_error_900, SystemColor.system_error_100, 0xff410002, 0xffffdad6)

    fun shape(color: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = context.dp(radius).toFloat()
        if (border != null) setStroke(context.dp(1), border)
    }

    fun ripple(shape: GradientDrawable) = RippleDrawable(
        ColorStateList.valueOf((onSurface and 0xffffff) or 0x24000000), shape,
        (shape.constantState!!.newDrawable().mutate() as GradientDrawable).apply { setColor(Color.WHITE) },
    )
}

internal fun Activity.prepareTheme(): ThemePalette {
    val palette = ThemePalette(this)
    setTheme(if (palette.dark) R.style.AppTheme else R.style.AppTheme_Light)
    window.setBackgroundDrawable(ColorDrawable(palette.surface))
    val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
    // デコレーションビューの生成後に、初回描画に使うアイコンの明暗を設定する。
    val decor = window.decorView
    val appearance = if (palette.dark) 0 else mask
    val controller = decor.windowInsetsController
    if (controller != null) controller.setSystemBarsAppearance(appearance, mask)
    else decor.post { decor.windowInsetsController?.setSystemBarsAppearance(appearance, mask) }
    return palette
}

internal fun Activity.content(root: View, ime: Boolean = false) {
    root.setOnApplyWindowInsetsListener { view, insets ->
        val safe = insets.getInsets(Type.systemBars() or Type.displayCutout() or if (ime) Type.ime() else 0)
        view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
        insets
    }
    setContentView(root)
    root.requestApplyInsets()
}

internal fun Activity.toolbar(palette: ThemePalette, title: Int, back: (() -> Unit)? = null) =
    Toolbar(this).apply {
        setTitle(title)
        setTitleTextColor(palette.onSurface)
        minimumHeight = dp(56)
        if (back != null) {
            navigationIcon = context.getDrawable(R.drawable.ic_back)?.mutate()?.apply { setTint(palette.onSurface) }
            setNavigationContentDescription(R.string.back)
            setNavigationOnClickListener { back() }
        }
    }
