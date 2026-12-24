package net.ryuya_dev.arrowsbar

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.LinearLayout.LayoutParams

/** チップの高さと折り返し位置を同じ規則で計測・配置する。 */
internal class ChipFlow(context: Context, val single: Boolean) : ViewGroup(context) {
    var selected: (Int) -> Unit = {}
    private val gap = context.dp(6)

    fun select(index: Int) {
        for (i in 0 until childCount) (getChildAt(i) as CheckBox).isChecked = i == index
        selected(index)
    }

    private fun rows(width: Int, layout: Boolean): Int {
        var x = 0
        var y = 0
        var height = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val w = child.measuredWidth
            if (x > 0 && x + w > width) {
                y += height
                x = 0
                height = 0
            }
            if (layout) {
                val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - x - w else x
                child.layout(left, y, left + w, y + child.measuredHeight)
            }
            height = maxOf(height, child.measuredHeight)
            x += w + gap
        }
        return y + height
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        measureChildren(widthSpec, heightSpec)
        val width = MeasureSpec.getSize(widthSpec)
        setMeasuredDimension(width, resolveSize(rows(width, false), heightSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        rows(right - left, true)
    }
}

/** 選択値は設定から、展開状態は保存された画面から復元する。 */
internal class SettingsViews(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val saved: Bundle?,
    val palette: ThemePalette,
) {
    private val sections = mutableMapOf<String, LinearLayout>()
    fun dp(value: Int) = context.dp(value)
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun card(parent: LinearLayout, title: Int? = null, master: Boolean = false): LinearLayout {
        val body = column()
        body.background = palette.shape(palette.surfaceContainerLow, 20)
        body.setPadding(dp(16), dp(if (master) 4 else 12), dp(16), dp(if (master) 10 else 12))
        parent.addView(body, LayoutParams(-1, -2).apply {
            if (master) setMargins(dp(16), 0, dp(16), dp(8)) else bottomMargin = dp(12)
        })
        if (title != null) heading(body, title)
        return body
    }

    fun heading(parent: LinearLayout, label: Int, small: Boolean = false) = TextView(context).apply {
        textSize = if (small) 14f else 17f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (small) palette.onSurfaceVariant else palette.onSurface)
        isAccessibilityHeading = true
        setText(label)
        parent.addView(this, LayoutParams(-1, -2).apply {
            topMargin = dp(if (small) 8 else 2)
            bottomMargin = dp(6)
        })
    }

    fun note(parent: LinearLayout? = null, label: Int? = null, singleLine: Boolean = false) =
        TextView(context).apply {
            textSize = 13f
            setTextColor(palette.onSurfaceVariant)
            if (singleLine) {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, TypedValue.COMPLEX_UNIT_SP)
            }
            if (label != null) setText(label)
            parent?.addView(this, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }

    fun divider(parent: LinearLayout) {
        parent.addView(View(context).apply { setBackgroundColor(palette.outlineVariant) },
            LayoutParams(-1, dp(1)).apply { topMargin = dp(14); bottomMargin = dp(6) })
    }

    private fun states(on: Int, off: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(on, off),
    )

