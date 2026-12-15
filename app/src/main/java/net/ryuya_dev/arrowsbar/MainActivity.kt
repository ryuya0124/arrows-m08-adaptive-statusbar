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
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat.Type
import com.google.android.material.R as Material
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textview.MaterialTextView
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var ui: SettingsViews
    private lateinit var pages: SettingsTabs
    private lateinit var colors: LinearLayout
    private var adjustments: LinearLayout? = null
    private lateinit var master: MaterialSwitch
    private lateinit var masterNote: MaterialTextView
    private lateinit var masterCard: MaterialCardView
    private var lastMasterState: Pair<Boolean, Boolean>? = null
    private val masterListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        val allowed = checked && !protectionBlocked()
        prefs.edit { putBoolean("enabled", allowed) }
        refreshStatus()
    }
    private lateinit var statusSummary: MaterialTextView
    private lateinit var details: MaterialTextView
    private lateinit var guardSummary: MaterialTextView
    private lateinit var guardResetControl: MaterialButton
    private var guardResetting = false
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 2000)
        }
    }

    public override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = getSharedPreferences("config", MODE_PRIVATE)
        if (protectionBlocked() || intent.getBooleanExtra("disable", false)) {
            prefs.edit { putBoolean("enabled", false) }
            intent.removeExtra("disable")
        }
        ui = SettingsViews(this, prefs, state)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = ui.column()
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val area = insets.getInsets(Type.systemBars() or Type.displayCutout())
            view.setPadding(area.left, area.top, area.right, area.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        val toolbar = MaterialToolbar(this).apply { setTitle(R.string.app_name) }
        root.addView(toolbar, LayoutParams(-1, ui.dp(56)))
        addMaster(root)
        pages = SettingsTabs(this, root, state)
        colors = pages.page(R.string.tab_colors)
        addColorOptions()
        val display = pages.page(R.string.tab_adjustments)
        adjustments = display
        addBattery(display)
        addMotion(display)
        val icons = ui.card(display, R.string.notification_icons_title)
        addNotificationIconOptions(icons)
        addStatus(pages.page(R.string.tab_status))
        addInformation(pages.page(R.string.tab_about))
        refreshStatus()
        pages.restore()
    }

    private fun addMaster(parent: LinearLayout) {
        val content = ui.card(parent, master = true)
        masterCard = content.parent as MaterialCardView
        master = ui.switch(content, R.string.enabled).apply {
            id = R.id.module_enabled
            setTextAppearance(Material.style.TextAppearance_Material3_TitleMedium)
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
            blocked -> Material.attr.colorErrorContainer
            active -> Material.attr.colorPrimaryContainer
            else -> Material.attr.colorSurfaceContainerHigh
        }
        val foreground = when {
            blocked -> Material.attr.colorOnErrorContainer
            active -> Material.attr.colorOnPrimaryContainer
            else -> Material.attr.colorOnSurface
        }
        masterCard.setCardBackgroundColor(MaterialColors.getColor(masterCard, background))
        val textColor = MaterialColors.getColor(masterCard, foreground)
        master.setTextColor(textColor)
        masterNote.setTextColor(textColor)
        masterNote.setText(when {
            blocked -> R.string.master_blocked
            !active -> R.string.master_off
            else -> R.string.enabled_note
        })
        ui.setInteractive(colors, active)
        adjustments?.let { ui.setInteractive(it, active) }
    }

    private fun openPattern() = startActivity(Intent(this, PatternActivity::class.java))

    private fun addColorOptions() {
        val style = ui.card(colors, R.string.color_style)
        val preview = MaterialCardView(this).apply {
            radius = ui.dp(20).toFloat()
            cardElevation = 0f
            strokeWidth = 0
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
                resources.configuration.locales[0], getString(R.string.advanced_summary),
                fade, rate, labels[algorithm], suppression,
            )
        }
        updateSummary()
        val duration = ui.heading(content, R.string.fade_duration, small = true)
        duration.id = R.id.fade_duration_value
        duration.text = getString(R.string.fade_duration_value, fade)
        val fadeSlider = Slider(this).apply {
            id = R.id.fade_duration_slider
            isSaveEnabled = false
            contentDescription = getString(R.string.fade_duration)
            valueFrom = 0f
            valueTo = ColorFade.MAX_DURATION_MS.toFloat()
            stepSize = ColorFade.STEP_MS.toFloat()
            value = fade.toFloat()
            setLabelFormatter { getString(R.string.fade_milliseconds, it.roundToInt()) }
            addOnChangeListener { _, value, fromUser ->
                fade = value.roundToInt()
                duration.text = getString(R.string.fade_duration_value, fade)
                if (fromUser) prefs.edit { putInt("fade_ms", fade) }
                updateSummary()
            }
        }
        content.addView(fadeSlider)
        ui.note(content, R.string.fade_duration_note)
        ui.divider(content)
        ui.heading(content, R.string.frequency, small = true)
        val choices = ui.chips(content, single = true).apply { id = R.id.update_rate }
        for (hz in rates) {
            val option = ui.chip(choices, getString(R.string.frequency_hz, hz))
            option.isChecked = hz == rate
        }
        choices.setOnCheckedStateChangeListener { group, ids ->
            val selected = ids.singleOrNull() ?: return@setOnCheckedStateChangeListener
            rate = rates[group.indexOfChild(group.findViewById(selected))]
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
        content.addView(Slider(this).apply {
            id = R.id.hysteresis_slider
            isSaveEnabled = false
            contentDescription = getString(R.string.hysteresis)
            valueFrom = 0f
            valueTo = 50f
            stepSize = 1f
            value = suppression.toFloat()
            addOnChangeListener { _, value, fromUser ->
                suppression = value.roundToInt()
                reduction.text = getString(R.string.hysteresis_value, suppression)
                if (fromUser) prefs.edit { putFloat("hysteresis", value / 100f) }
                updateSummary()
            }
        })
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
        statusSummary = MaterialTextView(this).apply {
            id = R.id.status_summary
            setTextAppearance(Material.style.TextAppearance_Material3_BodyLarge)
        }
        status.addView(statusSummary)
        ui.note(status, R.string.experimental_note)
        ui.divider(status)
        val log = ui.section(status, R.string.status_details, R.id.status_details_toggle, R.id.status_details_content)
        details = MaterialTextView(this).apply {
            setTextAppearance(Material.style.TextAppearance_Material3_BodyMedium)
            setTextIsSelectable(true)
        }
        log.addView(details, LayoutParams(-1, -2))
        ui.button(log, R.string.copy_status) {
            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.status_details), details.text))
        }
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
        val active = !blocked && prefs.getBoolean("enabled", false)
        updateMaster(active, blocked)
        if (!blocked) guardResetting = false
        guardResetControl.isEnabled = blocked && !guardResetting
        guardSummary.setText(when {
            guardResetting -> R.string.guard_reset_scheduled
            blocked -> R.string.guard_blocked
            else -> R.string.guard_note
        })
        val latest = getSharedPreferences("status", MODE_PRIVATE)
        val age = (System.currentTimeMillis() - latest.getLong("time", 0)) / 1000
        statusSummary.text = when {
            blocked -> getString(R.string.status_blocked)
            !active -> getString(R.string.master_off)
            age in 0..14 -> getString(R.string.status_running, age)
            else -> getString(R.string.status_waiting)
        }
        // コピー中の選択範囲を定期更新で失わないようにする。
        if (details.hasSelection()) return
        details.text = when {
            blocked -> getString(R.string.guard_blocked)
            age in 0..14 -> latest.getString("text", "").orEmpty() + "\n" + getString(R.string.updated_seconds, age)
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
        ui.divider(settings)
        val tags = listOf("", "ja", "en")
        val names = listOf(getString(R.string.system_default), "日本語", "English")
        val current = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        ui.dropdown(settings, R.string.language, names, tags.indexOf(current).coerceAtLeast(0)) { index ->
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags[index]))
        }
        ui.divider(settings)
        ui.heading(settings, R.string.theme, small = true)
        val themes = listOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES,
        )
        ui.segments(
            settings, R.id.ui_theme, listOf(R.string.theme_auto, R.string.light, R.string.dark),
            themes.indexOf(prefs.getInt("ui_theme", themes.first())).coerceAtLeast(0),
        ) { index ->
            prefs.edit { putInt("ui_theme", themes[index]) }
            AppCompatDelegate.setDefaultNightMode(themes[index])
        }
        ui.divider(settings)
        settings.addView(materialYouSetting(), -1, -2)

        val about = ui.card(parent, R.string.about_title)
        ui.note(about).text = getString(R.string.version, BuildConfig.VERSION_NAME)
        ui.button(about, R.string.about) { startActivity(Intent(this, AboutActivity::class.java)) }
        ui.button(about, R.string.legal_title) { startActivity(Intent(this, LicensesActivity::class.java)) }
    }

    private fun resetCrashGuard() {
        guardResetting = true
        guardResetControl.setEnabled(false)
        Thread(
                Runnable {
                    var resetSaved = false
                    var reloaded = false
                    try {
                        resetSaved =
                            prefs
                                .edit()
                                .putString("guard_reset_token", UUID.randomUUID().toString())
                                .putBoolean("enabled", false)
                                .commit()
                        if (resetSaved) {
                            // 非 root 環境でもトークン保存が成功していればリセット予約自体は完了扱いとする。
                            runCatching {
                                val process =
                                    ProcessBuilder(
                                            "su",
                                            "-c",
                                            "kill -TERM $(pidof com.fujitsu.mobile_phone.fjhome) $(pidof com.android.systemui)",
                                        )
                                        .redirectErrorStream(true)
                                        .start()
                                if (!process.waitFor(15, TimeUnit.SECONDS)) process.destroy()
                                else reloaded = process.exitValue() == 0
                            }
                        }
                    } catch (ignored: Exception) {}
                    val outcome = evaluateGuardResetOutcome(resetSaved, reloaded)
                    runOnUiThread(
                        Runnable {
                            if (isFinishing() || isDestroyed()) return@Runnable
                            val reserved = outcome != GuardResetOutcome.SAVE_FAILED
                            guardResetting = reserved
                            guardResetControl.setEnabled(!reserved)
                            if (outcome == GuardResetOutcome.SCHEDULED_MANUAL_RESTART) {
                                guardSummary.setText(getString(R.string.guard_reset_scheduled))
                            }
                            val messageRes =
                                when (outcome) {
                                    GuardResetOutcome.RELOADED -> R.string.guard_reloaded
                                    GuardResetOutcome.SCHEDULED_MANUAL_RESTART -> R.string.guard_reset_scheduled
                                    GuardResetOutcome.SAVE_FAILED -> R.string.guard_reload_failed
                                }
                            MaterialAlertDialogBuilder(this)
                                .setTitle(getString(R.string.guard_title))
                                .setMessage(getString(messageRes))
                                .setPositiveButton(getString(R.string.close), null)
                                .show()
                        },
                    )
                },
                "ArrowsBarGuardReset",
            )
            .start()
    }

    private fun protectionBlocked(): Boolean {
        return getSharedPreferences("guard", Context.MODE_PRIVATE).getBoolean("blocked", false) ||
            (getSharedPreferences("guard_launcher", Context.MODE_PRIVATE)
                .getBoolean("blocked", false))
    }

    private fun checkRoot() {
        Thread(
                Runnable {
                    var result: String?
                    try {
                        val process =
                            ProcessBuilder("su", "-c", "id; cat /proc/self/attr/current")
                                .redirectErrorStream(true)
                                .start()
                        if (!process.waitFor(15, TimeUnit.SECONDS)) {
                            process.destroy()
                            result = getString(R.string.root_timeout)
                        } else result = String(process.getInputStream().readAllBytes())
                    } catch (error: Exception) {
                        result = error.toString()
                    }
                    val message: String? = result
                    runOnUiThread(
                        Runnable {
                            if (!isFinishing() && !isDestroyed())
                                MaterialAlertDialogBuilder(this)
                                    .setTitle(getString(R.string.root_status))
                                    .setMessage(message)
                                    .setPositiveButton(getString(R.string.close), null)
                                    .show()
                                    .findViewById<android.widget.TextView>(android.R.id.message)
                                    ?.apply {
                                        setLineSpacing(4 * resources.displayMetrics.density, 1f)
                                        setTextIsSelectable(true)
                                    }
                        },
                    )
                },
                "ArrowsBarRootCheck",
            )
            .start()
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
        pages.save(out)
        ui.save(out)
        super.onSaveInstanceState(out)
    }

    override fun onResume() {
        super.onResume()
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
