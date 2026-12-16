//! Fase 3: Unified vector Display List + single `vello_cpu` + `usvg` + `skrifa` rasterizer
//! + parallel cancelable Unicode/accent-insensitive geometric search (shared by DOCX & PPTX).

use crate::fonts::FontStore;
use kurbo::{Affine, BezPath, Cap, Join, Point, Rect, RoundedRect, Shape as _, Stroke};
use parking_lot::{Mutex, RwLock};
use rayon::prelude::*;
use skrifa::raw::FontRef;
use skrifa::MetadataProvider;
use std::cell::RefCell;
use std::collections::HashMap;
use std::io::Cursor;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use vello_cpu::color::{AlphaColor, Srgb};
use vello_cpu::peniko::{Blob, Fill, FontData, ImageAlphaType, ImageQuality, ImageSampler};
use vello_cpu::{
    Glyph, Image, ImageSource, PixelMetadata, Pixmap, RasterizerSettings, RenderContext,
    RenderMode, RenderSettings, Resources, TargetInit,
};

const MAX_EMBEDDED_IMAGE_DIM: u32 = 2048;

thread_local! {
    static VELLO_RESOURCES: RefCell<Resources> = RefCell::new(Resources::new());
}

/// Pre-parsed SVG tree & pre-extracted `<text>` labels so zoom/pan tiles never re-parse XML.
#[derive(Debug)]
pub struct ParsedSvg {
    pub tree: usvg::Tree,
    pub labels: Vec<SvgTextLabel>,
}

#[derive(Debug, Clone)]
pub struct SvgTextLabel {
    pub xform: Affine,
    pub x: f32,
    pub y: f32,
    pub text: String,
    pub font_size_pt: f32,
    pub bold: bool,
    pub argb: u32,
}

pub const DEFAULT_PAGE_GAP_PT: f32 = 12.0;

#[derive(Debug, Clone)]
pub enum PathCmd {
    MoveTo(f64, f64),
    LineTo(f64, f64),
    QuadTo(f64, f64, f64, f64),
    CurveTo(f64, f64, f64, f64, f64, f64),
    Close,
}

#[derive(Debug, Clone)]
pub enum DrawOp {
    FillRect {
        x: f32,
        y: f32,
        w: f32,
        h: f32,
        argb: u32,
        rx: f32,
    },
    StrokeRect {
        x: f32,
        y: f32,
        w: f32,
        h: f32,
        argb: u32,
        width_pt: f32,
        rx: f32,
        dashed: bool,
    },
    Line {
        x0: f32,
        y0: f32,
        x1: f32,
        y1: f32,
        argb: u32,
        width_pt: f32,
        dashed: bool,
    },
    Path {
        commands: Vec<PathCmd>,
        fill_argb: Option<u32>,
        stroke_argb: Option<u32>,
        stroke_width_pt: f32,
        transform: [f64; 6],
    },
    TextRun {
        x: f32,
        baseline_y: f32,
        text: String,
        font_family: String,
        font_size_pt: f32,
        bold: bool,
        italic: bool,
        underline: bool,
        strike: bool,
        argb: u32,
        transform: [f64; 6],
    },
    RasterImage {
        x: f32,
        y: f32,
        w: f32,
        h: f32,
        pixmap: Arc<Pixmap>,
        /// Normalized crop insets `[left, top, right, bottom]` in `0.0..1.0`.
        crop: [f32; 4],
        rotation_deg: f64,
        flip_h: bool,
        flip_v: bool,
    },
    Svg {
        x: f32,
        y: f32,
        w: f32,
        h: f32,
        svg_xml: String,
    },
}

/// Per-character geometric text map for exact search highlight rects & snippets.
#[derive(Debug, Clone, Default)]
pub struct PageTextMap {
    pub chars: Vec<char>,
    /// `[x0, y0, x1, y1]` in page points (top-down origin) for each char in `chars`.
    pub boxes: Vec<[f32; 4]>,
}

impl PageTextMap {
    pub fn push_char(&mut self, ch: char, bbox: [f32; 4]) {
        self.chars.push(ch);
        self.boxes.push(bbox);
    }

    pub fn push_space_if_needed(&mut self) {
        if let Some(&last) = self.chars.last() {
            if !last.is_whitespace() {
                let b = self.boxes.last().copied().unwrap_or([0.0; 4]);
                self.chars.push(' ');
                self.boxes.push([b[2], b[1], b[2], b[3]]);
            }
        }
    }

    pub fn push_newline_if_needed(&mut self) {
        if let Some(&last) = self.chars.last() {
            if last != '\n' {
                let b = self.boxes.last().copied().unwrap_or([0.0; 4]);
                self.chars.push('\n');
                self.boxes.push([b[2], b[1], b[2], b[3]]);
            }
        }
    }
}

#[derive(Debug, Clone)]
pub struct DisplayPage {
    pub width_pt: f32,
    pub height_pt: f32,
    pub y_offset_pt: f32,
    pub bg_argb: u32,
    pub ops: Vec<DrawOp>,
    pub text_map: PageTextMap,
    /// Speaker notes (PPTX) or page notes, also searchable!
    pub notes: String,
}

#[derive(Debug, Clone)]
pub struct OfficeSearchHit {
    pub page_index: usize,
    /// Bounding rects in page points (empty if hit is inside speaker notes).
    pub rects: Vec<[f32; 4]>,
    pub snippet: String,
    pub in_notes: bool,
}

#[derive(Debug, Clone, Default)]
pub struct OfficeSearchState {
    pub generation: u64,
    pub query: String,
    pub hits: Vec<OfficeSearchHit>,
    pub hits_by_page: HashMap<usize, Vec<usize>>,
    pub scanned_pages: usize,
    pub total_pages: usize,
    pub done: bool,
}

pub struct DisplayDocument {
    pub pages: Vec<DisplayPage>,
    /// Pre-parsed SVGs keyed by `(page_index, op_index)` so zoom/pan tiles never re-parse SVG XML.
    parsed_svgs: HashMap<(usize, usize), Arc<ParsedSvg>>,
    /// Optional fast in-memory relayout callback (used by DOCX mobile-reflow toggle without re-unzipping).
    relayout_fn: Option<Arc<dyn Fn(f32) -> DisplayDocument + Send + Sync>>,
    pub total_height_pt: f32,
    pub max_width_pt: f32,
    pub page_gap_pt: f32,
    search_gen: AtomicU64,
    search_state: Arc<RwLock<OfficeSearchState>>,
    search_cancel: Mutex<Option<Arc<AtomicBool>>>,
    search_scanned: Arc<AtomicUsize>,
}

impl DisplayDocument {
    pub fn from_pages(mut pages: Vec<DisplayPage>, page_gap_pt: f32) -> Self {
        let mut y = 0.0f32;
        let mut max_w = 1.0f32;
        let n_pages = pages.len();
        let mut parsed_svgs = HashMap::new();
        for (i, p) in pages.iter_mut().enumerate() {
            p.y_offset_pt = y;
            max_w = max_w.max(p.width_pt);
            y += p.height_pt;
            if i + 1 < n_pages {
                y += page_gap_pt;
            }
            for (op_idx, op) in p.ops.iter().enumerate() {
                if let DrawOp::Svg { svg_xml, .. } = op {
                    if let Some(parsed) = parse_svg_once(svg_xml) {
                        parsed_svgs.insert((i, op_idx), Arc::new(parsed));
                    }
                }
            }
        }
        Self {
            pages,
            parsed_svgs,
            relayout_fn: None,
            total_height_pt: y.max(1.0),
            max_width_pt: max_w,
            page_gap_pt,
            search_gen: AtomicU64::new(0),
            search_state: Arc::new(RwLock::new(OfficeSearchState::default())),
            search_cancel: Mutex::new(None),
            search_scanned: Arc::new(AtomicUsize::new(0)),
        }
    }

    pub fn with_relayout_fn<F>(mut self, f: F) -> Self
    where
        F: Fn(f32) -> DisplayDocument + Send + Sync + 'static,
    {
        self.relayout_fn = Some(Arc::new(f));
        self
    }

    /// Re-layouts an already-parsed document at a new `mobile_width_pt` (0.0 = standard paginated)
    /// without re-reading disk, re-decrypting, or re-unzipping the OOXML archive!
    pub fn relayout(&self, mobile_width_pt: f32) -> Option<Arc<DisplayDocument>> {
        let f = self.relayout_fn.as_ref()?.clone();
        let mut next = f(mobile_width_pt);
        next.relayout_fn = Some(f);
        Some(Arc::new(next))
    }

    pub fn page_count(&self) -> usize {
        self.pages.len()
    }

    /// Flat geometry array matching `ContinuousPdfView`: `[widthPt, heightPt, yOffsetPt, ...]`
    pub fn geometry_flat(&self) -> Vec<f32> {
        let mut out = Vec::with_capacity(self.pages.len() * 3);
        for p in &self.pages {
            out.push(p.width_pt);
            out.push(p.height_pt);
            out.push(p.y_offset_pt);
        }
        out
    }

