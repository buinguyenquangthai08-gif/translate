package com.velotrans.app.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Lightweight SharedPreferences wrapper holding all VeloTrans zero-cast settings.
 */
class PrefsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("velotrans_prefs", Context.MODE_PRIVATE)

    var sourceLang: String
        get() = prefs.getString(KEY_SOURCE_LANG, "auto") ?: "auto"
        set(value) = prefs.edit().putString(KEY_SOURCE_LANG, value).apply()

    var lastDetectedLang: String
        get() = prefs.getString(KEY_LAST_DETECTED, "en") ?: "en"
        set(value) = prefs.edit().putString(KEY_LAST_DETECTED, value).apply()

    /** If true, translates Vietnamese -> selected sourceLang (fallback: en). */
    var reverseMode: Boolean
        get() = prefs.getBoolean(KEY_REVERSE_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_REVERSE_MODE, value).apply()

    var ultraFastOcr: Boolean
        get() = prefs.getBoolean(KEY_ULTRA_FAST_OCR, false)
        set(value) = prefs.edit().putBoolean(KEY_ULTRA_FAST_OCR, value).apply()

    var accessibilityFirst: Boolean
        get() = prefs.getBoolean(KEY_ACCESSIBILITY_FIRST, true)
        set(value) = prefs.edit().putBoolean(KEY_ACCESSIBILITY_FIRST, value).apply()

    /** Idle bubble opacity percentage (20..100). Default 40%. */
    var bubbleIdleOpacityPct: Int
        get() = prefs.getInt(KEY_BUBBLE_OPACITY, 40).coerceIn(20, 100)
        set(value) = prefs.edit().putInt(KEY_BUBBLE_OPACITY, value.coerceIn(20, 100)).apply()

    /** Auto live-subtitle polling interval in ms (1200 / 1800 / 2500 — strictly >= 1100ms). */
    var autoIntervalMs: Long
        get() = prefs.getLong(KEY_AUTO_INTERVAL, 1_800L).coerceIn(1_100L, 4_000L)
        set(value) = prefs.edit().putLong(KEY_AUTO_INTERVAL, value.coerceIn(1_100L, 4_000L)).apply()

    /** Default single-tap action: "fullscreen", "region", "select_copy", "auto" */
    var defaultTapAction: String
        get() = prefs.getString(KEY_DEFAULT_ACTION, "fullscreen") ?: "fullscreen"
        set(value) = prefs.edit().putString(KEY_DEFAULT_ACTION, value).apply()

    var enabledAutoScripts: Set<String>
        get() = prefs.getStringSet(KEY_ENABLED_SCRIPTS, setOf("en", "ko", "zh", "ja"))
            ?.takeIf { it.isNotEmpty() } ?: setOf("en", "ko", "zh", "ja")
        set(value) {
            val safe = value.ifEmpty { setOf("en") }
            prefs.edit().putStringSet(KEY_ENABLED_SCRIPTS, safe).apply()
        }

    var lastBubbleX: Int
        get() = prefs.getInt(KEY_BUBBLE_X, -1)
        set(value) = prefs.edit().putInt(KEY_BUBBLE_X, value).apply()

    var lastBubbleY: Int
        get() = prefs.getInt(KEY_BUBBLE_Y, -1)
        set(value) = prefs.edit().putInt(KEY_BUBBLE_Y, value).apply()

    fun effectiveSourceLang(): String = if (reverseMode) "vi" else sourceLang

    fun effectiveTargetLang(): String {
        if (!reverseMode) return "vi"
        return when (sourceLang) {
            "ko", "zh", "ja", "en" -> sourceLang
            else -> if (lastDetectedLang in setOf("en", "ko", "zh", "ja")) lastDetectedLang else "en"
        }
    }

    /** Cycles AUTO -> EN -> KO -> ZH -> JA -> AUTO. */
    fun cycleSourceLang(): String {
        val next = when (sourceLang) {
            "auto" -> "en"
            "en" -> "ko"
            "ko" -> "zh"
            "zh" -> "ja"
            else -> "auto"
        }
        sourceLang = next
        return next
    }

    fun maxCaptureWidth(): Int = if (ultraFastOcr) 720 else 1080

    fun displayPairBadge(): String {
        val src = effectiveSourceLang().uppercase()
        val dst = effectiveTargetLang().uppercase()
        return "$src → $dst"
    }

    companion object {
        private const val KEY_SOURCE_LANG = "source_lang"
        private const val KEY_LAST_DETECTED = "last_detected_lang"
        private const val KEY_REVERSE_MODE = "reverse_mode"
        private const val KEY_ULTRA_FAST_OCR = "ultra_fast_ocr"
        private const val KEY_ACCESSIBILITY_FIRST = "accessibility_first"
        private const val KEY_BUBBLE_OPACITY = "bubble_opacity_pct"
        private const val KEY_AUTO_INTERVAL = "auto_interval_ms"
        private const val KEY_DEFAULT_ACTION = "default_tap_action"
        private const val KEY_ENABLED_SCRIPTS = "enabled_auto_scripts"
        private const val KEY_BUBBLE_X = "bubble_x"
        private const val KEY_BUBBLE_Y = "bubble_y"
    }
}
