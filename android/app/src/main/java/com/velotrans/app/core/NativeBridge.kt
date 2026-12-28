package com.velotrans.app.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.velotrans_core.CacheStats
import uniffi.velotrans_core.FrameDiffResult
import uniffi.velotrans_core.GlossaryEntry
import uniffi.velotrans_core.HistoryEntry
import uniffi.velotrans_core.MergedBlock
import uniffi.velotrans_core.OcrBox
import uniffi.velotrans_core.ScriptAnalysis
import uniffi.velotrans_core.TranslatedBlock
import uniffi.velotrans_core.TranslationResult
import uniffi.velotrans_core.VeloEngine
import java.io.File

/**
 * Thread-safe Kotlin bridge over the UniFFI-generated Rust `VeloEngine`.
 * Uses Rust Tier-0 SQLite WAL + LRU cache (<1 ms offline hit for repeated text)
 * and Tier-1 free batched HTTP/2 pool (GTX -> Lingva -> MyMemory with circuit breaker).
 */
class NativeBridge(
    context: Context,
    private val prefs: PrefsManager
) {
    private val engine: VeloEngine

    init {
        val dbFile = File(context.noBackupFilesDir, "velotrans.db")
        engine = VeloEngine(dbFile.absolutePath)
    }

    fun analyzeTextScript(text: String): ScriptAnalysis = engine.analyzeTextScript(text)

    fun detectLanguage(text: String): String = engine.detectLanguage(text)

    fun cleanText(raw: String): String = engine.cleanText(raw)

    fun mergeOcrBoxes(boxes: List<OcrBox>): List<MergedBlock> = engine.mergeOcrBoxes(boxes)

    fun checkLiveFrameChange(grayscale9x8: ByteArray, threshold: UInt = 5u): FrameDiffResult =
        engine.checkLiveFrameChange(grayscale9x8, threshold)

    fun resetFrameDiff() = engine.resetFrameDiff()

    suspend fun translateText(
        text: String,
        srcLang: String = prefs.effectiveSourceLang(),
        dstLang: String = prefs.effectiveTargetLang(),
        saveToHistory: Boolean = true
    ): TranslationResult = withContext(Dispatchers.IO) {
        val cleaned = engine.cleanText(text)
        if (cleaned.isBlank()) {
            return@withContext TranslationResult(
                original = "",
                translated = "",
                detectedLang = srcLang,
                targetLang = dstLang,
                fromCache = false,
                provider = "noop"
            )
        }
        engine.translateText(cleaned, srcLang, dstLang, saveToHistory)
    }

    suspend fun translateMergedBlocks(
        blocks: List<MergedBlock>,
        srcLang: String = prefs.effectiveSourceLang(),
        dstLang: String = prefs.effectiveTargetLang()
    ): List<TranslatedBlock> = withContext(Dispatchers.IO) {
        if (blocks.isEmpty()) return@withContext emptyList()
        engine.translateMergedBlocks(blocks, srcLang, dstLang)
    }

    // Glossary CRUD
    suspend fun upsertGlossary(
        source: String,
        target: String,
        lang: String,
        caseSensitive: Boolean
    ): Long = withContext(Dispatchers.IO) {
        engine.upsertGlossary(source, target, lang, caseSensitive)
    }

    suspend fun listGlossary(): List<GlossaryEntry> = withContext(Dispatchers.IO) {
        engine.listGlossary()
    }

    suspend fun deleteGlossary(id: Long) = withContext(Dispatchers.IO) {
        engine.deleteGlossary(id)
    }

    // History & Cache
    suspend fun saveHistory(
        source: String,
        translated: String,
        sourceLang: String,
        targetLang: String,
        isFavorite: Boolean
    ): Long = withContext(Dispatchers.IO) {
        engine.saveHistory(source, translated, sourceLang, targetLang, isFavorite)
    }

    suspend fun listHistory(
        query: String = "",
        favoritesOnly: Boolean = false,
        limit: UInt = 150u
    ): List<HistoryEntry> = withContext(Dispatchers.IO) {
        engine.listHistory(query, favoritesOnly, limit)
    }

    suspend fun toggleFavorite(id: Long): Boolean = withContext(Dispatchers.IO) {
        engine.toggleFavorite(id)
    }

    suspend fun deleteHistory(id: Long) = withContext(Dispatchers.IO) {
        engine.deleteHistory(id)
    }

    suspend fun clearHistory(keepFavorites: Boolean = true) = withContext(Dispatchers.IO) {
        engine.clearHistory(keepFavorites)
    }

    suspend fun clearCache() = withContext(Dispatchers.IO) {
        engine.clearCache()
    }

    suspend fun getCacheStats(): CacheStats = withContext(Dispatchers.IO) {
        engine.getCacheStats()
    }
}
