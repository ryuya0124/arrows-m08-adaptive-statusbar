package net.ryuya_dev.arrowsbar

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.TextView

class AboutActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val palette = prepareTheme()
        val ui = SettingsViews(this, getSharedPreferences("config", MODE_PRIVATE), state, palette)
        val root = ui.column()
        content(root)
        root.addView(toolbar(palette, R.string.about) { finish() })
        val scroll = ScrollView(this)
        root.addView(scroll, LayoutParams(-1, 0, 1f))
        val body = ui.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        scroll.addView(body)
        body.addView(ImageView(this).apply { setImageResource(R.mipmap.ic_launcher) }, dp(96), dp(96))
        body.addView(TextView(this).apply {
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(palette.onSurface)
            setText(R.string.app_name)
        })
        ui.note(body).apply {
            gravity = Gravity.CENTER
            text = getString(R.string.version, BuildConfig.VERSION_NAME)
            setPadding(0, dp(4), 0, dp(18))
        }
        ui.button(body, R.string.source) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE_URL))) }
        }
        ui.button(body, R.string.project_license) {
            startActivity(Intent(this, LicensesActivity::class.java).putExtra("library", "project"))
        }
        ui.button(body, R.string.open_source) { startActivity(Intent(this, LicensesActivity::class.java)) }
        ui.button(body, R.string.back) { finish() }
    }

    companion object {
        const val SOURCE_URL: String = "https://github.com/ryuya0124/arrows-m08-adaptive-statusbar"
    }
}
