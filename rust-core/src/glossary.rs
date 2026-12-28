use crate::models::GlossaryEntry;
use crate::script_detect::is_cjk_or_kana_or_hangul;
use regex::Regex;
use std::sync::OnceLock;

#[derive(Debug, Clone)]
pub struct ProtectedText {
    pub text: String,
    pub tokens: Vec<(String, String)>, // (token_index_str, target_term)
}

fn token_restore_regex() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        // Tolerates translators adding spaces or changing casing around the token marker.
        Regex::new(r"⟦\s*[Gg]\s*(\d+)\s*⟧").expect("valid static glossary regex")
    })
}

fn lang_matches(entry_lang: &str, active_lang: &str) -> bool {
    let el = entry_lang.trim().to_ascii_lowercase();
    if el.is_empty() || el == "all" || el == "auto" {
        return true;
    }
    let al = active_lang.trim().to_ascii_lowercase();
    if al.is_empty() || al == "auto" {
        return true;
    }
    if el == al {
        return true;
    }
    // Match zh with zh-cn / zh-tw
    el.starts_with("zh") && al.starts_with("zh")
}

#[inline]
fn is_word_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || c == '_'
}

fn needs_word_boundary(term: &str) -> bool {
    let first = term.chars().next();
    let last = term.chars().last();
    match (first, last) {
        (Some(f), Some(l)) => {
            !is_cjk_or_kana_or_hangul(f)
                && !is_cjk_or_kana_or_hangul(l)
                && f.is_ascii_alphanumeric()
                && l.is_ascii_alphanumeric()
        }
        _ => false,
    }
}

/// Replaces matching glossary source terms with protected tokens (⟦G0⟧, ⟦G1⟧, ...).
/// Longer terms are matched first so phrases take precedence over substrings.
pub fn protect_terms(input: &str, entries: &[GlossaryEntry], active_lang: &str) -> ProtectedText {
    if input.is_empty() || entries.is_empty() {
        return ProtectedText {
            text: input.to_string(),
            tokens: Vec::new(),
        };
    }

    let mut applicable: Vec<&GlossaryEntry> = entries
        .iter()
        .filter(|e| !e.source_term.trim().is_empty() && lang_matches(&e.lang, active_lang))
        .collect();

    if applicable.is_empty() {
        return ProtectedText {
            text: input.to_string(),
            tokens: Vec::new(),
        };
    }

    applicable.sort_by(|a, b| {
        b.source_term
            .chars()
            .count()
            .cmp(&a.source_term.chars().count())
    });

    let mut current = input.to_string();
    let mut tokens: Vec<(String, String)> = Vec::new();

    for entry in applicable {
        let term = entry.source_term.trim();
        let word_boundary = needs_word_boundary(term);

        let replaced = replace_term(&current, term, entry.case_sensitive, word_boundary, || {
            let idx = tokens.len();
            let placeholder = format!("⟦G{idx}⟧");
            tokens.push((idx.to_string(), entry.target_term.clone()));
            placeholder
        });

        current = replaced;
    }

    ProtectedText {
        text: current,
        tokens,
    }
}

fn replace_term<F>(
    text: &str,
    term: &str,
    case_sensitive: bool,
    word_boundary: bool,
    mut make_token: F,
) -> String
where
    F: FnMut() -> String,
{
    if term.is_empty() {
        return text.to_string();
    }

    let mut out = String::with_capacity(text.len());
    let mut cursor = 0usize;
    let term_lower = if case_sensitive {
        String::new()
    } else {
        term.to_lowercase()
    };
    let text_bytes = text.as_bytes();
    let mut token_for_term: Option<String> = None;

    while cursor < text.len() {
        // Never replace inside an already inserted ⟦G...⟧ marker
        if text[cursor..].starts_with('⟦') {
            if let Some(end_rel) = text[cursor..].find('⟧') {
                let end = cursor + end_rel + '⟧'.len_utf8();
                out.push_str(&text[cursor..end]);
                cursor = end;
                continue;
            }
        }

        let matched_len = if case_sensitive {
            if text[cursor..].starts_with(term) {
                Some(term.len())
            } else {
                None
            }
        } else {
            match_case_insensitive_prefix(&text[cursor..], &term_lower)
        };

        if let Some(mlen) = matched_len {
            let end = cursor + mlen;
            let boundary_ok = if word_boundary {
                let prev_ok = if cursor == 0 {
                    true
                } else {
                    text[..cursor]
                        .chars()
                        .last()
                        .map(|c| !is_word_char(c))
                        .unwrap_or(true)
                };
                let next_ok = if end >= text_bytes.len() {
                    true
                } else {
                    text[end..]
                        .chars()
                        .next()
                        .map(|c| !is_word_char(c))
                        .unwrap_or(true)
                };
                prev_ok && next_ok
            } else {
                true
            };

            if boundary_ok {
                let tok = token_for_term.get_or_insert_with(&mut make_token);
                out.push_str(tok);
                cursor = end;
                continue;
            }
        }

        if let Some(ch) = text[cursor..].chars().next() {
            out.push(ch);
            cursor += ch.len_utf8();
        } else {
            break;
        }
    }

    out
}

fn match_case_insensitive_prefix(haystack: &str, needle_lower: &str) -> Option<usize> {
    let mut h_chars = haystack.char_indices();
    let mut n_chars = needle_lower.chars().peekable();
    let mut consumed = 0usize;

    while n_chars.peek().is_some() {
        let (byte_idx, h_ch) = h_chars.next()?;
        for l_ch in h_ch.to_lowercase() {
            let expected = n_chars.next()?;
            if l_ch != expected {
                return None;
            }
        }
        consumed = byte_idx + h_ch.len_utf8();
    }
    Some(consumed)
}

/// Restores protected tokens back into their exact user-defined Vietnamese glossary terms.
pub fn restore_terms(translated: &str, tokens: &[(String, String)]) -> String {
    if tokens.is_empty() || !translated.contains('⟦') {
        return translated.to_string();
    }

    let re = token_restore_regex();
    re.replace_all(translated, |caps: &regex::Captures| {
        if let Some(idx_str) = caps.get(1).map(|m| m.as_str()) {
            if let Some((_, target)) = tokens.iter().find(|(k, _)| k == idx_str) {
                return target.clone();
            }
        }
        caps.get(0).map(|m| m.as_str().to_string()).unwrap_or_default()
    })
    .into_owned()
}
