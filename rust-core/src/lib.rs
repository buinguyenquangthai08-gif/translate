mod cache_db;
mod frame_diff;
mod glossary;
mod layout_merger;
mod models;
mod script_detect;
mod translator;

use std::sync::{Arc, Mutex};

use cache_db::CacheDb;
use models::{
    CacheStats, FrameDiffResult, GlossaryEntry, HistoryEntry, MergedBlock, OcrBox, ScriptAnalysis,
    TranslatedBlock, TranslationResult, VeloError,
};
use script_detect::normalize_lang_code;
use translator::FreeTranslator;

uniffi::setup_scaffolding!();

#[derive(uniffi::Object)]
pub struct VeloEngine {
    db: CacheDb,
    translator: FreeTranslator,
    runtime: tokio::runtime::Runtime,
    last_dhash: Mutex<Option<u64>>,
}

#[uniffi::export]
impl VeloEngine {
    #[uniffi::constructor]
    pub fn new(db_path: String) -> Result<Arc<Self>, VeloError> {
        let db = CacheDb::open(&db_path)?;
        let translator = FreeTranslator::new()?;

        // Ultra-lightweight Tokio runtime: max 2 worker threads, 1 MB stack each.
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_stack_size(1024 * 1024)
            .enable_all()
            .thread_name("velotrans-io")
            .build()
            .map_err(|e| VeloError::NetworkError {
                msg: format!("Failed to initialize Tokio runtime: {e}"),
            })?;

        Ok(Arc::new(Self {
            db,
            translator,
            runtime,
            last_dhash: Mutex::new(None),
        }))
    }

    /// Analyzes Unicode codepoints to detect EN/KO/ZH/JA/VI with confidence metrics.
    pub fn analyze_text_script(&self, text: String) -> ScriptAnalysis {
        script_detect::analyze_script(&text)
    }

    /// Fast language code classifier returning "en", "ko", "zh", "ja", or "vi".
    pub fn detect_language(&self, text: String) -> String {
        script_detect::detect_language(&text)
    }

    /// Spatial paragraph & vertical manga (Tategaki) block merger.
    pub fn merge_ocr_boxes(&self, boxes: Vec<OcrBox>) -> Vec<MergedBlock> {
        layout_merger::merge_ocr_boxes(&boxes)
    }

    /// Cleans OCR artifacts from raw text.
    pub fn clean_text(&self, raw: String) -> String {
        layout_merger::clean_ocr_text(&raw)
    }

    /// Stateless 64-bit dHash frame change check (expects 9x8 = 72 grayscale bytes).
    pub fn compute_dhash_and_check_change(
        &self,
        prev_hash: Option<u64>,
        grayscale_9x8: Vec<u8>,
        threshold: u32,
    ) -> Result<FrameDiffResult, VeloError> {
        frame_diff::check_frame_diff(prev_hash, &grayscale_9x8, threshold).ok_or_else(|| {
            VeloError::InvalidInput {
                msg: "Expected at least 72 grayscale bytes (9x8)".into(),
            }
        })
    }

    /// Stateful dHash frame change check for live subtitle mode.
    pub fn check_live_frame_change(
        &self,
        grayscale_9x8: Vec<u8>,
        threshold: u32,
    ) -> Result<FrameDiffResult, VeloError> {
        let mut guard = self.last_dhash.lock().map_err(|_| VeloError::InvalidInput {
            msg: "Frame diff mutex poisoned".into(),
        })?;
        let res = frame_diff::check_frame_diff(*guard, &grayscale_9x8, threshold).ok_or_else(
            || VeloError::InvalidInput {
                msg: "Expected at least 72 grayscale bytes (9x8)".into(),
            },
        )?;
        if res.changed {
            *guard = Some(res.hash);
        }
        Ok(res)
    }

    /// Resets live subtitle frame-diff baseline (e.g., when user repositions the capture frame).
    pub fn reset_frame_diff(&self) {
        if let Ok(mut guard) = self.last_dhash.lock() {
            *guard = None;
        }
    }

