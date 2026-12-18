//! Exact PDF text extraction and geometric search powered by `hayro_interpret::Device`.
//!
//! Captures:
//! - True Unicode via `ToUnicode` CMap, Adobe Glyph List, `uniXXXX`, and `/ActualText` marked content
//! - Invisible OCR text layers (`DrawMode::Invisible` — PDF `3 Tr` / `7 Tr`)
//! - Exact per-character bounding boxes `[x0, y0, x1, y1]` in page display PDF points (top-left origin)
//! - Rigorous reading-order reconstruction: baseline line grouping, L-to-R sorting, space detection
//!   from horizontal gaps, ligature decomposition (`fi`/`fl`/`ff`/`ffi`/`ffl`), and hyphenation joining!

use crate::unicode_search::{
    decompose_ligature, is_whole_word_match, normalize_query, normalize_with_byte_map,
};
use hayro::hayro_interpret::font::{Glyph, GlyphRun};
use hayro::hayro_interpret::hayro_cmap::BfString;
use hayro::hayro_interpret::hayro_syntax::object::{Dict, String as PdfString};
use hayro::hayro_interpret::hayro_syntax::page::Page;
use hayro::hayro_interpret::{
    interpret_page, BlendMode, ClipPath, Context, Device, DrawMode, DrawProps, Image,
    ImageDrawProps, InterpreterCache, InterpreterSettings, SoftMask,
};
use hayro::kurbo::{Affine, BezPath, Point, Rect, Shape};
use memchr::memmem;

#[derive(Debug, Clone)]
pub struct PageTextIndex {
    /// Reading-order reconstructed Unicode text for the page.
    pub display_text: String,
    /// Bounding box `[x0, y0, x1, y1]` (PDF display points, top-left origin) per char in `display_text`.
    pub char_rects: Vec<[f32; 4]>,
    /// Starting UTF-8 byte offset of each char in `display_text` (length == `char_rects.len() + 1`).
    pub char_byte_offsets: Vec<usize>,
}

#[derive(Debug, Clone)]
pub struct PdfSearchHit {
    pub page_index: u32,
    /// Merged per-line highlight boxes in page display PDF points `[x0, y0, x1, y1]`.
    pub rects: Vec<[f32; 4]>,
    /// Clean surrounding context excerpt for the collapsible results list.
    pub snippet: String,
}

#[derive(Debug, Clone)]
struct ExtractedGlyph {
    text: String,
    x0: f32,
    y0: f32,
    x1: f32,
    y1: f32,
    baseline_y: f32,
    height: f32,
}

struct MarkedContentEntry {
    actual_text: Option<String>,
    emitted_actual: bool,
    bbox: Option<[f32; 4]>,
    baseline_y: f32,
    height: f32,
}

struct PdfTextExtractorDevice {
    glyphs: Vec<ExtractedGlyph>,
    mc_stack: Vec<MarkedContentEntry>,
    /// Deduplicates `FillStroke` (which calls `draw_glyph_run` twice: Fill then Stroke).
    last_fill_sig: Option<([u64; 6], usize)>,
}

impl PdfTextExtractorDevice {
    fn new() -> Self {
        Self {
            glyphs: Vec::with_capacity(256),
            mc_stack: Vec::new(),
            last_fill_sig: None,
        }
    }

    fn active_actual_text_mut(&mut self) -> Option<&mut MarkedContentEntry> {
        self.mc_stack
            .iter_mut()
            .rev()
            .find(|e| e.actual_text.is_some())
    }
}

impl<'a> Device<'a> for PdfTextExtractorDevice {
    fn draw_path(&mut self, _: &BezPath, _: DrawProps<'a>, _: &DrawMode) {
        self.last_fill_sig = None;
    }

