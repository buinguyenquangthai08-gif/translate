package com.velotrans.app.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * On-demand Android TextToSpeech wrapper that auto-releases native resources after 60s idle.
 */
class TtsHelper(private val context: Context) {

    private var tts: TextToSpeech? = null
    private var ready = false
    private var pendingText: String? = null
    private var pendingLang: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val releaseRunnable = Runnable { shutdown() }

    fun speak(text: String, langCode: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return

        mainHandler.removeCallbacks(releaseRunnable)
        mainHandler.postDelayed(releaseRunnable, IDLE_RELEASE_MS)

        val current = tts
        if (current != null && ready) {
            speakInternal(current, cleaned, langCode)
            return
        }

        pendingText = cleaned
        pendingLang = langCode
        if (current == null) {
            tts = TextToSpeech(context.applicationContext) { status ->
                ready = status == TextToSpeech.SUCCESS
                if (ready) {
                    val t = pendingText
                    val l = pendingLang
                    pendingText = null
                    pendingLang = null
                    if (t != null && l != null) {
                        tts?.let { speakInternal(it, t, l) }
                    }
                }
            }
        }
    }

    private fun speakInternal(engine: TextToSpeech, text: String, langCode: String) {
        val locale = when (langCode.lowercase(Locale.ROOT)) {
            "vi" -> Locale.forLanguageTag("vi-VN")
            "ko" -> Locale.KOREAN
            "ja" -> Locale.JAPANESE
            "zh", "zh-cn", "zh-tw" -> if (langCode.lowercase(Locale.ROOT).contains("tw")) {
                Locale.TRADITIONAL_CHINESE
            } else {
                Locale.SIMPLIFIED_CHINESE
            }
            else -> Locale.US
        }
        engine.language = locale
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "velotrans_tts")
    }

    fun shutdown() {
        mainHandler.removeCallbacks(releaseRunnable)
        ready = false
        pendingText = null
        pendingLang = null
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }

    companion object {
        private const val IDLE_RELEASE_MS = 60_000L
    }
}