    /// Translates a single text with Tier 0 cache + protected glossary + Tier 1 online pool.
    pub fn translate_text(
        &self,
        text: String,
        src_lang: String,
        dst_lang: String,
        save_to_history: bool,
    ) -> Result<TranslationResult, VeloError> {
        let cleaned = layout_merger::clean_ocr_text(&text);
        if cleaned.is_empty() {
            return Err(VeloError::InvalidInput {
                msg: "Input text is empty".into(),
            });
        }

        let norm_src = normalize_lang_code(&src_lang);
        let norm_dst = normalize_lang_code(&dst_lang);
        let effective_hint = if norm_src == "auto" {
            script_detect::detect_language(&cleaned)
        } else {
            norm_src.clone()
        };

        let glossary_entries = self.db.list_glossary().unwrap_or_default();
        let protected = glossary::protect_terms(&cleaned, &glossary_entries, &effective_hint);

        // Tier 0 cache keyed on protected text so glossary target edits reflect immediately.
        if let Some(hit) = self.db.get_cached(&norm_src, &norm_dst, &protected.text) {
            let restored = glossary::restore_terms(&hit.translated_text, &protected.tokens);
            if save_to_history {
                let _ = self.db.add_history(&cleaned, &restored, &hit.detected_lang, &norm_dst, false);
            }
            return Ok(TranslationResult {
                original: cleaned,
                translated: restored,
                detected_lang: hit.detected_lang,
                target_lang: norm_dst,
                from_cache: true,
                provider: format!("cache:{}", hit.provider),
            });
        }

        let raw = self
            .runtime
            .block_on(self.translator.translate_single(&protected.text, &norm_src, &norm_dst))?;

        self.db.put_cached(
            &norm_src,
            &norm_dst,
            &protected.text,
            &raw.text,
            &raw.detected_lang,
            &raw.provider,
        );

        let restored = glossary::restore_terms(&raw.text, &protected.tokens);
        if save_to_history {
            let _ = self
                .db
                .add_history(&cleaned, &restored, &raw.detected_lang, &norm_dst, false);
        }

        Ok(TranslationResult {
            original: cleaned,
            translated: restored,
            detected_lang: raw.detected_lang,
            target_lang: norm_dst,
            from_cache: false,
            provider: raw.provider,
        })
    }

    /// Merges raw OCR boxes, checks cache, applies glossary, and batch-translates all misses in 1 round-trip.
    pub fn merge_and_translate_blocks(
        &self,
        boxes: Vec<OcrBox>,
        src_lang: String,
        dst_lang: String,
    ) -> Result<Vec<TranslatedBlock>, VeloError> {
        let merged = layout_merger::merge_ocr_boxes(&boxes);
        self.translate_merged_blocks(merged, src_lang, dst_lang)
    }

    /// Batch-translates already merged blocks in 1 HTTP round-trip per chunk with caching and glossary protection.
    pub fn translate_merged_blocks(
        &self,
        blocks: Vec<MergedBlock>,
        src_lang: String,
        dst_lang: String,
    ) -> Result<Vec<TranslatedBlock>, VeloError> {
        if blocks.is_empty() {
            return Ok(Vec::new());
        }

        let norm_src = normalize_lang_code(&src_lang);
        let norm_dst = normalize_lang_code(&dst_lang);
        let glossary_entries = self.db.list_glossary().unwrap_or_default();

        let mut results: Vec<Option<TranslatedBlock>> = vec![None; blocks.len()];
        let mut pending_indices: Vec<usize> = Vec::new();
        let mut pending_texts: Vec<String> = Vec::new();
        let mut pending_tokens: Vec<Vec<(String, String)>> = Vec::new();

        for (i, blk) in blocks.iter().enumerate() {
            let hint = if norm_src == "auto" {
                script_detect::detect_language(&blk.text)
            } else {
                norm_src.clone()
            };
            let protected = glossary::protect_terms(&blk.text, &glossary_entries, &hint);

            if let Some(hit) = self.db.get_cached(&norm_src, &norm_dst, &protected.text) {
                let restored = glossary::restore_terms(&hit.translated_text, &protected.tokens);
                results[i] = Some(TranslatedBlock {
                    id: blk.id,
                    x: blk.x,
                    y: blk.y,
                    w: blk.w,
                    h: blk.h,
                    original: blk.text.clone(),
                    translated: restored,
                    is_vertical: blk.is_vertical,
                    detected_lang: hit.detected_lang,
                    from_cache: true,
                    provider: format!("cache:{}", hit.provider),
                });
            } else {
                pending_indices.push(i);
                pending_texts.push(protected.text);
                pending_tokens.push(protected.tokens);
            }
        }

        if !pending_texts.is_empty() {
            let raw_batch = self.runtime.block_on(self.translator.translate_batch(
                &pending_texts,
                &norm_src,
                &norm_dst,
            ))?;

            for (pos, raw) in raw_batch.into_iter().enumerate() {
                let blk_idx = pending_indices[pos];
                let blk = &blocks[blk_idx];
                self.db.put_cached(
                    &norm_src,
                    &norm_dst,
                    &pending_texts[pos],
                    &raw.text,
                    &raw.detected_lang,
                    &raw.provider,
                );
                let restored = glossary::restore_terms(&raw.text, &pending_tokens[pos]);
                results[blk_idx] = Some(TranslatedBlock {
                    id: blk.id,
                    x: blk.x,
                    y: blk.y,
                    w: blk.w,
                    h: blk.h,
                    original: blk.text.clone(),
                    translated: restored,
                    is_vertical: blk.is_vertical,
                    detected_lang: raw.detected_lang,
                    from_cache: false,
                    provider: raw.provider,
                });
            }
        }

        Ok(results.into_iter().flatten().collect())
    }

