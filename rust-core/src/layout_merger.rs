use crate::models::{MergedBlock, OcrBox};
use crate::script_detect::{is_cjk_or_kana_or_hangul, is_han, is_kana};

/// Cleans OCR artifacts (control chars, excess whitespace, stray OCR pipe/caret noise).
pub fn clean_ocr_text(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut prev_space = false;

    for ch in raw.chars() {
        if ch.is_control() && ch != '\n' && ch != '\t' {
            continue;
        }
        let mapped = match ch {
            '\n' | '\r' | '\t' | '\u{3000}' | '\u{00A0}' => ' ',
            '\u{200B}' | '\u{200C}' | '\u{200D}' | '\u{FEFF}' => continue,
            _ => ch,
        };
        if mapped == ' ' {
            if !prev_space && !out.is_empty() {
                out.push(' ');
                prev_space = true;
            }
        } else {
            out.push(mapped);
            prev_space = false;
        }
    }

    out.trim().to_string()
}

/// Joins two consecutive text segments without inserting artificial spaces between CJK glyphs.
pub fn smart_join_text(a: &str, b: &str) -> String {
    let a_trim = a.trim_end();
    let b_trim = b.trim_start();
    if a_trim.is_empty() {
        return b_trim.to_string();
    }
    if b_trim.is_empty() {
        return a_trim.to_string();
    }

    // Handle English hyphenated line breaks like "trans-\nlation" -> "translation"
    if a_trim.ends_with('-')
        && a_trim.len() >= 2
        && a_trim
            .chars()
            .rev()
            .nth(1)
            .map(|c| c.is_ascii_alphabetic())
            .unwrap_or(false)
        && b_trim
            .chars()
            .next()
            .map(|c| c.is_ascii_lowercase())
            .unwrap_or(false)
    {
        let mut s = a_trim[..a_trim.len() - 1].to_string();
        s.push_str(b_trim);
        return s;
    }

    let last_a = a_trim.chars().last();
    let first_b = b_trim.chars().next();

    let need_space = match (last_a, first_b) {
        (Some(ca), Some(cb)) => {
            let cjk_a = is_cjk_or_kana_or_hangul(ca) || is_cjk_punct(ca);
            let cjk_b = is_cjk_or_kana_or_hangul(cb) || is_cjk_punct(cb);
            !(cjk_a || cjk_b)
        }
        _ => true,
    };

    if need_space {
        format!("{a_trim} {b_trim}")
    } else {
        format!("{a_trim}{b_trim}")
    }
}

#[inline]
fn is_cjk_punct(c: char) -> bool {
    matches!(
        c,
        '。' | '、' | '！' | '？' | '，' | '．' | '：' | '；' | '「' | '」' | '『' | '』'
            | '（' | '）' | '【' | '】' | '…' | '—' | '・' | 'ー' | '〜' | '～'
    )
}

#[derive(Debug, Clone)]
struct WorkBox {
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    text: String,
    angle: f32,
    is_vertical: bool,
}

impl WorkBox {
    #[inline]
    fn right(&self) -> f32 {
        self.x + self.w
    }
    #[inline]
    fn bottom(&self) -> f32 {
        self.y + self.h
    }
    #[inline]
    fn cx(&self) -> f32 {
        self.x + self.w * 0.5
    }
    #[inline]
    fn cy(&self) -> f32 {
        self.y + self.h * 0.5
    }
}

/// Detects whether an OCR box belongs to vertical (Tategaki) JA/ZH text.
fn is_vertical_box(b: &OcrBox, cleaned: &str) -> bool {
    if b.w <= 0.0 || b.h <= 0.0 {
        return false;
    }
    let ratio = b.h / b.w;
    let char_count = cleaned.chars().count();
    let has_cjk_ja = cleaned.chars().any(|c| is_han(c) || is_kana(c));

    // Strong vertical column signal: tall aspect ratio with multiple CJK/Kana characters
    if ratio > 1.4 && has_cjk_ja && char_count >= 2 {
        return true;
    }
    // Single-character or tall box with near-90 deg OCR angle
    if ratio > 1.4 && char_count >= 1 && b.angle.abs() > 60.0 {
        return true;
    }
    false
}

