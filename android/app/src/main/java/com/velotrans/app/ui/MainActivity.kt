package com.velotrans.app.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.velotrans.app.R
import com.velotrans.app.VeloApp
import com.velotrans.app.databinding.ActivityMainBinding
import com.velotrans.app.databinding.DialogGlossaryEditBinding
import com.velotrans.app.service.VeloAccessibilityService
import com.velotrans.app.ui.adapters.GlossaryAdapter
import com.velotrans.app.ui.adapters.HistoryAdapter
import kotlinx.coroutines.launch
import uniffi.velotrans_core.GlossaryEntry

/**
 * Ultra-lightweight 4-tab OLED MainActivity for VeloTrans Zero-Cast.
 * Single 1-step Accessibility setup — zero MediaProjection, zero ForegroundService clutter.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val container by lazy { (application as VeloApp).container }
    private val prefs by lazy { container.prefs }

    private lateinit var glossaryAdapter: GlossaryAdapter
    private lateinit var historyAdapter: HistoryAdapter
    private var favoritesOnly = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupNavigation()
        setupHomeTab()
        setupGlossaryTab()
        setupHistoryTab()
        setupSettingsTab()

        handleDeepLinkIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLinkIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        VeloAccessibilityService.onStateChanged = {
            runOnUiThread { refreshStatusUi() }
        }
        refreshStatusUi()
        refreshStats()
        loadGlossary()
        loadHistory()
    }

    override fun onPause() {
        VeloAccessibilityService.onStateChanged = null
        super.onPause()
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        val tab = intent?.getStringExtra("open_tab") ?: return
        when (tab) {
            "history" -> binding.bottomNav.selectedItemId = R.id.nav_history
            "glossary" -> {
                binding.bottomNav.selectedItemId = R.id.nav_glossary
                val src = intent.getStringExtra("glossary_source")
                val lang = intent.getStringExtra("glossary_lang") ?: "all"
                if (!src.isNullOrBlank()) {
                    showGlossaryDialog(
                        existing = GlossaryEntry(0L, src, "", lang, false)
                    )
                }
            }
        }
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabHome.visibility = if (item.itemId == R.id.nav_home) View.VISIBLE else View.GONE
            binding.tabGlossary.visibility = if (item.itemId == R.id.nav_glossary) View.VISIBLE else View.GONE
            binding.tabHistory.visibility = if (item.itemId == R.id.nav_history) View.VISIBLE else View.GONE
            binding.tabSettings.visibility = if (item.itemId == R.id.nav_settings) View.VISIBLE else View.GONE

            when (item.itemId) {
                R.id.nav_glossary -> loadGlossary()
                R.id.nav_history -> loadHistory()
                R.id.nav_settings -> refreshStats()
            }
            true
        }
    }

    private fun setupHomeTab() {
        binding.btnToggleBubble.setOnClickListener {
            if (!VeloAccessibilityService.isServiceRunning()) {
                openAccessibilitySettings()
                return@setOnClickListener
            }
            VeloAccessibilityService.toggleBubble()
            refreshStatusUi()
        }

        // Source Language selector pills
        val langButtons = listOf(
            "auto" to binding.btnLangAuto,
            "en" to binding.btnLangEn,
            "ko" to binding.btnLangKo,
            "zh" to binding.btnLangZh,
            "ja" to binding.btnLangJa
        )
        langButtons.forEach { (code, view) ->
            view.setOnClickListener {
                prefs.sourceLang = code
                refreshLangChips()
                VeloAccessibilityService.refreshLang()
            }
        }

        // 4 VIP quick launch cards
        binding.cardModeFull.setOnClickListener { triggerModeOrPrompt("fullscreen") }
        binding.cardModeRegion.setOnClickListener { triggerModeOrPrompt("region") }
        binding.cardModeSelectCopy.setOnClickListener { triggerModeOrPrompt("select_copy") }
        binding.cardModeAuto.setOnClickListener { triggerModeOrPrompt("auto") }

        // 1-step setup card
        binding.btnPermAccessibility.setOnClickListener { openAccessibilitySettings() }

        binding.btnPermBattery.setOnClickListener {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                @SuppressLint("BatteryLife")
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                try {
                    startActivity(intent)
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            } else {
                Toast.makeText(this, "Đã tắt tối ưu hóa pin cho VeloTrans", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openAccessibilitySettings() {
        Toast.makeText(
            this,
            "Tìm và bật \"VeloTrans Bong Bóng Dịch\"",
            Toast.LENGTH_LONG
        ).show()
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
        }
    }

    private fun triggerModeOrPrompt(mode: String) {
        if (!VeloAccessibilityService.isServiceRunning()) {
            openAccessibilitySettings()
            return
        }
        VeloAccessibilityService.showBubble()
        VeloAccessibilityService.triggerMode(mode)
        moveTaskToBack(true)
    }

    private fun refreshStatusUi() {
        val running = VeloAccessibilityService.isServiceRunning()
        val visible = VeloAccessibilityService.isBubbleVisible()

        binding.tvServiceStatus.text = when {
            !running -> "Chưa bật dịch vụ Trợ năng"
            visible -> "Bong bóng đang hoạt động"
            else -> "Bong bóng đang ẩn"
        }

        val dotColor = when {
            visible -> R.color.accent_emerald
            running -> R.color.accent_amber
            else -> R.color.text_muted
        }
        binding.viewStatusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, dotColor))
        }

        binding.btnToggleBubble.text = when {
            !running -> getString(R.string.action_enable_a11y)
            visible -> getString(R.string.action_hide_bubble)
            else -> getString(R.string.action_show_bubble)
        }
        val btnColor = when {
            visible -> R.color.accent_rose
            else -> R.color.accent_cyan
        }
        binding.btnToggleBubble.backgroundTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(this, btnColor)
        )

        // Setup card buttons live state
        binding.btnPermAccessibility.text = if (running) {
            "✓ Đã bật Dịch Vụ Bong Bóng (Trợ Năng)"
        } else {
            getString(R.string.action_enable_a11y)
        }
        binding.btnPermAccessibility.backgroundTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(this, if (running) R.color.surface_elevated else R.color.accent_emerald)
        )
        binding.btnPermAccessibility.setTextColor(
            if (running) ContextCompat.getColor(this, R.color.accent_emerald) else Color.parseColor("#04131D")
        )

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        binding.btnPermBattery.text = if (batteryOk) {
            "✓ ${getString(R.string.perm_battery_simple)}"
        } else {
            getString(R.string.perm_battery_simple)
        }
        binding.btnPermBattery.setTextColor(
            ContextCompat.getColor(this, if (batteryOk) R.color.accent_emerald else R.color.text_primary)
        )

        refreshLangChips()
    }

    private fun refreshLangChips() {
        binding.tvActiveLangBadge.text = prefs.displayPairBadge()
        val active = prefs.sourceLang
        val map = listOf(
            "auto" to binding.btnLangAuto,
            "en" to binding.btnLangEn,
            "ko" to binding.btnLangKo,
            "zh" to binding.btnLangZh,
            "ja" to binding.btnLangJa
        )
        map.forEach { (code, tv) ->
            val selected = code == active
            tv.setTextColor(
                if (selected) Color.parseColor("#04131D")
                else ContextCompat.getColor(this, R.color.text_secondary)
            )
            tv.background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(
                    if (selected) ContextCompat.getColor(this@MainActivity, R.color.accent_cyan)
                    else ContextCompat.getColor(this@MainActivity, R.color.surface_elevated)
                )
            }
        }
    }

    // --- Tab 2: Glossary ---

    private fun setupGlossaryTab() {
        glossaryAdapter = GlossaryAdapter(
            onEdit = { entry -> showGlossaryDialog(entry) },
            onDelete = { entry ->
                lifecycleScope.launch {
                    container.nativeBridge.deleteGlossary(entry.id)
                    loadGlossary()
                    refreshStats()
                }
            }
        )
        binding.rvGlossary.layoutManager = LinearLayoutManager(this)
        binding.rvGlossary.adapter = glossaryAdapter

        binding.fabAddGlossary.setOnClickListener { showGlossaryDialog(null) }
    }

    private fun loadGlossary() {
        lifecycleScope.launch {
            val list = container.nativeBridge.listGlossary()
            glossaryAdapter.submit(list)
            binding.tvGlossaryEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showGlossaryDialog(existing: GlossaryEntry?) {
        val dlgBinding = DialogGlossaryEditBinding.inflate(layoutInflater)
        val langs = listOf("all", "en", "ko", "zh", "ja")
        val langLabels = listOf(
            "Tất cả (ALL)",
            "Tiếng Anh (EN)",
            "Tiếng Hàn (KO)",
            "Tiếng Trung (ZH)",
            "Tiếng Nhật (JA)"
        )
        dlgBinding.spGlossaryLang.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            langLabels
        )

        if (existing != null) {
            dlgBinding.etSourceTerm.setText(existing.sourceTerm)
            dlgBinding.etTargetTerm.setText(existing.targetTerm)
            dlgBinding.cbCaseSensitive.isChecked = existing.caseSensitive
            val idx = langs.indexOf(existing.lang.lowercase()).takeIf { it >= 0 } ?: 0
            dlgBinding.spGlossaryLang.setSelection(idx)
        }

        AlertDialog.Builder(this)
            .setTitle(if (existing == null || existing.id == 0L) "Thêm thuật ngữ" else "Sửa thuật ngữ")
            .setView(dlgBinding.root)
            .setPositiveButton("Lưu") { _, _ ->
                val src = dlgBinding.etSourceTerm.text?.toString()?.trim().orEmpty()
                val dst = dlgBinding.etTargetTerm.text?.toString()?.trim().orEmpty()
                val lang = langs[dlgBinding.spGlossaryLang.selectedItemPosition]
                val cs = dlgBinding.cbCaseSensitive.isChecked
                if (src.isEmpty() || dst.isEmpty()) {
                    Toast.makeText(this, "Vui lòng nhập đủ từ gốc và bản dịch", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    container.nativeBridge.upsertGlossary(src, dst, lang, cs)
                    Toast.makeText(this@MainActivity, getString(R.string.glossary_saved), Toast.LENGTH_SHORT).show()
                    loadGlossary()
                    refreshStats()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    // --- Tab 3: History & Favorites ---

    private fun setupHistoryTab() {
        historyAdapter = HistoryAdapter(
            onCopy = { e -> copyText(e.translatedText) },
            onSpeak = { e -> container.ttsHelper.speak(e.translatedText, e.targetLang) },
            onToggleFavorite = { e ->
                lifecycleScope.launch {
                    val nowFav = container.nativeBridge.toggleFavorite(e.id)
                    Toast.makeText(
                        this@MainActivity,
                        getString(if (nowFav) R.string.saved_favorite else R.string.removed_favorite),
                        Toast.LENGTH_SHORT
                    ).show()
                    loadHistory()
                    refreshStats()
                }
            },
            onDelete = { e ->
                lifecycleScope.launch {
                    container.nativeBridge.deleteHistory(e.id)
                    loadHistory()
                    refreshStats()
                }
            }
        )
        binding.rvHistory.layoutManager = LinearLayoutManager(this)
        binding.rvHistory.adapter = historyAdapter

        binding.etHistorySearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                loadHistory()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnFilterAll.setOnClickListener {
            favoritesOnly = false
            updateHistoryFilterChips()
            loadHistory()
        }
        binding.btnFilterFavorites.setOnClickListener {
            favoritesOnly = true
            updateHistoryFilterChips()
            loadHistory()
        }
        binding.btnClearHistory.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Xóa lịch sử?")
                .setMessage("Các mục Yêu thích ★ sẽ được giữ lại an toàn.")
                .setPositiveButton("Xóa") { _, _ ->
                    lifecycleScope.launch {
                        container.nativeBridge.clearHistory(keepFavorites = true)
                        loadHistory()
                        refreshStats()
                    }
                }
                .setNegativeButton("Hủy", null)
                .show()
        }
    }

    private fun updateHistoryFilterChips() {
        binding.btnFilterAll.setTextColor(
            ContextCompat.getColor(this, if (!favoritesOnly) R.color.accent_cyan else R.color.text_secondary)
        )
        binding.btnFilterFavorites.setTextColor(
            ContextCompat.getColor(this, if (favoritesOnly) R.color.accent_amber else R.color.text_secondary)
        )
    }

    private fun loadHistory() {
        val q = binding.etHistorySearch.text?.toString().orEmpty()
        lifecycleScope.launch {
            val list = container.nativeBridge.listHistory(query = q, favoritesOnly = favoritesOnly, limit = 150u)
            historyAdapter.submit(list)
            binding.tvHistoryEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    // --- Tab 4: Settings ---

    private fun setupSettingsTab() {
        binding.switchReverseMode.isChecked = prefs.reverseMode
        binding.switchReverseMode.setOnCheckedChangeListener { _, checked ->
            prefs.reverseMode = checked
            refreshLangChips()
        }

        binding.switchUltraFastOcr.isChecked = prefs.ultraFastOcr
        binding.switchUltraFastOcr.setOnCheckedChangeListener { _, checked ->
            prefs.ultraFastOcr = checked
        }

        binding.switchAccessibilityFirst.isChecked = prefs.accessibilityFirst
        binding.switchAccessibilityFirst.setOnCheckedChangeListener { _, checked ->
            prefs.accessibilityFirst = checked
        }

        binding.seekBubbleOpacity.progress = (prefs.bubbleIdleOpacityPct - 20).coerceIn(0, 80)
        binding.seekBubbleOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) prefs.bubbleIdleOpacityPct = 20 + progress
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        when (prefs.autoIntervalMs) {
            1_200L -> binding.rb1200.isChecked = true
            2_500L -> binding.rb2500.isChecked = true
            else -> binding.rb1800.isChecked = true
        }
        binding.rgAutoInterval.setOnCheckedChangeListener { _, checkedId ->
            prefs.autoIntervalMs = when (checkedId) {
                R.id.rb1200 -> 1_200L
                R.id.rb2500 -> 2_500L
                else -> 1_800L
            }
        }

        val enabled = prefs.enabledAutoScripts
        binding.cbAutoEn.isChecked = "en" in enabled
        binding.cbAutoKo.isChecked = "ko" in enabled
        binding.cbAutoZh.isChecked = "zh" in enabled
        binding.cbAutoJa.isChecked = "ja" in enabled

        val autoListener = CompoundButton.OnCheckedChangeListener { _, _ ->
            val next = mutableSetOf<String>()
            if (binding.cbAutoEn.isChecked) next.add("en")
            if (binding.cbAutoKo.isChecked) next.add("ko")
            if (binding.cbAutoZh.isChecked) next.add("zh")
            if (binding.cbAutoJa.isChecked) next.add("ja")
            if (next.isEmpty()) {
                next.add("en")
                binding.cbAutoEn.isChecked = true
            }
            prefs.enabledAutoScripts = next
        }
        binding.cbAutoEn.setOnCheckedChangeListener(autoListener)
        binding.cbAutoKo.setOnCheckedChangeListener(autoListener)
        binding.cbAutoZh.setOnCheckedChangeListener(autoListener)
        binding.cbAutoJa.setOnCheckedChangeListener(autoListener)

        binding.btnClearCache.setOnClickListener {
            lifecycleScope.launch {
                container.nativeBridge.clearCache()
                Toast.makeText(this@MainActivity, getString(R.string.clear_cache_done), Toast.LENGTH_SHORT).show()
                refreshStats()
            }
        }
    }

    private fun refreshStats() {
        lifecycleScope.launch {
            try {
                val st = container.nativeBridge.getCacheStats()
                val text = "Cache: ${st.cacheEntries} (LRU: ${st.lruEntries}) • Lịch sử: ${st.historyEntries} • Yêu thích: ${st.favoriteEntries} • Thuật ngữ: ${st.glossaryEntries}"
                binding.tvStatsFooter.text = text
                binding.tvCacheSummary.text = text
            } catch (_: Exception) {
            }
        }
    }

    private fun copyText(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("VeloTrans", text))
        Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
    }
}
