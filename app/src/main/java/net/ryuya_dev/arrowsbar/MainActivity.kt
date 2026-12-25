package net.ryuya_dev.arrowsbar

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.app.Activity
import android.app.AlertDialog
import android.app.LocaleManager
import android.os.LocaleList
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Switch
import android.widget.TextView
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

internal fun resolveLanguageIndex(languageTag: String, tags: List<String>): Int =
    tags.indexOf(Locale.forLanguageTag(languageTag).language).coerceAtLeast(0)

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var ui: SettingsViews
    private lateinit var pages: SettingsTabs
    private lateinit var colors: LinearLayout
    private var adjustments: LinearLayout? = null
    private lateinit var master: Switch
    private lateinit var masterNote: TextView
    private lateinit var masterCard: LinearLayout
    private var lastMasterState: Pair<Boolean, Boolean>? = null
    private val masterListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        val allowed = checked && !vectorLocked && !protectionBlocked()
        prefs.edit { putBoolean("enabled", allowed) }
        refreshStatus()
    }
    private lateinit var statusSummary: TextView
    private lateinit var details: TextView
    private lateinit var guardSummary: TextView
    private lateinit var guardResetControl: Button
    private var guardResetting = false
    private lateinit var vectorSummary: TextView
    private lateinit var vectorCheck: Button
    private var vectorState = VectorSafetyState.UNKNOWN
    private var vectorAccess: RootAccess? = null
    private var checkingVector = false
    private var checkingRoot = false
    private var activeDialog: AlertDialog? = null
    private lateinit var statusPage: LinearLayout
    private lateinit var informationPage: LinearLayout
    private var vectorLocked = false
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 2000)
        }
    }

    public override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        guardResetting = state?.getBoolean("guardResetting") ?: false
        prefs = getSharedPreferences("config", MODE_PRIVATE)
        if (protectionBlocked() || intent.getBooleanExtra("disable", false)) {
            prefs.edit { putBoolean("enabled", false) }
            intent.removeExtra("disable")
        }
        val palette = prepareTheme()
        ui = SettingsViews(this, prefs, state, palette)
        val root = ui.column()
        content(root)
        val toolbar = toolbar(palette, R.string.app_name)
        root.addView(toolbar, LayoutParams(-1, ui.dp(56)))
        addMaster(root)
        pages = SettingsTabs(this, root, state, palette)
        colors = pages.page(R.string.tab_colors)
        addColorOptions()
        val display = pages.page(R.string.tab_adjustments)
        adjustments = display
        addBattery(display)
        addMotion(display)
        val icons = ui.card(display, R.string.notification_icons_title)
        addNotificationIconOptions(icons)
        statusPage = pages.page(R.string.tab_status)
        informationPage = pages.page(R.string.tab_about)
        addStatus(statusPage)
        addInformation(informationPage)
        if (VectorInspection.decode(VectorDiagnostics.saved(this))?.state == VectorSafetyState.CONTAMINATED) {
            vectorState = VectorSafetyState.CONTAMINATED
        }
        refreshStatus()
        pages.restore()
    }

    private fun addMaster(parent: LinearLayout) {
        val content = ui.card(parent, master = true)
        masterCard = content
        master = ui.switch(content, R.string.enabled).apply {
            id = R.id.module_enabled
            textSize = 17f
        }
        masterNote = ui.note(content, singleLine = true).apply { id = R.id.module_note }
        master.setOnCheckedChangeListener(masterListener)
    }

    private fun updateMaster(active: Boolean, blocked: Boolean) {
        val state = active to blocked
        if (lastMasterState == state && master.isChecked == active) return
        lastMasterState = state
        // 保護や外部からの停止を表示するときは、設定へ書き戻さない。
        master.isEnabled = !blocked
        master.setOnCheckedChangeListener(null)
        master.isChecked = active
        master.setOnCheckedChangeListener(masterListener)
        val background = when {
            blocked -> ui.palette.errorContainer
            active -> ui.palette.primaryContainer
            else -> ui.palette.surfaceContainerHigh
        }
        val foreground = when {
            blocked -> ui.palette.onErrorContainer
            active -> ui.palette.onPrimaryContainer
            else -> ui.palette.onSurface
        }
        masterCard.background = ui.palette.shape(background, 20)
        val textColor = foreground
        master.setTextColor(textColor)
        masterNote.setTextColor(textColor)
        masterNote.setText(when {
            vectorLocked -> R.string.vector_locked
            blocked -> R.string.master_blocked
            !active -> R.string.master_off
            else -> R.string.enabled_note
        })
        ui.setInteractive(colors, active && !blocked)
        adjustments?.let { ui.setInteractive(it, active && !blocked) }
    }

    private fun openPattern() = startActivity(Intent(this, PatternActivity::class.java))

    private fun addColorOptions() {
        val style = ui.card(colors, R.string.color_style)
        val preview = FrameLayout(this).apply {
            background = ui.palette.shape(ui.palette.surfaceContainerHigh, 20)
            clipToOutline = true
            isFocusable = true
            contentDescription = getString(R.string.open_pattern)
            setOnClickListener { openPattern() }
        }
        val sample = ColorPreview(this).apply {
            id = R.id.color_preview
            grouping = ColorGrouping.fromPreference(prefs.getString(ColorGrouping.KEY, null))
        }
        preview.addView(sample)
        style.addView(preview, LayoutParams(-1, ui.dp(80)))
        ui.button(style, R.string.open_pattern, ::openPattern)
        ui.heading(style, R.string.color_grouping, small = true)
        val explanation = ui.note(label = SettingsUiFormatter.groupingNote(sample.grouping))
        explanation.id = R.id.grouping_note
        ui.segments(
            style, R.id.color_grouping,
            listOf(R.string.color_grouping_characters, R.string.color_grouping_parts, R.string.color_grouping_auto),
            sample.grouping.ordinal,
        ) { index ->
            val mode = ColorGrouping.entries[index]
            prefs.edit { putString(ColorGrouping.KEY, mode.preference) }
            sample.grouping = mode
            explanation.setText(SettingsUiFormatter.groupingNote(mode))
        }
        style.addView(explanation, LayoutParams(-1, -2))
        val targets = ui.card(colors, R.string.color_targets)
        val group = ui.chips(targets).apply { id = R.id.color_targets }
        ui.filter(group, R.string.clock, "clock", true)
        ui.filter(group, R.string.notifications, "notifications", true)
        ui.filter(group, R.string.signals, "signals", true)
        ui.filter(group, R.string.battery, "battery", true)
        ui.note(targets, R.string.battery_note, singleLine = true)
        addAdvanced()
    }

    private fun addAdvanced() {
        val summary = ui.note(singleLine = true).apply { id = R.id.color_advanced_summary }
        val content = ui.section(
            ui.card(colors), R.string.advanced, R.id.color_advanced_toggle, R.id.color_advanced_content, summary,
        )
        val algorithms = listOf("robust", "mean", "median", "vote")
        val labels = listOf(R.string.robust, R.string.mean, R.string.median, R.string.vote).map { getString(it) }
        val rates = listOf(5, 10, 15, 30)
        var fade = ColorFade.clampDuration(prefs.getInt("fade_ms", ColorFade.DEFAULT_DURATION_MS))
        var rate = prefs.getInt("hz", 10).takeIf { it in rates } ?: 10
        var algorithm = algorithms.indexOf(prefs.getString("algorithm", "robust")).coerceAtLeast(0)
        var suppression = (prefs.getFloat("hysteresis", .15f) * 100).roundToInt().coerceIn(0, 50)
        fun updateSummary() {
            summary.text = SettingsUiFormatter.advancedSummary(
                resources.configuration.locales.takeIf { !it.isEmpty }?.get(0) ?: Locale.getDefault(),
                getString(R.string.advanced_summary),
                fade, rate, labels[algorithm], suppression,
            )
        }
        updateSummary()
        val duration = ui.heading(content, R.string.fade_duration, small = true)
        duration.id = R.id.fade_duration_value
        duration.text = getString(R.string.fade_duration_value, fade)
        ui.slider(content, R.id.fade_duration_slider, R.string.fade_duration,
            ColorFade.MAX_DURATION_MS, ColorFade.STEP_MS, fade) { value ->
            fade = value
            duration.text = getString(R.string.fade_duration_value, fade)
            prefs.edit { putInt("fade_ms", fade) }
            updateSummary()
        }
        ui.note(content, R.string.fade_duration_note)
        ui.divider(content)
        ui.heading(content, R.string.frequency, small = true)
        val choices = ui.chips(content, single = true).apply { id = R.id.update_rate }
        for (hz in rates) {
            val option = ui.chip(choices, getString(R.string.frequency_hz, hz))
            option.isChecked = hz == rate
        }
        choices.selected = { index ->
            rate = rates[index]
            prefs.edit { putInt("hz", rate) }
            updateSummary()
        }
        ui.note(content, R.string.power_note)
        ui.divider(content)
        ui.dropdown(content, R.string.algorithm, labels, algorithm, R.id.background_algorithm) { index ->
            algorithm = index
            prefs.edit { putString("algorithm", algorithms[index]) }
            updateSummary()
        }
        val reduction = ui.heading(content, R.string.hysteresis, small = true)
        reduction.text = getString(R.string.hysteresis_value, suppression)
        ui.slider(content, R.id.hysteresis_slider, R.string.hysteresis, 50, 1, suppression) { value ->
            suppression = value
            reduction.text = getString(R.string.hysteresis_value, suppression)
            prefs.edit { putFloat("hysteresis", value / 100f) }
            updateSummary()
        }
    }

    private fun addBattery(parent: LinearLayout) {
        val battery = ui.card(parent, R.string.battery_display)
        ui.heading(battery, R.string.battery_icon_only, small = true)
        val group = ui.chips(battery)
        val summary = ui.note(battery, singleLine = true).apply { id = R.id.battery_icon_only_summary }
        fun updateSummary() {
            summary.setText(SettingsUiFormatter.batterySummary(
                prefs.getBoolean(BatteryIconOnly.KEY, false),
                prefs.getBoolean(BatteryIconOnly.QUICK_PANEL_KEY, false),
            ))
        }
        ui.filter(group, R.string.battery_icon_only_status_bar, BatteryIconOnly.KEY, false,
            R.id.battery_icon_only_status_bar, ::updateSummary)
        ui.filter(group, R.string.battery_icon_only_quick_panel, BatteryIconOnly.QUICK_PANEL_KEY, false,
            R.id.battery_icon_only_quick_panel, ::updateSummary)
        updateSummary()
    }

    private fun addMotion(parent: LinearLayout) {
        val motion = ui.card(parent, R.string.animations)
        ui.toggle(motion, R.string.motion_enabled, "motion", true).id = R.id.motion_enabled
        ui.note(motion, R.string.motion_note)
    }

    private fun addNotificationIconOptions(parent: LinearLayout) {
        ui.heading(parent, R.string.notification_icon_style, small = true)
        val style = NotificationIconStyle.fromPreference(prefs.getString(NotificationIconStyle.KEY, null))
        ui.segments(
            parent, R.id.notification_icon_style,
            listOf(R.string.notification_icon_letters, R.string.notification_icon_monochrome),
            style.ordinal,
        ) { index ->
            prefs.edit { putString(NotificationIconStyle.KEY, NotificationIconStyle.entries[index].preference) }
        }
    }

    private fun addStatus(parent: LinearLayout) {
        val status = ui.card(parent, R.string.status)
        statusSummary = TextView(this).apply {
            id = R.id.status_summary
            textSize = 16f
            setTextColor(ui.palette.onSurface)
        }
        status.addView(statusSummary)
        ui.note(status, R.string.experimental_note)
        ui.divider(status)
        val log = ui.section(status, R.string.status_details, R.id.status_details_toggle, R.id.status_details_content)
        details = TextView(this).apply {
            textSize = 14f
            setTextColor(ui.palette.onSurface)
            setTextIsSelectable(true)
        }
        log.addView(details, LayoutParams(-1, -2))
        ui.button(log, R.string.copy_status) {
            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.status_details), details.text))
        }
        val vector = ui.card(parent, R.string.vector_title)
        vectorSummary = ui.note(vector)
        vectorCheck = ui.button(vector, R.string.vector_recheck) { checkVector() }
        val guard = ui.card(parent, R.string.guard_title)
        guardSummary = ui.note(guard)
        guardResetControl = ui.button(
            guard, R.string.guard_reset, ::resetCrashGuard,
        ).apply { id = R.id.guard_reset }
        ui.note(guard, R.string.guard_reload_note)
        ui.button(guard, R.string.root_check, ::checkRoot)
        val tools = ui.section(
            ui.card(parent), R.string.developer_tools, R.id.developer_tools_toggle, R.id.developer_tools_content,
        )
        ui.button(tools, R.string.open_pattern, ::openPattern)
        ui.toggle(tools, R.string.fixed_test, "fixed", false)
        ui.toggle(tools, R.string.debug, "debug", false)
    }

    private fun refreshStatus() {
        val blocked = protectionBlocked()
        val warning = vectorState == VectorSafetyState.CONTAMINATED
        if (vectorLocked != warning) {
            vectorLocked = warning
            ui.setInteractive(statusPage, !warning)
            statusPage.alpha = 1f
            ui.setInteractive(informationPage, !warning)
            lastMasterState = null
        }
        val savedEnabled = prefs.getBoolean("enabled", false)
        updateMaster(savedEnabled, blocked || warning)
        if (!blocked) guardResetting = false
        guardResetControl.setText(if (VectorSafetyGate.allowsHostRestart(vectorState))
            R.string.guard_reset else R.string.guard_schedule)
        guardResetControl.isEnabled = blocked && !guardResetting && !checkingVector &&
            VectorSafetyGate.allowsGuardReset(vectorState)
        vectorCheck.isEnabled = !checkingVector && !warning
        vectorSummary.text = vectorMessage()
        vectorSummary.setTextColor(if (warning) ui.palette.onErrorContainer else ui.palette.onSurfaceVariant)
        vectorSummary.setBackgroundColor(if (warning) ui.palette.errorContainer else android.graphics.Color.TRANSPARENT)
        guardSummary.setText(when {
            guardResetting -> R.string.guard_reset_scheduled
            blocked -> R.string.guard_blocked
            else -> R.string.guard_note
        })
        val latest = ConfigProvider.status(this)
        val age = (System.currentTimeMillis() - latest.time) / 1000
        val operation = when {
            blocked -> getString(R.string.status_blocked)
            !savedEnabled && !warning -> getString(R.string.master_off)
            age !in 0..14 -> getString(R.string.status_waiting)
            latest.state == "running" -> getString(R.string.status_running, age)
            latest.state == "stopped" -> getString(R.string.status_stopped)
            latest.state == "paused" -> getString(R.string.status_paused)
            latest.state == "disabled" -> getString(R.string.status_disabled)
            else -> getString(R.string.status_waiting)
        }
        statusSummary.text = if (warning) getString(R.string.vector_controls_locked) + "\n" + operation else operation
        // コピー中の選択範囲を定期更新で失わないようにする。
        if (details.hasSelection()) return
        details.text = when {
            blocked -> getString(R.string.guard_blocked)
            age in 0..14 -> latest.text + "\n" + getString(R.string.updated_seconds, age)
            else -> getString(R.string.waiting_hook)
        }
    }

    private fun addInformation(parent: LinearLayout) {
        val settings = ui.card(parent, R.string.appearance)
        ui.switch(settings, R.string.start_on_boot).apply {
            isChecked = BootSettings.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked -> BootSettings.setEnabled(this@MainActivity, checked) }
        }
        ui.note(settings, R.string.start_on_boot_detail)
        getSystemService(LocaleManager::class.java)?.let { locales ->
            ui.divider(settings)
            val tags = listOf("", "ja", "en")
            val names = listOf(getString(R.string.system_default), "日本語", "English")
            val current = locales.applicationLocales.takeIf { !it.isEmpty }?.get(0)?.language.orEmpty()
            ui.dropdown(settings, R.string.language, names, resolveLanguageIndex(current, tags)) { index ->
                locales.applicationLocales = LocaleList.forLanguageTags(tags[index])
            }
        }
        ui.divider(settings)
        ui.heading(settings, R.string.theme, small = true)
        val themes = listOf(-1, 1, 2)
        ui.segments(
            settings, R.id.ui_theme, listOf(R.string.theme_auto, R.string.light, R.string.dark),
            themes.indexOf(prefs.getInt("ui_theme", themes.first())).coerceAtLeast(0),
        ) { index ->
            prefs.edit { putInt("ui_theme", themes[index]) }
            recreate()
        }
        ui.divider(settings)
        ui.switch(settings, R.string.material_you).apply {
            isChecked = ui.palette.dynamic
            setOnCheckedChangeListener { _, checked ->
                getSharedPreferences("app_ui", MODE_PRIVATE).edit { putBoolean("dynamic", checked) }
                recreate()
            }
        }
        ui.note(settings, R.string.material_you_description)

        val about = ui.card(parent, R.string.about_title)
        ui.note(about).text = getString(R.string.version, BuildConfig.VERSION_NAME)
        ui.button(about, R.string.about) { startActivity(Intent(this, AboutActivity::class.java)) }
        ui.button(about, R.string.legal_title) { startActivity(Intent(this, LicensesActivity::class.java)) }
    }

    private fun withAccess(message: Int): String {
        val access = vectorAccess?.takeUnless { checkingVector } ?: return getString(message)
        return getString(access.message) + "\n" + getString(message)
    }

    private fun vectorMessage() = withAccess(when {
        vectorState == VectorSafetyState.CONTAMINATED -> R.string.vector_contaminated
        checkingVector -> R.string.vector_checking
        vectorState == VectorSafetyState.RESTARTED -> R.string.vector_restarted
        vectorState == VectorSafetyState.HEALTHY -> R.string.vector_healthy
        vectorState == VectorSafetyState.NO_ROOT -> R.string.vector_no_root
        else -> R.string.vector_unknown
    })

    private fun resetCrashGuard() {
        if (checkingVector || guardResetting || !protectionBlocked() ||
            !VectorSafetyGate.allowsGuardReset(vectorState)) return
        checkVector(reset = true)
    }

    private fun checkVector(reset: Boolean = false) {
        if (checkingVector) return
        checkingVector = true
        refreshStatus()
        val app = applicationContext
        val scheduleOnly = reset && !VectorSafetyGate.allowsHostRestart(vectorState)
        val previousAccess = vectorAccess
        VectorDiagnostics.worker.execute {
            var saved = false
            var reloaded = false
            var access: RootAccess? = if (scheduleOnly) previousAccess else null
            val result = runCatching {
                // 予約はアプリ内の設定保存だけで完了する。非 root では再度 su を要求しない。
                if (reset) {
                    if (VectorInspection.decode(VectorDiagnostics.saved(app))?.state == VectorSafetyState.CONTAMINATED)
                        return@runCatching VectorSafetyState.CONTAMINATED
                    saved = prefs.edit()
                        .putString("guard_reset_token", UUID.randomUUID().toString())
                        .putBoolean("enabled", false)
                        .commit()
                    if (scheduleOnly) return@runCatching VectorSafetyState.NO_ROOT
                }
                val session = ServerProperties.bootSession(app)
                val initial = VectorDiagnostics.baseline(app, session)
                val verified = VectorDiagnostics.inspect(app) { access = it }
                val current = ServerProperties.read(session)
                val state = VectorSafetyGate.state(
                    initial, current, verified, verified?.daemon,
                    rootUnavailable = VectorDiagnostics.saved(app) == "$session NO_ROOT",
                )
                if (saved && verified != null && access == RootAccess.GRANTED &&
                    VectorSafetyGate.allowsHostRestart(state)
                ) {
                    reloaded = VectorDiagnostics.restartHosts(app, verified) { access = it }
                    if (!reloaded) {
                        val report = VectorDiagnostics.saved(app)
                        val last = VectorInspection.decode(report)
                        return@runCatching VectorSafetyGate.state(
                            initial, ServerProperties.read(session), last, last?.daemon,
                            rootUnavailable = report == "$session NO_ROOT",
                        )
                    }
                }
                state
            }.getOrElse {
                if (VectorInspection.decode(VectorDiagnostics.saved(app))?.state == VectorSafetyState.CONTAMINATED)
                    VectorSafetyState.CONTAMINATED else VectorSafetyState.UNKNOWN
            }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                checkingVector = false
                vectorAccess = access
                vectorState = result
                if (reset) guardResetting = saved
                refreshStatus()
                if (!reset) return@post
                val message = if (result == VectorSafetyState.CONTAMINATED) vectorMessage() else {
                    withAccess(when (evaluateGuardResetOutcome(saved, reloaded)) {
                        GuardResetOutcome.RELOADED -> R.string.guard_reloaded
                        GuardResetOutcome.SCHEDULED_MANUAL_RESTART -> R.string.guard_reset_scheduled
                        GuardResetOutcome.SAVE_FAILED -> R.string.guard_reload_failed
                    })
                }
                showDialog(R.string.guard_title, message)
            }
        }
    }

    private fun protectionBlocked(): Boolean {
        return getSharedPreferences("guard", Context.MODE_PRIVATE).getBoolean("blocked", false) ||
            (getSharedPreferences("guard_launcher", Context.MODE_PRIVATE)
                .getBoolean("blocked", false))
    }

    private fun checkRoot() {
        if (checkingRoot) return
        checkingRoot = true
        VectorDiagnostics.worker.execute {
            val access = runCatching { VectorDiagnostics.checkRoot() }.getOrDefault(RootAccess.UNKNOWN)
            handler.post {
                checkingRoot = false
                if (isFinishing || isDestroyed) return@post
                showDialog(R.string.root_status, getString(access.message))
            }
        }
    }

    private fun showDialog(titleRes: Int, message: String) {
        activeDialog?.dismiss()
        activeDialog = null
        if (isFinishing || isDestroyed || window?.decorView?.windowToken == null) return
        val dialog = AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMessage(message)
            .setPositiveButton(R.string.close, null)
            .create()
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        runCatching { dialog.show() }.onSuccess { activeDialog = dialog }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::pages.isInitialized) pages.close()
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val disable = intent.getBooleanExtra("disable", false)
        intent.removeExtra("disable")
        setIntent(intent)
        if (disable) {
            prefs.edit { putBoolean("enabled", false) }
            recreate()
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putBoolean("guardResetting", guardResetting)
        pages.save(out)
        ui.save(out)
        super.onSaveInstanceState(out)
    }

    override fun onResume() {
        super.onResume()
        checkVector()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    /** クラッシュ保護リセット実行の結果分類。 */
    internal enum class GuardResetOutcome {
        RELOADED,
        SCHEDULED_MANUAL_RESTART,
        SAVE_FAILED,
    }

    companion object {
        /**
         * トークン保存と root 再読み込み結果から UI 表示結果を判定する。
         * トークン保存に成功していれば非 root 環境でも予約成功扱いとし、手動再起動を案内する。
         */
        internal fun evaluateGuardResetOutcome(saved: Boolean, reloaded: Boolean): GuardResetOutcome =
            when {
                !saved -> GuardResetOutcome.SAVE_FAILED
                reloaded -> GuardResetOutcome.RELOADED
                else -> GuardResetOutcome.SCHEDULED_MANUAL_RESTART
            }
    }
}