/// Normalizes spacing inside CJK/JA strings produced by OCR engines that inject spaces between chars.
fn normalize_cjk_internal_spaces(text: &str) -> String {
    let chars: Vec<char> = text.chars().collect();
    if chars.len() < 3 {
        return text.to_string();
    }
    let mut out = String::with_capacity(text.len());
    for i in 0..chars.len() {
        let c = chars[i];
        if c == ' ' && i > 0 && i + 1 < chars.len() {
            let prev = chars[i - 1];
            let next = chars[i + 1];
            // Strip space if both sides are Han/Kana or CJK punctuation (keep Hangul spacing!)
            let prev_jk = is_han(prev) || is_kana(prev) || is_cjk_punct(prev);
            let next_jk = is_han(next) || is_kana(next) || is_cjk_punct(next);
            if prev_jk && next_jk {
                continue;
            }
        }
        out.push(c);
    }
    out
}

fn horizontal_overlap(a_left: f32, a_right: f32, b_left: f32, b_right: f32) -> f32 {
    (a_right.min(b_right) - a_left.max(b_left)).max(0.0)
}

fn vertical_overlap(a_top: f32, a_bottom: f32, b_top: f32, b_bottom: f32) -> f32 {
    (a_bottom.min(b_bottom) - a_top.max(b_top)).max(0.0)
}

/// Merges fragmented OCR boxes into clean horizontal paragraphs and vertical (tategaki) manga bubbles.
pub fn merge_ocr_boxes(boxes: &[OcrBox]) -> Vec<MergedBlock> {
    let mut work: Vec<WorkBox> = Vec::with_capacity(boxes.len());
    for b in boxes {
        if b.w <= 1.0 || b.h <= 1.0 {
            continue;
        }
        let cleaned = normalize_cjk_internal_spaces(&clean_ocr_text(&b.text));
        if cleaned.is_empty() {
            continue;
        }
        // Skip pure punctuation / tiny noise artifacts
        if cleaned.chars().count() == 1 {
            let ch = cleaned.chars().next().unwrap_or(' ');
            if matches!(ch, '.' | ',' | '|' | '_' | '-' | ':' | ';' | '`' | '\'' | '"')
                && b.w < 12.0
                && b.h < 12.0
            {
                continue;
            }
        }
        let is_vert = is_vertical_box(b, &cleaned);
        work.push(WorkBox {
            x: b.x.max(0.0),
            y: b.y.max(0.0),
            w: b.w,
            h: b.h,
            text: cleaned,
            angle: b.angle,
            is_vertical: is_vert,
        });
    }

    if work.is_empty() {
        return Vec::new();
    }

    let mut vert_boxes: Vec<WorkBox> = Vec::new();
    let mut horiz_boxes: Vec<WorkBox> = Vec::new();
    for wb in work {
        if wb.is_vertical {
            vert_boxes.push(wb);
        } else {
            horiz_boxes.push(wb);
        }
    }

    // Reclassify single CJK chars that sit stacked directly in a vertical column with a vertical box
    // (ML Kit sometimes outputs single Kanji lines as ~1:1 aspect ratio inside manga bubbles).
    let mut moved = vec![false; horiz_boxes.len()];
    if !vert_boxes.is_empty() {
        for (i, hb) in horiz_boxes.iter().enumerate() {
            if hb.text.chars().count() <= 2 && hb.text.chars().all(|c| is_han(c) || is_kana(c) || is_cjk_punct(c)) {
                let aligns_with_vert = vert_boxes.iter().any(|vb| {
                    let h_ov = horizontal_overlap(hb.x, hb.right(), vb.x, vb.right());
                    let min_w = hb.w.min(vb.w).max(1.0);
                    let v_gap = (hb.y - vb.bottom()).max(vb.y - hb.bottom()).max(0.0);
                    h_ov / min_w >= 0.45 && v_gap <= vb.w.max(hb.h) * 1.4
                });
                if aligns_with_vert {
                    moved[i] = true;
                }
            }
        }
        let mut remaining_h = Vec::with_capacity(horiz_boxes.len());
        for (i, mut hb) in horiz_boxes.into_iter().enumerate() {
            if moved[i] {
                hb.is_vertical = true;
                vert_boxes.push(hb);
            } else {
                remaining_h.push(hb);
            }
        }
        horiz_boxes = remaining_h;
    }

    let mut merged: Vec<MergedBlock> = Vec::new();
    let mut next_id = 0u32;

    // 1. Merge vertical (Tategaki) columns: top-to-bottom within column, then right-to-left across bubble.
    if !vert_boxes.is_empty() {
        let mut vert_blocks = merge_vertical_columns(vert_boxes, &mut next_id);
        merged.append(&mut vert_blocks);
    }

    // 2. Merge horizontal lines into paragraphs / speech bubbles / UI elements.
    if !horiz_boxes.is_empty() {
        let mut horiz_blocks = merge_horizontal_lines(horiz_boxes, &mut next_id);
        merged.append(&mut horiz_blocks);
    }

    // Natural reading order sort: roughly top-to-bottom band, then left-to-right (or RTL for adjacent vertical).
    merged.sort_by(|a, b| {
        let band = a.avg_line_height.min(b.avg_line_height).max(18.0) * 0.7;
        if (a.y - b.y).abs() <= band {
            if a.is_vertical && b.is_vertical {
                b.x.total_cmp(&a.x)
            } else {
                a.x.total_cmp(&b.x)
            }
        } else {
            a.y.total_cmp(&b.y)
        }
    });

    // Re-index deterministically 0..N
    for (i, block) in merged.iter_mut().enumerate() {
        block.id = i as u32;
    }

    merged
}

