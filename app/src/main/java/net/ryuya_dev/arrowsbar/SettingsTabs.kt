package net.ryuya_dev.arrowsbar

import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver.OnGlobalLayoutListener
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.view.Gravity
import android.widget.ScrollView
import android.widget.TextView

/** タブを固定し、各ページのスクロール位置を個別に復元する。 */
internal class SettingsTabs(
    private val context: Context,
    root: LinearLayout,
    private val saved: Bundle?,
    private val palette: ThemePalette,
) {
    val tabs = LinearLayout(context).apply { id = R.id.settings_tabs }
    private val content = FrameLayout(context)
    private var restoring: OnGlobalLayoutListener? = null
    private val pages = ArrayList<ScrollView>()
    private val pendingScrolls = ArrayList<Int?>()
    var selectedTabPosition = 0
        private set

    init {
        root.addView(tabs, LinearLayout.LayoutParams(-1, context.dp(56)))
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    fun page(title: Int, maximumWidthDp: Int = 640): LinearLayout {
        val index = pages.size
        val scroll = ScrollView(context)
        scroll.setFillViewport(true)
        val body = LinearLayout(context)
        body.setOrientation(LinearLayout.VERTICAL)
        val padding = Math.round(16 * context.getResources().getDisplayMetrics().density)
        body.setPadding(padding, padding, padding, padding)
        scroll.addView(
            body,
            android.widget.FrameLayout.LayoutParams(
                -1, -2, android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL,
            ),
        )
        val maximumWidth = (maximumWidthDp * context.resources.displayMetrics.density).toInt()
        scroll.addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
            val available = right - left - view.paddingLeft - view.paddingRight
            val width = if (available > maximumWidth) maximumWidth else -1
            val params = body.layoutParams
            if (params.width != width) {
                params.width = width
                body.requestLayout()
            }
        }
        pages.add(scroll)
        val restoreY = if (saved == null) 0 else saved.getInt("page_scroll_" + index, 0)
        pendingScrolls.add(if (restoreY > 0) restoreY else null)
        content.addView(scroll, android.widget.FrameLayout.LayoutParams(-1, -1))
        scroll.setVisibility(if (index == 0) View.VISIBLE else View.GONE)
        val tab = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isFocusable = true
            background = palette.ripple(palette.shape(android.graphics.Color.TRANSPARENT, 12))
            addView(TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = 14f
                minHeight = context.dp(48)
                setText(title)
                setPadding(context.dp(3), 0, context.dp(3), 0)
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(View(context).apply { background = palette.shape(palette.primary, 2) },
                context.dp(34), context.dp(3))
            setOnClickListener { show(index) }
        }
        tabs.addView(tab, LinearLayout.LayoutParams(0, -1, 1f))
        return body
    }

    fun restore() {
        val selected = if (saved == null) 0 else saved.getInt("selected_tab", 0)
        show(selected.coerceIn(pages.indices))
    }

    fun save(out: Bundle) {
        out.putInt("selected_tab", selectedTabPosition)
        for (i in pages.indices) out.putInt("page_scroll_" + i, pendingScrolls[i] ?: pages[i].scrollY)
    }

    fun close() {
        val listener = restoring ?: return
        restoring = null
        pages[selectedTabPosition].viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(listener)
    }

    private fun show(index: Int) {
        close()
        selectedTabPosition = index
        for (i in pages.indices) {
            val current = i == index
            pages[i].visibility = if (current) View.VISIBLE else View.GONE
            val tab = tabs.getChildAt(i) as LinearLayout
            tab.isSelected = current
            (tab.getChildAt(0) as TextView).setTextColor(if (current) palette.primary else palette.onSurfaceVariant)
            tab.getChildAt(1).visibility = if (current) View.VISIBLE else View.INVISIBLE
        }
        val restoreY = pendingScrolls[index] ?: return
        val scroll = pages[index]
        val listener = object : OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (restoring !== this || scroll.visibility != View.VISIBLE || scroll.height == 0) return
                close()
                pendingScrolls[index] = null
                scroll.scrollTo(0, restoreY)
            }
        }
        restoring = listener
        scroll.viewTreeObserver.addOnGlobalLayoutListener(listener)
    }
}
