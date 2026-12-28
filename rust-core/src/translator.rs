use crate::models::VeloError;
use crate::script_detect::{detect_language, normalize_lang_code};
use regex::Regex;
use reqwest::Client;
use serde_json::Value;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

const USER_AGENT: &str =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";

const MAX_BATCH_CHARS: usize = 2_400;
const MAX_BATCH_ITEMS: usize = 28;
const CIRCUIT_FAILURE_THRESHOLD: u32 = 3;
const CIRCUIT_COOLDOWN_SECS: u64 = 60;

const LINGVA_INSTANCES: &[&str] = &[
    "https://lingva.ml",
    "https://lingva.lunar.icu",
    "https://translate.plausibility.cloud",
];

#[derive(Debug, Clone)]
pub struct RawTranslation {
    pub text: String,
    pub detected_lang: String,
    pub provider: String,
}

#[derive(Debug, Default)]
struct CircuitState {
    consecutive_failures: u32,
    open_until: Option<Instant>,
}

impl CircuitState {
    fn is_open(&self) -> bool {
        match self.open_until {
            Some(until) => Instant::now() < until,
            None => false,
        }
    }

    fn record_success(&mut self) {
        self.consecutive_failures = 0;
        self.open_until = None;
    }

    fn record_failure(&mut self, rate_limited: bool) {
        self.consecutive_failures = self.consecutive_failures.saturating_add(1);
        if rate_limited || self.consecutive_failures >= CIRCUIT_FAILURE_THRESHOLD {
            self.open_until = Some(Instant::now() + Duration::from_secs(CIRCUIT_COOLDOWN_SECS));
        }
    }
}

#[derive(Debug, Default)]
struct Breakers {
    gtx: CircuitState,
    lingva: CircuitState,
    mymemory: CircuitState,
}

pub struct FreeTranslator {
    client: Client,
    breakers: Mutex<Breakers>,
}

fn batch_marker_regex() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        // Resilient to translators injecting spaces around the index delimiter.
        Regex::new(r"⟪\s*(\d+)\s*⟫").expect("valid static batch regex")
    })
}

/// RFC 3986 percent-encoder for UTF-8 strings (zero external crate overhead).
pub fn percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 3 / 2);
    for &b in input.as_bytes() {
        let is_unreserved = b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~');
        if is_unreserved {
            out.push(b as char);
        } else {
            const HEX: &[u8; 16] = b"0123456789ABCDEF";
            out.push('%');
            out.push(HEX[(b >> 4) as usize] as char);
            out.push(HEX[(b & 0x0F) as usize] as char);
        }
    }
    out
}

/// Parses delimited batch output back into exact per-index translations.
pub fn parse_batch_response(combined: &str, expected_count: usize) -> Vec<Option<String>> {
    let mut slots: Vec<Option<String>> = vec![None; expected_count];
    if expected_count == 0 {
        return slots;
    }

    let re = batch_marker_regex();
    let matches: Vec<(usize, usize, usize)> = re
        .captures_iter(combined)
        .filter_map(|cap| {
            let full = cap.get(0)?;
            let idx = cap.get(1)?.as_str().parse::<usize>().ok()?;
            Some((full.start(), full.end(), idx))
        })
        .collect();

    if matches.is_empty() {
        if expected_count == 1 && !combined.trim().is_empty() {
            slots[0] = Some(combined.trim().to_string());
        }
        return slots;
    }

    for (pos, &(_, content_start, idx)) in matches.iter().enumerate() {
        if idx >= expected_count {
            continue;
        }
        let content_end = if pos + 1 < matches.len() {
            matches[pos + 1].0
        } else {
            combined.len()
        };
        if content_start <= content_end && content_end <= combined.len() {
            let piece = combined[content_start..content_end].trim();
            if !piece.is_empty() {
                slots[idx] = Some(piece.to_string());
            }
        }
    }

    slots
}

impl FreeTranslator {
    pub fn new() -> Result<Self, VeloError> {
        let client = Client::builder()
            .user_agent(USER_AGENT)
            .timeout(Duration::from_secs(9))
            .connect_timeout(Duration::from_secs(4))
            .pool_idle_timeout(Duration::from_secs(30))
            .pool_max_idle_per_host(2)
            .build()
            .map_err(|e| VeloError::NetworkError {
                msg: format!("Failed to build HTTP client: {e}"),
            })?;

        Ok(Self {
            client,
            breakers: Mutex::new(Breakers::default()),
        })
    }