struct Cluster {
    boxes: Vec<WorkBox>,
    min_x: f32,
    min_y: f32,
    max_x: f32,
    max_y: f32,
    avg_unit: f32, // avg line height (horizontal) or avg column width (vertical)
}

impl Cluster {
    fn from_box(b: WorkBox, unit: f32) -> Self {
        Self {
            min_x: b.x,
            min_y: b.y,
            max_x: b.right(),
            max_y: b.bottom(),
            avg_unit: unit.max(1.0),
            boxes: vec![b],
        }
    }

    fn push(&mut self, b: WorkBox, unit: f32) {
        let n = self.boxes.len() as f32;
        self.min_x = self.min_x.min(b.x);
        self.min_y = self.min_y.min(b.y);
        self.max_x = self.max_x.max(b.right());
        self.max_y = self.max_y.max(b.bottom());
        self.avg_unit = (self.avg_unit * n + unit.max(1.0)) / (n + 1.0);
        self.boxes.push(b);
    }

    fn merge_other(&mut self, other: Cluster) {
        let n1 = self.boxes.len() as f32;
        let n2 = other.boxes.len() as f32;
        self.min_x = self.min_x.min(other.min_x);
        self.min_y = self.min_y.min(other.min_y);
        self.max_x = self.max_x.max(other.max_x);
        self.max_y = self.max_y.max(other.max_y);
        self.avg_unit = (self.avg_unit * n1 + other.avg_unit * n2) / (n1 + n2).max(1.0);
        self.boxes.extend(other.boxes);
    }
}