    pub fn slide_notes(&self, page_index: usize) -> &str {
        self.pages
            .get(page_index)
            .map(|p| p.notes.as_str())
            .unwrap_or("")
    }

    /// Renders a full page at the exact target dimensions into premultiplied RGBA8888 bytes.
    pub fn render_full_page(&self, page_index: usize, width_px: u32, height_px: u32) -> Option<Vec<u8>> {
        let page = self.pages.get(page_index)?;
        let w = width_px.clamp(1, 4096);
        let h = height_px.clamp(1, 4096);
        let scale_x = w as f64 / page.width_pt.max(1.0) as f64;
        let scale_y = h as f64 / page.height_pt.max(1.0) as f64;
        let scale = scale_x.min(scale_y);
        Some(rasterize_page(
            page_index,
            page,
            &self.parsed_svgs,
            scale,
            0.0,
            0.0,
            w as u16,
            h as u16,
        ))
    }

    /// Renders a crisp 1:1 viewport region of `page_index` at `scale` (px/pt) starting at `(vx, vy)` px.
    pub fn render_region(
        &self,
        page_index: usize,
        scale: f32,
        vx: i32,
        vy: i32,
        vw: u32,
        vh: u32,
    ) -> Option<Vec<u8>> {
        let page = self.pages.get(page_index)?;
        let w = vw.clamp(1, 4096) as u16;
        let h = vh.clamp(1, 4096) as u16;
        let s = (scale as f64).clamp(0.1, 16.0);
        Some(rasterize_page(
            page_index,
            page,
            &self.parsed_svgs,
            s,
            vx as f64,
            vy as f64,
            w,
            h,
        ))
    }

    /// Cancels any active search immediately and bumps generation token.
    pub fn cancel_search(&self) {
        self.search_gen.fetch_add(1, Ordering::AcqRel);
        if let Some(flag) = self.search_cancel.lock().take() {
            flag.store(true, Ordering::Relaxed);
        }
    }

    /// Launches a parallel cancelable Unicode/accent-insensitive search across all pages + speaker notes.
    /// Returns a monotonic `search_gen` token to prevent stale UI polling races.
    pub fn start_search_async(
        self: &Arc<Self>,
        query: &str,
        case_sensitive: bool,
        whole_word: bool,
    ) -> u64 {
        if let Some(flag) = self.search_cancel.lock().take() {
            flag.store(true, Ordering::Relaxed);
        }
        let search_gen = self.search_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let trimmed = query.trim();
        if trimmed.is_empty() {
            let mut st = self.search_state.write();
            *st = OfficeSearchState {
                generation: search_gen,
                query: String::new(),
                hits: Vec::new(),
                hits_by_page: HashMap::new(),
                scanned_pages: self.pages.len(),
                total_pages: self.pages.len(),
                done: true,
            };
            return search_gen;
        }

        let cancel = Arc::new(AtomicBool::new(false));
        *self.search_cancel.lock() = Some(cancel.clone());
        self.search_scanned.store(0, Ordering::Relaxed);
        {
            let mut st = self.search_state.write();
            *st = OfficeSearchState {
                generation: search_gen,
                query: trimmed.to_string(),
                hits: Vec::new(),
                hits_by_page: HashMap::new(),
                scanned_pages: 0,
                total_pages: self.pages.len(),
                done: false,
            };
        }

        let doc = self.clone();
        let q_owned = trimmed.to_string();
        std::thread::spawn(move || {
            let needle = normalize_search_str(&q_owned, case_sensitive);
            if needle.is_empty() {
                let mut st = doc.search_state.write();
                if st.generation == search_gen {
                    st.done = true;
                }
                return;
            }
            let needle_chars: Vec<char> = needle.chars().collect();

            let page_results: Vec<(usize, Vec<OfficeSearchHit>)> = (0..doc.pages.len())
                .into_par_iter()
                .map(|page_idx| {
                    if cancel.load(Ordering::Relaxed)
                        || doc.search_gen.load(Ordering::Acquire) != search_gen
                    {
                        return (page_idx, Vec::new());
                    }
                    let page = &doc.pages[page_idx];
                    let mut local_hits = search_page_text_map(
                        page_idx,
                        &page.text_map,
                        &needle_chars,
                        case_sensitive,
                        whole_word,
                    );
                    if !page.notes.is_empty() && !cancel.load(Ordering::Relaxed) {
                        search_notes_string(
                            page_idx,
                            &page.notes,
                            &needle_chars,
                            case_sensitive,
                            whole_word,
                            &mut local_hits,
                        );
                    }
                    doc.search_scanned.fetch_add(1, Ordering::Relaxed);
                    (page_idx, local_hits)
                })
                .collect();

            if cancel.load(Ordering::Relaxed) || doc.search_gen.load(Ordering::Acquire) != search_gen {
                return;
            }

            let mut all_hits = Vec::new();
            let mut by_page: HashMap<usize, Vec<usize>> = HashMap::new();
            for (page_idx, mut hits) in page_results {
                for h in hits.drain(..) {
                    let idx = all_hits.len();
                    by_page.entry(page_idx).or_default().push(idx);
                    all_hits.push(h);
                }
            }
            let mut st = doc.search_state.write();
            if st.generation != search_gen {
                return;
            }
            st.hits = all_hits;
            st.hits_by_page = by_page;
            st.scanned_pages = doc.pages.len();
            st.total_pages = doc.pages.len();
            st.done = true;
        });
        search_gen
    }

    /// Synchronous search helper (convenient for tests & immediate lookups).
    pub fn search_sync(
        &self,
        query: &str,
        case_sensitive: bool,
        whole_word: bool,
    ) -> Vec<OfficeSearchHit> {
        let needle = normalize_search_str(query.trim(), case_sensitive);
        if needle.is_empty() {
            return Vec::new();
        }
        let needle_chars: Vec<char> = needle.chars().collect();
        let mut all_hits = Vec::new();
        for (page_idx, page) in self.pages.iter().enumerate() {
            let mut local = search_page_text_map(
                page_idx,
                &page.text_map,
                &needle_chars,
                case_sensitive,
                whole_word,
            );
            if !page.notes.is_empty() {
                search_notes_string(
                    page_idx,
                    &page.notes,
                    &needle_chars,
                    case_sensitive,
                    whole_word,
                    &mut local,
                );
            }
            all_hits.extend(local);
        }
        all_hits
    }

    /// `[hitCount, scannedPages, totalPages, isDone]` gated by `search_gen`.
    pub fn search_status(&self, search_gen: u64) -> [i32; 4] {
        let st = self.search_state.read();
        if search_gen != 0 && st.generation != search_gen {
            return [0, 0, self.pages.len() as i32, 0];
        }
        let scanned = if st.done {
            st.total_pages
        } else {
            self.search_scanned.load(Ordering::Relaxed).min(st.total_pages)
        };
        [
            st.hits.len() as i32,
            scanned as i32,
            st.total_pages as i32,
            if st.done { 1 } else { 0 },
        ]
    }

    /// Flat highlight rects for `page_index`: `[x0, y0, x1, y1, isActive, ...]`
    pub fn page_highlights(&self, search_gen: u64, page_index: usize, active_hit_index: i32) -> Vec<f32> {
        let st = self.search_state.read();
        if search_gen != 0 && st.generation != search_gen {
            return Vec::new();
        }
        let Some(indices) = st.hits_by_page.get(&page_index) else {
            return Vec::new();
        };
        let mut out = Vec::with_capacity(indices.len() * 5);
        for &hit_idx in indices {
            if let Some(hit) = st.hits.get(hit_idx) {
                let active = if hit_idx as i32 == active_hit_index {
                    1.0f32
                } else {
                    0.0f32
                };
                for r in &hit.rects {
                    out.push(r[0]);
                    out.push(r[1]);
                    out.push(r[2]);
                    out.push(r[3]);
                    out.push(active);
                }
            }
        }
        out
    }

    /// Focus tuple `[pageIndex, x0, y0, x1, y1]` for `hit_index`.
    pub fn search_hit_focus(&self, search_gen: u64, hit_index: usize) -> Option<[f32; 5]> {
        let st = self.search_state.read();
        if search_gen != 0 && st.generation != search_gen {
            return None;
        }
        let hit = st.hits.get(hit_index)?;
        let r = hit.rects.first().copied().unwrap_or([0.0, 0.0, 0.0, 0.0]);
        Some([hit.page_index as f32, r[0], r[1], r[2], r[3]])
    }

    /// Snippets for the results drawer: each entry formatted as `"<page1based>|<snippet>"`.
    pub fn search_hit_snippets(&self, search_gen: u64, start: usize, count: usize) -> Vec<String> {
        let st = self.search_state.read();
        if search_gen != 0 && st.generation != search_gen {
            return Vec::new();
        }
        st.hits
            .iter()
            .skip(start)
            .take(count)
            .map(|h| {
                if h.in_notes {
                    format!("{}|[Notas] {}", h.page_index + 1, h.snippet)
                } else {
                    format!("{}|{}", h.page_index + 1, h.snippet)
                }
            })
            .collect()
    }
}

