package net.ryuya_dev.arrowsbar

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Future
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ListView
import android.widget.Toast
import android.app.Activity
import android.view.WindowInsets.Type
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toolbar
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

class LicensesActivity : Activity() {
    private lateinit var palette: ThemePalette
    private lateinit var root: LinearLayout
    private lateinit var toolbar: Toolbar
    private lateinit var entries: List<LicenseEntry>
    private var catalog: ListView? = null
    private var detail: SettingsTabs? = null
    private val reader = BackgroundExecutors.serial("ArrowsBarLicenses")
    private val main = Handler(Looper.getMainLooper())
    private var loading: Future<*>? = null
    private var request = 0L
    private var pendingState: Bundle? = null
    private var selected: LicenseEntry? = null
    private var query = ""
    private var first = 0
    private var offset = 0

    private var detailBackRegistered = false
    private val detailBack = OnBackInvokedCallback { showCatalog() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        palette = prepareTheme()
        val frame = FrameLayout(this)
        val surface = palette.surface
        frame.setBackgroundColor(surface)
        root = column()
        frame.addView(root, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
        frame.addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
            val available = right - left - view.paddingLeft - view.paddingRight
            val width = if (available > dp(704)) dp(704) else -1
            if (root.layoutParams.width != width) {
                root.layoutParams = root.layoutParams.apply { this.width = width }
            }
        }
        content(frame, ime = true)
        toolbar = toolbar(palette, R.string.legal_title) {
            if (selected != null && !intent.hasExtra("library")) showCatalog() else finish()
        }
        root.addView(toolbar, -1, -2)
        entries = runCatching {
            parseLicenses(getString(R.string.app_name), getString(R.string.legal_distribution_notices)) { path ->
                assets.open(path).bufferedReader().use { it.readText() }
            }
        }.getOrElse {
            toolbar.setTitle(R.string.legal_title)
            root.addView(label(getString(R.string.legal_load_error)).apply { gravity = Gravity.CENTER })
            return
        }
        query = state?.getString("query").orEmpty()
        first = state?.getInt("first") ?: 0
        offset = state?.getInt("offset") ?: 0
        val id = state?.getString("entry") ?: intent.getStringExtra("library")
        val item = entries.find { it.id == id }
        if (item == null) showCatalog() else showDetail(item, state)
    }