fn merge_vertical_columns(mut boxes: Vec<WorkBox>, next_id: &mut u32) -> Vec<MergedBlock> {
    // First pass: group stacked segments belonging to the same vertical column (top-to-bottom).
    boxes.sort_by(|a, b| b.cx().total_cmp(&a.cx()).then_with(|| a.y.total_cmp(&b.y)));

    let mut columns: Vec<Cluster> = Vec::new();
    for b in boxes {
        let col_w = b.w.max(12.0);
        let mut target_idx: Option<usize> = None;
        for (i, col) in columns.iter().enumerate() {
            let h_ov = horizontal_overlap(b.x, b.right(), col.min_x, col.max_x);
            let min_w = b.w.min(col.max_x - col.min_x).max(1.0);
            let v_gap = (b.y - col.max_y).max(col.min_y - b.bottom()).max(0.0);
            let max_unit = col.avg_unit.max(col_w);
            if h_ov / min_w >= 0.4 && v_gap <= max_unit * 1.35 {
                target_idx = Some(i);
                break;
            }
        }
        if let Some(idx) = target_idx {
            columns[idx].push(b, col_w);
        } else {
            columns.push(Cluster::from_box(b, col_w));
        }
    }

    // Sort segments within each column top-to-bottom.
    for col in &mut columns {
        col.boxes.sort_by(|a, b| a.y.total_cmp(&b.y));
    }

    // Second pass: sort columns right-to-left (classic Tategaki manga order) and group adjacent columns.
    columns.sort_by(|a, b| b.max_x.total_cmp(&a.max_x));

    let mut groups: Vec<Vec<Cluster>> = Vec::new();
    for col in columns {
        let mut best: Option<usize> = None;
        for (gi, grp) in groups.iter().enumerate() {
            let g_min_x = grp.iter().map(|c| c.min_x).fold(f32::INFINITY, f32::min);
            let g_max_x = grp.iter().map(|c| c.max_x).fold(f32::NEG_INFINITY, f32::max);
            let g_min_y = grp.iter().map(|c| c.min_y).fold(f32::INFINITY, f32::min);
            let g_max_y = grp.iter().map(|c| c.max_y).fold(f32::NEG_INFINITY, f32::max);
            let g_unit = grp.iter().map(|c| c.avg_unit).sum::<f32>() / grp.len().max(1) as f32;

            let unit = g_unit.max(col.avg_unit).max(12.0);
            let unit_ratio = g_unit.max(col.avg_unit) / g_unit.min(col.avg_unit).max(1.0);
            let h_gap = (col.min_x - g_max_x).max(g_min_x - col.max_x).max(0.0);
            let v_ov = vertical_overlap(col.min_y, col.max_y, g_min_y, g_max_y);
            let min_h = (col.max_y - col.min_y).min(g_max_y - g_min_y).max(1.0);

            if unit_ratio <= 1.75 && h_gap <= unit * 1.15 && v_ov / min_h >= 0.35 {
                best = Some(gi);
                break;
            }
        }
        if let Some(gi) = best {
            groups[gi].push(col);
        } else {
            groups.push(vec![col]);
        }
    }

    let mut out = Vec::with_capacity(groups.len());
    for mut grp in groups {
        // Right-to-left column order
        grp.sort_by(|a, b| b.max_x.total_cmp(&a.max_x));
        let mut combined_text = String::new();
        let mut min_x = f32::INFINITY;
        let mut min_y = f32::INFINITY;
        let mut max_x = f32::NEG_INFINITY;
        let mut max_y = f32::NEG_INFINITY;
        let mut line_count = 0u32;
        let mut unit_sum = 0.0f32;
        let mut angle_sum = 0.0f32;

        for col in grp {
            let mut col_text = String::new();
            for b in &col.boxes {
                col_text = smart_join_text(&col_text, &b.text);
                angle_sum += b.angle;
                line_count += 1;
            }
            combined_text = smart_join_text(&combined_text, &col_text);
            min_x = min_x.min(col.min_x);
            min_y = min_y.min(col.min_y);
            max_x = max_x.max(col.max_x);
            max_y = max_y.max(col.max_y);
            unit_sum += col.avg_unit * col.boxes.len() as f32;
        }

        let id = *next_id;
        *next_id += 1;
        out.push(MergedBlock {
            id,
            x: min_x,
            y: min_y,
            w: (max_x - min_x).max(1.0),
            h: (max_y - min_y).max(1.0),
            text: normalize_cjk_internal_spaces(&combined_text),
            is_vertical: true,
            line_count,
            avg_line_height: unit_sum / line_count.max(1) as f32,
            angle: angle_sum / line_count.max(1) as f32,
        });
    }
    out
}

