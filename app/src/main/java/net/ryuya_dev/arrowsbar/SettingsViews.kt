package net.ryuya_dev.arrowsbar

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.edit
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import com.google.android.material.R as Material
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import kotlin.math.roundToInt

/** 設定画面で共通の部品。選択値は設定から、開閉状態だけは画面の保存状態から復元する。 */
internal class SettingsViews(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val saved: Bundle?,
) {
    private val sections = mutableMapOf<String, LinearLayout>()
    private val filterTheme = ContextThemeWrapper(context, R.style.FilterChipTheme)
    private val segmentTheme = ContextThemeWrapper(context, R.style.SegmentedButtonTheme)

    fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun card(parent: LinearLayout, title: Int? = null, master: Boolean = false): LinearLayout {
        val surface = MaterialCardView(context).apply {
            radius = dp(20).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(MaterialColors.getColor(this, Material.attr.colorSurfaceContainerLow))
        }
        val position = LayoutParams(-1, -2)
        if (master) position.setMargins(dp(16), 0, dp(16), dp(8))
        else position.bottomMargin = dp(12)
        parent.addView(surface, position)
        val body = column()
        body.setPadding(dp(16), dp(if (master) 4 else 12), dp(16), dp(if (master) 10 else 12))
        surface.addView(body)
        if (title != null) heading(body, title)
        return body
    }

    fun heading(parent: LinearLayout, label: Int, small: Boolean = false) =
        MaterialTextView(context).apply {
            setTextAppearance(
                if (small) Material.style.TextAppearance_Material3_TitleSmall
                else Material.style.TextAppearance_Material3_TitleMedium,
            )
            if (small) setTextColor(MaterialColors.getColor(this, Material.attr.colorOnSurfaceVariant))
            isAccessibilityHeading = true
            setText(label)
            parent.addView(this, LayoutParams(-1, -2).apply {
                topMargin = dp(if (small) 8 else 2)
                bottomMargin = dp(6)
            })
        }

    fun note(parent: LinearLayout? = null, label: Int? = null, singleLine: Boolean = false) =
        MaterialTextView(context).apply {
            setTextAppearance(Material.style.TextAppearance_Material3_BodySmall)
            setTextColor(MaterialColors.getColor(this, Material.attr.colorOnSurfaceVariant))
            if (singleLine) {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this, 10, 12, 1, TypedValue.COMPLEX_UNIT_SP,
                )
            }
            if (label != null) setText(label)
            parent?.addView(this, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }

    fun divider(parent: LinearLayout) {
        parent.addView(MaterialDivider(context), LayoutParams(-1, -2).apply {
            topMargin = dp(14)
            bottomMargin = dp(6)
        })
    }

    fun switch(parent: LinearLayout, label: Int) = MaterialSwitch(context).apply {
        isSaveEnabled = false
        minHeight = dp(48)
        switchPadding = dp(12)
        setTextAppearance(Material.style.TextAppearance_Material3_BodyLarge)
        setText(label)
        parent.addView(this, LayoutParams(-1, -2))
    }

    fun toggle(
        parent: LinearLayout,
        label: Int,
        key: String,
        defaultValue: Boolean,
        changed: (Boolean) -> Unit = {},
    ) = switch(parent, label).apply {
        isChecked = prefs.getBoolean(key, defaultValue)
        setOnCheckedChangeListener { _, checked ->
            prefs.edit { putBoolean(key, checked) }
            changed(checked)
        }
    }

    fun chips(parent: LinearLayout, single: Boolean = false) = ChipGroup(context).apply {
        isSaveEnabled = false
        isSingleSelection = single
        isSelectionRequired = single
        chipSpacingHorizontal = dp(6)
        chipSpacingVertical = 0
        parent.addView(this, LayoutParams(-1, -2))
    }

    fun chip(group: ChipGroup, label: String, chipId: Int = View.generateViewId()) =
        Chip(filterTheme).apply {
            id = chipId
            isSaveEnabled = false
            isCheckable = true
            isCheckedIconVisible = true
            text = label
            ellipsize = TextUtils.TruncateAt.END
            ensureAccessibleTouchTarget(dp(48))
            group.addView(this)
        }

    fun filter(
        group: ChipGroup,
        label: Int,
        key: String,
        defaultValue: Boolean,
        chipId: Int = View.generateViewId(),
        changed: () -> Unit = {},
    ) = chip(group, context.getString(label), chipId).apply {
        isChecked = prefs.getBoolean(key, defaultValue)
        setOnCheckedChangeListener { _, checked ->
            prefs.edit { putBoolean(key, checked) }
            changed()
        }
    }

    fun segments(parent: LinearLayout, groupId: Int, labels: List<Int>, selected: Int, choose: (Int) -> Unit) {
        val group = MaterialButtonToggleGroup(context).apply {
            id = groupId
            isSaveEnabled = false
            isSingleSelection = true
            isSelectionRequired = true
        }
        parent.addView(group, LayoutParams(-1, -2))
        for (label in labels) {
            val button = MaterialButton(segmentTheme).apply {
                id = View.generateViewId()
                isSaveEnabled = false
                minWidth = 0
                setText(label)
            }
            group.addView(button, LayoutParams(0, -1, 1f))
            // グループに追加すると一行に制限されるため、追加後に二行表示を許可する。
            fitLabel(button)
        }
        group.check(group.getChildAt(selected).id)
        group.addOnButtonCheckedListener { _, id, checked ->
            if (checked) choose(group.indexOfChild(group.findViewById(id)))
        }
    }

    private fun fitLabel(button: MaterialButton) {
        button.minHeight = dp(48)
        button.isSingleLine = false
        button.maxLines = 2
        button.ellipsize = TextUtils.TruncateAt.END
        button.setPaddingRelative(dp(8), button.paddingTop, dp(8), button.paddingBottom)
    }

    fun button(parent: LinearLayout, label: Int, action: () -> Unit): MaterialButton {
        val button = MaterialButton(ContextThemeWrapper(context, R.style.TonalActionTheme))
        fitLabel(button)
        button.isSaveEnabled = false
        button.setText(label)
        button.setOnClickListener { action() }
        parent.addView(button, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        return button
    }

    fun dropdown(
        parent: LinearLayout,
        title: Int,
        labels: List<String>,
        selected: Int,
        inputId: Int = View.NO_ID,
        choose: (Int) -> Unit,
    ) {
        val field = TextInputLayout(context, null, Material.attr.textInputFilledExposedDropdownMenuStyle)
        field.isSaveEnabled = false
        field.hint = context.getString(title)
        val input = MaterialAutoCompleteTextView(field.context)
        input.id = inputId
        input.isSaveEnabled = false
        input.inputType = InputType.TYPE_NULL
        input.setAdapter(ArrayAdapter(context, R.layout.dropdown_item, labels))
        input.setText(labels[selected], false)
        input.setOnItemClickListener { _, _, index, _ ->
            input.setText(labels[index], false)
            choose(index)
        }
        field.addView(input, LayoutParams(-1, -2))
        parent.addView(field, LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    fun section(
        parent: LinearLayout,
        title: Int,
        toggleId: Int,
        contentId: Int,
        summary: MaterialTextView? = null,
    ): LinearLayout {
        val header = LinearLayout(context).apply {
            id = toggleId
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            isFocusable = true
            val background = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, background, true)) {
                setBackgroundResource(background.resourceId)
            }
        }
        parent.addView(header, LayoutParams(-1, -2))
        val labels = column()
        header.addView(labels, LayoutParams(0, -2, 1f))
        heading(labels, title)
        if (summary != null) labels.addView(summary, LayoutParams(-1, -2))
        val arrow = MaterialTextView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            textSize = 20f
            gravity = Gravity.CENTER
        }
        header.addView(arrow, LayoutParams(dp(28), -2))
        val content = column().apply { id = contentId }
        parent.addView(content, LayoutParams(-1, -2))
        val key = context.resources.getResourceEntryName(contentId)
        sections[key] = content
        fun expand(open: Boolean) {
            content.isVisible = open
            arrow.text = if (open) "▴" else "▾"
            header.stateDescription = context.getString(if (open) R.string.expanded else R.string.collapsed)
        }
        expand(saved?.getBoolean(key) == true)
        header.setOnClickListener { expand(!content.isVisible) }
        return content
    }

    fun save(out: Bundle) {
        for ((key, content) in sections) out.putBoolean(key, content.isVisible)
    }

    fun setInteractive(container: View, active: Boolean) {
        container.alpha = if (active) 1f else 0.5f
        fun update(view: View) {
            view.isEnabled = active
            if (view is ViewGroup) view.children.forEach(::update)
        }
        update(container)
    }
}