    // --- Glossary CRUD ---

    pub fn upsert_glossary(
        &self,
        source_term: String,
        target_term: String,
        lang: String,
        case_sensitive: bool,
    ) -> Result<i64, VeloError> {
        self.db
            .upsert_glossary(&source_term, &target_term, &lang, case_sensitive)
    }

    pub fn list_glossary(&self) -> Result<Vec<GlossaryEntry>, VeloError> {
        self.db.list_glossary()
    }

    pub fn delete_glossary(&self, id: i64) -> Result<(), VeloError> {
        self.db.delete_glossary(id)
    }

    pub fn apply_glossary_preview(&self, text: String, src_lang: String) -> String {
        let entries = self.db.list_glossary().unwrap_or_default();
        let hint = if src_lang == "auto" {
            script_detect::detect_language(&text)
        } else {
            normalize_lang_code(&src_lang)
        };
        let protected = glossary::protect_terms(&text, &entries, &hint);
        glossary::restore_terms(&protected.text, &protected.tokens)
    }

    // --- History & Cache Management ---

    pub fn save_history(
        &self,
        source_text: String,
        translated_text: String,
        source_lang: String,
        target_lang: String,
        is_favorite: bool,
    ) -> Result<i64, VeloError> {
        self.db.add_history(
            &source_text,
            &translated_text,
            &source_lang,
            &target_lang,
            is_favorite,
        )
    }

    pub fn list_history(
        &self,
        query: String,
        favorites_only: bool,
        limit: u32,
    ) -> Result<Vec<HistoryEntry>, VeloError> {
        self.db.list_history(&query, favorites_only, limit)
    }

    pub fn toggle_favorite(&self, id: i64) -> Result<bool, VeloError> {
        self.db.toggle_favorite(id)
    }

    pub fn delete_history(&self, id: i64) -> Result<(), VeloError> {
        self.db.delete_history(id)
    }

    pub fn clear_history(&self, keep_favorites: bool) -> Result<(), VeloError> {
        self.db.clear_history(keep_favorites)
    }

    pub fn clear_cache(&self) -> Result<(), VeloError> {
        self.db.clear_cache()
    }