    fn push_clip_path(&mut self, _: &ClipPath) {}
    fn push_transparency_group(&mut self, _: f32, _: Option<SoftMask<'a>>, _: BlendMode) {}
    fn draw_image(&mut self, _: Image<'a, '_>, _: ImageDrawProps<'a>) {}
    fn pop_clip(&mut self) {}
    fn pop_transparency_group(&mut self) {}

    fn begin_marked_content(&mut self, _tag: &[u8], properties: Option<&Dict<'_>>) {
        let actual_text = properties
            .and_then(|d| d.get::<PdfString<'_>>(b"ActualText".as_slice()))
            .and_then(|s| decode_pdf_text_string(s.as_ref()));

        self.mc_stack.push(MarkedContentEntry {
            actual_text,
            emitted_actual: false,
            bbox: None,
            baseline_y: 0.0,
            height: 10.0,
        });
    }

    fn end_marked_content(&mut self) {
        if let Some(entry) = self.mc_stack.pop() {
            if let (Some(text), Some(bb)) = (entry.actual_text, entry.bbox) {
                if !entry.emitted_actual && !text.is_empty() {
                    self.glyphs.push(ExtractedGlyph {
                        text,
                        x0: bb[0],
                        y0: bb[1],
                        x1: bb[2],
                        y1: bb[3],
                        baseline_y: entry.baseline_y,
                        height: entry.height.max(4.0),
                    });
                }
            }
        }
    }

    fn draw_glyph_run(
        &mut self,
        glyph_run: &GlyphRun<'_, 'a>,
        _props: DrawProps<'a>,
        draw_mode: &DrawMode,
    ) {
        let run_glyphs = glyph_run.glyphs();
        if run_glyphs.is_empty() {
            return;
        }

        // Deduplicate FillStroke double emission (Stroke immediately after identical Fill)
        let first_coeffs = run_glyphs[0].transform().as_coeffs().map(f64::to_bits);
        let sig = (first_coeffs, run_glyphs.len());
        match draw_mode {
            DrawMode::Fill(_) => {
                self.last_fill_sig = Some(sig);
            }
            DrawMode::Stroke(_) => {
                if self.last_fill_sig == Some(sig) {
                    self.last_fill_sig = None;
                    return;
                }
                self.last_fill_sig = None;
            }
            DrawMode::Invisible | DrawMode::FillAndStroke(_, _) => {
                // Capture OCR / clipping-only invisible text & combined FillAndStroke!
                self.last_fill_sig = None;
            }
        }

        let in_actual_text = self.active_actual_text_mut().is_some();

        for (i, pg) in run_glyphs.iter().enumerate() {
            let tr = pg.transform();
            let coeffs = tr.as_coeffs();
            // Compute font scale from transform matrix (UPEM = 1000)
            let sx = (coeffs[0] * coeffs[0] + coeffs[1] * coeffs[1]).sqrt();
            let sy = (coeffs[2] * coeffs[2] + coeffs[3] * coeffs[3]).sqrt();
            let font_h = (sy * 1000.0).max(sx * 1000.0).clamp(3.0, 200.0) as f32;

            // Compute next glyph origin to estimate exact horizontal advance when outline is empty (spaces / OCR)
            let origin = tr * Point::new(0.0, 0.0);
            let fallback_advance = if i + 1 < run_glyphs.len() {
                let next_origin = run_glyphs[i + 1].transform() * Point::new(0.0, 0.0);
                let dist = ((next_origin.x - origin.x).hypot(next_origin.y - origin.y)) as f32;
                if dist > 0.5 && dist < font_h * 2.5 {
                    dist
                } else {
                    font_h * 0.52
                }
            } else {
                font_h * 0.52
            };

            let rect = compute_glyph_rect(pg, tr, origin, font_h, fallback_advance);
            let x0 = rect.x0.min(rect.x1) as f32;
            let y0 = rect.y0.min(rect.y1) as f32;
            let x1 = rect.x0.max(rect.x1) as f32;
            let y1 = rect.y0.max(rect.y1) as f32;
            let baseline_y = origin.y as f32;

            if in_actual_text {
                if let Some(mc) = self.active_actual_text_mut() {
                    mc.bbox = Some(match mc.bbox {
                        Some(b) => [b[0].min(x0), b[1].min(y0), b[2].max(x1), b[3].max(y1)],
                        None => [x0, y0, x1, y1],
                    });
                    mc.baseline_y = baseline_y;
                    mc.height = mc.height.max(font_h);
                }
                continue;
            }

            let unicode = extract_glyph_unicode(pg);
            if unicode.is_empty() {
                continue;
            }

            self.glyphs.push(ExtractedGlyph {
                text: unicode,
                x0,
                y0,
                x1,
                y1,
                baseline_y,
                height: font_h,
            });
        }
    }
}

fn compute_glyph_rect(
    pg: &hayro::hayro_interpret::font::PositionedGlyph<'_>,
    tr: Affine,
    origin: Point,
    font_h: f32,
    fallback_advance: f32,
) -> Rect {
    let mut bbox: Option<Rect> = None;
    if let Glyph::Outline(ref og) = **pg {
        let outline = og.outline();
        if outline.segments().next().is_some() {
            let b = (tr * outline).bounding_box();
            if b.width().is_finite() && b.height().is_finite() && b.width() > 0.1 && b.height() > 0.1 {
                bbox = Some(b);
            }
        }
    }

    match bbox {
        Some(b) => {
            // Pad vertically slightly toward cap/baseline for clean highlight boxes
            let min_h = (font_h * 0.85) as f64;
            if b.height() < min_h {
                let top = (origin.y - font_h as f64 * 0.82).min(b.y0);
                let bot = (origin.y + font_h as f64 * 0.20).max(b.y1);
                Rect::new(b.x0, top, b.x1.max(b.x0 + 1.0), bot)
            } else {
                b
            }
        }
        None => {
            // Metric box for spaces or invisible OCR glyphs without outline paths
            Rect::new(
                origin.x,
                origin.y - (font_h as f64) * 0.82,
                origin.x + fallback_advance as f64,
                origin.y + (font_h as f64) * 0.20,
            )
        }
    }
}

fn extract_glyph_unicode(pg: &hayro::hayro_interpret::font::PositionedGlyph<'_>) -> String {
    if let Some(bf) = pg.as_unicode() {
        return match bf {
            BfString::Char(c) => {
                if c == '\0' {
                    String::new()
                } else {
                    c.to_string()
                }
            }
            BfString::String(s) => s.replace('\0', ""),
        };
    }
    // Fallback to char_code for unmapped basic ASCII/Latin-1 PDF fonts
    let code = pg.char_code();
    if (0x20..=0x7E).contains(&code) || (0xA0..=0xFF).contains(&code) {
        if let Some(c) = char::from_u32(code) {
            return c.to_string();
        }
    }
    String::new()
}

pub(crate) fn decode_pdf_text_string(bytes: &[u8]) -> Option<String> {
    if bytes.is_empty() {
        return None;
    }
    // UTF-16BE with BOM
    if bytes.len() >= 2 && bytes[0] == 0xFE && bytes[1] == 0xFF {
        let u16s: Vec<u16> = bytes[2..]
            .chunks_exact(2)
            .map(|c| u16::from_be_bytes([c[0], c[1]]))
            .collect();
        return Some(String::from_utf16_lossy(&u16s));
    }
    // UTF-8 with BOM
    if bytes.len() >= 3 && bytes[0] == 0xEF && bytes[1] == 0xBB && bytes[2] == 0xBF {
        return Some(String::from_utf8_lossy(&bytes[3..]).into_owned());
    }
    // PDFDocEncoding: 0x80..=0x9F maps to specific Unicode punctuation/symbols, not C1 controls
    const PDF_DOC_80_9F: [char; 32] = [
        '\u{2022}', '\u{2020}', '\u{2021}', '\u{2026}', '\u{2014}', '\u{2013}', '\u{0192}', '\u{2044}',
        '\u{2039}', '\u{203A}', '\u{2212}', '\u{2030}', '\u{201E}', '\u{201C}', '\u{201D}', '\u{2018}',
        '\u{2019}', '\u{201A}', '\u{2122}', '\u{FB01}', '\u{FB02}', '\u{0141}', '\u{0152}', '\u{0160}',
        '\u{0178}', '\u{017D}', '\u{0131}', '\u{0142}', '\u{0153}', '\u{0161}', '\u{017E}', '\u{FFFD}',
    ];
    Some(
        bytes
            .iter()
            .map(|&b| match b {
                0x80..=0x9F => PDF_DOC_80_9F[(b - 0x80) as usize],
                0xA0 => '\u{20AC}',
                _ => b as char,
            })
            .collect(),
    )
}

/// Extracts a complete reading-order `PageTextIndex` reusing a caller-supplied `InterpreterCache`
/// (avoiding redundant OpenType/CFF font re-parsing across multi-hundred-page PDFs!).
pub fn extract_page_text_with_cache<'a>(
    page: &Page<'a>,
    cache: &InterpreterCache<'a>,
) -> PageTextIndex {
    let (pt_w, pt_h) = page.render_dimensions();
    let target = Rect::new(0.0, 0.0, pt_w.max(1.0) as f64, pt_h.max(1.0) as f64);
    let transform = Affine::new(page.initial_transform(true).as_coeffs());
    let settings = InterpreterSettings::default();

    let mut ctx = Context::new(transform, target, cache, page.xref(), settings);
    let mut device = PdfTextExtractorDevice::new();
    interpret_page(page, &mut ctx, &mut device);

    reconstruct_reading_order(device.glyphs)
}

/// Extracts a complete reading-order `PageTextIndex` with exact per-character bounding boxes
/// in display PDF points (top-left origin, matching `page.render_dimensions()`).
pub fn extract_page_text(page: &Page<'_>) -> PageTextIndex {
    let cache = InterpreterCache::new();
    extract_page_text_with_cache(page, &cache)
}

fn group_glyphs_into_lines(mut glyphs: Vec<ExtractedGlyph>) -> Vec<(f32, f32, Vec<ExtractedGlyph>)> {
    // Sort by baseline_y first so grouping only scans nearby recent lines (O(G log G) instead of O(G*L))
    glyphs.sort_by(|a, b| a.baseline_y.total_cmp(&b.baseline_y));
    let mut lines: Vec<(f32, f32, Vec<ExtractedGlyph>)> = Vec::new(); // (avg_baseline_y, avg_h, glyphs)
    for g in glyphs.drain(..) {
        let tol = (g.height * 0.48).max(3.5);
        let mut matched_idx = None;
        for idx in (0..lines.len()).rev() {
            let (ly, lh, _) = &lines[idx];
            let max_tol = tol.max(*lh * 0.48);
            if (g.baseline_y - *ly).abs() <= max_tol {
                matched_idx = Some(idx);
                break;
            }
            if g.baseline_y - *ly > max_tol * 2.5 {
                break;
            }
        }
        if let Some(idx) = matched_idx {
            let line = &mut lines[idx];
            let n = line.2.len() as f32;
            line.0 = (line.0 * n + g.baseline_y) / (n + 1.0);
            line.1 = (line.1 * n + g.height) / (n + 1.0);
            line.2.push(g);
        } else {
            lines.push((g.baseline_y, g.height, vec![g]));
        }
    }
    lines.sort_by(|a, b| a.0.total_cmp(&b.0));
    for (_, _, line_glyphs) in &mut lines {
        line_glyphs.sort_by(|a, b| a.x0.total_cmp(&b.x0));
    }
    lines
}

/// Detects a 2-column vertical gutter in academic/newsletter PDFs so search reads all of
/// column 1 top-to-bottom before column 2 instead of interleaving across the gutter!
fn detect_two_column_split(glyphs: &[ExtractedGlyph]) -> Option<(f32, f32, f32)> {
    if glyphs.len() < 48 {
        return None;
    }
    let mut min_x = f32::MAX;
    let mut max_x = f32::MIN;
    for g in glyphs {
        if g.x0 < min_x {
            min_x = g.x0;
        }
        if g.x1 > max_x {
            max_x = g.x1;
        }
    }
    let span = max_x - min_x;
    if span < 220.0 {
        return None;
    }

    const BINS: usize = 64;
    let bin_w = span / BINS as f32;
    let mut bin_counts = [0u32; BINS];
    for g in glyphs {
        if g.text.trim().is_empty() {
            continue;
        }
        let b0 = (((g.x0 - min_x) / bin_w).floor() as isize).clamp(0, (BINS - 1) as isize) as usize;
        let b1 = (((g.x1 - min_x) / bin_w).floor() as isize).clamp(0, (BINS - 1) as isize) as usize;
        for b in b0..=b1 {
            bin_counts[b] = bin_counts[b].saturating_add(1);
        }
    }

    // Look for a clear quiet gutter in central band [36% .. 64%] of page width
    let search_lo = (BINS * 36) / 100;
    let search_hi = (BINS * 64) / 100;
    let max_gutter_noise = (glyphs.len() as u32 / 120).max(2);

    let mut best_start = 0usize;
    let mut best_len = 0usize;
    let mut cur_start = 0usize;
    let mut cur_len = 0usize;

    for b in search_lo..=search_hi {
        if bin_counts[b] <= max_gutter_noise {
            if cur_len == 0 {
                cur_start = b;
            }
            cur_len += 1;
            if cur_len > best_len {
                best_len = cur_len;
                best_start = cur_start;
            }
        } else {
            cur_len = 0;
        }
    }

    let gutter_w = best_len as f32 * bin_w;
    if best_len < 2 || gutter_w < 10.0 {
        return None;
    }

    let split_x = min_x + (best_start as f32 + best_len as f32 * 0.5) * bin_w;
    let left_cnt = glyphs.iter().filter(|g| (g.x0 + g.x1) * 0.5 < split_x).count();
    let right_cnt = glyphs.len() - left_cnt;
    if left_cnt * 4 < glyphs.len() || right_cnt * 4 < glyphs.len() {
        return None;
    }

    // Estimate vertical band where columns exist (excluding full-width title/footer lines)
    let gutter_x0 = min_x + best_start as f32 * bin_w;
    let gutter_x1 = min_x + (best_start + best_len) as f32 * bin_w;
    let mut col_top = f32::MAX;
    let mut col_bot = f32::MIN;
    let mut left_ys = Vec::new();
    let mut right_ys = Vec::new();
    for g in glyphs {
        if g.x0 < gutter_x0 && g.x1 > gutter_x1 {
            continue; // spans gutter
        }
        let cx = (g.x0 + g.x1) * 0.5;
        if cx < gutter_x0 {
            left_ys.push(g.baseline_y);
        } else if cx > gutter_x1 {
            right_ys.push(g.baseline_y);
        }
    }
    if left_ys.len() < 16 || right_ys.len() < 16 {
        return None;
    }
    for &y in left_ys.iter().chain(right_ys.iter()) {
        if y < col_top {
            col_top = y;
        }
        if y > col_bot {
            col_bot = y;
        }
    }
    Some((split_x, col_top - 4.0, col_bot + 4.0))
}

fn reconstruct_reading_order(glyphs: Vec<ExtractedGlyph>) -> PageTextIndex {
    if glyphs.is_empty() {
        return PageTextIndex {
            display_text: String::new(),
            char_rects: Vec::new(),
            char_byte_offsets: vec![0],
        };
    }

    // 1. Detect 2-column pages vs single-column pages & order visual lines cleanly
    let lines: Vec<(f32, f32, Vec<ExtractedGlyph>)> =
        if let Some((split_x, col_top, col_bot)) = detect_two_column_split(&glyphs) {
            let mut header = Vec::new();
            let mut left_col = Vec::new();
            let mut right_col = Vec::new();
            let mut footer = Vec::new();
            for g in glyphs {
                if g.baseline_y < col_top {
                    header.push(g);
                } else if g.baseline_y > col_bot {
                    footer.push(g);
                } else if (g.x0 + g.x1) * 0.5 < split_x {
                    left_col.push(g);
                } else {
                    right_col.push(g);
                }
            }
            let mut ordered = group_glyphs_into_lines(header);
            ordered.extend(group_glyphs_into_lines(left_col));
            ordered.extend(group_glyphs_into_lines(right_col));
            ordered.extend(group_glyphs_into_lines(footer));
            ordered
        } else {
            group_glyphs_into_lines(glyphs)
        };

    // 3. Emit characters with space-gap insertion, ligature decomposition, and hyphenation joining
    let mut display_text = String::with_capacity(1024);
    let mut char_rects: Vec<[f32; 4]> = Vec::with_capacity(1024);
    let mut char_byte_offsets: Vec<usize> = Vec::with_capacity(1025);

    let push_char = |ch: char,
                     rect: [f32; 4],
                     display_text: &mut String,
                     char_rects: &mut Vec<[f32; 4]>,
                     char_byte_offsets: &mut Vec<usize>| {
        char_byte_offsets.push(display_text.len());
        display_text.push(ch);
        char_rects.push(rect);
    };

    for line_idx in 0..lines.len() {
        let line_glyphs = &lines[line_idx].2;
        let line_h = lines[line_idx].1.max(6.0);

        // Handle inter-line separator & hyphenation joining (`word-\nnext` -> `wordnext`)
        if line_idx > 0 && !display_text.is_empty() {
            let trimmed_ends_hyphen = display_text.ends_with('-') || display_text.ends_with('\u{00AD}');
            let next_starts_alpha = line_glyphs
                .first()
                .and_then(|g| g.text.chars().next())
                .map(|c| c.is_alphabetic())
                .unwrap_or(false);

            if trimmed_ends_hyphen && next_starts_alpha && display_text.len() >= 2 {
                // Pop trailing hyphen so hyphenated words across line breaks match seamlessly!
                display_text.pop();
                char_rects.pop();
                char_byte_offsets.pop();
            } else if !display_text.ends_with(' ') && !display_text.ends_with('\n') {
                let last_rect = char_rects.last().copied().unwrap_or([0.0; 4]);
                push_char(
                    ' ',
                    [last_rect[2], last_rect[1], last_rect[2] + 1.0, last_rect[3]],
                    &mut display_text,
                    &mut char_rects,
                    &mut char_byte_offsets,
                );
            }
        }

        let mut prev_x1: Option<f32> = None;
        let mut prev_y0 = 0.0f32;
        let mut prev_y1 = 0.0f32;

        for g in line_glyphs {
            // Insert synthetic space when horizontal gap clearly separates words
            if let Some(px1) = prev_x1 {
                let gap = g.x0 - px1;
                let space_thresh = (line_h * 0.20).max(1.8);
                let already_space = display_text.ends_with(' ')
                    || g.text.starts_with(' ');
                if gap > space_thresh && !already_space {
                    push_char(
                        ' ',
                        [px1, prev_y0.min(g.y0), g.x0, prev_y1.max(g.y1)],
                        &mut display_text,
                        &mut char_rects,
                        &mut char_byte_offsets,
                    );
                }
            }

            // Expand ligatures & multi-char BfStrings, subdividing rect proportionally
            let mut expanded = String::with_capacity(g.text.len());
            for ch in g.text.chars() {
                if let Some(lig) = decompose_ligature(ch) {
                    expanded.push_str(lig);
                } else {
                    expanded.push(ch);
                }
            }

            let count = expanded.chars().count();
            if count == 1 {
                let ch = expanded.chars().next().unwrap();
                push_char(
                    ch,
                    [g.x0, g.y0, g.x1, g.y1],
                    &mut display_text,
                    &mut char_rects,
                    &mut char_byte_offsets,
                );
            } else if count > 1 {
                let step = (g.x1 - g.x0) / (count as f32);
                for (ci, ch) in expanded.chars().enumerate() {
                    let cx0 = g.x0 + step * (ci as f32);
                    let cx1 = cx0 + step;
                    push_char(
                        ch,
                        [cx0, g.y0, cx1, g.y1],
                        &mut display_text,
                        &mut char_rects,
                        &mut char_byte_offsets,
                    );
                }
            }

            prev_x1 = Some(g.x1);
            prev_y0 = g.y0;
            prev_y1 = g.y1;
        }
    }

    char_byte_offsets.push(display_text.len());
    PageTextIndex {
        display_text,
        char_rects,
        char_byte_offsets,
    }
}

/// Searches a single extracted `PageTextIndex` and returns all exact matches with merged per-line
/// highlight boxes and readable context snippets.
pub fn search_page_text(
    page_index: u32,
    page_text: &PageTextIndex,
    query: &str,
    case_sensitive: bool,
    whole_word: bool,
    ignore_accents: bool,
) -> Vec<PdfSearchHit> {
    if query.is_empty() || page_text.display_text.is_empty() {
        return Vec::new();
    }
    let norm_needle = normalize_query(query, case_sensitive, ignore_accents);
    if norm_needle.is_empty() {
        return Vec::new();
    }

    let (norm_text, norm_to_display_byte) =
        normalize_with_byte_map(&page_text.display_text, case_sensitive, ignore_accents);
    let norm_bytes = norm_text.as_bytes();
    let needle_bytes = norm_needle.as_bytes();
    if needle_bytes.len() > norm_bytes.len() {
        return Vec::new();
    }

    let finder = memmem::Finder::new(needle_bytes);
    let mut hits = Vec::new();
    let mut pos = 0usize;

    while pos + needle_bytes.len() <= norm_bytes.len() {
        let Some(rel) = finder.find(&norm_bytes[pos..]) else {
            break;
        };
        let n_start = pos + rel;
        let n_end = n_start + needle_bytes.len();
        if whole_word && !is_whole_word_match(&norm_text, n_start, n_end) {
            pos = n_start + 1;
            continue;
        }

        let disp_byte_start = norm_to_display_byte[n_start];
        let disp_byte_end = norm_to_display_byte[n_end];

        let char_start = page_text
            .char_byte_offsets
            .partition_point(|&b| b < disp_byte_start)
            .min(page_text.char_rects.len().saturating_sub(1));
        let char_end = page_text
            .char_byte_offsets
            .partition_point(|&b| b < disp_byte_end)
            .clamp(char_start + 1, page_text.char_rects.len());

        let rects = merge_char_rects_by_line(&page_text.char_rects[char_start..char_end]);
        let snippet = extract_snippet(&page_text.display_text, disp_byte_start, disp_byte_end);

        hits.push(PdfSearchHit {
            page_index,
            rects,
            snippet,
        });
        pos = n_end.max(n_start + 1);
    }

    hits
}

/// Merges adjacent character bounding boxes on the same visual line into clean highlight rectangles.
pub(crate) fn merge_char_rects_by_line(rects: &[[f32; 4]]) -> Vec<[f32; 4]> {
    let mut merged: Vec<[f32; 4]> = Vec::new();
    for &r in rects {
        if r[2] <= r[0] && r[3] <= r[1] {
            continue;
        }
        if let Some(last) = merged.last_mut() {
            let last_h = (last[3] - last[1]).max(4.0);
            let same_line = (r[1] - last[1]).abs() < last_h * 0.75
                && (r[3] - last[3]).abs() < last_h * 0.75
                && r[0] >= last[0] - last_h * 0.5;
            if same_line {
                last[0] = last[0].min(r[0]);
                last[1] = last[1].min(r[1]);
                last[2] = last[2].max(r[2]);
                last[3] = last[3].max(r[3]);
                continue;
            }
        }
        merged.push(r);
    }
    merged
}

fn extract_snippet(text: &str, start_byte: usize, end_byte: usize) -> String {
    let s = floor_char_boundary(text, start_byte.saturating_sub(32));
    let e = ceil_char_boundary(text, (end_byte + 48).min(text.len()));
    let mut out = String::with_capacity(e - s + 6);
    if s > 0 {
        out.push('…');
    }
    out.push_str(text[s..e].trim());
    if e < text.len() {
        out.push('…');
    }
    out.replace(['\n', '\r', '|'], " ")
}

fn floor_char_boundary(s: &str, mut idx: usize) -> usize {
    idx = idx.min(s.len());
    while idx > 0 && !s.is_char_boundary(idx) {
        idx -= 1;
    }
    idx
}

fn ceil_char_boundary(s: &str, mut idx: usize) -> usize {
    idx = idx.min(s.len());
    while idx < s.len() && !s.is_char_boundary(idx) {
        idx += 1;
    }
    idx
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_word_glyphs(word: &str, x_start: f32, y: f32) -> Vec<ExtractedGlyph> {
        word.chars()
            .enumerate()
            .map(|(i, c)| {
                let x0 = x_start + i as f32 * 6.0;
                ExtractedGlyph {
                    text: c.to_string(),
                    x0,
                    y0: y - 9.0,
                    x1: x0 + 5.5,
                    y1: y + 2.0,
                    baseline_y: y,
                    height: 11.0,
                }
            })
            .collect()
    }

    #[test]
    fn two_column_pdf_reading_order_keeps_columns_separate() {
        let mut glyphs = Vec::new();
        for row in 0..8 {
            let y = 100.0 + row as f32 * 16.0;
            glyphs.extend(mk_word_glyphs(&format!("Left{row}"), 40.0, y));
            glyphs.extend(mk_word_glyphs(&format!("Right{row}"), 340.0, y));
        }
        let idx = reconstruct_reading_order(glyphs);
        let pos_left7 = idx.display_text.find("Left7").unwrap();
        let pos_right0 = idx.display_text.find("Right0").unwrap();
        assert!(
            pos_left7 < pos_right0,
            "Left column must finish before Right column starts, got: {}",
            idx.display_text
        );
    }
}
