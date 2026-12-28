use crate::models::ScriptAnalysis;

#[inline]
pub fn is_hangul(c: char) -> bool {
    let u = c as u32;
    (0xAC00..=0xD7A3).contains(&u)
        || (0x1100..=0x11FF).contains(&u)
        || (0x3130..=0x318F).contains(&u)
        || (0xA960..=0xA97F).contains(&u)
        || (0xD7B0..=0xD7FF).contains(&u)
}

#[inline]
pub fn is_kana(c: char) -> bool {
    let u = c as u32;
    (0x3040..=0x309F).contains(&u) // Hiragana
        || (0x30A0..=0x30FF).contains(&u) // Katakana
        || (0x31F0..=0x31FF).contains(&u) // Katakana Phonetic Extensions
        || (0xFF66..=0xFF9D).contains(&u) // Halfwidth Katakana
}

#[inline]
pub fn is_han(c: char) -> bool {
    let u = c as u32;
    (0x4E00..=0x9FFF).contains(&u) // CJK Unified Ideographs
        || (0x3400..=0x4DBF).contains(&u) // Extension A
        || (0xF900..=0xFAFF).contains(&u) // Compatibility Ideographs
}

#[inline]
pub fn is_cjk_or_kana_or_hangul(c: char) -> bool {
    is_han(c) || is_kana(c) || is_hangul(c)
}

#[inline]
pub fn is_ascii_latin(c: char) -> bool {
    c.is_ascii_alphabetic()
}

#[inline]
pub fn is_vietnamese_diacritic(c: char) -> bool {
    matches!(
        c,
        'ă' | 'Ă' | 'â' | 'Â' | 'đ' | 'Đ' | 'ê' | 'Ê' | 'ô' | 'Ô' | 'ơ' | 'Ơ' | 'ư' | 'Ư'
            | 'à' | 'á' | 'ả' | 'ã' | 'ạ' | 'À' | 'Á' | 'Ả' | 'Ã' | 'Ạ'
            | 'ằ' | 'ắ' | 'ẳ' | 'ẵ' | 'ặ' | 'Ằ' | 'Ắ' | 'Ẳ' | 'Ẵ' | 'Ặ'
            | 'ầ' | 'ấ' | 'ẩ' | 'ẫ' | 'ậ' | 'Ầ' | 'Ấ' | 'Ẩ' | 'Ẫ' | 'Ậ'
            | 'è' | 'é' | 'ẻ' | 'ẽ' | 'ẹ' | 'È' | 'É' | 'Ẻ' | 'Ẽ' | 'Ẹ'
            | 'ề' | 'ế' | 'ể' | 'ễ' | 'ệ' | 'Ề' | 'Ế' | 'Ể' | 'Ễ' | 'Ệ'
            | 'ì' | 'í' | 'ỉ' | 'ĩ' | 'ị' | 'Ì' | 'Í' | 'Ỉ' | 'Ĩ' | 'Ị'
            | 'ò' | 'ó' | 'ỏ' | 'õ' | 'ọ' | 'Ò' | 'Ó' | 'Ỏ' | 'Õ' | 'Ọ'
            | 'ồ' | 'ố' | 'ổ' | 'ỗ' | 'ộ' | 'Ồ' | 'Ố' | 'Ổ' | 'Ỗ' | 'Ộ'
            | 'ờ' | 'ớ' | 'ở' | 'ỡ' | 'ợ' | 'Ờ' | 'Ớ' | 'Ở' | 'Ỡ' | 'Ợ'
            | 'ù' | 'ú' | 'ủ' | 'ũ' | 'ụ' | 'Ù' | 'Ú' | 'Ủ' | 'Ũ' | 'Ụ'
            | 'ừ' | 'ứ' | 'ử' | 'ữ' | 'ự' | 'Ừ' | 'Ứ' | 'Ử' | 'Ữ' | 'Ự'
            | 'ỳ' | 'ý' | 'ỷ' | 'ỹ' | 'ỵ' | 'Ỳ' | 'Ý' | 'Ỷ' | 'Ỹ' | 'Ỵ'
    )
}

/// Fast Unicode codepoint classifier returning EN/KO/ZH/JA (and VI hint if strong diacritics).
pub fn analyze_script(text: &str) -> ScriptAnalysis {
    let mut hangul = 0u32;
    let mut kana = 0u32;
    let mut han = 0u32;
    let mut latin = 0u32;
    let mut vi_marks = 0u32;

    for c in text.chars() {
        if is_hangul(c) {
            hangul += 1;
        } else if is_kana(c) {
            kana += 1;
        } else if is_han(c) {
            han += 1;
        } else if is_vietnamese_diacritic(c) {
            latin += 1;
            vi_marks += 1;
        } else if is_ascii_latin(c) {
            latin += 1;
        }
    }

    let total = hangul + kana + han + latin;
    if total == 0 {
        return ScriptAnalysis {
            detected_lang: "en".to_string(),
            confidence: 0.0,
            hangul_count: 0,
            kana_count: 0,
            han_count: 0,
            latin_count: 0,
        };
    }

    let (lang, score) = if hangul > 0 && hangul >= kana && (hangul * 2 >= han || hangul >= 2) {
        ("ko", (hangul + han) as f32 / total as f32)
    } else if kana > 0 && (kana + han >= latin || kana >= 2) {
        // Presence of Hiragana/Katakana strongly distinguishes Japanese from Chinese.
        ("ja", (kana + han) as f32 / total as f32)
    } else if han > 0 && han * 3 >= latin {
        // Pure CJK Unified Ideographs without Kana => Chinese.
        ("zh", han as f32 / total as f32)
    } else if vi_marks >= 2 && (vi_marks as f32 / latin.max(1) as f32) >= 0.08 {
        ("vi", latin as f32 / total as f32)
    } else if hangul > 0 {
        ("ko", hangul as f32 / total as f32)
    } else if kana > 0 {
        ("ja", (kana + han) as f32 / total as f32)
    } else if han > 0 {
        ("zh", han as f32 / total as f32)
    } else {
        ("en", latin as f32 / total as f32)
    };

    ScriptAnalysis {
        detected_lang: lang.to_string(),
        confidence: score.clamp(0.0, 1.0),
        hangul_count: hangul,
        kana_count: kana,
        han_count: han,
        latin_count: latin,
    }
}

pub fn detect_language(text: &str) -> String {
    analyze_script(text).detected_lang
}

pub fn normalize_lang_code(code: &str) -> String {
    match code.trim().to_ascii_lowercase().as_str() {
        "" | "auto" | "detect" => "auto".to_string(),
        "en" | "eng" | "english" => "en".to_string(),
        "ko" | "kor" | "korean" => "ko".to_string(),
        "zh" | "zh-cn" | "zh-hans" | "zh-tw" | "zh-hant" | "zho" | "chi" | "chinese" => {
            if code.to_ascii_lowercase().contains("tw") || code.to_ascii_lowercase().contains("hant") {
                "zh-TW".to_string()
            } else {
                "zh-CN".to_string()
            }
        }
        "ja" | "jp" | "jpn" | "japanese" => "ja".to_string(),
        "vi" | "vie" | "vietnamese" => "vi".to_string(),
        other => other.to_string(),
    }
}