// ============================================================================
// Unicode Accent-Insensitive Geometric Search Helpers
// ============================================================================

fn strip_diacritic(ch: char) -> char {
    match ch {
        'á' | 'à' | 'â' | 'ä' | 'ã' | 'å' => 'a',
        'Á' | 'À' | 'Â' | 'Ä' | 'Ã' | 'Å' => 'A',
        'é' | 'è' | 'ê' | 'ë' => 'e',
        'É' | 'È' | 'Ê' | 'Ë' => 'E',
        'í' | 'ì' | 'î' | 'ï' => 'i',
        'Í' | 'Ì' | 'Î' | 'Ï' => 'I',
        'ó' | 'ò' | 'ô' | 'ö' | 'õ' => 'o',
        'Ó' | 'Ò' | 'Ô' | 'Ö' | 'Õ' => 'O',
        'ú' | 'ù' | 'û' | 'ü' => 'u',
        'Ú' | 'Ù' | 'Û' | 'Ü' => 'U',
        'ñ' => 'n',
        'Ñ' => 'N',
        'ç' => 'c',
        'Ç' => 'C',
        'ý' | 'ÿ' => 'y',
        'Ý' => 'Y',
        _ => ch,
    }
}

fn normalize_char(ch: char, case_sensitive: bool) -> char {
    let base = strip_diacritic(ch);
    if case_sensitive {
        base
    } else {
        base.to_lowercase().next().unwrap_or(base)
    }
}

fn normalize_search_str(s: &str, case_sensitive: bool) -> String {
    s.chars()
        .map(|c| {
            if c.is_whitespace() {
                ' '
            } else {
                normalize_char(c, case_sensitive)
            }
        })
        .collect()
}

fn is_word_char(c: char) -> bool {
    c.is_alphanumeric() || c == '_'
}

fn search_page_text_map(
    page_index: usize,
    map: &PageTextMap,
    needle: &[char],
    case_sensitive: bool,
    whole_word: bool,
) -> Vec<OfficeSearchHit> {
    if needle.is_empty() || map.chars.len() < needle.len() {
        return Vec::new();
    }
    let norm: Vec<char> = map
        .chars
        .iter()
        .map(|&c| {
            if c.is_whitespace() {
                ' '
            } else {
                normalize_char(c, case_sensitive)
            }
        })
        .collect();

    let mut hits = Vec::new();
    let nlen = needle.len();
    let first_ch = needle[0];
    let mut i = 0usize;
    let limit = norm.len() - nlen;
    while i <= limit {
        // Fast scan for first character before comparing full slice
        if norm[i] != first_ch {
            i += 1;
            continue;
        }
        if nlen == 1 || norm[i + 1..i + nlen] == needle[1..] {
            let boundary_ok = if whole_word {
                let left_ok = i == 0 || !is_word_char(map.chars[i - 1]);
                let right_ok = i + nlen >= map.chars.len() || !is_word_char(map.chars[i + nlen]);
                left_ok && right_ok
            } else {
                true
            };
            if boundary_ok {
                let rects = merge_char_boxes(&map.boxes[i..i + nlen]);
                let snip_start = i.saturating_sub(28);
                let snip_end = (i + nlen + 36).min(map.chars.len());
                let snippet: String = map.chars[snip_start..snip_end]
                    .iter()
                    .map(|&c| if c == '\n' || c == '\r' { ' ' } else { c })
                    .collect();
                hits.push(OfficeSearchHit {
                    page_index,
                    rects,
                    snippet: snippet.trim().to_string(),
                    in_notes: false,
                });
                i += nlen;
                continue;
            }
        }
        i += 1;
    }
    hits
}

fn search_notes_string(
    page_index: usize,
    notes: &str,
    needle: &[char],
    case_sensitive: bool,
    whole_word: bool,
    out: &mut Vec<OfficeSearchHit>,
) {
    let raw: Vec<char> = notes.chars().collect();
    if needle.is_empty() || raw.len() < needle.len() {
        return;
    }
    let norm: Vec<char> = raw
        .iter()
        .map(|&c| {
            if c.is_whitespace() {
                ' '
            } else {
                normalize_char(c, case_sensitive)
            }
        })
        .collect();
    let nlen = needle.len();
    let mut i = 0usize;
    while i + nlen <= norm.len() {
        if norm[i..i + nlen] == *needle {
            let boundary_ok = if whole_word {
                let left_ok = i == 0 || !is_word_char(raw[i - 1]);
                let right_ok = i + nlen >= raw.len() || !is_word_char(raw[i + nlen]);
                left_ok && right_ok
            } else {
                true
            };
            if boundary_ok {
                let s0 = i.saturating_sub(24);
                let s1 = (i + nlen + 32).min(raw.len());
                let snippet: String = raw[s0..s1]
                    .iter()
                    .map(|&c| if c == '\n' || c == '\r' { ' ' } else { c })
                    .collect();
                out.push(OfficeSearchHit {
                    page_index,
                    rects: Vec::new(),
                    snippet: snippet.trim().to_string(),
                    in_notes: true,
                });
                i += nlen;
                continue;
            }
        }
        i += 1;
    }
}

fn merge_char_boxes(boxes: &[[f32; 4]]) -> Vec<[f32; 4]> {
    let mut merged: Vec<[f32; 4]> = Vec::new();
    for &b in boxes {
        if b[2] <= b[0] && b[3] <= b[1] {
            continue;
        }
        if let Some(last) = merged.last_mut() {
            // Merge boxes on the same visual line
            let same_line = (last[1] - b[1]).abs() < (last[3] - last[1]).max(6.0) * 0.65;
            if same_line {
                last[0] = last[0].min(b[0]);
                last[1] = last[1].min(b[1]);
                last[2] = last[2].max(b[2]);
                last[3] = last[3].max(b[3]);
                continue;
            }
        }
        merged.push(b);
    }
    merged
}

// ============================================================================
// Metric-Exact Font Measurement & Word Wrapping (`skrifa`)
// ============================================================================

/// Per-run parsed font handle: parses OpenType tables ONCE per run instead of per character (100× faster)!
pub struct RunFontMeasurer<'a> {
    font_size_pt: f32,
    inner: Option<(skrifa::charmap::Charmap<'a>, skrifa::metrics::GlyphMetrics<'a>)>,
}

impl<'a> RunFontMeasurer<'a> {
    pub fn new(font_bytes: &'a [u8], font_size_pt: f32) -> Self {
        let inner = FontRef::from_index(font_bytes, 0).ok().map(|f| {
            let cm = f.charmap();
            let gm = f.glyph_metrics(
                skrifa::instance::Size::new(font_size_pt),
                skrifa::instance::LocationRef::default(),
            );
            (cm, gm)
        });
        Self {
            font_size_pt,
            inner,
        }
    }

    #[inline]
    pub fn char_advance(&self, ch: char) -> f32 {
        if let Some((ref cm, ref gm)) = self.inner {
            let gid = cm.map(ch).unwrap_or_default();
            return gm.advance_width(gid).unwrap_or(self.font_size_pt * 0.52);
        }
        self.font_size_pt * 0.52
    }

    #[inline]
    pub fn measure_str(&self, s: &str) -> f32 {
        let mut w = 0.0f32;
        for ch in s.chars() {
            w += self.char_advance(ch);
        }
        w
    }
}

pub fn measure_text_width(family: &str, bold: bool, italic: bool, font_size_pt: f32, text: &str) -> f32 {
    let bytes = FontStore::global().resolve_face(family, bold, italic);
    RunFontMeasurer::new(&bytes, font_size_pt).measure_str(text)
}

