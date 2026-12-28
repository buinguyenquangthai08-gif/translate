use crate::models::{CacheStats, GlossaryEntry, HistoryEntry, VeloError};
use lru::LruCache;
use rusqlite::{params, Connection, OptionalExtension};
use std::num::NonZeroUsize;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};
use xxhash_rust::xxh3::xxh3_64;

const LRU_CAPACITY: usize = 512;
const MAX_CACHE_ROWS: i64 = 5_000;
const MAX_NON_FAVORITE_HISTORY: i64 = 500;

#[derive(Debug, Clone)]
pub struct CachedTranslation {
    pub translated_text: String,
    pub detected_lang: String,
    pub provider: String,
}

pub struct CacheDb {
    conn: Mutex<Connection>,
    lru: Mutex<LruCache<String, CachedTranslation>>,
    glossary_cache: Mutex<Option<Vec<GlossaryEntry>>>,
}

fn now_epoch_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

pub fn make_cache_key(src_lang: &str, dst_lang: &str, normalized_text: &str) -> String {
    let mut buf = String::with_capacity(src_lang.len() + dst_lang.len() + normalized_text.len() + 2);
    buf.push_str(&src_lang.to_ascii_lowercase());
    buf.push('\0');
    buf.push_str(&dst_lang.to_ascii_lowercase());
    buf.push('\0');
    buf.push_str(normalized_text.trim());
    let hash = xxh3_64(buf.as_bytes());
    format!("{hash:016x}")
}

fn db_err(e: rusqlite::Error) -> VeloError {
    VeloError::DbError { msg: e.to_string() }
}

impl CacheDb {
    pub fn open(db_path: &str) -> Result<Self, VeloError> {
        let conn = if db_path == ":memory:" {
            Connection::open_in_memory().map_err(db_err)?
        } else {
            if let Some(parent) = std::path::Path::new(db_path).parent() {
                if !parent.as_os_str().is_empty() {
                    std::fs::create_dir_all(parent).map_err(|e| VeloError::DbError {
                        msg: format!("Failed to create DB directory: {e}"),
                    })?;
                }
            }
            Connection::open(db_path).map_err(db_err)?
        };

        // Low-memory WAL configuration tuned for <45 MB idle RAM budget.
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA synchronous = NORMAL;
             PRAGMA temp_store = MEMORY;
             PRAGMA cache_size = -2000;
             PRAGMA busy_timeout = 3000;

             CREATE TABLE IF NOT EXISTS translation_cache (
                 cache_key TEXT PRIMARY KEY,
                 src_lang TEXT NOT NULL,
                 dst_lang TEXT NOT NULL,
                 source_text TEXT NOT NULL,
                 translated_text TEXT NOT NULL,
                 detected_lang TEXT NOT NULL,
                 provider TEXT NOT NULL,
                 updated_at INTEGER NOT NULL
             );

             CREATE INDEX IF NOT EXISTS idx_cache_updated ON translation_cache(updated_at);

             CREATE TABLE IF NOT EXISTS history (
                 id INTEGER PRIMARY KEY AUTOINCREMENT,
                 source_text TEXT NOT NULL,
                 translated_text TEXT NOT NULL,
                 source_lang TEXT NOT NULL,
                 target_lang TEXT NOT NULL,
                 is_favorite INTEGER NOT NULL DEFAULT 0,
                 created_at INTEGER NOT NULL
             );

             CREATE INDEX IF NOT EXISTS idx_history_created ON history(created_at DESC);

             CREATE TABLE IF NOT EXISTS glossary (
                 id INTEGER PRIMARY KEY AUTOINCREMENT,
                 source_term TEXT NOT NULL,
                 target_term TEXT NOT NULL,
                 lang TEXT NOT NULL DEFAULT 'all',
                 case_sensitive INTEGER NOT NULL DEFAULT 0,
                 UNIQUE(source_term, lang)
             );",
        )
        .map_err(db_err)?;