    /// Translates a batch of texts using 1 round-trip per chunk with automatic provider failover.
    pub async fn translate_batch(
        &self,
        texts: &[String],
        src_lang: &str,
        dst_lang: &str,
    ) -> Result<Vec<RawTranslation>, VeloError> {
        if texts.is_empty() {
            return Ok(Vec::new());
        }

        let norm_src = normalize_lang_code(src_lang);
        let norm_dst = normalize_lang_code(dst_lang);
        let mut results: Vec<Option<RawTranslation>> = vec![None; texts.len()];

        // Split into bounded chunks so HTTP requests stay fast and never overflow size limits.
        let mut start = 0usize;
        while start < texts.len() {
            let mut end = start;
            let mut char_budget = 0usize;
            while end < texts.len() && (end - start) < MAX_BATCH_ITEMS {
                let len = texts[end].chars().count() + 10;
                if end > start && char_budget + len > MAX_BATCH_CHARS {
                    break;
                }
                char_budget += len;
                end += 1;
            }

            let slice = &texts[start..end];
            if slice.len() == 1 {
                let single = self.translate_single(&slice[0], &norm_src, &norm_dst).await?;
                results[start] = Some(single);
            } else {
                let mut payload = String::with_capacity(char_budget + slice.len() * 8);
                for (local_idx, item) in slice.iter().enumerate() {
                    if local_idx > 0 {
                        payload.push('\n');
                    }
                    payload.push('⟪');
                    payload.push_str(&local_idx.to_string());
                    payload.push('⟫');
                    payload.push(' ');
                    payload.push_str(item.trim());
                }

                let batch_raw = self.translate_single(&payload, &norm_src, &norm_dst).await?;
                let parsed = parse_batch_response(&batch_raw.text, slice.len());

                for (local_idx, slot) in parsed.into_iter().enumerate() {
                    let global_idx = start + local_idx;
                    if let Some(translated_text) = slot {
                        let det = if norm_src == "auto" {
                            detect_language(&slice[local_idx])
                        } else {
                            batch_raw.detected_lang.clone()
                        };
                        results[global_idx] = Some(RawTranslation {
                            text: translated_text,
                            detected_lang: det,
                            provider: batch_raw.provider.clone(),
                        });
                    } else {
                        // Fallback for any single block whose marker was altered/dropped by upstream.
                        let fallback = self
                            .translate_single(&slice[local_idx], &norm_src, &norm_dst)
                            .await?;
                        results[global_idx] = Some(fallback);
                    }
                }
            }

            start = end;
        }

        let mut finalized = Vec::with_capacity(texts.len());
        for (i, item) in results.into_iter().enumerate() {
            match item {
                Some(t) => finalized.push(t),
                None => finalized.push(RawTranslation {
                    text: texts[i].clone(),
                    detected_lang: detect_language(&texts[i]),
                    provider: "fallback".to_string(),
                }),
            }
        }
        Ok(finalized)
    }

    pub async fn translate_single(
        &self,
        text: &str,
        src_lang: &str,
        dst_lang: &str,
    ) -> Result<RawTranslation, VeloError> {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return Ok(RawTranslation {
                text: String::new(),
                detected_lang: if src_lang == "auto" {
                    "en".to_string()
                } else {
                    src_lang.to_string()
                },
                provider: "noop".to_string(),
            });
        }

        let norm_src = normalize_lang_code(src_lang);
        let norm_dst = normalize_lang_code(dst_lang);
        let mut last_err: Option<VeloError> = None;
        let mut saw_rate_limit = false;

        // Provider 1: Google Translate GTX (fast, free, supports batching & auto-detect)
        let try_gtx = !self
            .breakers
            .lock()
            .map(|b| b.gtx.is_open())
            .unwrap_or(false);
        if try_gtx {
            match self.call_gtx_with_backoff(trimmed, &norm_src, &norm_dst).await {
                Ok(res) => {
                    if let Ok(mut b) = self.breakers.lock() {
                        b.gtx.record_success();
                    }
                    return Ok(res);
                }
                Err(e) => {
                    let rl = matches!(e, VeloError::RateLimited { .. });
                    saw_rate_limit |= rl;
                    if let Ok(mut b) = self.breakers.lock() {
                        b.gtx.record_failure(rl);
                    }
                    last_err = Some(e);
                }
            }
        }