/// Decodes JPEG/PNG/WebP/GIF/BMP bytes into a premultiplied `vello_cpu::Pixmap` (fast pure-Rust),
/// automatically bounding dimensions to `MAX_EMBEDDED_IMAGE_DIM` (2048 px) so photo-heavy DOCX/PPTX
/// documents never OOM on mobile devices.
pub fn decode_raster_to_pixmap(bytes: &[u8]) -> Option<Arc<Pixmap>> {
    let make_pm = |rgba: Vec<u8>, w: u16, h: u16, has_alpha: bool| -> Arc<Pixmap> {
        let (final_rgba, fw, fh) = downscale_rgba_if_needed(rgba, w as u32, h as u32, MAX_EMBEDDED_IMAGE_DIM);
        Arc::new(Pixmap::from_parts(
            final_rgba,
            fw as u16,
            fh as u16,
            PixelMetadata {
                may_have_transparency: has_alpha,
                alpha_type: ImageAlphaType::AlphaPremultiplied,
            },
        ))
    };

    // Fast path: JPEG via zune-jpeg
    if bytes.len() >= 3 && bytes[0..3] == [0xFF, 0xD8, 0xFF] {
        let mut dec = zune_jpeg::JpegDecoder::new(Cursor::new(bytes));
        if let Ok(pixels) = dec.decode() {
            if let Some(info) = dec.info() {
                let w = info.width;
                let h = info.height;
                if w > 0 && h > 0 && w <= 8192 && h <= 8192 {
                    let mut rgba = Vec::with_capacity(w as usize * h as usize * 4);
                    if pixels.len() >= w as usize * h as usize * 3 {
                        for rgb in pixels.chunks_exact(3) {
                            rgba.extend_from_slice(&[rgb[0], rgb[1], rgb[2], 255]);
                        }
                        return Some(make_pm(rgba, w, h, false));
                    } else if pixels.len() >= w as usize * h as usize {
                        for &g in &pixels[..w as usize * h as usize] {
                            rgba.extend_from_slice(&[g, g, g, 255]);
                        }
                        return Some(make_pm(rgba, w, h, false));
                    }
                }
            }
        }
    }

    // Fast path: PNG via png crate
    if bytes.len() >= 8 && bytes[0..8] == [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A] {
        let mut decoder = png::Decoder::new(Cursor::new(bytes));
        decoder.set_transformations(png::Transformations::EXPAND | png::Transformations::STRIP_16);
        if let Ok(mut reader) = decoder.read_info() {
            if let Some(buf_size) = reader.output_buffer_size() {
                if buf_size <= 256 * 1024 * 1024 {
                    let mut buf = vec![0u8; buf_size];
                    if let Ok(info) = reader.next_frame(&mut buf) {
                        if info.width > 0 && info.height > 0 && info.width <= 8192 && info.height <= 8192 {
                            let w = info.width as u16;
                            let h = info.height as u16;
                            let raw = &buf[..info.buffer_size()];
                            let mut rgba = Vec::with_capacity(w as usize * h as usize * 4);
                            match info.color_type {
                                png::ColorType::Rgba => {
                                    for px in raw.chunks_exact(4) {
                                        rgba.extend_from_slice(&premul_rgba(px[0], px[1], px[2], px[3]));
                                    }
                                    return Some(make_pm(rgba, w, h, true));
                                }
                                png::ColorType::Rgb => {
                                    for px in raw.chunks_exact(3) {
                                        rgba.extend_from_slice(&[px[0], px[1], px[2], 255]);
                                    }
                                    return Some(make_pm(rgba, w, h, false));
                                }
                                png::ColorType::GrayscaleAlpha => {
                                    for px in raw.chunks_exact(2) {
                                        rgba.extend_from_slice(&premul_rgba(px[0], px[0], px[0], px[1]));
                                    }
                                    return Some(make_pm(rgba, w, h, true));
                                }
                                png::ColorType::Grayscale => {
                                    for &g in raw {
                                        rgba.extend_from_slice(&[g, g, g, 255]);
                                    }
                                    return Some(make_pm(rgba, w, h, false));
                                }
                                _ => {}
                            }
                        }
                    }
                }
            }
        }
    }

    // Fallback: WebP / GIF / BMP / ICO via `image` crate
    if let Ok(dyn_img) = image::load_from_memory(bytes) {
        let img = dyn_img.to_rgba8();
        let (w, h) = img.dimensions();
        if w > 0 && h > 0 && w <= 8192 && h <= 8192 {
            let mut rgba = Vec::with_capacity(w as usize * h as usize * 4);
            for px in img.as_raw().chunks_exact(4) {
                rgba.extend_from_slice(&premul_rgba(px[0], px[1], px[2], px[3]));
            }
            return Some(make_pm(rgba, w as u16, h as u16, true));
        }
    }

    None
}

fn downscale_rgba_if_needed(rgba: Vec<u8>, w: u32, h: u32, max_dim: u32) -> (Vec<u8>, u32, u32) {
    if w <= max_dim && h <= max_dim {
        return (rgba, w, h);
    }
    let (dst_w, dst_h) = if w >= h {
        (max_dim, ((h as u64 * max_dim as u64) / w as u64).max(1) as u32)
    } else {
        (((w as u64 * max_dim as u64) / h as u64).max(1) as u32, max_dim)
    };
    let mut out = vec![0u8; (dst_w as usize) * (dst_h as usize) * 4];
    let src_stride = (w as usize) * 4;
    let dst_stride = (dst_w as usize) * 4;
    for y in 0..dst_h as usize {
        let sy = (y * h as usize) / dst_h as usize;
        let src_row = &rgba[sy * src_stride..(sy + 1) * src_stride];
        let dst_row = &mut out[y * dst_stride..(y + 1) * dst_stride];
        for x in 0..dst_w as usize {
            let sx = (x * w as usize) / dst_w as usize;
            let sp = sx * 4;
            let dp = x * 4;
            dst_row[dp..dp + 4].copy_from_slice(&src_row[sp..sp + 4]);
        }
    }
    (out, dst_w, dst_h)
}

#[inline]
fn premul_rgba(r: u8, g: u8, b: u8, a: u8) -> [u8; 4] {
    if a == 255 {
        [r, g, b, a]
    } else if a == 0 {
        [0, 0, 0, 0]
    } else {
        let af = a as u16;
        [
            ((r as u16 * af + 127) / 255) as u8,
            ((g as u16 * af + 127) / 255) as u8,
            ((b as u16 * af + 127) / 255) as u8,
            a,
        ]
    }
}

#[inline]
pub fn argb_to_vello(argb: u32) -> AlphaColor<Srgb> {
    let a = ((argb >> 24) & 0xFF) as u8;
    let r = ((argb >> 16) & 0xFF) as u8;
    let g = ((argb >> 8) & 0xFF) as u8;
    let b = (argb & 0xFF) as u8;
    AlphaColor::from_rgba8(r, g, b, a)
}

// ============================================================================
// Single Unified `vello_cpu` + `usvg` Rasterizer
// ============================================================================

fn rasterize_page(
    page_index: usize,
    page: &DisplayPage,
    parsed_svgs: &HashMap<(usize, usize), Arc<ParsedSvg>>,
    scale: f64,
    vx: f64,
    vy: f64,
    out_w: u16,
    out_h: u16,
) -> Vec<u8> {
    VELLO_RESOURCES.with(|res_cell| {
        let mut resources = res_cell.borrow_mut();
        rasterize_page_with_resources(
            page_index,
            page,
            parsed_svgs,
            &mut resources,
            scale,
            vx,
            vy,
            out_w,
            out_h,
        )
    })
}

