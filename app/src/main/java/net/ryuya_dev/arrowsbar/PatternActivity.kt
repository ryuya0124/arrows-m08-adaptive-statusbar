package net.ryuya_dev.arrowsbar

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.app.Activity
import android.widget.FrameLayout
import android.widget.ScrollView
import android.view.WindowInsets.Type
import kotlin.jvm.JvmField

/** 背景はバーまで広げ、操作部分だけに余白を設ける。 */
class PatternActivity : Activity() {
    private lateinit var pattern: Pattern
    private lateinit var choices: ChipFlow

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val palette = prepareTheme()
        val ui = SettingsViews(this, getSharedPreferences("config", MODE_PRIVATE), state, palette)
        val frame = FrameLayout(this)
        pattern = Pattern()
        frame.addView(pattern)
        val card = ScrollView(this).apply {
            background = palette.shape(palette.surfaceContainerHigh, 28)
            clipToOutline = true
        }
        val position = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        frame.addView(card, position)
        frame.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(Type.systemBars() or Type.displayCutout())
            position.setMargins(safe.left + dp(16), safe.top + dp(16), safe.right + dp(16), safe.bottom + dp(16))
            position.width = minOf(dp(560), (view.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) -
                position.leftMargin - position.rightMargin).coerceAtLeast(1)
            card.layoutParams = position
            insets
        }
        val body = ui.column()
        body.setPadding(dp(20), dp(16), dp(20), dp(12))
        card.addView(body)
        ui.heading(body, R.string.pattern_title)
        ui.note(body, R.string.pattern_body)
        choices = ui.chips(body, single = true)
        for (label in listOf(R.string.white, R.string.black, R.string.split, R.string.stripes, R.string.moving))
            ui.chip(choices, getString(label))
        choices.selected = { index ->
            pattern.mode = index
            pattern.invalidate()
        }
        ui.button(body, R.string.back_settings) { finish() }
        setContentView(frame)
        choices.select((state?.getInt("pattern") ?: intent.getIntExtra("pattern", 0)).coerceIn(0, 4))
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putInt("pattern", pattern.mode)
        super.onSaveInstanceState(out)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        choices.select(intent.getIntExtra("pattern", 0).coerceIn(0, 4))
    }

    private inner class Pattern : View(this@PatternActivity) {
        @JvmField var mode: Int = 0
        @JvmField val start: Long = System.nanoTime()
        @JvmField val paint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(if (mode == 0) Color.WHITE else Color.BLACK)
            if (mode == 2) {
                paint.setColor(Color.WHITE)
                canvas.drawRect(0f, 0f, getWidth() / 2f, getHeight().toFloat(), paint)
            }
            if (mode >= 3) {
                val stripe: Int = 40
                val offset: Int =
                    if (mode == 4) ((System.nanoTime() - start) / 10000000 % 80).toInt() else 0
                var x: Int = -80
                while (x < getWidth() + 80) {
                    paint.setColor(if (((x / stripe) and 1) == 0) Color.WHITE else Color.BLACK)
                    canvas.drawRect(
                        (x + offset).toFloat(),
                        0f,
                        (x + offset + stripe).toFloat(),
                        getHeight().toFloat(),
                        paint,
                    )
                    x += stripe
                }
            }
            if (mode == 4) postInvalidateOnAnimation()
        }
    }
}