        // Provider 2: Lingva public pool
        let try_lingva = !self
            .breakers
            .lock()
            .map(|b| b.lingva.is_open())
            .unwrap_or(false);
        if try_lingva {
            match self.call_lingva_pool(trimmed, &norm_src, &norm_dst).await {
                Ok(res) => {
                    if let Ok(mut b) = self.breakers.lock() {
                        b.lingva.record_success();
                    }
                    return Ok(res);
                }
                Err(e) => {
                    let rl = matches!(e, VeloError::RateLimited { .. });
                    saw_rate_limit |= rl;
                    if let Ok(mut b) = self.breakers.lock() {
                        b.lingva.record_failure(rl);
                    }
                    last_err = Some(e);
                }
            }
        }

        // Provider 3: MyMemory fallback
        let try_mm = !self
            .breakers
            .lock()
            .map(|b| b.mymemory.is_open())
            .unwrap_or(false);
        if try_mm {
            match self.call_mymemory(trimmed, &norm_src, &norm_dst).await {
                Ok(res) => {
                    if let Ok(mut b) = self.breakers.lock() {
                        b.mymemory.record_success();
                    }
                    return Ok(res);
                }
                Err(e) => {
                    let rl = matches!(e, VeloError::RateLimited { .. });
                    saw_rate_limit |= rl;
                    if let Ok(mut b) = self.breakers.lock() {
                        b.mymemory.record_failure(rl);
                    }
                    last_err = Some(e);
                }
            }
        }