#[allow(clippy::too_many_arguments)]
fn rasterize_page_with_resources(
    page_index: usize,
    page: &DisplayPage,
    parsed_svgs: &HashMap<(usize, usize), Arc<ParsedSvg>>,
    resources: &mut Resources,
    scale: f64,
    vx: f64,
    vy: f64,
    out_w: u16,
    out_h: u16,
) -> Vec<u8> {
    let mut ctx = RenderContext::new_with(
        out_w,
        out_h,
        RenderSettings {
            num_threads: 0,
            ..RenderSettings::default()
        },
    );

    // Base viewport transform: page_pt * scale - (vx, vy)
    let base_xform = Affine::translate((-vx, -vy)) * Affine::scale(scale);

    // Paint page background
    ctx.set_transform(base_xform);
    ctx.set_paint(argb_to_vello(page.bg_argb));
    ctx.fill_rect(&Rect::new(0.0, 0.0, page.width_pt as f64, page.height_pt as f64));

    // Viewport culling bounds in page points
    let cull_min_x = (vx / scale) - 64.0;
    let cull_min_y = (vy / scale) - 64.0;
    let cull_max_x = ((vx + out_w as f64) / scale) + 64.0;
    let cull_max_y = ((vy + out_h as f64) / scale) + 64.0;

    for (op_idx, op) in page.ops.iter().enumerate() {
        match op {
            DrawOp::FillRect { x, y, w, h, argb, rx } => {
                if (*x as f64) > cull_max_x
                    || (*y as f64) > cull_max_y
                    || ((*x + *w) as f64) < cull_min_x
                    || ((*y + *h) as f64) < cull_min_y
                {
                    continue;
                }
                if ((*argb) >> 24) == 0 {
                    continue;
                }
                ctx.set_transform(base_xform);
                ctx.set_paint(argb_to_vello(*argb));
                if *rx > 0.1 {
                    let rr = RoundedRect::new(
                        *x as f64,
                        *y as f64,
                        (*x + *w) as f64,
                        (*y + *h) as f64,
                        (*rx as f64).min((*w as f64) * 0.5).min((*h as f64) * 0.5),
                    );
                    ctx.fill_path(&rr.to_path(0.1));
                } else {
                    ctx.fill_rect(&Rect::new(
                        *x as f64,
                        *y as f64,
                        (*x + *w) as f64,
                        (*y + *h) as f64,
                    ));
                }
            }
            DrawOp::StrokeRect {
                x,
                y,
                w,
                h,
                argb,
                width_pt,
                rx,
                dashed,
            } => {
                if (*x as f64) > cull_max_x
                    || (*y as f64) > cull_max_y
                    || ((*x + *w) as f64) < cull_min_x
                    || ((*y + *h) as f64) < cull_min_y
                {
                    continue;
                }
                if ((*argb) >> 24) == 0 || *width_pt <= 0.0 {
                    continue;
                }
                ctx.set_transform(base_xform);
                ctx.set_paint(argb_to_vello(*argb));
                let mut stroke = Stroke::new(*width_pt as f64);
                if *dashed {
                    stroke = stroke.with_dashes(0.0, [(*width_pt * 3.0) as f64, (*width_pt * 2.0) as f64]);
                }
                ctx.set_stroke(stroke);
                if *rx > 0.1 {
                    let rr = RoundedRect::new(
                        *x as f64,
                        *y as f64,
                        (*x + *w) as f64,
                        (*y + *h) as f64,
                        (*rx as f64).min((*w as f64) * 0.5).min((*h as f64) * 0.5),
                    );
                    ctx.stroke_path(&rr.to_path(0.1));
                } else {
                    ctx.stroke_rect(&Rect::new(
                        *x as f64,
                        *y as f64,
                        (*x + *w) as f64,
                        (*y + *h) as f64,
                    ));
                }
            }
            DrawOp::Line {
                x0,
                y0,
                x1,
                y1,
                argb,
                width_pt,
                dashed,
            } => {
                let min_x = x0.min(*x1) as f64;
                let max_x = x0.max(*x1) as f64;
                let min_y = y0.min(*y1) as f64;
                let max_y = y0.max(*y1) as f64;
                if min_x > cull_max_x || max_x < cull_min_x || min_y > cull_max_y || max_y < cull_min_y {
                    continue;
                }
                if ((*argb) >> 24) == 0 || *width_pt <= 0.0 {
                    continue;
                }
                let mut path = BezPath::new();
                path.move_to(Point::new(*x0 as f64, *y0 as f64));
                path.line_to(Point::new(*x1 as f64, *y1 as f64));
                ctx.set_transform(base_xform);
                ctx.set_paint(argb_to_vello(*argb));
                let mut stroke = Stroke::new(*width_pt as f64);
                if *dashed {
                    stroke = stroke.with_dashes(0.0, [(*width_pt * 3.0) as f64, (*width_pt * 2.0) as f64]);
                }
                ctx.set_stroke(stroke);
                ctx.stroke_path(&path);
            }
            DrawOp::Path {
                commands,
                fill_argb,
                stroke_argb,
                stroke_width_pt,
                transform,
            } => {
                let local_xf = Affine::new(*transform);
                // Fast 2D viewport culling over path control points before building BezPath
                let mut p_min_x = f64::INFINITY;
                let mut p_min_y = f64::INFINITY;
                let mut p_max_x = f64::NEG_INFINITY;
                let mut p_max_y = f64::NEG_INFINITY;
                let mut acc_pt = |px: f64, py: f64| {
                    let pt = local_xf * Point::new(px, py);
                    if pt.x < p_min_x { p_min_x = pt.x; }
                    if pt.x > p_max_x { p_max_x = pt.x; }
                    if pt.y < p_min_y { p_min_y = pt.y; }
                    if pt.y > p_max_y { p_max_y = pt.y; }
                };
                for cmd in commands {
                    match *cmd {
                        PathCmd::MoveTo(x, y) | PathCmd::LineTo(x, y) => acc_pt(x, y),
                        PathCmd::QuadTo(cx, cy, x, y) => {
                            acc_pt(cx, cy);
                            acc_pt(x, y);
                        }
                        PathCmd::CurveTo(c1x, c1y, c2x, c2y, x, y) => {
                            acc_pt(c1x, c1y);
                            acc_pt(c2x, c2y);
                            acc_pt(x, y);
                        }
                        PathCmd::Close => {}
                    }
                }
                let pad = (*stroke_width_pt as f64).max(2.0);
                if p_min_x.is_finite()
                    && (p_min_x - pad > cull_max_x
                        || p_max_x + pad < cull_min_x
                        || p_min_y - pad > cull_max_y
                        || p_max_y + pad < cull_min_y)
                {
                    continue;
                }
                let mut path = BezPath::new();
                for cmd in commands {
                    match *cmd {
                        PathCmd::MoveTo(x, y) => path.move_to((x, y)),
                        PathCmd::LineTo(x, y) => path.line_to((x, y)),
                        PathCmd::QuadTo(cx, cy, x, y) => path.quad_to((cx, cy), (x, y)),
                        PathCmd::CurveTo(c1x, c1y, c2x, c2y, x, y) => {
                            path.curve_to((c1x, c1y), (c2x, c2y), (x, y))
                        }
                        PathCmd::Close => path.close_path(),
                    }
                }
                let xf = base_xform * local_xf;
                ctx.set_transform(xf);
                ctx.set_fill_rule(Fill::NonZero);
                if let Some(fill) = fill_argb {
                    if ((*fill) >> 24) != 0 {
                        ctx.set_paint(argb_to_vello(*fill));
                        ctx.fill_path(&path);
                    }
                }
                if let Some(stroke_col) = stroke_argb {
                    if ((*stroke_col) >> 24) != 0 && *stroke_width_pt > 0.0 {
                        ctx.set_paint(argb_to_vello(*stroke_col));
                        ctx.set_stroke(Stroke::new(*stroke_width_pt as f64));
                        ctx.stroke_path(&path);
                    }
                }
            }
            DrawOp::TextRun {
                x,
                baseline_y,
                text,
                font_family,
                font_size_pt,
                bold,
                italic,
                underline,
                strike,
                argb,
                transform,
            } => {
                if text.is_empty() || ((*argb) >> 24) == 0 {
                    continue;
                }
                // Quick 2D culling when transform is identity
                let is_identity = *transform == [1.0, 0.0, 0.0, 1.0, 0.0, 0.0];
                if is_identity {
                    let top = (*baseline_y - *font_size_pt * 1.2) as f64;
                    let bot = (*baseline_y + *font_size_pt * 0.4) as f64;
                    let est_right = (*x + (text.len() as f32) * (*font_size_pt) * 1.15) as f64;
                    if top > cull_max_y
                        || bot < cull_min_y
                        || (*x as f64) > cull_max_x
                        || est_right < cull_min_x
                    {
                        continue;
                    }
                }
                draw_text_run(
                    &mut ctx,
                    resources,
                    base_xform * Affine::new(*transform),
                    *x,
                    *baseline_y,
                    text,
                    font_family,
                    *font_size_pt,
                    *bold,
                    *italic,
                    *underline,
                    *strike,
                    *argb,
                );
            }
            DrawOp::RasterImage {
                x,
                y,
                w,
                h,
                pixmap,
                crop,
                rotation_deg,
                flip_h,
                flip_v,
            } => {
                if *w <= 0.1 || *h <= 0.1 || pixmap.width() == 0 || pixmap.height() == 0 {
                    continue;
                }
                if (*x as f64) > cull_max_x + 200.0
                    || (*y as f64) > cull_max_y + 200.0
                    || ((*x + *w) as f64) < cull_min_x - 200.0
                    || ((*y + *h) as f64) < cull_min_y - 200.0
                {
                    continue;
                }
                draw_raster_image(
                    &mut ctx,
                    resources,
                    base_xform,
                    *x as f64,
                    *y as f64,
                    *w as f64,
                    *h as f64,
                    pixmap,
                    *crop,
                    *rotation_deg,
                    *flip_h,
                    *flip_v,
                );
            }
            DrawOp::Svg { x, y, w, h, svg_xml } => {
                if *w <= 0.1 || *h <= 0.1 {
                    continue;
                }
                if (*x as f64) > cull_max_x
                    || (*y as f64) > cull_max_y
                    || ((*x + *w) as f64) < cull_min_x
                    || ((*y + *h) as f64) < cull_min_y
                {
                    continue;
                }
                if let Some(parsed) = parsed_svgs.get(&(page_index, op_idx)) {
                    draw_parsed_svg(
                        &mut ctx,
                        resources,
                        base_xform,
                        *x as f64,
                        *y as f64,
                        *w as f64,
                        *h as f64,
                        parsed,
                    );
                } else {
                    draw_svg_via_usvg(
                        &mut ctx,
                        resources,
                        base_xform,
                        *x as f64,
                        *y as f64,
                        *w as f64,
                        *h as f64,
                        svg_xml,
                    );
                }
            }
        }
    }

    ctx.flush();
    let mut target = Pixmap::new(out_w, out_h);
    ctx.render_with(
        &mut target,
        resources,
        RasterizerSettings {
            render_mode: RenderMode::OptimizeSpeed,
            target_init: TargetInit::Clear(argb_to_vello(page.bg_argb)),
            ..RasterizerSettings::default()
        },
    );
    target.data_as_u8_slice().to_vec()
}

