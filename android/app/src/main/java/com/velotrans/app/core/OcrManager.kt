package com.velotrans.app.core

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import uniffi.velotrans_core.OcrBox
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Lazy-loaded ML Kit TextRecognizer pool covering Latin (EN/VI), Korean, Chinese, and Japanese.
 * Automatically calls `.close()` on idle recognizers after 45s to keep idle RAM < 45 MB.
 */
class OcrManager(
    private val prefs: PrefsManager,
    private val nativeBridge: NativeBridge
) {

    data class OcrOutput(
        val boxes: List<OcrBox>,
        val wordBoxes: List<OcrBox>,
        val detectedScript: String
    )

    private val lock = Any()
    private val recognizers = mutableMapOf<String, TextRecognizer>()
    private val lastUsedMs = mutableMapOf<String, Long>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cleanupRunnable = Runnable { closeIdleRecognizers() }

    private fun getOrCreate(script: String): TextRecognizer = synchronized(lock) {
        val norm = normalizeScript(script)
        lastUsedMs[norm] = System.currentTimeMillis()
        scheduleCleanup()
        recognizers.getOrPut(norm) {
            when (norm) {
                "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            }
        }
    }

    private fun normalizeScript(code: String): String = when (code.lowercase()) {
        "ko", "kor" -> "ko"
        "zh", "zh-cn", "zh-tw" -> "zh"
        "ja", "jp", "jpn" -> "ja"
        else -> "en"
    }

    private fun scheduleCleanup() {
        mainHandler.removeCallbacks(cleanupRunnable)
        mainHandler.postDelayed(cleanupRunnable, IDLE_CLOSE_MS)
    }

    fun closeIdleRecognizers(forceAll: Boolean = false) {
        val now = System.currentTimeMillis()
        val toClose = mutableListOf<TextRecognizer>()
        synchronized(lock) {
            val iter = recognizers.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val last = lastUsedMs[entry.key] ?: 0L
                if (forceAll || (now - last >= IDLE_CLOSE_MS)) {
                    toClose.add(entry.value)
                    lastUsedMs.remove(entry.key)
                    iter.remove()
                }
            }
            if (recognizers.isNotEmpty() && !forceAll) {
                mainHandler.postDelayed(cleanupRunnable, IDLE_CLOSE_MS / 2)
            }
        }
        for (rec in toClose) {
            try {
                rec.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Runs OCR with smart AUTO script cascading:
     * - Fixed mode (EN/KO/ZH/JA/VI): single pass with matching recognizer.
     * - AUTO mode: tries last detected language first for 1-pass speed; if confidence/char count
     *   is low or Unicode script disagrees, cascades across enabled scripts and picks the best result.
     */
    suspend fun recognize(bitmap: Bitmap, sourceLangOverride: String? = null): OcrOutput {
        val requested = (sourceLangOverride ?: prefs.effectiveSourceLang()).lowercase()
        val image = InputImage.fromBitmap(bitmap, 0)

        if (requested != "auto") {
            val script = normalizeScript(requested)
            val result = runSingle(image, script)
            val extracted = extractBoxes(result)
            val combined = extracted.first.joinToString(" ") { it.text }
            val det = if (combined.isNotBlank()) nativeBridge.detectLanguage(combined) else script
            if (requested !in setOf("vi")) {
                prefs.lastDetectedLang = script
            }
            return OcrOutput(extracted.first, extracted.second, det)
        }

        // AUTO cascade order: lastDetected first, then remaining enabled favorite scripts
        val enabled = prefs.enabledAutoScripts.map { normalizeScript(it) }.distinct()
        val order = buildList {
            val last = normalizeScript(prefs.lastDetectedLang)
            if (last in enabled) add(last)
            for (s in enabled) {
                if (s !in this) add(s)
            }
        }

        var bestOutput: OcrOutput? = null
        var bestScore = -1f

        for (script in order) {
            val result = runSingle(image, script)
            val (lineBoxes, wordBoxes) = extractBoxes(result)
            val combined = lineBoxes.joinToString(" ") { it.text }
            if (combined.isBlank()) continue

            val analysis = nativeBridge.analyzeTextScript(combined)
            val scriptCharCount = when (script) {
                "ko" -> analysis.hangulCount
                "ja" -> analysis.kanaCount + (if (analysis.kanaCount > 0u) analysis.hanCount else 0u)
                "zh" -> analysis.hanCount
                else -> analysis.latinCount
            }.toFloat()

            val totalChars = (analysis.hangulCount + analysis.kanaCount + analysis.hanCount + analysis.latinCount)
                .toFloat()
                .coerceAtLeast(1f)
            val ratio = scriptCharCount / totalChars

            val candidateScore = scriptCharCount * (0.5f + ratio) + analysis.confidence * 4f
            if (candidateScore > bestScore) {
                bestScore = candidateScore
                bestOutput = OcrOutput(lineBoxes, wordBoxes, analysis.detectedLang)
            }

            // Early exit: strong 1-pass match for active script!
            if (scriptCharCount >= 4f && ratio >= 0.55f && analysis.detectedLang == script) {
                prefs.lastDetectedLang = script
                return OcrOutput(lineBoxes, wordBoxes, script)
            }
            // Also fast exit for Latin/English text that has plenty of clean ASCII chars and no CJK
            if (script == "en" && analysis.latinCount >= 8u && analysis.hangulCount == 0u && analysis.kanaCount == 0u && analysis.hanCount == 0u) {
                prefs.lastDetectedLang = "en"
                return OcrOutput(lineBoxes, wordBoxes, analysis.detectedLang)
            }
        }

        val finalOut = bestOutput ?: OcrOutput(emptyList(), emptyList(), prefs.lastDetectedLang)
        if (finalOut.boxes.isNotEmpty() && finalOut.detectedScript in setOf("en", "ko", "zh", "ja")) {
            prefs.lastDetectedLang = finalOut.detectedScript
        }
        return finalOut
    }

    private suspend fun runSingle(image: InputImage, script: String): Text {
        val client = getOrCreate(script)
        return suspendCancellableCoroutine { cont ->
            client.process(image)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener { e ->
                    if (cont.isActive) cont.resumeWithException(e)
                }
        }
    }

    private fun extractBoxes(textResult: Text): Pair<List<OcrBox>, List<OcrBox>> {
        val lines = mutableListOf<OcrBox>()
        val words = mutableListOf<OcrBox>()

        for (block in textResult.textBlocks) {
            for (line in block.lines) {
                val rect = line.boundingBox ?: continue
                val t = line.text.trim()
                if (t.isEmpty() || rect.width() <= 1 || rect.height() <= 1) continue
                lines.add(
                    OcrBox(
                        x = rect.left.toFloat(),
                        y = rect.top.toFloat(),
                        w = rect.width().toFloat(),
                        h = rect.height().toFloat(),
                        text = t,
                        angle = line.angle,
                        confidence = line.confidence ?: 0.9f
                    )
                )
                for (el in line.elements) {
                    val wr = el.boundingBox ?: continue
                    val wt = el.text.trim()
                    if (wt.isEmpty()) continue
                    words.add(
                        OcrBox(
                            x = wr.left.toFloat(),
                            y = wr.top.toFloat(),
                            w = wr.width().toFloat(),
                            h = wr.height().toFloat(),
                            text = wt,
                            angle = el.angle,
                            confidence = el.confidence ?: 0.9f
                        )
                    )
                }
            }
        }
        return lines to words
    }

    companion object {
        private const val IDLE_CLOSE_MS = 30_000L
    }
}