    fun switch(parent: LinearLayout, label: Int) = Switch(context).apply {
        isSaveEnabled = false
        minHeight = dp(48)
        switchPadding = dp(12)
        switchMinWidth = dp(52)
        thumbTextPadding = 0
        showText = false
        splitTrack = false
        trackTintList = null
        thumbTintList = null
        trackDrawable = palette.shape(palette.outlineVariant, 16).apply {
            setSize(dp(52), dp(32))
            color = states(palette.primary, palette.outlineVariant)
            setStroke(dp(2), states(palette.primary, palette.outline))
        }
        thumbDrawable = object : Drawable() {
            // Switchはthumbのpadding分だけ端へはみ出させるため、padding=0の32dp枠内に円を描画する
            private val size = dp(32)
            private val checkedRadius = dp(12).toFloat()
            private val uncheckedRadius = dp(8).toFloat()
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            private var checked = false

            override fun isStateful() = true
            override fun getIntrinsicWidth() = size
            override fun getIntrinsicHeight() = size
            override fun onStateChange(state: IntArray): Boolean {
                val next = android.R.attr.state_checked in state
                if (next == checked) return false
                checked = next
                invalidateSelf()
                return true
            }

            override fun draw(canvas: Canvas) {
                paint.color = if (checked) palette.onPrimary else palette.outline
                val radius = if (checked) checkedRadius else uncheckedRadius
                canvas.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), radius, paint)
            }

            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java")
            override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        textSize = 16f
        setTextColor(palette.onSurface)
        setText(label)
        parent.addView(this, LayoutParams(-1, -2))
    }

    fun toggle(parent: LinearLayout, label: Int, key: String, defaultValue: Boolean) =
        switch(parent, label).apply {
            isChecked = prefs.getBoolean(key, defaultValue)
            setOnCheckedChangeListener { _, checked -> prefs.edit { putBoolean(key, checked) } }
        }

    fun chips(parent: LinearLayout, single: Boolean = false) = ChipFlow(context, single).apply {
        parent.addView(this, LayoutParams(-1, -2))
    }

    fun chip(group: ChipFlow, label: String, chipId: Int = View.generateViewId()): CheckBox {
        val chip = object : CheckBox(context) {
            override fun toggle() {
                if (group.single) group.select(group.indexOfChild(this)) else super.toggle()
            }
        }
        return chip.apply {
            id = chipId
            isSaveEnabled = false
            buttonDrawable = null
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setTextColor(states(palette.onSecondaryContainer, palette.onSurfaceVariant))
            val shape = palette.shape(Color.TRANSPARENT, 10).apply {
                color = states(palette.secondaryContainer, Color.TRANSPARENT)
                setStroke(dp(1), states(Color.TRANSPARENT, palette.outline))
            }
            background = InsetDrawable(palette.ripple(shape), 0, dp(5), 0, dp(5))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            group.addView(this, ViewGroup.LayoutParams(-2, -2))
            setOnCheckedChangeListener { _, checked -> text = if (checked) "✓  $label" else label }
        }
    }

    fun filter(group: ChipFlow, label: Int, key: String, defaultValue: Boolean,
        chipId: Int = View.generateViewId(), changed: () -> Unit = {}) =
        chip(group, context.getString(label), chipId).apply {
            isChecked = prefs.getBoolean(key, defaultValue)
            setOnClickListener {
                prefs.edit { putBoolean(key, isChecked) }
                changed()
            }
        }

    fun segments(parent: LinearLayout, groupId: Int, labels: List<Int>, selected: Int, choose: (Int) -> Unit) {
        val group = RadioGroup(context).apply { id = groupId; orientation = LinearLayout.HORIZONTAL }
        parent.addView(group, LayoutParams(-1, -2))
        for ((index, label) in labels.withIndex()) {
            val start = if (index == 0) dp(24).toFloat() else 0f
            val end = if (index == labels.lastIndex) dp(24).toFloat() else 0f
            val button = RadioButton(context).apply {
                id = View.generateViewId()
                isSaveEnabled = false
                buttonDrawable = null
                minWidth = 0
                minHeight = dp(48)
                gravity = Gravity.CENTER
                textSize = 14f
                setText(label)
                setTextColor(states(palette.onSecondaryContainer, palette.onSurface))
                background = palette.ripple(palette.shape(Color.TRANSPARENT, 0, palette.outline).apply {
                    color = states(palette.secondaryContainer, Color.TRANSPARENT)
                    cornerRadii = floatArrayOf(start, start, end, end, end, end, start, start)
                })
                setPadding(dp(4), dp(6), dp(4), dp(6))
            }
            group.addView(button, RadioGroup.LayoutParams(0, -1, 1f).apply {
                if (index > 0) marginStart = -dp(1)
            })
        }
        group.check(group.getChildAt(selected).id)
        group.setOnCheckedChangeListener { _, id ->
            val index = group.indexOfChild(group.findViewById(id))
            if (index >= 0) choose(index)
        }
    }

    fun button(parent: LinearLayout, label: Int, action: () -> Unit) = Button(context).apply {
        isAllCaps = false
        minHeight = dp(48)
        stateListAnimator = null
        background = palette.ripple(palette.shape(palette.secondaryContainer, 24))
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(palette.onSecondaryContainer, palette.outline),
        ))
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setText(label)
        setOnClickListener { action() }
        parent.addView(this, LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    fun slider(parent: LinearLayout, controlId: Int, label: Int, limit: Int, step: Int,
        value: Int, changed: (Int) -> Unit) = SeekBar(context).apply {
        id = controlId
        isSaveEnabled = false
        contentDescription = context.getString(label)
        minimumHeight = dp(48)
        max = limit / step
        progress = value / step
        thumbTintList = ColorStateList.valueOf(palette.primary)
        progressTintList = thumbTintList
        progressBackgroundTintList = ColorStateList.valueOf(palette.outlineVariant)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) {}
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) changed(progress * step)
            }
        })
        parent.addView(this, LayoutParams(-1, dp(48)))
    }

    fun dropdown(parent: LinearLayout, title: Int, labels: List<String>, selected: Int,
        inputId: Int = View.NO_ID, choose: (Int) -> Unit) {
        var current = selected
        heading(parent, title, small = true)
        val field = Button(context).apply {
            id = inputId
            isSaveEnabled = false
            isAllCaps = false
            stateListAnimator = null
            minHeight = dp(52)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            background = palette.ripple(palette.shape(palette.surfaceContainerHigh, 14))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextColor(palette.onSurface)
            text = labels[current] + "  ▾"
            setOnClickListener {
                val context = this@SettingsViews.context
                if (context is Activity && (context.isFinishing || context.isDestroyed)) return@setOnClickListener
                AlertDialog.Builder(context).setTitle(title)
                    .setSingleChoiceItems(labels.toTypedArray(), current) { dialog, index ->
                        current = index
                        text = labels[index] + "  ▾"
                        dialog.dismiss()
                        choose(index)
                    }.setNegativeButton(android.R.string.cancel, null).show()
            }
        }
        parent.addView(field, LayoutParams(-1, -2))
    }

    fun section(parent: LinearLayout, title: Int, toggleId: Int, contentId: Int, summary: TextView? = null): LinearLayout {
        val header = LinearLayout(context).apply {
            id = toggleId
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            isFocusable = true
            background = palette.ripple(palette.shape(Color.TRANSPARENT, 12))
        }
        parent.addView(header, LayoutParams(-1, -2))
        val labels = column()
        header.addView(labels, LayoutParams(0, -2, 1f))
        heading(labels, title)
        if (summary != null) labels.addView(summary, LayoutParams(-1, -2))
        val arrow = TextView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            text = "▾"
            textSize = 20f
            setTextColor(palette.primary)
            gravity = Gravity.CENTER
        }
        header.addView(arrow, LayoutParams(dp(28), -2))
        val content = column().apply { id = contentId }
        parent.addView(content, LayoutParams(-1, -2))
        val key = context.resources.getResourceEntryName(contentId)
        sections[key] = content
        fun expand(open: Boolean, animate: Boolean) {
            content.visibility = if (open) View.VISIBLE else View.GONE
            val rotation = if (open) 180f else 0f
            if (animate) arrow.animate().rotation(rotation).setDuration(180).start() else arrow.rotation = rotation
            header.stateDescription = context.getString(if (open) R.string.expanded else R.string.collapsed)
        }
        expand(saved?.getBoolean(key) == true, false)
        header.setOnClickListener { expand(content.visibility != View.VISIBLE, true) }
        return content
    }

    fun save(out: Bundle) {
        for ((key, content) in sections) out.putBoolean(key, content.visibility == View.VISIBLE)
    }

    fun setInteractive(container: View, active: Boolean) {
        container.alpha = if (active) 1f else 0.5f
        fun update(view: View) {
            view.isEnabled = active
            if (view is ViewGroup) for (i in 0 until view.childCount) update(view.getChildAt(i))
        }
        update(container)
    }
}