#[allow(clippy::too_many_arguments)]
fn draw_text_run(
    ctx: &mut RenderContext,
    resources: &mut Resources,
    xform: Affine,
    x: f32,
    baseline_y: f32,
    text: &str,
    font_family: &str,
    font_size_pt: f32,
    bold: bool,
    italic: bool,
    underline: bool,
    strike: bool,
    argb: u32,
) {
    let store = FontStore::global();
    let primary_bytes = store.resolve_face(font_family, bold, italic);
    let Ok(primary_ref) = FontRef::from_index(primary_bytes.as_ref().as_ref(), 0) else {
        return;
    };
    let primary_cm = primary_ref.charmap();
    let primary_gm = primary_ref.glyph_metrics(
        skrifa::instance::Size::new(font_size_pt),
        skrifa::instance::LocationRef::default(),
    );

    // Lazy fallback faces loaded (via mmap!) only if a glyph is missing from the primary face
    let mut fallback_bytes_cache: Option<Vec<Arc<crate::fonts::FontBytes>>> = None;
    let mut primary_glyphs: Vec<Glyph> = Vec::with_capacity(text.len());
    let mut fallback_runs: HashMap<usize, Vec<Glyph>> = HashMap::new();

    let mut pen_x = x;
    for ch in text.chars() {
        if let Some(gid) = primary_cm.map(ch).filter(|g| g.to_u32() != 0) {
            let adv = primary_gm.advance_width(gid).unwrap_or(font_size_pt * 0.52);
            if !ch.is_whitespace() {
                primary_glyphs.push(Glyph {
                    id: gid.to_u32(),
                    x: pen_x,
                    y: baseline_y,
                });
            }
            pen_x += adv;
            continue;
        }
        if ch.is_whitespace() {
            let gid = primary_cm.map(' ').unwrap_or_default();
            pen_x += primary_gm.advance_width(gid).unwrap_or(font_size_pt * 0.3);
            continue;
        }
        // Probe Android `/system/fonts` fallback faces for CJK / symbols / emoji
        let fbs = fallback_bytes_cache.get_or_insert_with(|| store.fallback_faces());
        let mut resolved_fallback = false;
        for (fb_idx, fb_bytes) in fbs.iter().enumerate() {
            if let Ok(fb_ref) = FontRef::from_index(fb_bytes.as_ref().as_ref(), 0) {
                if let Some(gid) = fb_ref.charmap().map(ch).filter(|g| g.to_u32() != 0) {
                    let adv = fb_ref
                        .glyph_metrics(
                            skrifa::instance::Size::new(font_size_pt),
                            skrifa::instance::LocationRef::default(),
                        )
                        .advance_width(gid)
                        .unwrap_or(font_size_pt * 0.6);
                    fallback_runs.entry(fb_idx).or_default().push(Glyph {
                        id: gid.to_u32(),
                        x: pen_x,
                        y: baseline_y,
                    });
                    pen_x += adv;
                    resolved_fallback = true;
                    break;
                }
            }
        }
        if !resolved_fallback {
            primary_glyphs.push(Glyph {
                id: 0,
                x: pen_x,
                y: baseline_y,
            });
            pen_x += font_size_pt * 0.52;
        }
    }

    let color = argb_to_vello(argb);
    ctx.set_transform(xform);
    ctx.set_paint(color);

    if !primary_glyphs.is_empty() {
        let font_data = FontData::new(Blob::new(primary_bytes), 0);
        let _ = ctx
            .glyph_run(resources, &font_data)
            .font_size(font_size_pt)
            .fill_glyphs(primary_glyphs.into_iter());
    }
    if let Some(fbs) = fallback_bytes_cache {
        for (fb_idx, glyphs) in fallback_runs {
            if !glyphs.is_empty() {
                let font_data = FontData::new(Blob::new(fbs[fb_idx].clone()), 0);
                let _ = ctx
                    .glyph_run(resources, &font_data)
                    .font_size(font_size_pt)
                    .fill_glyphs(glyphs.into_iter());
            }
        }
    }

    let run_w = (pen_x - x).max(0.0);
    if run_w > 0.1 && (underline || strike) {
        let stroke_w = (font_size_pt * 0.065).clamp(0.5, 2.5) as f64;
        ctx.set_stroke(Stroke::new(stroke_w));
        if underline {
            let uy = (baseline_y + font_size_pt * 0.13) as f64;
            let mut p = BezPath::new();
            p.move_to((x as f64, uy));
            p.line_to(((x + run_w) as f64, uy));
            ctx.stroke_path(&p);
        }
        if strike {
            let sy = (baseline_y - font_size_pt * 0.28) as f64;
            let mut p = BezPath::new();
            p.move_to((x as f64, sy));
            p.line_to(((x + run_w) as f64, sy));
            ctx.stroke_path(&p);
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn draw_raster_image(
    ctx: &mut RenderContext,
    _resources: &mut Resources,
    base_xform: Affine,
    x: f64,
    y: f64,
    w: f64,
    h: f64,
    pixmap: &Arc<Pixmap>,
    crop: [f32; 4],
    rotation_deg: f64,
    flip_h: bool,
    flip_v: bool,
) {
    let img_w = pixmap.width() as f64;
    let img_h = pixmap.height() as f64;

    // `a:srcRect` normalized crop insets [left, top, right, bottom]
    let cl = (crop[0] as f64).clamp(0.0, 0.95);
    let ct = (crop[1] as f64).clamp(0.0, 0.95);
    let cr = (crop[2] as f64).clamp(0.0, 0.95);
    let cb = (crop[3] as f64).clamp(0.0, 0.95);
    let vis_w = (1.0 - cl - cr).max(0.05);
    let vis_h = (1.0 - ct - cb).max(0.05);

    let cx = x + w * 0.5;
    let cy = y + h * 0.5;
    let mut local = Affine::translate((cx, cy));
    if rotation_deg.abs() > 0.01 {
        local *= Affine::rotate(rotation_deg.to_radians());
    }
    if flip_h || flip_v {
        local *= Affine::scale_non_uniform(
            if flip_h { -1.0 } else { 1.0 },
            if flip_v { -1.0 } else { 1.0 },
        );
    }
    local *= Affine::translate((-cx, -cy));

    let shape_xform = base_xform * local;
    ctx.set_transform(shape_xform);

    // Map cropped source region to destination rect `(x, y, w, h)` via paint transform
    let sx = w / (img_w * vis_w);
    let sy = h / (img_h * vis_h);
    let tx = x - cl * img_w * sx;
    let ty = y - ct * img_h * sy;

    let img_paint = Image {
        image: ImageSource::Pixmap(pixmap.clone()),
        sampler: ImageSampler {
            quality: ImageQuality::Medium,
            ..ImageSampler::default()
        },
    };
    ctx.set_paint(img_paint);
    ctx.set_paint_transform(Affine::translate((tx, ty)) * Affine::scale_non_uniform(sx, sy));
    ctx.fill_rect(&Rect::new(x, y, x + w, y + h));
    ctx.reset_paint_transform();
}

/// Parses an SVG string once into a reusable `usvg::Tree` + pre-extracted `<text>` labels.
fn parse_svg_once(svg_xml: &str) -> Option<ParsedSvg> {
    let opts = usvg::Options::default();
    let tree = usvg::Tree::from_str(svg_xml, &opts).ok()?;
    let mut labels = Vec::new();
    if let Ok(doc) = usvg::roxmltree::Document::parse(svg_xml) {
        collect_svg_text_labels(doc.root_element(), Affine::IDENTITY, &mut labels);
    }
    Some(ParsedSvg { tree, labels })
}

#[allow(clippy::too_many_arguments)]
fn draw_parsed_svg(
    ctx: &mut RenderContext,
    resources: &mut Resources,
    base_xform: Affine,
    x: f64,
    y: f64,
    w: f64,
    h: f64,
    parsed: &ParsedSvg,
) {
    let sz = parsed.tree.size();
    let sw = sz.width().max(1.0) as f64;
    let sh = sz.height().max(1.0) as f64;
    let svg_xform =
        base_xform * Affine::translate((x, y)) * Affine::scale_non_uniform(w / sw, h / sh);

    render_usvg_group(ctx, parsed.tree.root(), svg_xform, 1.0);
    for lbl in &parsed.labels {
        draw_text_run(
            ctx,
            resources,
            svg_xform * lbl.xform,
            lbl.x,
            lbl.y,
            &lbl.text,
            "sans-serif",
            lbl.font_size_pt,
            lbl.bold,
            false,
            false,
            false,
            lbl.argb,
        );
    }
}

fn collect_svg_text_labels(
    node: usvg::roxmltree::Node<'_, '_>,
    parent_xform: Affine,
    out: &mut Vec<SvgTextLabel>,
) {
    let local_xf = node
        .attribute("transform")
        .map(parse_svg_transform)
        .unwrap_or(Affine::IDENTITY);
    let xf = parent_xform * local_xf;

    if node.tag_name().name() == "text" {
        let base_x: f32 = parse_svg_len(node.attribute("x"), 11.0).unwrap_or(0.0);
        let base_y: f32 = parse_svg_len(node.attribute("y"), 11.0).unwrap_or(0.0);
        let base_fs: f32 = parse_svg_len(node.attribute("font-size"), 11.0).unwrap_or(11.0);
        let base_bold = node
            .attribute("font-weight")
            .map(|w| w == "bold" || w.parse::<u32>().unwrap_or(400) >= 600)
            .unwrap_or(false);
        let base_anchor = node.attribute("text-anchor").unwrap_or("start");
        let base_argb = node
            .attribute("fill")
            .and_then(parse_css_hex_argb)
            .unwrap_or(0xFF333333);

        let has_tspan = node
            .children()
            .any(|c| c.is_element() && c.tag_name().name() == "tspan");

        if has_tspan {
            let mut cur_x = base_x;
            let mut cur_y = base_y;
            for child in node.children() {
                if child.is_element() && child.tag_name().name() == "tspan" {
                    let t_fs = parse_svg_len(child.attribute("font-size"), base_fs).unwrap_or(base_fs);
                    let t_bold = child
                        .attribute("font-weight")
                        .map(|w| w == "bold" || w.parse::<u32>().unwrap_or(400) >= 600)
                        .unwrap_or(base_bold);
                    let t_anchor = child.attribute("text-anchor").unwrap_or(base_anchor);
                    let t_argb = child
                        .attribute("fill")
                        .and_then(parse_css_hex_argb)
                        .unwrap_or(base_argb);

                    if let Some(nx) = parse_svg_len(child.attribute("x"), t_fs) {
                        cur_x = nx;
                    }
                    if let Some(ny) = parse_svg_len(child.attribute("y"), t_fs) {
                        cur_y = ny;
                    }
                    if let Some(dx) = parse_svg_len(child.attribute("dx"), t_fs) {
                        cur_x += dx;
                    }
                    if let Some(dy) = parse_svg_len(child.attribute("dy"), t_fs) {
                        cur_y += dy;
                    }

                    let span_text: String = child
                        .descendants()
                        .filter(|n| n.is_text())
                        .filter_map(|n| n.text())
                        .collect();
                    let trimmed = span_text.trim();
                    if !trimmed.is_empty() {
                        let w = measure_text_width("sans-serif", t_bold, false, t_fs, trimmed);
                        let adj_x = match t_anchor {
                            "middle" => cur_x - w * 0.5,
                            "end" => cur_x - w,
                            _ => cur_x,
                        };
                        out.push(SvgTextLabel {
                            xform: xf,
                            x: adj_x,
                            y: cur_y,
                            text: trimmed.to_string(),
                            font_size_pt: t_fs,
                            bold: t_bold,
                            argb: t_argb,
                        });
                        if child.attribute("x").is_none() && t_anchor == "start" {
                            cur_x += w;
                        }
                    }
                } else if child.is_text() {
                    if let Some(raw) = child.text() {
                        let trimmed = raw.trim();
                        if !trimmed.is_empty() {
                            let w =
                                measure_text_width("sans-serif", base_bold, false, base_fs, trimmed);
                            let adj_x = match base_anchor {
                                "middle" => cur_x - w * 0.5,
                                "end" => cur_x - w,
                                _ => cur_x,
                            };
                            out.push(SvgTextLabel {
                                xform: xf,
                                x: adj_x,
                                y: cur_y,
                                text: trimmed.to_string(),
                                font_size_pt: base_fs,
                                bold: base_bold,
                                argb: base_argb,
                            });
                            if base_anchor == "start" {
                                cur_x += w;
                            }
                        }
                    }
                }
            }
        } else {
            let text: String = node
                .descendants()
                .filter(|n| n.is_text())
                .filter_map(|n| n.text())
                .collect();
            let trimmed = text.trim();
            if !trimmed.is_empty() {
                let w = measure_text_width("sans-serif", base_bold, false, base_fs, trimmed);
                let adj_x = match base_anchor {
                    "middle" => base_x - w * 0.5,
                    "end" => base_x - w,
                    _ => base_x,
                };
                out.push(SvgTextLabel {
                    xform: xf,
                    x: adj_x,
                    y: base_y,
                    text: trimmed.to_string(),
                    font_size_pt: base_fs,
                    bold: base_bold,
                    argb: base_argb,
                });
            }
        }
        return;
    }

    for child in node.children() {
        if child.is_element() {
            collect_svg_text_labels(child, xf, out);
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn draw_svg_via_usvg(
    ctx: &mut RenderContext,
    resources: &mut Resources,
    base_xform: Affine,
    x: f64,
    y: f64,
    w: f64,
    h: f64,
    svg_xml: &str,
) {
    let opts = usvg::Options::default();
    let Ok(tree) = usvg::Tree::from_str(svg_xml, &opts) else {
        return;
    };
    let sz = tree.size();
    let sw = sz.width().max(1.0) as f64;
    let sh = sz.height().max(1.0) as f64;
    let svg_xform =
        base_xform * Affine::translate((x, y)) * Affine::scale_non_uniform(w / sw, h / sh);

    render_usvg_group(ctx, tree.root(), svg_xform, 1.0);

    // `usvg` with `default-features = false` does not rasterize `<text>` nodes,
    // so we also draw chart `<text>` labels from the SVG cleanly via `vello_cpu::glyph_run`!
    draw_svg_text_labels(ctx, resources, svg_xform, svg_xml);
}

fn render_usvg_group(
    ctx: &mut RenderContext,
    group: &usvg::Group,
    parent_xform: Affine,
    parent_opacity: f32,
) {
    let t = group.transform();
    let xf = parent_xform
        * Affine::new([
            t.sx as f64,
            t.ky as f64,
            t.kx as f64,
            t.sy as f64,
            t.tx as f64,
            t.ty as f64,
        ]);
    let opacity = parent_opacity * group.opacity().get();

    for node in group.children() {
        match node {
            usvg::Node::Group(g) => render_usvg_group(ctx, g, xf, opacity),
            usvg::Node::Path(p) => {
                if !p.is_visible() {
                    continue;
                }
                let bez = tiny_skia_path_to_bez(p.data());
                ctx.set_transform(xf);

                if let Some(fill) = p.fill() {
                    if let Some(color) = usvg_paint_to_color(fill.paint(), fill.opacity().get() * opacity) {
                        ctx.set_fill_rule(match fill.rule() {
                            usvg::FillRule::NonZero => Fill::NonZero,
                            usvg::FillRule::EvenOdd => Fill::EvenOdd,
                        });
                        ctx.set_paint(color);
                        ctx.fill_path(&bez);
                    }
                }
                if let Some(stroke) = p.stroke() {
                    if let Some(color) = usvg_paint_to_color(stroke.paint(), stroke.opacity().get() * opacity) {
                        let mut st = Stroke::new(stroke.width().get() as f64)
                            .with_caps(match stroke.linecap() {
                                usvg::LineCap::Butt => Cap::Butt,
                                usvg::LineCap::Round => Cap::Round,
                                usvg::LineCap::Square => Cap::Square,
                            })
                            .with_join(match stroke.linejoin() {
                                usvg::LineJoin::Miter | usvg::LineJoin::MiterClip => Join::Miter,
                                usvg::LineJoin::Round => Join::Round,
                                usvg::LineJoin::Bevel => Join::Bevel,
                            });
                        if let Some(dashes) = stroke.dasharray() {
                            let d: Vec<f64> = dashes.iter().map(|&v| v as f64).collect();
                            st = st.with_dashes(stroke.dashoffset() as f64, d);
                        }
                        ctx.set_stroke(st);
                        ctx.set_paint(color);
                        ctx.stroke_path(&bez);
                    }
                }
            }
            _ => {}
        }
    }
}

fn tiny_skia_path_to_bez(path: &usvg::tiny_skia_path::Path) -> BezPath {
    use usvg::tiny_skia_path::PathSegment;
    let mut bez = BezPath::new();
    for seg in path.segments() {
        match seg {
            PathSegment::MoveTo(p) => bez.move_to((p.x as f64, p.y as f64)),
            PathSegment::LineTo(p) => bez.line_to((p.x as f64, p.y as f64)),
            PathSegment::QuadTo(p0, p1) => {
                bez.quad_to((p0.x as f64, p0.y as f64), (p1.x as f64, p1.y as f64))
            }
            PathSegment::CubicTo(p0, p1, p2) => bez.curve_to(
                (p0.x as f64, p0.y as f64),
                (p1.x as f64, p1.y as f64),
                (p2.x as f64, p2.y as f64),
            ),
            PathSegment::Close => bez.close_path(),
        }
    }
    bez
}

fn usvg_paint_to_color(paint: &usvg::Paint, opacity: f32) -> Option<AlphaColor<Srgb>> {
    let a = (opacity.clamp(0.0, 1.0) * 255.0).round() as u8;
    match paint {
        usvg::Paint::Color(c) => Some(AlphaColor::from_rgba8(c.red, c.green, c.blue, a)),
        usvg::Paint::LinearGradient(g) => g.stops().first().map(|s| {
            let c = s.color();
            AlphaColor::from_rgba8(c.red, c.green, c.blue, a)
        }),
        usvg::Paint::RadialGradient(g) => g.stops().first().map(|s| {
            let c = s.color();
            AlphaColor::from_rgba8(c.red, c.green, c.blue, a)
        }),
        usvg::Paint::Pattern(_) => None,
    }
}

/// Recursive SVG `<text>` overlay for chart axis/legend/title labels generated by `duke-office-charts`,
/// accumulating ancestor `<g transform="...">` & `<text transform="...">` matrices accurately!
fn draw_svg_text_labels(
    ctx: &mut RenderContext,
    resources: &mut Resources,
    svg_xform: Affine,
    svg_xml: &str,
) {
    let Ok(doc) = usvg::roxmltree::Document::parse(svg_xml) else {
        return;
    };
    walk_svg_text_node(ctx, resources, doc.root_element(), svg_xform);
}

fn walk_svg_text_node(
    ctx: &mut RenderContext,
    resources: &mut Resources,
    node: usvg::roxmltree::Node<'_, '_>,
    parent_xform: Affine,
) {
    let local_xf = node
        .attribute("transform")
        .map(parse_svg_transform)
        .unwrap_or(Affine::IDENTITY);
    let xf = parent_xform * local_xf;

    if node.tag_name().name() == "text" {
        let base_x: f32 = parse_svg_len(node.attribute("x"), 11.0).unwrap_or(0.0);
        let base_y: f32 = parse_svg_len(node.attribute("y"), 11.0).unwrap_or(0.0);
        let base_fs: f32 = parse_svg_len(node.attribute("font-size"), 11.0).unwrap_or(11.0);
        let base_bold = node
            .attribute("font-weight")
            .map(|w| w == "bold" || w.parse::<u32>().unwrap_or(400) >= 600)
            .unwrap_or(false);
        let base_anchor = node.attribute("text-anchor").unwrap_or("start");
        let base_argb = node
            .attribute("fill")
            .and_then(parse_css_hex_argb)
            .unwrap_or(0xFF333333);

        let has_tspan = node
            .children()
            .any(|c| c.is_element() && c.tag_name().name() == "tspan");

        if has_tspan {
            let mut cur_x = base_x;
            let mut cur_y = base_y;
            for child in node.children() {
                if child.is_element() && child.tag_name().name() == "tspan" {
                    let t_fs = parse_svg_len(child.attribute("font-size"), base_fs).unwrap_or(base_fs);
                    let t_bold = child
                        .attribute("font-weight")
                        .map(|w| w == "bold" || w.parse::<u32>().unwrap_or(400) >= 600)
                        .unwrap_or(base_bold);
                    let t_anchor = child.attribute("text-anchor").unwrap_or(base_anchor);
                    let t_argb = child
                        .attribute("fill")
                        .and_then(parse_css_hex_argb)
                        .unwrap_or(base_argb);

                    if let Some(nx) = parse_svg_len(child.attribute("x"), t_fs) {
                        cur_x = nx;
                    }
                    if let Some(ny) = parse_svg_len(child.attribute("y"), t_fs) {
                        cur_y = ny;
                    }
                    if let Some(dx) = parse_svg_len(child.attribute("dx"), t_fs) {
                        cur_x += dx;
                    }
                    if let Some(dy) = parse_svg_len(child.attribute("dy"), t_fs) {
                        cur_y += dy;
                    }

                    let span_text: String = child
                        .descendants()
                        .filter(|n| n.is_text())
                        .filter_map(|n| n.text())
                        .collect();
                    let trimmed = span_text.trim();
                    if !trimmed.is_empty() {
                        let w = measure_text_width("sans-serif", t_bold, false, t_fs, trimmed);
                        let adj_x = match t_anchor {
                            "middle" => cur_x - w * 0.5,
                            "end" => cur_x - w,
                            _ => cur_x,
                        };
                        draw_text_run(
                            ctx, resources, xf, adj_x, cur_y, trimmed, "sans-serif", t_fs, t_bold,
                            false, false, false, t_argb,
                        );
                        if child.attribute("x").is_none() && t_anchor == "start" {
                            cur_x += w;
                        }
                    }
                } else if child.is_text() {
                    if let Some(raw) = child.text() {
                        let trimmed = raw.trim();
                        if !trimmed.is_empty() {
                            let w =
                                measure_text_width("sans-serif", base_bold, false, base_fs, trimmed);
                            let adj_x = match base_anchor {
                                "middle" => cur_x - w * 0.5,
                                "end" => cur_x - w,
                                _ => cur_x,
                            };
                            draw_text_run(
                                ctx, resources, xf, adj_x, cur_y, trimmed, "sans-serif", base_fs,
                                base_bold, false, false, false, base_argb,
                            );
                            if base_anchor == "start" {
                                cur_x += w;
                            }
                        }
                    }
                }
            }
        } else {
            let text: String = node
                .descendants()
                .filter(|n| n.is_text())
                .filter_map(|n| n.text())
                .collect();
            let trimmed = text.trim();
            if !trimmed.is_empty() {
                let w = measure_text_width("sans-serif", base_bold, false, base_fs, trimmed);
                let adj_x = match base_anchor {
                    "middle" => base_x - w * 0.5,
                    "end" => base_x - w,
                    _ => base_x,
                };
                draw_text_run(
                    ctx, resources, xf, adj_x, base_y, trimmed, "sans-serif", base_fs, base_bold,
                    false, false, false, base_argb,
                );
            }
        }
        return;
    }

    for child in node.children() {
        if child.is_element() {
            walk_svg_text_node(ctx, resources, child, xf);
        }
    }
}

fn parse_svg_len(raw: Option<&str>, font_size_pt: f32) -> Option<f32> {
    let s = raw?.trim();
    if s.is_empty() {
        return None;
    }
    if let Some(em) = s.strip_suffix("em") {
        return em.trim().parse::<f32>().ok().map(|v| v * font_size_pt);
    }
    s.trim_end_matches("px")
        .trim_end_matches("pt")
        .trim()
        .parse::<f32>()
        .ok()
}

/// Parses SVG `transform` attributes (`translate`, `scale`, `rotate`, `matrix`).
fn parse_svg_transform(raw: &str) -> Affine {
    let mut acc = Affine::IDENTITY;
    let mut rest = raw.trim();
    while !rest.is_empty() {
        let Some(open) = rest.find('(') else { break };
        let Some(close) = rest[open..].find(')') else { break };
        let op = rest[..open].trim();
        let args_str = &rest[open + 1..open + close];
        let nums: Vec<f64> = args_str
            .split(|c: char| c == ',' || c.is_whitespace())
            .filter(|s| !s.is_empty())
            .filter_map(|s| s.parse::<f64>().ok())
            .collect();
        let m = match op {
            "translate" if !nums.is_empty() => {
                Affine::translate((nums[0], nums.get(1).copied().unwrap_or(0.0)))
            }
            "scale" if !nums.is_empty() => {
                let sx = nums[0];
                let sy = nums.get(1).copied().unwrap_or(sx);
                Affine::scale_non_uniform(sx, sy)
            }
            "rotate" if !nums.is_empty() => {
                let rad = nums[0].to_radians();
                if nums.len() >= 3 {
                    Affine::translate((nums[1], nums[2]))
                        * Affine::rotate(rad)
                        * Affine::translate((-nums[1], -nums[2]))
                } else {
                    Affine::rotate(rad)
                }
            }
            "matrix" if nums.len() >= 6 => {
                Affine::new([nums[0], nums[1], nums[2], nums[3], nums[4], nums[5]])
            }
            _ => Affine::IDENTITY,
        };
        acc *= m;
        rest = rest[open + close + 1..].trim_start_matches(|c: char| c == ',' || c.is_whitespace());
    }
    acc
}

pub fn parse_css_hex_argb(s: &str) -> Option<u32> {
    let hex = s.trim().trim_start_matches('#');
    if hex.len() == 6 {
        let rgb = u32::from_str_radix(hex, 16).ok()?;
        Some(0xFF00_0000 | rgb)
    } else if hex.len() == 8 {
        let rgba = u32::from_str_radix(hex, 16).ok()?;
        let r = (rgba >> 24) & 0xFF;
        let g = (rgba >> 16) & 0xFF;
        let b = (rgba >> 8) & 0xFF;
        let a = rgba & 0xFF;
        Some((a << 24) | (r << 16) | (g << 8) | b)
    } else if hex.len() == 3 {
        let c0 = u32::from_str_radix(&hex[0..1], 16).ok()? * 17;
        let c1 = u32::from_str_radix(&hex[1..2], 16).ok()? * 17;
        let c2 = u32::from_str_radix(&hex[2..3], 16).ok()? * 17;
        Some(0xFF00_0000 | (c0 << 16) | (c1 << 8) | c2)
    } else {
        None
    }
}