        if let Some(err) = last_err {
            Err(err)
        } else if saw_rate_limit {
            Err(VeloError::RateLimited {
                msg: "All translation providers are temporarily rate-limited".into(),
            })
        } else {
            Err(VeloError::NetworkError {
                msg: "All translation provider circuit breakers are temporarily open".into(),
            })
        }
    }

    async fn call_gtx_with_backoff(
        &self,
        text: &str,
        src: &str,
        dst: &str,
    ) -> Result<RawTranslation, VeloError> {
        let mut delay_ms = 220u64;
        let mut last_err = VeloError::NetworkError {
            msg: "GTX request failed".into(),
        };

        for attempt in 0..2 {
            match self.call_gtx_once(text, src, dst).await {
                Ok(res) => return Ok(res),
                Err(err) => {
                    if matches!(err, VeloError::RateLimited { .. }) {
                        // Don't hammer a rate-limited endpoint; immediately failover to next provider.
                        return Err(err);
                    }
                    last_err = err;
                    if attempt == 0 {
                        tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                        delay_ms *= 2;
                    }
                }
            }
        }
        Err(last_err)
    }

    async fn call_gtx_once(
        &self,
        text: &str,
        src: &str,
        dst: &str,
    ) -> Result<RawTranslation, VeloError> {
        let gtx_src = if src == "auto" { "auto" } else { src };
        let url = format!(
            "https://translate.googleapis.com/translate_a/single?client=gtx&sl={}&tl={}&dt=t&ie=UTF-8&oe=UTF-8",
            percent_encode(gtx_src),
            percent_encode(dst),
        );
        let body = format!("q={}", percent_encode(text));

        let resp = self
            .client
            .post(&url)
            .header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
            .header("Accept", "application/json")
            .body(body)
            .send()
            .await
            .map_err(|e| VeloError::NetworkError {
                msg: format!("GTX connect failed: {e}"),
            })?;

        let status = resp.status().as_u16();
        if status == 429 || status == 503 {
            return Err(VeloError::RateLimited {
                msg: format!("GTX HTTP {status}"),
            });
        }
        if !resp.status().is_success() {
            return Err(VeloError::NetworkError {
                msg: format!("GTX HTTP {status}"),
            });
        }

        let json: Value = resp.json().await.map_err(|e| VeloError::ParseError {
            msg: format!("GTX JSON decode error: {e}"),
        })?;

        let mut translated = String::new();
        if let Some(sentences) = json.get(0).and_then(|v| v.as_array()) {
            for seg in sentences {
                if let Some(piece) = seg.get(0).and_then(|v| v.as_str()) {
                    translated.push_str(piece);
                }
            }
        }

        if translated.trim().is_empty() {
            return Err(VeloError::ParseError {
                msg: "GTX returned empty translation".into(),
            });
        }

        let detected_lang = json
            .get(2)
            .and_then(|v| v.as_str())
            .map(normalize_lang_code)
            .unwrap_or_else(|| {
                if src == "auto" {
                    detect_language(text)
                } else {
                    src.to_string()
                }
            });

        Ok(RawTranslation {
            text: translated,
            detected_lang,
            provider: "gtx".to_string(),
        })
    }

    async fn call_lingva_pool(
        &self,
        text: &str,
        src: &str,
        dst: &str,
    ) -> Result<RawTranslation, VeloError> {
        let l_src = match src {
            "zh-CN" => "zh",
            "zh-TW" => "zh_HANT",
            other => other,
        };
        let l_dst = match dst {
            "zh-CN" => "zh",
            "zh-TW" => "zh_HANT",
            other => other,
        };
        let encoded = percent_encode(text);
        let mut last_err = VeloError::NetworkError {
            msg: "Lingva pool exhausted".into(),
        };

        for base in LINGVA_INSTANCES {
            let url = format!("{base}/api/v1/{l_src}/{l_dst}/{encoded}");
            let resp = match self
                .client
                .get(&url)
                .header("Accept", "application/json")
                .send()
                .await
            {
                Ok(r) => r,
                Err(e) => {
                    last_err = VeloError::NetworkError {
                        msg: format!("Lingva {base}: {e}"),
                    };
                    continue;
                }
            };

            let status = resp.status().as_u16();
            if status == 429 {
                last_err = VeloError::RateLimited {
                    msg: format!("Lingva HTTP 429 ({base})"),
                };
                continue;
            }
            if !resp.status().is_success() {
                last_err = VeloError::NetworkError {
                    msg: format!("Lingva HTTP {status} ({base})"),
                };
                continue;
            }

            if let Ok(json) = resp.json::<Value>().await {
                if let Some(t) = json.get("translation").and_then(|v| v.as_str()) {
                    if !t.trim().is_empty() {
                        let det = json
                            .get("info")
                            .and_then(|i| i.get("detectedSource"))
                            .and_then(|d| d.as_str())
                            .map(normalize_lang_code)
                            .unwrap_or_else(|| {
                                if src == "auto" {
                                    detect_language(text)
                                } else {
                                    src.to_string()
                                }
                            });
                        return Ok(RawTranslation {
                            text: t.to_string(),
                            detected_lang: det,
                            provider: "lingva".to_string(),
                        });
                    }
                }
            }
        }
        Err(last_err)
    }

    async fn call_mymemory(
        &self,
        text: &str,
        src: &str,
        dst: &str,
    ) -> Result<RawTranslation, VeloError> {
        let effective_src = if src == "auto" {
            detect_language(text)
        } else {
            src.to_string()
        };
        let mm_src = if effective_src.starts_with("zh") {
            "zh-CN"
        } else {
            effective_src.as_str()
        };
        let pair = format!("{mm_src}|{dst}");
        let url = format!(
            "https://api.mymemory.translated.net/get?q={}&langpair={}",
            percent_encode(text),
            percent_encode(&pair)
        );

        let resp = self
            .client
            .get(&url)
            .header("Accept", "application/json")
            .send()
            .await
            .map_err(|e| VeloError::NetworkError {
                msg: format!("MyMemory failed: {e}"),
            })?;

        let status = resp.status().as_u16();
        if status == 429 {
            return Err(VeloError::RateLimited {
                msg: "MyMemory HTTP 429".into(),
            });
        }
        if !resp.status().is_success() {
            return Err(VeloError::NetworkError {
                msg: format!("MyMemory HTTP {status}"),
            });
        }

        let json: Value = resp.json().await.map_err(|e| VeloError::ParseError {
            msg: format!("MyMemory JSON error: {e}"),
        })?;

        let response_status = json
            .get("responseStatus")
            .and_then(|v| v.as_i64())
            .unwrap_or(200);
        if response_status == 429 {
            return Err(VeloError::RateLimited {
                msg: "MyMemory daily quota reached".into(),
            });
        }

        let translated = json
            .get("responseData")
            .and_then(|rd| rd.get("translatedText"))
            .and_then(|v| v.as_str())
            .ok_or_else(|| VeloError::ParseError {
                msg: "MyMemory missing translatedText".into(),
            })?;

        if translated.trim().is_empty() {
            return Err(VeloError::ParseError {
                msg: "MyMemory empty response".into(),
            });
        }

        Ok(RawTranslation {
            text: translated.to_string(),
            detected_lang: effective_src,
            provider: "mymemory".to_string(),
        })
    }
}