fn can_merge_horizontal(a: &Cluster, b: &Cluster) -> bool {
    let min_u = a.avg_unit.min(b.avg_unit).max(1.0);
    let max_u = a.avg_unit.max(b.avg_unit).max(1.0);

    // Reject vastly different font sizes (e.g., giant header vs tiny caption)
    if max_u / min_u > 1.7 {
        return false;
    }

    let v_gap = (b.min_y - a.max_y).max(a.min_y - b.max_y).max(0.0);
    let h_gap = (b.min_x - a.max_x).max(a.min_x - b.max_x).max(0.0);
    let v_ov = vertical_overlap(a.min_y, a.max_y, b.min_y, b.max_y);
    let h_ov = horizontal_overlap(a.min_x, a.max_x, b.min_x, b.max_x);

    // Same visual line (side-by-side fragments separated by small horizontal gap)
    if v_ov >= min_u * 0.45 && h_gap <= max_u * 1.15 {
        return true;
    }

    // Stacked lines belonging to the same paragraph or speech bubble
    let min_w = (a.max_x - a.min_x).min(b.max_x - b.min_x).max(1.0);
    let left_aligned = (a.min_x - b.min_x).abs() <= max_u * 1.8;
    let center_aligned =
        (((a.min_x + a.max_x) * 0.5) - ((b.min_x + b.max_x) * 0.5)).abs() <= max_u * 2.2;
    let overlap_ok = h_ov / min_w >= 0.25 || left_aligned || center_aligned;

    v_gap <= max_u * 0.95 && h_gap <= max_u * 0.6 && overlap_ok
}

fn merge_horizontal_lines(mut boxes: Vec<WorkBox>, next_id: &mut u32) -> Vec<MergedBlock> {
    boxes.sort_by(|a, b| a.y.total_cmp(&b.y).then_with(|| a.x.total_cmp(&b.x)));

    let mut clusters: Vec<Cluster> = boxes
        .into_iter()
        .map(|b| {
            let h = b.h;
            Cluster::from_box(b, h)
        })
        .collect();

    // Iterative union-merge until fixed point (O(N^2) with N typically < 80 -> microseconds).
    let mut changed = true;
    let mut passes = 0;
    while changed && passes < 6 {
        changed = false;
        passes += 1;
        let mut i = 0;
        while i < clusters.len() {
            let mut j = i + 1;
            while j < clusters.len() {
                if can_merge_horizontal(&clusters[i], &clusters[j]) {
                    let other = clusters.swap_remove(j);
                    clusters[i].merge_other(other);
                    changed = true;
                } else {
                    j += 1;
                }
            }
            i += 1;
        }
    }

    let mut out = Vec::with_capacity(clusters.len());
    for mut c in clusters {
        let band = (c.avg_unit * 0.5).max(6.0);
        // Sort boxes inside cluster in reading order (row bands top-to-bottom, left-to-right).
        c.boxes.sort_by(|a, b| {
            if (a.cy() - b.cy()).abs() <= band {
                a.x.total_cmp(&b.x)
            } else {
                a.y.total_cmp(&b.y)
            }
        });

        let mut text = String::new();
        let mut angle_sum = 0.0f32;
        for b in &c.boxes {
            text = smart_join_text(&text, &b.text);
            angle_sum += b.angle;
        }

        let line_count = c.boxes.len() as u32;
        let id = *next_id;
        *next_id += 1;

        out.push(MergedBlock {
            id,
            x: c.min_x,
            y: c.min_y,
            w: (c.max_x - c.min_x).max(1.0),
            h: (c.max_y - c.min_y).max(1.0),
            text: normalize_cjk_internal_spaces(&text),
            is_vertical: false,
            line_count,
            avg_line_height: c.avg_unit,
            angle: angle_sum / line_count.max(1) as f32,
        });
    }

    out
}
