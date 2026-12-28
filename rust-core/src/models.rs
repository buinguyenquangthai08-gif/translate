use thiserror::Error;

#[derive(Debug, Error, uniffi::Error)]
pub enum VeloError {
    #[error("Database error: {msg}")]
    DbError { msg: String },
    #[error("Network error: {msg}")]
    NetworkError { msg: String },
    #[error("Parse error: {msg}")]
    ParseError { msg: String },
    #[error("Invalid input: {msg}")]
    InvalidInput { msg: String },
    #[error("Rate limited by upstream providers: {msg}")]
    RateLimited { msg: String },
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct OcrBox {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
    pub text: String,
    pub angle: f32,
    pub confidence: f32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MergedBlock {
    pub id: u32,
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
    pub text: String,
    pub is_vertical: bool,
    pub line_count: u32,
    pub avg_line_height: f32,
    pub angle: f32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TranslatedBlock {
    pub id: u32,
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
    pub original: String,
    pub translated: String,
    pub is_vertical: bool,
    pub detected_lang: String,
    pub from_cache: bool,
    pub provider: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TranslationResult {
    pub original: String,
    pub translated: String,
    pub detected_lang: String,
    pub target_lang: String,
    pub from_cache: bool,
    pub provider: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct GlossaryEntry {
    pub id: i64,
    pub source_term: String,
    pub target_term: String,
    pub lang: String,
    pub case_sensitive: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct HistoryEntry {
    pub id: i64,
    pub source_text: String,
    pub translated_text: String,
    pub source_lang: String,
    pub target_lang: String,
    pub is_favorite: bool,
    pub created_at: i64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FrameDiffResult {
    pub hash: u64,
    pub distance: u32,
    pub changed: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct CacheStats {
    pub cache_entries: u64,
    pub history_entries: u64,
    pub favorite_entries: u64,
    pub glossary_entries: u64,
    pub lru_entries: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ScriptAnalysis {
    pub detected_lang: String,
    pub confidence: f32,
    pub hangul_count: u32,
    pub kana_count: u32,
    pub han_count: u32,
    pub latin_count: u32,
}