    private fun rememberPosition() {
        catalog?.let {
            first = it.firstVisiblePosition
            offset = (it.getChildAt(0)?.top ?: it.paddingTop) - it.paddingTop
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        rememberPosition()
        outState.putInt("first", first)
        outState.putInt("offset", offset)
        outState.putString("query", query)
        outState.putString("entry", selected?.id)
        pendingState?.let { outState.putAll(it) }
        detail?.save(outState)
    }

    override fun onDestroy() {
        unregisterDetailBack()
        clearDetail()
        reader.shutdownNow()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun unregisterDetailBack() {
        if (detailBackRegistered) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(detailBack)
            detailBackRegistered = false
        }
    }

    private fun clearDetail() {
        request++
        loading?.cancel(true)
        loading = null
        pendingState = null
        detail?.close()
        detail = null
        selected = null
    }

    private fun showCatalog() {
        unregisterDetailBack()
        clearDetail()
        root.removeViews(1, root.childCount - 1)
        toolbar.menu.clear()
        toolbar.setTitle(R.string.legal_title)
        root.addView(label(getString(R.string.catalog_summary, entries.size)).apply {
            setPadding(dp(20), dp(4), dp(20), dp(12))
        })
        val list = ListView(this).apply {
            id = R.id.license_list
            divider = null
            setPadding(dp(16), 0, dp(16), dp(24))
            clipToPadding = false
            isSaveEnabled = false
        }
        catalog = list
        val empty = label(getString(R.string.legal_no_results)).apply { gravity = Gravity.CENTER }
        val rows = CatalogRows()
        list.emptyView = empty
        list.adapter = rows
        if (entries.size >= 4) {
            val field = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = palette.shape(palette.surfaceContainerHigh, 28)
                setPadding(dp(16), 0, dp(4), 0)
            }
            val input = EditText(this).apply {
                setTextColor(palette.onSurface)
                setHintTextColor(palette.onSurfaceVariant)
                setCompoundDrawablesRelativeWithIntrinsicBounds(
                    context.getDrawable(android.R.drawable.ic_menu_search)?.apply { setTint(palette.onSurfaceVariant) },
                    null, null, null)
                compoundDrawablePadding = dp(8)
                id = R.id.license_search
                background = null
                minHeight = dp(56)
                setSingleLine()
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                hint = getString(R.string.legal_search)
                isSaveEnabled = false
                setText(query)
                setSelection(query.length)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        query = s.toString()
                        rows.filter()
                        list.setSelection(0)
                    }
                })
            }
            field.addView(input, LayoutParams(0, -2, 1f))
            field.addView(ImageButton(this).apply {
                setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
                setColorFilter(palette.onSurfaceVariant)
                contentDescription = getString(R.string.clear_search)
                background = palette.ripple(palette.shape(android.graphics.Color.TRANSPARENT, 24))
                setOnClickListener { input.text.clear() }
            }, dp(48), dp(48))
            root.addView(field, LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(4)) })
        }
        root.addView(empty, LayoutParams(-1, 0, 1f))
        root.addView(list, LayoutParams(-1, 0, 1f))
        list.setSelectionFromTop(first, offset)
    }

    private inner class CatalogRows : BaseAdapter() {
        private var items = entries.filter { it.matches(query) }

        fun filter() {
            items = entries.filter { it.matches(query) }
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = items[position]
            val start = items.getOrNull(position - 1)?.isApp != item.isApp
            val end = items.getOrNull(position + 1)?.isApp != item.isApp
            val group = column()
            if (start) {
                val title = if (item.isApp) R.string.catalog_app else R.string.catalog_libraries
                group.addView(label(getString(title), 15,
                    palette.primary).apply {
                    isAccessibilityHeading = true
                    setPadding(dp(8), dp(18), dp(8), dp(8))
                })
            }
            val row = LinearLayout(this@LicensesActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(metadata(item, false), LayoutParams(0, -2, 1f))
                addView(label("›").apply {
                    textSize = 20f
                    gravity = Gravity.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, dp(20), -2)
            }
            val card = card(20).apply {
                val top = if (start) dp(20).toFloat() else 0f
                val bottom = if (end) dp(20).toFloat() else 0f
                background = palette.ripple(palette.shape(palette.surfaceContainerLow, 0).apply {
                    cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
                })
                setOnClickListener { showDetail(item, null) }
                addView(column().apply {
                    addView(row, -1, -2)
                    if (!end) addView(View(context).apply { setBackgroundColor(palette.outlineVariant) },
                        LayoutParams(-1, dp(1)).apply { setMargins(dp(16), 0, dp(16), 0) })
                }, -1, -2)
            }
            group.addView(card, -1, -2)
            group.setOnClickListener { card.performClick() }
            group.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            return group
        }
    }

    private fun metadata(item: LicenseEntry, detail: Boolean): LinearLayout {
        val body = column()
        val titleStyle = if (detail) 22
            else 17
        body.addView(label(item.title, titleStyle, palette.onSurface))
        val meta = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val ink = if (detail) palette.onPrimaryContainer else palette.onSecondaryContainer
        meta.addView(label(item.license, 12, ink).apply {
            background = palette.shape(if (detail) palette.primaryContainer else palette.secondaryContainer, 999)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }, -2, -2)
        if (item.version.isNotBlank()) {
            meta.addView(label(item.version, 13).apply {
                setPaddingRelative(dp(8), 0, 0, 0)
            })
        }
        body.addView(meta, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        if (detail && !item.isApp) {
            body.addView(label(item.id, 13).apply {
                setPadding(0, dp(8), 0, 0)
            })
            if (item.reference) body.addView(label(getString(R.string.legal_reference_only)))
        }
        return body
    }

    private fun showDetail(item: LicenseEntry, state: Bundle?) {
        toolbar.menu.clear()
        rememberPosition()
        catalog = null
        clearDetail()
        selected = item
        if (!intent.hasExtra("library") && !detailBackRegistered) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, detailBack,
            )
            detailBackRegistered = true
        }
        window.insetsController?.hide(Type.ime())
        root.removeViews(1, root.childCount - 1)
        toolbar.title = item.title
        val current = request
        pendingState = state
        val files = applicationContext.assets
        loading = reader.submit {
            val loaded = runCatching {
                item.load { path -> files.open(path).bufferedReader().use { it.readText() } }
            }
            main.post {
                if (isDestroyed || isFinishing || current != request) return@post
                loading = null
                pendingState = null
                loaded.onSuccess { displayDetail(item, it, state) }.onFailure {
                    root.addView(label(getString(R.string.legal_load_error)).apply { gravity = Gravity.CENTER })
                }
            }
        }
    }

    private fun displayDetail(item: LicenseEntry, content: LicenseDetail, state: Bundle?) {
        toolbar.menu.add(android.R.string.copy).apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener {
                val text = if (detail?.selectedTabPosition == 1) content.notice else content.body
                getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                    clipboard.setPrimaryClip(ClipData.newPlainText(item.title, text))
                    Toast.makeText(this@LicensesActivity, R.string.catalog_copied, Toast.LENGTH_SHORT).show()
                }
                true
            }
        }
        val pages = SettingsTabs(this, root, state, palette)
        detail = pages
        fun addPage(title: Int, value: String) {
            val page = pages.page(title, maximumWidthDp = 704)
            page.addView(metaCard(item), -1, -2)
            page.addView(readerCard(value, title == R.string.legal_license_text), LayoutParams(-1, -2).apply {
                topMargin = dp(16)
            })
        }
        addPage(R.string.legal_license_text, content.body)
        if (content.notice.isBlank()) {
            pages.tabs.visibility = View.GONE
        } else {
            addPage(R.string.legal_notices, content.notice)
        }
        pages.restore()
    }

    private fun readerCard(value: String, isLicense: Boolean) = card(16).apply {
        background = palette.shape(palette.surface, 16, palette.outlineVariant)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        addView(label(value, ink = palette.onSurface).apply {
            if (isLicense) id = R.id.license_text
            setTextIsSelectable(true)
            textSize = 14f
            setLineSpacing(dp(4).toFloat(), 1f)
        }, -1, -2)
    }

    private fun metaCard(item: LicenseEntry) = card(20).apply {
        setPadding(dp(16), dp(16), dp(16), dp(16))
        addView(metadata(item, true), -1, -2)
    }

    private fun card(corners: Int) = FrameLayout(this).apply {
        background = palette.shape(palette.surfaceContainerLow, corners)
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun label(value: String, size: Int = 14, ink: Int = palette.onSurfaceVariant) =
        TextView(this).apply {
            textSize = size.toFloat()
            setTextColor(ink)
            text = value
        }
}