        let cap = NonZeroUsize::new(LRU_CAPACITY).expect("nonzero LRU capacity");
        Ok(Self {
            conn: Mutex::new(conn),
            lru: Mutex::new(LruCache::new(cap)),
            glossary_cache: Mutex::new(None),
        })
    }

    pub fn get_cached(&self, src_lang: &str, dst_lang: &str, text: &str) -> Option<CachedTranslation> {
        let key = make_cache_key(src_lang, dst_lang, text);

        // Fast path: in-memory LRU
        if let Ok(mut lru) = self.lru.lock() {
            if let Some(hit) = lru.get(&key) {
                return Some(hit.clone());
            }
        }

        // Tier 0 SQLite hit
        let conn = self.conn.lock().ok()?;
        let row: Option<(String, String, String)> = conn
            .query_row(
                "SELECT translated_text, detected_lang, provider FROM translation_cache WHERE cache_key = ?1",
                params![key],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()
            .ok()?;

        if let Some((translated_text, detected_lang, provider)) = row {
            let _ = conn.execute(
                "UPDATE translation_cache SET updated_at = ?1 WHERE cache_key = ?2",
                params![now_epoch_secs(), key],
            );
            let cached = CachedTranslation {
                translated_text,
                detected_lang,
                provider,
            };
            if let Ok(mut lru) = self.lru.lock() {
                lru.put(key, cached.clone());
            }
            return Some(cached);
        }
        None
    }

    pub fn put_cached(
        &self,
        src_lang: &str,
        dst_lang: &str,
        source_text: &str,
        translated_text: &str,
        detected_lang: &str,
        provider: &str,
    ) {
        let trimmed = source_text.trim();
        if trimmed.is_empty() || translated_text.trim().is_empty() {
            return;
        }
        let key = make_cache_key(src_lang, dst_lang, trimmed);
        let cached = CachedTranslation {
            translated_text: translated_text.to_string(),
            detected_lang: detected_lang.to_string(),
            provider: provider.to_string(),
        };

        if let Ok(mut lru) = self.lru.lock() {
            lru.put(key.clone(), cached);
        }

        if let Ok(conn) = self.conn.lock() {
            let _ = conn.execute(
                "INSERT INTO translation_cache (cache_key, src_lang, dst_lang, source_text, translated_text, detected_lang, provider, updated_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
                 ON CONFLICT(cache_key) DO UPDATE SET
                   translated_text = excluded.translated_text,
                   detected_lang = excluded.detected_lang,
                   provider = excluded.provider,
                   updated_at = excluded.updated_at",
                params![
                    key,
                    src_lang,
                    dst_lang,
                    trimmed,
                    translated_text,
                    detected_lang,
                    provider,
                    now_epoch_secs()
                ],
            );

            // Periodically prune excess rows to stay tiny
            let count: i64 = conn
                .query_row("SELECT COUNT(*) FROM translation_cache", [], |r| r.get(0))
                .unwrap_or(0);
            if count > MAX_CACHE_ROWS + 250 {
                let delete_count = count - MAX_CACHE_ROWS;
                let _ = conn.execute(
                    "DELETE FROM translation_cache WHERE cache_key IN (
                        SELECT cache_key FROM translation_cache ORDER BY updated_at ASC LIMIT ?1
                    )",
                    params![delete_count],
                );
            }
        }
    }

    pub fn clear_cache(&self) -> Result<(), VeloError> {
        if let Ok(mut lru) = self.lru.lock() {
            lru.clear();
        }
        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;
        conn.execute("DELETE FROM translation_cache", []).map_err(db_err)?;
        Ok(())
    }

    // --- History & Favorites ---

    pub fn add_history(
        &self,
        source_text: &str,
        translated_text: &str,
        source_lang: &str,
        target_lang: &str,
        is_favorite: bool,
    ) -> Result<i64, VeloError> {
        let src = source_text.trim();
        let dst = translated_text.trim();
        if src.is_empty() || dst.is_empty() {
            return Err(VeloError::InvalidInput {
                msg: "Empty text cannot be saved to history".into(),
            });
        }
        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;

        // Deduplicate immediately repeated entry
        let existing: Option<(i64, i64)> = conn
            .query_row(
                "SELECT id, is_favorite FROM history WHERE source_text = ?1 AND target_lang = ?2 ORDER BY created_at DESC LIMIT 1",
                params![src, target_lang],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(db_err)?;

        let ts = now_epoch_secs();
        let id = if let Some((existing_id, existing_fav)) = existing {
            let fav = if is_favorite { 1 } else { existing_fav };
            conn.execute(
                "UPDATE history SET translated_text = ?1, source_lang = ?2, is_favorite = ?3, created_at = ?4 WHERE id = ?5",
                params![dst, source_lang, fav, ts, existing_id],
            )
            .map_err(db_err)?;
            existing_id
        } else {
            conn.execute(
                "INSERT INTO history (source_text, translated_text, source_lang, target_lang, is_favorite, created_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                params![src, dst, source_lang, target_lang, if is_favorite { 1 } else { 0 }, ts],
            )
            .map_err(db_err)?;
            conn.last_insert_rowid()
        };

        let non_fav_count: i64 = conn
            .query_row("SELECT COUNT(*) FROM history WHERE is_favorite = 0", [], |r| r.get(0))
            .unwrap_or(0);
        if non_fav_count > MAX_NON_FAVORITE_HISTORY + 50 {
            let del = non_fav_count - MAX_NON_FAVORITE_HISTORY;
            let _ = conn.execute(
                "DELETE FROM history WHERE id IN (
                    SELECT id FROM history WHERE is_favorite = 0 ORDER BY created_at ASC LIMIT ?1
                )",
                params![del],
            );
        }

        Ok(id)
    }

    pub fn list_history(
        &self,
        query: &str,
        favorites_only: bool,
        limit: u32,
    ) -> Result<Vec<HistoryEntry>, VeloError> {
        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;
        let lim = limit.clamp(1, 500) as i64;
        let q = query.trim();

        let map_row = |r: &rusqlite::Row| -> rusqlite::Result<HistoryEntry> {
            Ok(HistoryEntry {
                id: r.get(0)?,
                source_text: r.get(1)?,
                translated_text: r.get(2)?,
                source_lang: r.get(3)?,
                target_lang: r.get(4)?,
                is_favorite: r.get::<_, i64>(5)? != 0,
                created_at: r.get(6)?,
            })
        };

        let mut results = Vec::new();
        if q.is_empty() {
            let sql = if favorites_only {
                "SELECT id, source_text, translated_text, source_lang, target_lang, is_favorite, created_at
                 FROM history WHERE is_favorite = 1 ORDER BY created_at DESC LIMIT ?1"
            } else {
                "SELECT id, source_text, translated_text, source_lang, target_lang, is_favorite, created_at
                 FROM history ORDER BY created_at DESC LIMIT ?1"
            };
            let mut stmt = conn.prepare(sql).map_err(db_err)?;
            let rows = stmt.query_map(params![lim], map_row).map_err(db_err)?;
            for item in rows {
                results.push(item.map_err(db_err)?);
            }
        } else {
            let pattern = format!("%{q}%");
            let sql = if favorites_only {
                "SELECT id, source_text, translated_text, source_lang, target_lang, is_favorite, created_at
                 FROM history
                 WHERE is_favorite = 1 AND (source_text LIKE ?1 OR translated_text LIKE ?1)
                 ORDER BY created_at DESC LIMIT ?2"
            } else {
                "SELECT id, source_text, translated_text, source_lang, target_lang, is_favorite, created_at
                 FROM history
                 WHERE source_text LIKE ?1 OR translated_text LIKE ?1
                 ORDER BY created_at DESC LIMIT ?2"
            };
            let mut stmt = conn.prepare(sql).map_err(db_err)?;
            let rows = stmt.query_map(params![pattern, lim], map_row).map_err(db_err)?;
            for item in rows {
                results.push(item.map_err(db_err)?);
            }
        }

        Ok(results)
    }

    pub fn toggle_favorite(&self, id: i64) -> Result<bool, VeloError> {
        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;
        let current: Option<i64> = conn
            .query_row("SELECT is_favorite FROM history WHERE id = ?1", params![id], |r| r.get(0))
            .optional()
            .map_err(db_err)?;
        let Some(cur) = current else {
            return Err(VeloError::InvalidInput {
                msg: format!("History id {id} not found"),
            });
        };
        let next = if cur == 0 { 1 } else { 0 };
        conn.execute("UPDATE history SET is_favorite = ?1 WHERE id = ?2", params![next, id])
            .map_err(db_err)?;
        Ok(next != 0)
    }

    pub fn delete_history(&self, id: i64) -> Result<(), VeloError> {
        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;
        conn.execute("DELETE FROM history WHERE id = ?1", params![id])
            .map_err(db_err)?;
        Ok(())
    }

    pub fn clear_history(&self, keep_favorites: bool) -> Result<(), VeloError> {
        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;
        if keep_favorites {
            conn.execute("DELETE FROM history WHERE is_favorite = 0", [])
                .map_err(db_err)?;
        } else {
            conn.execute("DELETE FROM history", []).map_err(db_err)?;
        }
        Ok(())
    }

    // --- Glossary ---

    pub fn upsert_glossary(
        &self,
        source_term: &str,
        target_term: &str,
        lang: &str,
        case_sensitive: bool,
    ) -> Result<i64, VeloError> {
        let src = source_term.trim();
        let dst = target_term.trim();
        if src.is_empty() || dst.is_empty() {
            return Err(VeloError::InvalidInput {
                msg: "Source and target glossary terms cannot be empty".into(),
            });
        }
        let norm_lang = if lang.trim().is_empty() {
            "all".to_string()
        } else {
            lang.trim().to_ascii_lowercase()
        };

        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;
        conn.execute(
            "INSERT INTO glossary (source_term, target_term, lang, case_sensitive)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(source_term, lang) DO UPDATE SET
               target_term = excluded.target_term,
               case_sensitive = excluded.case_sensitive",
            params![src, dst, norm_lang, if case_sensitive { 1 } else { 0 }],
        )
        .map_err(db_err)?;

        let id: i64 = conn
            .query_row(
                "SELECT id FROM glossary WHERE source_term = ?1 AND lang = ?2",
                params![src, norm_lang],
                |r| r.get(0),
            )
            .map_err(db_err)?;

        if let Ok(mut cache) = self.glossary_cache.lock() {
            *cache = None;
        }
        Ok(id)
    }

    pub fn list_glossary(&self) -> Result<Vec<GlossaryEntry>, VeloError> {
        if let Ok(cache) = self.glossary_cache.lock() {
            if let Some(entries) = cache.as_ref() {
                return Ok(entries.clone());
            }
        }

        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;
        let mut stmt = conn
            .prepare(
                "SELECT id, source_term, target_term, lang, case_sensitive
                 FROM glossary
                 ORDER BY LENGTH(source_term) DESC, source_term ASC",
            )
            .map_err(db_err)?;

        let rows = stmt
            .query_map([], |r| {
                Ok(GlossaryEntry {
                    id: r.get(0)?,
                    source_term: r.get(1)?,
                    target_term: r.get(2)?,
                    lang: r.get(3)?,
                    case_sensitive: r.get::<_, i64>(4)? != 0,
                })
            })
            .map_err(db_err)?;

        let mut list = Vec::new();
        for row in rows {
            list.push(row.map_err(db_err)?);
        }

        if let Ok(mut cache) = self.glossary_cache.lock() {
            *cache = Some(list.clone());
        }
        Ok(list)
    }

    pub fn delete_glossary(&self, id: i64) -> Result<(), VeloError> {
        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;
        conn.execute("DELETE FROM glossary WHERE id = ?1", params![id])
            .map_err(db_err)?;
        if let Ok(mut cache) = self.glossary_cache.lock() {
            *cache = None;
        }
        Ok(())
    }

    pub fn stats(&self) -> Result<CacheStats, VeloError> {
        let conn = self.conn.lock().map_err(|_| VeloError::DbError {
            msg: "DB mutex poisoned".into(),
        })?;
        let cache_entries: i64 = conn
            .query_row("SELECT COUNT(*) FROM translation_cache", [], |r| r.get(0))
            .unwrap_or(0);
        let history_entries: i64 = conn
            .query_row("SELECT COUNT(*) FROM history", [], |r| r.get(0))
            .unwrap_or(0);
        let favorite_entries: i64 = conn
            .query_row("SELECT COUNT(*) FROM history WHERE is_favorite = 1", [], |r| r.get(0))
            .unwrap_or(0);
        let glossary_entries: i64 = conn
            .query_row("SELECT COUNT(*) FROM glossary", [], |r| r.get(0))
            .unwrap_or(0);
        let lru_entries = self.lru.lock().map(|l| l.len() as u64).unwrap_or(0);

        Ok(CacheStats {
            cache_entries: cache_entries.max(0) as u64,
            history_entries: history_entries.max(0) as u64,
            favorite_entries: favorite_entries.max(0) as u64,
            glossary_entries: glossary_entries.max(0) as u64,
            lru_entries,
        })
    }
}