    pub fn get_cache_stats(&self) -> Result<CacheStats, VeloError> {
        self.db.stats()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_script_detection() {
        assert_eq!(script_detect::detect_language("안녕하세요 반갑습니다"), "ko");
        assert_eq!(script_detect::detect_language("これは日本語のテストです"), "ja");
        assert_eq!(script_detect::detect_language("你好，欢迎使用翻译工具"), "zh");
        assert_eq!(script_detect::detect_language("Hello world, press Start!"), "en");
        assert_eq!(
            script_detect::detect_language("Xin chào, đây là tiếng Việt"),
            "vi"
        );
        // Kanji + Hiragana must classify as Japanese, not Chinese
        assert_eq!(script_detect::detect_language("剣を使って戦う"), "ja");
    }

    #[test]
    fn test_layout_merger_horizontal_and_tategaki() {
        let boxes = vec![
            // Horizontal English paragraph (2 stacked lines)
            OcrBox {
                x: 100.0,
                y: 100.0,
                w: 320.0,
                h: 36.0,
                text: "Welcome to the".into(),
                angle: 0.0,
                confidence: 0.95,
            },
            OcrBox {
                x: 100.0,
                y: 142.0,
                w: 280.0,
                h: 36.0,
                text: "fantasy world!".into(),
                angle: 0.0,
                confidence: 0.95,
            },
            // Distant separate button
            OcrBox {
                x: 100.0,
                y: 600.0,
                w: 160.0,
                h: 40.0,
                text: "Start Game".into(),
                angle: 0.0,
                confidence: 0.99,
            },
            // Vertical manga speech bubble (right column then left column!)
            OcrBox {
                x: 780.0,
                y: 200.0,
                w: 44.0,
                h: 220.0,
                text: "お前は".into(),
                angle: 90.0,
                confidence: 0.92,
            },
            OcrBox {
                x: 724.0,
                y: 200.0,
                w: 44.0,
                h: 220.0,
                text: "もう死んでいる".into(),
                angle: 90.0,
                confidence: 0.92,
            },
        ];

        let merged = layout_merger::merge_ocr_boxes(&boxes);
        assert_eq!(merged.len(), 3);
        assert!(merged.iter().any(|b| b.text == "Welcome to the fantasy world!"));
        assert!(merged.iter().any(|b| b.text == "Start Game"));
        let manga = merged.iter().find(|b| b.is_vertical).expect("vertical block");
        assert_eq!(manga.text, "お前はもう死んでいる");
    }

    #[test]
    fn test_dhash_frame_diff() {
        let mut frame_a = vec![0u8; 72];
        for r in 0..8 {
            for c in 0..9 {
                frame_a[r * 9 + c] = (c * 25) as u8;
            }
        }
        let res1 = frame_diff::check_frame_diff(None, &frame_a, 4).unwrap();
        assert!(res1.changed);

        let res2 = frame_diff::check_frame_diff(Some(res1.hash), &frame_a, 4).unwrap();
        assert!(!res2.changed);
        assert_eq!(res2.distance, 0);

        let frame_b: Vec<u8> = frame_a.iter().map(|v| 255u8.saturating_sub(*v)).collect();
        let res3 = frame_diff::check_frame_diff(Some(res1.hash), &frame_b, 4).unwrap();
        assert!(res3.changed);
        assert!(res3.distance > 30);
    }

    #[test]
    fn test_glossary_protection_and_restoration() {
        let entries = vec![
            GlossaryEntry {
                id: 1,
                source_term: "Iron".into(),
                target_term: "Sắt".into(),
                lang: "en".into(),
                case_sensitive: false,
            },
            GlossaryEntry {
                id: 2,
                source_term: "Iron Sword".into(),
                target_term: "Thanh Kiếm Sắt Huyền Thoại".into(),
                lang: "en".into(),
                case_sensitive: false,
            },
            GlossaryEntry {
                id: 3,
                source_term: "hi".into(),
                target_term: "chào".into(),
                lang: "en".into(),
                case_sensitive: false,
            },
        ];

        let protected = glossary::protect_terms(
            "Equip this iron sword for high iron defense!",
            &entries,
            "en",
        );
        // Longer phrase "Iron Sword" matched first; "hi" must NOT corrupt "high"
        assert!(protected.text.contains("⟦G0⟧"));
        assert!(protected.text.contains("high"));
        assert!(protected.text.contains("⟦G1⟧"));

        // Simulate translator adding spaces around token markers
        let simulated_output = "Trang bị ⟦ G0 ⟧ này để tăng phòng thủ ⟦g1⟧ cao!";
        let restored = glossary::restore_terms(simulated_output, &protected.tokens);
        assert_eq!(
            restored,
            "Trang bị Thanh Kiếm Sắt Huyền Thoại này để tăng phòng thủ Sắt cao!"
        );
    }

    #[test]
    fn test_batch_delimiter_parsing() {
        let raw = "⟪0⟫ Xin chào thế giới\n⟪ 1 ⟫ Bắt đầu trò chơi\n⟪2⟫ Cài đặt";
        let slots = translator::parse_batch_response(raw, 3);
        assert_eq!(slots[0].as_deref(), Some("Xin chào thế giới"));
        assert_eq!(slots[1].as_deref(), Some("Bắt đầu trò chơi"));
        assert_eq!(slots[2].as_deref(), Some("Cài đặt"));
    }

    #[test]
    fn test_cache_db_roundtrip() {
        let db = CacheDb::open(":memory:").unwrap();
        assert!(db.get_cached("en", "vi", "Play").is_none());
        db.put_cached("en", "vi", "Play", "Chơi", "en", "gtx");
        let hit = db.get_cached("en", "vi", "Play").unwrap();
        assert_eq!(hit.translated_text, "Chơi");

        let g_id = db.upsert_glossary("HP", "Máu", "en", true).unwrap();
        assert_eq!(db.list_glossary().unwrap().len(), 1);
        db.delete_glossary(g_id).unwrap();
        assert!(db.list_glossary().unwrap().is_empty());

        let h_id = db.add_history("Start", "Bắt đầu", "en", "vi", false).unwrap();
        assert!(db.toggle_favorite(h_id).unwrap());
        assert_eq!(db.list_history("Bắt", true, 20).unwrap().len(), 1);
        db.clear_history(true).unwrap();
        assert_eq!(db.list_history("", false, 20).unwrap().len(), 1);
        db.delete_history(h_id).unwrap();
        assert_eq!(db.stats().unwrap().history_entries, 0);
    }
}
