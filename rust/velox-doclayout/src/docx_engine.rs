//! Fase 4: Word (`.docx`) paginated + mobile-reflow layout engine emitting directly into
//! the unified `DisplayDocument` (`vello_cpu` + `usvg` + exact geometric search).

use crate::container::{decrypt_ooxml_to_mapped, is_encrypted_ooxml, DecryptError, SafeMappedFile};
use crate::display::{
    build_text_run_op, parse_css_hex_argb, parse_svg_once, shape_text_run, DecodedImageCache,
    DisplayDocument, DisplayPage, DrawOp, LazyImage, PageTextMap, ParsedSvg, RunFontMeasurer,
    DEFAULT_IMAGE_CACHE_BUDGET_BYTES, DEFAULT_PAGE_GAP_PT,
};
use crate::fonts::{FontBytes, FontStore};
use docx_parse::block::BlockContent;
use docx_parse::formatting::{ParagraphFormatting, TextFormatting};
use docx_parse::inline::{InlineNode, Run, RunContent};
use docx_parse::paragraph::{Paragraph, ParagraphContent};
use docx_parse::s9::{
    parse_docx_s9_wire_parts_with_limits, S9PackageWire, S9ParseOptions,
};
use docx_parse::scalars::ColorValue;
use docx_parse::section::SectionProperties;
use docx_parse::styles::Style;
use docx_parse::table::Table;
use docx_parse::xml::ParseLimits;
use parking_lot::RwLock;
use std::collections::HashMap;
use std::path::Path;
use std::sync::Arc;

#[derive(Debug)]
pub enum DocOpenError {
    PasswordRequired,
    InvalidFormat(String),
    Io(String),
}

/// Opens a `.docx` file from disk, decrypting automatically if MS-OFFCRYPTO encrypted.
/// When `mobile_width_pt > 0.0`, reflows the document cleanly to that readable width.
pub fn open_docx_path(
    path: &str,
    password: Option<&str>,
    mobile_width_pt: f32,
    cache_dir: Option<&Path>,
) -> Result<Arc<DisplayDocument>, DocOpenError> {
    let mapped = SafeMappedFile::from_path(path).map_err(|e| DocOpenError::Io(e.to_string()))?;
    open_docx_bytes(mapped.as_bytes(), password, mobile_width_pt, cache_dir)
}

/// Opens a `.docx` from a raw Unix/Android file descriptor (zero-copy `mmap` or private temp stream).
pub fn open_docx_fd(
    raw_fd: i32,
    password: Option<&str>,
    mobile_width_pt: f32,
    cache_dir: Option<&Path>,
) -> Result<Arc<DisplayDocument>, DocOpenError> {
    let mapped =
        SafeMappedFile::from_fd(raw_fd, cache_dir).map_err(|e| DocOpenError::Io(e.to_string()))?;
    open_docx_bytes(mapped.as_bytes(), password, mobile_width_pt, cache_dir)
}

pub fn open_docx_bytes(
    raw_bytes: &[u8],
    password: Option<&str>,
    mobile_width_pt: f32,
    cache_dir: Option<&Path>,
) -> Result<Arc<DisplayDocument>, DocOpenError> {
    let decrypted_holder: Option<SafeMappedFile>;
    let data: &[u8] = if is_encrypted_ooxml(raw_bytes) {
        let pw = password.unwrap_or("");
        if pw.is_empty() {
            return Err(DocOpenError::PasswordRequired);
        }
        match decrypt_ooxml_to_mapped(raw_bytes, pw, cache_dir) {
            Ok(dec) => {
                decrypted_holder = Some(dec);
                decrypted_holder.as_ref().unwrap().as_bytes()
            }
            Err(DecryptError::WrongPassword) => return Err(DocOpenError::PasswordRequired),
            Err(e) => return Err(DocOpenError::InvalidFormat(format!("Decrypt error: {e:?}"))),
        }
    } else {
        raw_bytes
    };

    let (envelope, parts) = parse_docx_s9_wire_parts_with_limits(
        data,
        S9ParseOptions {
            parse_headers_footers: true,
            parse_notes: true,
            detect_variables: false,
            determinism_seed: None,
            include_canonical: false,
            source_ordinals: false,
        },
        &ParseLimits::default(),
    )
    .map_err(|e| DocOpenError::InvalidFormat(format!("DOCX parse error: {e}")))?;

    let parsed = Arc::new((envelope, parts));
    let shared_images: Arc<RwLock<HashMap<String, LazyImage>>> =
        Arc::new(RwLock::new(HashMap::new()));
    let image_lru = Arc::new(DecodedImageCache::new(DEFAULT_IMAGE_CACHE_BUDGET_BYTES));
    let doc = layout_docx_package(
        &parsed.0.document.package,
        &parsed.1,
        mobile_width_pt,
        Arc::clone(&shared_images),
        Arc::clone(&image_lru),
    );
    let parsed_for_relayout = Arc::clone(&parsed);
    let images_for_relayout = Arc::clone(&shared_images);
    let lru_for_relayout = Arc::clone(&image_lru);
    let doc = doc.with_relayout_fn(move |new_mobile_width_pt| {
        layout_docx_package(
            &parsed_for_relayout.0.document.package,
            &parsed_for_relayout.1,
            new_mobile_width_pt,
            Arc::clone(&images_for_relayout),
            Arc::clone(&lru_for_relayout),
        )
    });
    Ok(Arc::new(doc))
}

// ============================================================================
// Style & Resource Context
// ============================================================================

struct DocxCtx<'a> {
    pkg: &'a S9PackageWire,
    styles_by_id: HashMap<String, &'a Style>,
    part_map: HashMap<String, &'a [u8]>,
    rel_map: HashMap<String, String>,
    shared_images: Arc<RwLock<HashMap<String, LazyImage>>>,
    image_lru: Arc<DecodedImageCache>,
    default_font_family: String,
    default_font_size_pt: f32,
    default_para_style: ResolvedParaStyle,
    default_para_style_id: Option<String>,
}

impl<'a> DocxCtx<'a> {
    fn new(
        pkg: &'a S9PackageWire,
        parts: &'a [(String, Vec<u8>)],
        shared_images: Arc<RwLock<HashMap<String, LazyImage>>>,
        image_lru: Arc<DecodedImageCache>,
    ) -> Self {
        let mut styles_by_id = HashMap::new();
        let mut default_font_family = "Calibri".to_string();
        let mut default_font_size_pt = 11.0f32;
        let mut default_para_style = ResolvedParaStyle::default();
        let mut default_para_style_id: Option<String> = None;

        if let Some(defs) = &pkg.styles {
            if let Some(dd) = &defs.doc_defaults {
                if let Some(rpr) = &dd.r_pr {
                    if let Some(sz) = rpr.font_size {
                        default_font_size_pt = half_points_to_pt(sz);
                    }
                    if let Some(ff) = &rpr.font_family {
                        if let Some(name) = ff.ascii.as_deref().or(ff.h_ansi.as_deref()) {
                            default_font_family = name.to_string();
                        }
                    }
                }
                if let Some(ppr) = &dd.p_pr {
                    apply_ppr_with_theme(&mut default_para_style, ppr, Some(&pkg.theme));
                }
            }
            for s in &defs.styles {
                if s.style_type == "paragraph" && s.default == Some(true) {
                    default_para_style_id = Some(s.style_id.clone());
                }
                styles_by_id.insert(s.style_id.clone(), s);
            }
        }

        let mut part_map = HashMap::with_capacity(parts.len());
        for (name, bytes) in parts {
            part_map.insert(name.to_ascii_lowercase(), bytes.as_slice());
        }

        let mut rel_map = HashMap::new();
        for (rid, rel) in &pkg.relationship_entries {
            let target = rel.target.trim_start_matches('/');
            let full = if target.starts_with("word/") {
                target.to_string()
            } else {
                format!("word/{}", target.trim_start_matches("../"))
            };
            rel_map.insert(rid.clone(), full.to_ascii_lowercase());
        }

        Self {
            pkg,
            styles_by_id,
            part_map,
            rel_map,
            shared_images,
            image_lru,
            default_font_family,
            default_font_size_pt,
            default_para_style,
            default_para_style_id,
        }
    }

    fn resolve_para_style(&self, style_id: Option<&str>) -> (ResolvedParaStyle, ResolvedRunStyle) {
        let effective_id = style_id.or(self.default_para_style_id.as_deref());
        let mut chain: Vec<&Style> = Vec::new();
        let mut cur = effective_id;
        let mut depth = 0;
        while let Some(id) = cur {
            if depth > 12 {
                break;
            }
            if let Some(&st) = self.styles_by_id.get(id) {
                chain.push(st);
                cur = st.based_on.as_deref();
                depth += 1;
            } else {
                break;
            }
        }
        chain.reverse();

        let mut ps = self.default_para_style.clone();
        let mut rs = ResolvedRunStyle {
            font_family: self.default_font_family.clone(),
            font_size_pt: self.default_font_size_pt,
            bold: false,
            italic: false,
            underline: false,
            strike: false,
            argb: 0xFF1A1A1A,
            highlight_argb: None,
        };

        // Fallback defaults for standard Heading styles only when the style XML omits them
        if let Some(id) = style_id {
            let l = id.to_ascii_lowercase();
            if l == "heading1" || l == "title" || l == "titulo1" {
                rs.font_size_pt = 16.0;
                rs.bold = true;
                rs.argb = 0xFF1F3864;
                ps.space_before_pt = 12.0;
                ps.space_after_pt = 4.0;
            } else if l == "heading2" || l == "subtitle" || l == "titulo2" {
                rs.font_size_pt = 13.0;
                rs.bold = true;
                rs.argb = 0xFF2F5496;
                ps.space_before_pt = 8.0;
                ps.space_after_pt = 3.0;
            } else if l == "heading3" || l == "titulo3" {
                rs.font_size_pt = 11.5;
                rs.bold = true;
                rs.argb = 0xFF1F4E79;
                ps.space_before_pt = 6.0;
                ps.space_after_pt = 2.0;
            }
        }

        for st in chain {
            if let Some(ppr) = &st.p_pr {
                apply_ppr_with_theme(&mut ps, ppr, Some(&self.pkg.theme));
            }
            if let Some(rpr) = &st.r_pr {
                self.apply_rpr(&mut rs, rpr);
            }
        }
        (ps, rs)
    }

    fn apply_rpr(&self, rs: &mut ResolvedRunStyle, rpr: &TextFormatting) {
        if let Some(b) = rpr.bold {
            rs.bold = b;
        }
        if let Some(i) = rpr.italic {
            rs.italic = i;
        }
        if let Some(u) = &rpr.underline {
            rs.underline = u.style.as_str() != "none";
        }
        if let Some(s) = rpr.strike {
            rs.strike = s;
        }
        if let Some(sz) = rpr.font_size {
            rs.font_size_pt = half_points_to_pt(sz);
        }
        if let Some(ff) = &rpr.font_family {
            if let Some(name) = ff.ascii.as_deref().or(ff.h_ansi.as_deref()) {
                rs.font_family = name.to_string();
            }
        }
        if let Some(col) = &rpr.color {
            if let Some(argb) = self.resolve_docx_color(col) {
                rs.argb = argb;
            }
        }
        if let Some(hl) = &rpr.highlight {
            rs.highlight_argb = highlight_name_to_argb(hl);
        }
    }

    fn resolve_docx_color(&self, col: &ColorValue) -> Option<u32> {
        if let Some(rgb) = &col.rgb {
            if let Some(c) = parse_css_hex_argb(rgb) {
                return Some(c);
            }
        }
        if let Some(tc) = &col.theme_color {
            let hex = docx_parse::theme::get_theme_color(Some(&self.pkg.theme), tc);
            if let Some(c) = parse_css_hex_argb(&hex) {
                return Some(c);
            }
        }
        None
    }

    fn load_image_by_rid(&mut self, rid: &str) -> Option<ImageAsset> {
        let part_path = self.rel_map.get(rid)?.clone();
        if let Some(lazy) = self.shared_images.read().get(&part_path) {
            return Some(ImageAsset::Raster(lazy.clone()));
        }
        let bytes = *self.part_map.get(&part_path)?;
        if part_path.ends_with(".svg") {
            let xml = String::from_utf8_lossy(bytes);
            return Some(ImageAsset::Svg(parse_svg_once(&xml).map(Arc::new)));
        }
        let lazy = LazyImage::from_bytes_with_cache(bytes, Arc::clone(&self.image_lru));
        let stored = self
            .shared_images
            .write()
            .entry(part_path)
            .or_insert_with(|| lazy)
            .clone();
        Some(ImageAsset::Raster(stored))
    }
}

enum ImageAsset {
    Raster(LazyImage),
    Svg(Option<Arc<ParsedSvg>>),
}

#[derive(Clone, Copy, Debug)]
struct ResolvedBorder {
    argb: u32,
    width_pt: f32,
    dashed: bool,
}

#[derive(Clone, Debug)]
struct ResolvedParaStyle {
    align: Align,
    space_before_pt: f32,
    space_after_pt: f32,
    line_mult: f32,
    line_exact_pt: Option<f32>,
    line_at_least_pt: Option<f32>,
    indent_left_pt: f32,
    indent_right_pt: f32,
    indent_first_line_pt: f32,
    shading_argb: Option<u32>,
    border_top: Option<ResolvedBorder>,
    border_bottom: Option<ResolvedBorder>,
    border_left: Option<ResolvedBorder>,
    page_break_before: bool,
}

impl Default for ResolvedParaStyle {
    fn default() -> Self {
        Self {
            align: Align::Left,
            space_before_pt: 0.0,
            space_after_pt: 6.0,
            line_mult: 1.15,
            line_exact_pt: None,
            line_at_least_pt: None,
            indent_left_pt: 0.0,
            indent_right_pt: 0.0,
            indent_first_line_pt: 0.0,
            shading_argb: None,
            border_top: None,
            border_bottom: None,
            border_left: None,
            page_break_before: false,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Align {
    Left,
    Center,
    Right,
    Justify,
}

#[derive(Clone, Debug)]
struct ResolvedRunStyle {
    font_family: String,
    font_size_pt: f32,
    bold: bool,
    italic: bool,
    underline: bool,
    strike: bool,
    argb: u32,
    highlight_argb: Option<u32>,
}

/// Deterministic OOXML `w:sz` conversion: `betteroffice-docx-parse` ALWAYS stores half-points
/// (`22` = 11 pt, `48` = 24 pt). Never uses threshold heuristics!
#[inline]
pub(crate) fn half_points_to_pt(raw_half_points: f64) -> f32 {
    if raw_half_points <= 0.0 {
        11.0
    } else {
        (raw_half_points as f32 * 0.5).clamp(5.0, 144.0)
    }
}

/// Deterministic OOXML twips (`dxa`) conversion: `betteroffice-docx-parse` ALWAYS stores section
/// dimensions, margins, paragraph spacing/indents, and table grid widths in twips (1 pt = 20 twips).
#[inline]
pub(crate) fn twips_to_pt(raw_twips: f64) -> f32 {
    (raw_twips as f32) / 20.0
}

fn resolve_color_with_theme(
    col: &ColorValue,
    theme: Option<&docx_parse::theme::Theme>,
) -> Option<u32> {
    if let Some(rgb) = &col.rgb {
        if let Some(c) = parse_css_hex_argb(rgb) {
            return Some(c);
        }
    }
    if let Some(tc) = &col.theme_color {
        let hex = docx_parse::theme::get_theme_color(theme, tc);
        if let Some(c) = parse_css_hex_argb(&hex) {
            return Some(c);
        }
    }
    None
}

fn resolve_border_spec(
    spec: &docx_parse::borders::BorderSpec,
    theme: Option<&docx_parse::theme::Theme>,
) -> Option<ResolvedBorder> {
    let st = spec.style.to_ascii_lowercase();
    if st == "none" || st == "nil" || st.is_empty() {
        return None;
    }
    let argb = spec
        .color
        .as_ref()
        .and_then(|c| resolve_color_with_theme(c, theme))
        .unwrap_or(0xFF94A3B8);
    // OOXML border w:sz is in eighths of a point (e.g. 6 = 0.75 pt, 12 = 1.5 pt)
    let width_pt = (spec.size.unwrap_or(6.0) as f32 / 8.0).clamp(0.5, 6.0);
    let dashed = st.contains("dash") || st.contains("dot");
    Some(ResolvedBorder {
        argb,
        width_pt,
        dashed,
    })
}

fn apply_ppr_with_theme(
    ps: &mut ResolvedParaStyle,
    ppr: &ParagraphFormatting,
    theme: Option<&docx_parse::theme::Theme>,
) {
    if let Some(a) = &ppr.alignment {
        ps.align = match a.as_str() {
            "center" => Align::Center,
            "right" | "end" => Align::Right,
            "both" | "distribute" => Align::Justify,
            _ => Align::Left,
        };
    }
    if let Some(sb) = ppr.space_before {
        ps.space_before_pt = twips_to_pt(sb).clamp(0.0, 200.0);
    }
    if let Some(sa) = ppr.space_after {
        ps.space_after_pt = twips_to_pt(sa).clamp(0.0, 200.0);
    }
    if let Some(ls) = ppr.line_spacing {
        let rule = ppr.line_spacing_rule.as_deref().unwrap_or("auto");
        match rule {
            "exact" => {
                ps.line_exact_pt = Some(twips_to_pt(ls).clamp(6.0, 180.0));
                ps.line_at_least_pt = None;
            }
            "atLeast" => {
                ps.line_at_least_pt = Some(twips_to_pt(ls).clamp(6.0, 180.0));
                ps.line_exact_pt = None;
            }
            _ => {
                ps.line_mult = ((ls as f32) / 240.0).clamp(0.95, 2.5);
                ps.line_exact_pt = None;
                ps.line_at_least_pt = None;
            }
        }
    }
    if let Some(il) = ppr.indent_left {
        ps.indent_left_pt = twips_to_pt(il).clamp(0.0, 300.0);
    }
    if let Some(ir) = ppr.indent_right {
        ps.indent_right_pt = twips_to_pt(ir).clamp(0.0, 300.0);
    }
    if let Some(fl) = ppr.indent_first_line {
        let v = twips_to_pt(fl).clamp(-150.0, 150.0);
        ps.indent_first_line_pt = if ppr.hanging_indent == Some(true) {
            -v.abs()
        } else {
            v
        };
    }
    if let Some(shd) = &ppr.shading {
        if let Some(fill) = &shd.fill {
            if let Some(argb) = resolve_color_with_theme(fill, theme) {
                ps.shading_argb = Some(argb);
            }
        }
    }
    if let Some(borders) = &ppr.borders {
        if let Some(t) = &borders.top {
            ps.border_top = resolve_border_spec(t, theme);
        }
        if let Some(b) = &borders.bottom {
            ps.border_bottom = resolve_border_spec(b, theme);
        }
        if let Some(l) = borders.left.as_ref().or(borders.start.as_ref()) {
            ps.border_left = resolve_border_spec(l, theme);
        }
    }
    if ppr.page_break_before == Some(true) {
        ps.page_break_before = true;
    }
}

fn highlight_name_to_argb(name: &str) -> Option<u32> {
    match name.to_ascii_lowercase().as_str() {
        "yellow" => Some(0x99FFF176),
        "green" => Some(0x99A5D6A7),
        "cyan" => Some(0x9980DEEA),
        "magenta" => Some(0x99F48FB1),
        "blue" => Some(0x9990CAF9),
        "red" => Some(0x99EF9A9A),
        "lightgray" | "light_gray" => Some(0x99E0E0E0),
        "darkgray" | "dark_gray" => Some(0x99BDBDBD),
        _ => None,
    }
}

// ============================================================================
// Paginator & Layout Engine
// ============================================================================

pub(crate) struct PageGeometry {
    pub(crate) width_pt: f32,
    pub(crate) height_pt: f32,
    pub(crate) margin_top: f32,
    pub(crate) margin_bottom: f32,
    pub(crate) margin_left: f32,
    pub(crate) margin_right: f32,
}

impl PageGeometry {
    pub(crate) fn from_section(sec: Option<&SectionProperties>, mobile_width_pt: f32) -> Self {
        if mobile_width_pt > 120.0 {
            // Mobile Reading Reflow mode: comfortable portrait reading width & realistic page ratio
            let w = mobile_width_pt.clamp(320.0, 720.0);
            return Self {
                width_pt: w,
                height_pt: (w * 1.85).max(680.0),
                margin_top: 22.0,
                margin_bottom: 24.0,
                margin_left: 18.0,
                margin_right: 18.0,
            };
        }

        let mut w = 612.0f32; // Letter default (8.5 x 11 in)
        let mut h = 792.0f32;
        let mut mt = 72.0f32;
        let mut mb = 72.0f32;
        let mut ml = 72.0f32;
        let mut mr = 72.0f32;

        if let Some(s) = sec {
            if let Some(pw) = s.page_width {
                let v = twips_to_pt(pw);
                if v > 100.0 {
                    w = v;
                }
            }
            if let Some(ph) = s.page_height {
                let v = twips_to_pt(ph);
                if v > 100.0 {
                    h = v;
                }
            }
            if s.orientation.as_deref() == Some("landscape") && h > w {
                std::mem::swap(&mut w, &mut h);
            }
            if let Some(v) = s.margin_top {
                mt = twips_to_pt(v.abs()).clamp(18.0, h * 0.35);
            }
            if let Some(v) = s.margin_bottom {
                mb = twips_to_pt(v.abs()).clamp(18.0, h * 0.35);
            }
            if let Some(v) = s.margin_left {
                ml = twips_to_pt(v.abs()).clamp(18.0, w * 0.35);
            }
            if let Some(v) = s.margin_right {
                mr = twips_to_pt(v.abs()).clamp(18.0, w * 0.35);
            }
        }

        Self {
            width_pt: w,
            height_pt: h,
            margin_top: mt,
            margin_bottom: mb,
            margin_left: ml,
            margin_right: mr,
        }
    }

    fn content_width(&self) -> f32 {
        (self.width_pt - self.margin_left - self.margin_right).max(120.0)
    }

    fn bottom_limit(&self) -> f32 {
        self.height_pt - self.margin_bottom
    }
}

#[derive(Clone, Debug)]
struct HeaderFooterTemplate {
    template: String,
    align: Align,
    font_size_pt: f32,
    argb: u32,
}

struct LayoutBuilder<'a> {
    ctx: DocxCtx<'a>,
    geom: PageGeometry,
    pages: Vec<DisplayPage>,
    cur_ops: Vec<DrawOp>,
    cur_text: PageTextMap,
    cursor_y: f32,
    header_tpl: Option<HeaderFooterTemplate>,
    footer_tpl: Option<HeaderFooterTemplate>,
}

impl<'a> LayoutBuilder<'a> {
    fn new(ctx: DocxCtx<'a>, geom: PageGeometry) -> Self {
        let header_tpl = ctx
            .pkg
            .header_entries
            .as_ref()
            .and_then(|v| v.first())
            .and_then(|(_, hf)| extract_header_footer_template(&ctx, &hf.content));
        let footer_tpl = ctx
            .pkg
            .footer_entries
            .as_ref()
            .and_then(|v| v.first())
            .and_then(|(_, hf)| extract_header_footer_template(&ctx, &hf.content));

        let start_y = geom.margin_top;
        Self {
            ctx,
            geom,
            pages: Vec::new(),
            cur_ops: Vec::new(),
            cur_text: PageTextMap::default(),
            cursor_y: start_y,
            header_tpl,
            footer_tpl,
        }
    }

    fn flush_page(&mut self) {
        let page = DisplayPage {
            width_pt: self.geom.width_pt,
            height_pt: self.geom.height_pt,
            y_offset_pt: 0.0,
            bg_argb: 0xFFFFFFFF,
            ops: std::mem::take(&mut self.cur_ops),
            text_map: std::mem::take(&mut self.cur_text),
            notes: String::new(),
        };
        self.pages.push(page);
        self.cursor_y = self.geom.margin_top;
    }

    /// Stamps evaluated headers & footers (resolving `{PAGE}` and `{NUMPAGES}` accurately!) onto
    /// every finalized page.
    fn apply_headers_and_footers(&mut self) {
        let total_pages = self.pages.len().max(1);
        let content_w = self.geom.content_width();
        let header_y = (self.geom.margin_top * 0.55).max(16.0);
        let footer_y = self.geom.height_pt - (self.geom.margin_bottom * 0.42).max(12.0);
        let hf_font = FontStore::global().resolve_face(&self.ctx.default_font_family, false, false);
        let sans_font = FontStore::global().resolve_face("sans-serif", false, false);

        let build_aligned = |text: String,
                             font_bytes: &Arc<FontBytes>,
                             font_size_pt: f32,
                             argb: u32,
                             align: Align,
                             margin_left: f32,
                             page_w: f32,
                             baseline_y: f32| -> DrawOp {
            let (mut shaped, tw) = shape_text_run(0.0, baseline_y, &text, font_bytes, font_size_pt, None);
            let x = match align {
                Align::Center => margin_left + ((content_w - tw).max(0.0) * 0.5),
                Align::Right => margin_left + (content_w - tw).max(0.0),
                _ => {
                    if margin_left == 0.0 {
                        (page_w - tw) * 0.5
                    } else {
                        margin_left
                    }
                }
            };
            for run in &mut shaped {
                for g in &mut run.glyphs {
                    g.x += x;
                }
            }
            DrawOp::TextRun {
                x,
                baseline_y,
                text,
                font_size_pt,
                underline: false,
                strike: false,
                argb,
                transform: [1.0, 0.0, 0.0, 1.0, 0.0, 0.0],
                width_pt: tw,
                shaped,
            }
        };

        for (idx, page) in self.pages.iter_mut().enumerate() {
            let page_num = idx + 1;
            if let Some(ref hdr) = self.header_tpl {
                let text = hdr
                    .template
                    .replace("{PAGE}", &page_num.to_string())
                    .replace("{NUMPAGES}", &total_pages.to_string());
                page.ops.push(build_aligned(
                    text,
                    &hf_font,
                    hdr.font_size_pt,
                    hdr.argb,
                    hdr.align,
                    self.geom.margin_left,
                    self.geom.width_pt,
                    header_y,
                ));
            }

            if let Some(ref ftr) = self.footer_tpl {
                let text = ftr
                    .template
                    .replace("{PAGE}", &page_num.to_string())
                    .replace("{NUMPAGES}", &total_pages.to_string());
                page.ops.push(build_aligned(
                    text,
                    &hf_font,
                    ftr.font_size_pt,
                    ftr.argb,
                    ftr.align,
                    self.geom.margin_left,
                    self.geom.width_pt,
                    footer_y,
                ));
            } else {
                let label = format!("{page_num}");
                page.ops.push(build_aligned(
                    label,
                    &sans_font,
                    8.5,
                    0xFF9CA3AF,
                    Align::Left,
                    0.0,
                    self.geom.width_pt,
                    footer_y,
                ));
            }
        }
    }

    fn ensure_space(&mut self, needed_pt: f32) {
        if self.cursor_y + needed_pt > self.geom.bottom_limit()
            && self.cursor_y > self.geom.margin_top + 1.0
        {
            self.flush_page();
        }
    }

    fn layout_blocks(&mut self, blocks: &[BlockContent]) {
        for block in blocks {
            match block {
                BlockContent::Paragraph(p) => self.layout_paragraph(p),
                BlockContent::Table(t) => self.layout_table(t),
                BlockContent::BlockSdt(sdt) => self.layout_blocks(&sdt.content),
                BlockContent::RawXml(_) => {}
            }
        }
    }

    fn layout_paragraph(&mut self, para: &Paragraph) {
        let style_id = para
            .formatting
            .as_ref()
            .and_then(|f| f.style_id.as_deref());
        let (mut ps, base_rs) = self.ctx.resolve_para_style(style_id);
        if let Some(ppr) = &para.formatting {
            apply_ppr_with_theme(&mut ps, ppr, Some(&self.ctx.pkg.theme));
        }

        if (ps.page_break_before || para.rendered_page_break_before == Some(true))
            && self.cursor_y > self.geom.margin_top + 1.0
        {
            self.flush_page();
        }

        // Collect inline items (styled text tokens, explicit breaks, inline images)
        let mut items: Vec<InlineItem> = Vec::new();
        if let Some(lr) = &para.list_rendering {
            if lr.marker_hidden != Some(true) && !lr.marker.is_empty() {
                let mut m_rs = base_rs.clone();
                if let Some(b) = lr.marker_bold {
                    m_rs.bold = b;
                }
                if let Some(sz) = lr.marker_font_size {
                    m_rs.font_size_pt = half_points_to_pt(sz);
                }
                if let Some(ref mc) = lr.marker_color {
                    if let Some(argb) = self.ctx.resolve_docx_color(mc) {
                        m_rs.argb = argb;
                    }
                }
                items.push(InlineItem::Text(format!("{} ", lr.marker), m_rs));
                if let Some(il) = lr.indent_left {
                    if ps.indent_left_pt < 1.0 {
                        ps.indent_left_pt = twips_to_pt(il).clamp(0.0, 200.0);
                    }
                } else if ps.indent_left_pt < 12.0 {
                    ps.indent_left_pt = ((lr.level as f32 + 1.0) * 18.0).min(120.0);
                }
            }
        }

        collect_paragraph_items(&mut self.ctx, &para.content, &base_rs, &mut items);

        let x_left = self.geom.margin_left + ps.indent_left_pt;
        let x_right = (self.geom.width_pt - self.geom.margin_right - ps.indent_right_pt)
            .max(x_left + 48.0);
        let avail_w = x_right - x_left;

        // Empty paragraph still advances vertical space (unless at top of fresh page)
        if items.is_empty() {
            if self.cursor_y > self.geom.margin_top + 1.0 {
                let lh = base_rs.font_size_pt * ps.line_mult;
                self.cursor_y += ps.space_before_pt + lh * 0.65 + ps.space_after_pt;
            }
            return;
        }

        if self.cursor_y > self.geom.margin_top + 1.0 {
            self.cursor_y += ps.space_before_pt;
        }
        let para_top_y = self.cursor_y;

        if let Some(top_b) = ps.border_top {
            self.cur_ops.push(DrawOp::Line {
                x0: x_left,
                y0: self.cursor_y - 2.0,
                x1: x_right,
                y1: self.cursor_y - 2.0,
                argb: top_b.argb,
                width_pt: top_b.width_pt,
                dashed: top_b.dashed,
            });
        }

        // Wrap into visual lines (breaking cleanly on spaces & explicit line/page breaks)
        let lines = wrap_inline_items(&items, avail_w, ps.indent_first_line_pt);
        let total_para_lines = lines.len();

        for (line_idx, line) in lines.into_iter().enumerate() {
            if line.page_break {
                if self.cursor_y > self.geom.margin_top + 1.0 {
                    self.flush_page();
                }
                continue;
            }
            let base_line_h = line.height_pt.max(base_rs.font_size_pt * ps.line_mult);
            let line_h = if let Some(exact) = ps.line_exact_pt {
                exact
            } else if let Some(at_least) = ps.line_at_least_pt {
                base_line_h.max(at_least)
            } else {
                base_line_h
            };
            self.ensure_space(line_h);

            let indent = if line_idx == 0 {
                ps.indent_first_line_pt
            } else {
                0.0
            };
            let start_x = match ps.align {
                Align::Center => x_left + ((avail_w - line.width_pt).max(0.0) * 0.5),
                Align::Right => x_left + (avail_w - line.width_pt).max(0.0),
                Align::Left | Align::Justify => (x_left + indent).max(self.geom.margin_left),
            };

            if let Some(bg) = ps.shading_argb {
                self.cur_ops.push(DrawOp::FillRect {
                    x: x_left - 2.0,
                    y: self.cursor_y,
                    w: avail_w + 4.0,
                    h: line_h,
                    argb: bg,
                    rx: 0.0,
                });
            }
            if let Some(left_b) = ps.border_left {
                self.cur_ops.push(DrawOp::Line {
                    x0: x_left - 4.0,
                    y0: self.cursor_y,
                    x1: x_left - 4.0,
                    y1: self.cursor_y + line_h,
                    argb: left_b.argb,
                    width_pt: left_b.width_pt,
                    dashed: left_b.dashed,
                });
            }

            let mut pen_x = start_x;
            let baseline_y = self.cursor_y + line.ascent_pt;

            // Real justified text: distribute slack across inter-segment gaps on non-final lines
            let justify_extra = if ps.align == Align::Justify
                && line_idx + 1 < total_para_lines
                && line.segments.len() > 1
            {
                let slack = (avail_w - indent - line.width_pt).max(0.0);
                let gaps = (line.segments.len() - 1) as f32;
                (slack / gaps).min(14.0)
            } else {
                0.0
            };

            for seg in line.segments {
                match seg {
                    LineSeg::Text {
                        text,
                        style,
                        font_bytes,
                        width,
                    } => {
                        if let Some(hl) = style.highlight_argb {
                            self.cur_ops.push(DrawOp::FillRect {
                                x: pen_x,
                                y: self.cursor_y + 1.0,
                                w: width,
                                h: line_h - 1.0,
                                argb: hl,
                                rx: 1.0,
                            });
                        }
                        self.cur_ops.push(build_text_run_op(
                            pen_x,
                            baseline_y,
                            text,
                            &font_bytes,
                            style.font_size_pt,
                            style.underline,
                            style.strike,
                            style.argb,
                            [1.0, 0.0, 0.0, 1.0, 0.0, 0.0],
                            Some((
                                &mut self.cur_text,
                                baseline_y - style.font_size_pt * 0.85,
                                baseline_y + style.font_size_pt * 0.25,
                            )),
                        ));
                        pen_x += width + justify_extra;
                    }
                    LineSeg::Image { asset, w, h } => {
                        let iy = self.cursor_y + (line_h - h).max(0.0) * 0.5;
                        match asset {
                            ImageAsset::Raster(image) => {
                                self.cur_ops.push(DrawOp::RasterImage {
                                    x: pen_x,
                                    y: iy,
                                    w,
                                    h,
                                    image,
                                    crop: [0.0; 4],
                                    rotation_deg: 0.0,
                                    flip_h: false,
                                    flip_v: false,
                                });
                            }
                            ImageAsset::Svg(parsed) => {
                                self.cur_ops.push(DrawOp::Svg {
                                    x: pen_x,
                                    y: iy,
                                    w,
                                    h,
                                    parsed,
                                });
                            }
                        }
                        pen_x += w + 4.0;
                    }
                    LineSeg::HorizontalRule { w } => {
                        let ry = self.cursor_y + line_h * 0.5;
                        self.cur_ops.push(DrawOp::Line {
                            x0: x_left,
                            y0: ry,
                            x1: x_left + w,
                            y1: ry,
                            argb: 0xFFCBD5E1,
                            width_pt: 0.9,
                            dashed: false,
                        });
                    }
                }
            }

            self.cur_text.push_space_if_needed();
            self.cursor_y += line_h;
        }

        // Paragraph bottom border (from style chain OR direct pPr!)
        if let Some(bot_b) = ps.border_bottom {
            self.cur_ops.push(DrawOp::Line {
                x0: x_left,
                y0: self.cursor_y + 2.0,
                x1: x_right,
                y1: self.cursor_y + 2.0,
                argb: bot_b.argb,
                width_pt: bot_b.width_pt,
                dashed: bot_b.dashed,
            });
            self.cursor_y += bot_b.width_pt + 2.0;
        }

        let _ = para_top_y;
        self.cur_text.push_newline_if_needed();
        self.cursor_y += ps.space_after_pt;
    }

    fn layout_table(&mut self, table: &Table) {
        if table.rows.is_empty() {
            return;
        }
        let avail_w = self.geom.content_width();
        let x0 = self.geom.margin_left;

        // Compute column count and proportional widths
        let max_cols = table
            .rows
            .iter()
            .map(|r| {
                r.cells
                    .iter()
                    .map(|c| {
                        c.formatting
                            .as_ref()
                            .and_then(|f| f.grid_span)
                            .unwrap_or(1.0)
                            .max(1.0) as usize
                    })
                    .sum::<usize>()
            })
            .max()
            .unwrap_or(1)
            .max(1);

        let col_widths: Vec<f32> = if let Some(cw) = &table.column_widths {
            if !cw.is_empty() {
                let raw: Vec<f32> = cw.iter().map(|&v| twips_to_pt(v).max(16.0)).collect();
                let sum: f32 = raw.iter().sum::<f32>().max(1.0);
                let scale = if sum > avail_w { avail_w / sum } else { (avail_w / sum).min(1.0) };
                let mut out: Vec<f32> = raw.into_iter().map(|w| w * scale).collect();
                while out.len() < max_cols {
                    out.push(avail_w / max_cols as f32);
                }
                out
            } else {
                vec![avail_w / max_cols as f32; max_cols]
            }
        } else {
            vec![avail_w / max_cols as f32; max_cols]
        };

        self.cursor_y += 4.0;
        let pad_x = 5.0f32;
        let pad_y = 4.0f32;

        for (row_idx, row) in table.rows.iter().enumerate() {
            // Pre-measure every cell in this row
            struct MeasuredCell {
                x: f32,
                w: f32,
                bg_argb: Option<u32>,
                lines: Vec<WrappedLine>,
                total_h: f32,
            }

            let mut measured_cells: Vec<MeasuredCell> = Vec::with_capacity(row.cells.len());
            let mut col_cursor = 0usize;
            let mut cell_x = x0;
            let mut row_h = 18.0f32;

            for cell in &row.cells {
                let span = cell
                    .formatting
                    .as_ref()
                    .and_then(|f| f.grid_span)
                    .unwrap_or(1.0)
                    .max(1.0) as usize;
                let cw: f32 = (col_cursor..(col_cursor + span).min(col_widths.len()))
                    .map(|ci| col_widths[ci])
                    .sum::<f32>()
                    .max(24.0);
                col_cursor += span;

                let bg_argb = cell
                    .formatting
                    .as_ref()
                    .and_then(|f| f.shading.as_ref())
                    .and_then(|s| s.fill.as_ref())
                    .and_then(|c| self.ctx.resolve_docx_color(c))
                    .or_else(|| if row_idx == 0 { Some(0xFFF1F5F9) } else { None });

                let inner_w = (cw - pad_x * 2.0).max(16.0);
                let mut cell_lines = Vec::new();
                let mut ch = pad_y * 2.0;

                for blk in &cell.content {
                    if let BlockContent::Paragraph(p) = blk {
                        let style_id = p.formatting.as_ref().and_then(|f| f.style_id.as_deref());
                        let (mut cell_ps, rs) = self.ctx.resolve_para_style(style_id);
                        if let Some(ppr) = &p.formatting {
                            apply_ppr_with_theme(&mut cell_ps, ppr, Some(&self.ctx.pkg.theme));
                        }
                        let mut items = Vec::new();
                        collect_paragraph_items(&mut self.ctx, &p.content, &rs, &mut items);
                        let wrapped = wrap_inline_items(&items, inner_w, 0.0);
                        for l in wrapped {
                            ch += l.height_pt;
                            cell_lines.push(l);
                        }
                    }
                }
                row_h = row_h.max(ch);
                measured_cells.push(MeasuredCell {
                    x: cell_x,
                    w: cw,
                    bg_argb,
                    lines: cell_lines,
                    total_h: ch,
                });
                cell_x += cw;
            }

            // Ensure entire row fits on page (or start next page cleanly)
            self.ensure_space(row_h.min(self.geom.height_pt * 0.5));
            let row_y = self.cursor_y;

            for mc in measured_cells {
                if let Some(bg) = mc.bg_argb {
                    self.cur_ops.push(DrawOp::FillRect {
                        x: mc.x,
                        y: row_y,
                        w: mc.w,
                        h: row_h,
                        argb: bg,
                        rx: 0.0,
                    });
                }
                self.cur_ops.push(DrawOp::StrokeRect {
                    x: mc.x,
                    y: row_y,
                    w: mc.w,
                    h: row_h,
                    argb: 0xFFCBD5E1,
                    width_pt: 0.6,
                    rx: 0.0,
                    dashed: false,
                });

                let mut cy = row_y + pad_y;
                for line in mc.lines {
                    let mut pen_x = mc.x + pad_x;
                    let baseline_y = cy + line.ascent_pt;
                    for seg in line.segments {
                        match seg {
                            LineSeg::Text {
                                text,
                                style,
                                font_bytes,
                                width,
                            } => {
                                self.cur_ops.push(build_text_run_op(
                                    pen_x,
                                    baseline_y,
                                    text,
                                    &font_bytes,
                                    style.font_size_pt,
                                    style.underline,
                                    style.strike,
                                    style.argb,
                                    [1.0, 0.0, 0.0, 1.0, 0.0, 0.0],
                                    Some((
                                        &mut self.cur_text,
                                        baseline_y - style.font_size_pt * 0.85,
                                        baseline_y + style.font_size_pt * 0.25,
                                    )),
                                ));
                                pen_x += width;
                            }
                            LineSeg::Image { asset, w, h } => {
                                let iy = cy + (line.height_pt - h).max(0.0) * 0.5;
                                match asset {
                                    ImageAsset::Raster(image) => {
                                        self.cur_ops.push(DrawOp::RasterImage {
                                            x: pen_x,
                                            y: iy,
                                            w,
                                            h,
                                            image,
                                            crop: [0.0; 4],
                                            rotation_deg: 0.0,
                                            flip_h: false,
                                            flip_v: false,
                                        });
                                    }
                                    ImageAsset::Svg(parsed) => {
                                        self.cur_ops.push(DrawOp::Svg {
                                            x: pen_x,
                                            y: iy,
                                            w,
                                            h,
                                            parsed,
                                        });
                                    }
                                }
                                pen_x += w + 4.0;
                            }
                            LineSeg::HorizontalRule { w } => {
                                let ry = cy + line.height_pt * 0.5;
                                self.cur_ops.push(DrawOp::Line {
                                    x0: mc.x + pad_x,
                                    y0: ry,
                                    x1: mc.x + pad_x + w,
                                    y1: ry,
                                    argb: 0xFFCBD5E1,
                                    width_pt: 0.9,
                                    dashed: false,
                                });
                            }
                        }
                    }
                    self.cur_text.push_space_if_needed();
                    cy += line.height_pt;
                }
                let _ = mc.total_h;
            }
            self.cur_text.push_newline_if_needed();
            self.cursor_y += row_h;
        }
        self.cursor_y += 6.0;
    }
}

fn layout_docx_package(
    pkg: &S9PackageWire,
    parts: &[(String, Vec<u8>)],
    mobile_width_pt: f32,
    shared_images: Arc<RwLock<HashMap<String, LazyImage>>>,
    image_lru: Arc<DecodedImageCache>,
) -> DisplayDocument {
    let sec = pkg
        .document
        .sections
        .as_ref()
        .and_then(|s| s.first())
        .map(|s| &s.properties)
        .or(pkg.document.final_section_properties.as_ref());

    let geom = PageGeometry::from_section(sec, mobile_width_pt);
    let ctx = DocxCtx::new(pkg, parts, shared_images, image_lru);
    let mut builder = LayoutBuilder::new(ctx, geom);
    builder.layout_blocks(&pkg.document.content);

    // Append footnotes at bottom of document if present
    if let Some(footnotes) = &pkg.footnotes {
        let non_empty: Vec<_> = footnotes
            .iter()
            .filter(|n| !n.content.is_empty())
            .collect();
        if !non_empty.is_empty() {
            builder.cursor_y += 10.0;
            builder.cur_ops.push(DrawOp::Line {
                x0: builder.geom.margin_left,
                y0: builder.cursor_y,
                x1: builder.geom.margin_left + 140.0,
                y1: builder.cursor_y,
                argb: 0xFF94A3B8,
                width_pt: 0.7,
                dashed: false,
            });
            builder.cursor_y += 8.0;
            for note in non_empty {
                builder.layout_blocks(&note.content);
            }
        }
    }

    if !builder.cur_ops.is_empty() || builder.pages.is_empty() {
        builder.flush_page();
    }
    builder.apply_headers_and_footers();

    DisplayDocument::from_pages(builder.pages, DEFAULT_PAGE_GAP_PT)
}

// ============================================================================
// Inline Collection & Metric-Exact Line Wrapping
// ============================================================================

enum InlineItem {
    Text(String, ResolvedRunStyle),
    LineBreak,
    PageBreak,
    Image(ImageAsset, f32, f32),
    HorizontalRule,
}

fn collect_paragraph_items(
    ctx: &mut DocxCtx<'_>,
    nodes: &[ParagraphContent],
    base_rs: &ResolvedRunStyle,
    out: &mut Vec<InlineItem>,
) {
    for pc in nodes {
        match pc {
            ParagraphContent::Inline(inline) => collect_inline_node(ctx, inline, base_rs, out),
            ParagraphContent::Tracked(tr) => {
                // Show insertions, omit deletions
                if tr.node_type != "deletion" {
                    for inline in &tr.content {
                        collect_inline_node(ctx, inline, base_rs, out);
                    }
                }
            }
            _ => {}
        }
    }
}

fn collect_inline_node(
    ctx: &mut DocxCtx<'_>,
    node: &InlineNode,
    base_rs: &ResolvedRunStyle,
    out: &mut Vec<InlineItem>,
) {
    match node {
        InlineNode::Run(run) => collect_run(ctx, run, base_rs, out),
        InlineNode::Hyperlink(hl) => {
            let mut link_rs = base_rs.clone();
            link_rs.argb = 0xFF1D4ED8;
            link_rs.underline = true;
            for child in &hl.children {
                collect_inline_node(ctx, child, &link_rs, out);
            }
        }
        InlineNode::SimpleField(sf) => {
            for run in &sf.content {
                collect_run(ctx, run, base_rs, out);
            }
        }
        InlineNode::ComplexField(cf) => {
            for run in &cf.field_result {
                collect_run(ctx, run, base_rs, out);
            }
        }
        InlineNode::InlineSdt(sdt) => {
            for child in &sdt.content {
                collect_inline_node(ctx, child, base_rs, out);
            }
        }
        InlineNode::Tracked(tr) => {
            if tr.node_type != "deletion" {
                for child in &tr.content {
                    collect_inline_node(ctx, child, base_rs, out);
                }
            }
        }
        _ => {}
    }
}

fn collect_run(
    ctx: &mut DocxCtx<'_>,
    run: &Run,
    base_rs: &ResolvedRunStyle,
    out: &mut Vec<InlineItem>,
) {
    let mut rs = base_rs.clone();
    if let Some(rpr) = &run.formatting {
        if rpr.hidden == Some(true) {
            return;
        }
        if let Some(sid) = &rpr.style_id {
            if let Some(st) = ctx.styles_by_id.get(sid) {
                if let Some(srpr) = &st.r_pr {
                    ctx.apply_rpr(&mut rs, srpr);
                }
            }
        }
        ctx.apply_rpr(&mut rs, rpr);
    }

    for item in &run.content {
        match item {
            RunContent::Text { text, .. } => {
                if !text.is_empty() {
                    out.push(InlineItem::Text(text.clone(), rs.clone()));
                }
            }
            RunContent::Tab => {
                out.push(InlineItem::Text("    ".to_string(), rs.clone()));
            }
            RunContent::Break { break_type, .. } => {
                if break_type.as_deref() == Some("page") {
                    out.push(InlineItem::PageBreak);
                } else {
                    out.push(InlineItem::LineBreak);
                }
            }
            RunContent::NoBreakHyphen => {
                out.push(InlineItem::Text("-".to_string(), rs.clone()));
            }
            RunContent::Drawing { image, .. } => {
                if let Some(asset) = ctx.load_image_by_rid(&image.relationship_id) {
                    let w = (image.size.width as f32).max(24.0);
                    let h = (image.size.height as f32).max(24.0);
                    // Convert px (96 dpi) or EMU -> pt if needed
                    let (w_pt, h_pt) = if w > 10_000.0 || h > 10_000.0 {
                        (w / 12_700.0, h / 12_700.0)
                    } else {
                        (w * 0.75, h * 0.75)
                    };
                    out.push(InlineItem::Image(asset, w_pt, h_pt));
                }
            }
            RunContent::HorizontalRule { .. } => {
                out.push(InlineItem::HorizontalRule);
            }
            RunContent::FootnoteRef { id, .. } | RunContent::EndnoteRef { id, .. } => {
                let mut sup = rs.clone();
                sup.font_size_pt = (rs.font_size_pt * 0.72).max(6.5);
                out.push(InlineItem::Text(format!("[{}]", *id as i64), sup));
            }
            _ => {}
        }
    }
}

enum LineSeg {
    Text {
        text: String,
        style: ResolvedRunStyle,
        font_bytes: Arc<FontBytes>,
        width: f32,
    },
    Image {
        asset: ImageAsset,
        w: f32,
        h: f32,
    },
    HorizontalRule {
        w: f32,
    },
}

struct WrappedLine {
    segments: Vec<LineSeg>,
    width_pt: f32,
    height_pt: f32,
    ascent_pt: f32,
    page_break: bool,
}

fn wrap_inline_items(
    items: &[InlineItem],
    avail_w: f32,
    first_line_indent: f32,
) -> Vec<WrappedLine> {
    let mut lines: Vec<WrappedLine> = Vec::new();
    let mut cur_segs: Vec<LineSeg> = Vec::new();
    let mut cur_w = 0.0f32;
    let mut cur_h = 0.0f32;
    let mut cur_asc = 0.0f32;
    let mut line_max_w = (avail_w - first_line_indent.max(0.0)).max(48.0);

    let flush = |lines: &mut Vec<WrappedLine>,
                 segs: &mut Vec<LineSeg>,
                 w: &mut f32,
                 h: &mut f32,
                 asc: &mut f32,
                 max_w: &mut f32| {
        if !segs.is_empty() {
            lines.push(WrappedLine {
                segments: std::mem::take(segs),
                width_pt: *w,
                height_pt: (*h).max(12.0),
                ascent_pt: (*asc).max(9.5),
                page_break: false,
            });
        }
        *w = 0.0;
        *h = 0.0;
        *asc = 0.0;
        *max_w = avail_w;
    };

    for item in items {
        match item {
            InlineItem::PageBreak => {
                flush(&mut lines, &mut cur_segs, &mut cur_w, &mut cur_h, &mut cur_asc, &mut line_max_w);
                lines.push(WrappedLine {
                    segments: Vec::new(),
                    width_pt: 0.0,
                    height_pt: 0.0,
                    ascent_pt: 0.0,
                    page_break: true,
                });
            }
            InlineItem::LineBreak => {
                flush(&mut lines, &mut cur_segs, &mut cur_w, &mut cur_h, &mut cur_asc, &mut line_max_w);
            }
            InlineItem::HorizontalRule => {
                flush(&mut lines, &mut cur_segs, &mut cur_w, &mut cur_h, &mut cur_asc, &mut line_max_w);
                lines.push(WrappedLine {
                    segments: vec![LineSeg::HorizontalRule { w: avail_w }],
                    width_pt: avail_w,
                    height_pt: 10.0,
                    ascent_pt: 5.0,
                    page_break: false,
                });
            }
            InlineItem::Image(asset, w, h) => {
                let scale = if *w > avail_w { avail_w / *w } else { 1.0 };
                let dw = (*w * scale).max(16.0);
                let dh = (*h * scale).max(16.0);
                if cur_w > 0.0 && cur_w + dw > line_max_w {
                    flush(&mut lines, &mut cur_segs, &mut cur_w, &mut cur_h, &mut cur_asc, &mut line_max_w);
                }
                let cloned = match asset {
                    ImageAsset::Raster(pm) => ImageAsset::Raster(pm.clone()),
                    ImageAsset::Svg(s) => ImageAsset::Svg(s.clone()),
                };
                cur_segs.push(LineSeg::Image {
                    asset: cloned,
                    w: dw,
                    h: dh,
                });
                cur_w += dw + 4.0;
                cur_h = cur_h.max(dh + 6.0);
                cur_asc = cur_asc.max(dh);
            }
            InlineItem::Text(text, style) => {
                let font_bytes = FontStore::global().resolve_face(
                    &style.font_family,
                    style.bold,
                    style.italic,
                );
                let measurer = RunFontMeasurer::new(&font_bytes, style.font_size_pt);
                let seg_h = style.font_size_pt * 1.28;
                let seg_asc = style.font_size_pt * 0.92;

                // Split preserving trailing spaces so word boundaries wrap cleanly
                let mut token_start = 0usize;
                let bytes = text.as_bytes();
                while token_start < text.len() {
                    let mut end = token_start;
                    // Advance over non-space chars
                    while end < bytes.len() && bytes[end] != b' ' {
                        end += 1;
                    }
                    // Include following spaces
                    while end < bytes.len() && bytes[end] == b' ' {
                        end += 1;
                    }
                    // Ensure valid UTF-8 char boundary
                    while end < text.len() && !text.is_char_boundary(end) {
                        end += 1;
                    }
                    let token = &text[token_start..end];
                    token_start = end;

                    let tw = measurer.measure_str(token);

                    if cur_w > 0.0 && cur_w + tw > line_max_w {
                        flush(&mut lines, &mut cur_segs, &mut cur_w, &mut cur_h, &mut cur_asc, &mut line_max_w);
                    }

                    // If a single long word still exceeds line_max_w, break by characters
                    if tw > line_max_w && cur_w == 0.0 {
                        let mut chunk = String::new();
                        let mut cw = 0.0f32;
                        for ch in token.chars() {
                            let adv = measurer.char_advance(ch);
                            if cw > 0.0 && cw + adv > line_max_w {
                                cur_segs.push(LineSeg::Text {
                                    text: std::mem::take(&mut chunk),
                                    style: style.clone(),
                                    font_bytes: Arc::clone(&font_bytes),
                                    width: cw,
                                });
                                cur_w = cw;
                                cur_h = cur_h.max(seg_h);
                                cur_asc = cur_asc.max(seg_asc);
                                flush(&mut lines, &mut cur_segs, &mut cur_w, &mut cur_h, &mut cur_asc, &mut line_max_w);
                                cw = 0.0;
                            }
                            chunk.push(ch);
                            cw += adv;
                        }
                        if !chunk.is_empty() {
                            cur_segs.push(LineSeg::Text {
                                text: chunk,
                                style: style.clone(),
                                font_bytes: Arc::clone(&font_bytes),
                                width: cw,
                            });
                            cur_w += cw;
                            cur_h = cur_h.max(seg_h);
                            cur_asc = cur_asc.max(seg_asc);
                        }
                    } else {
                        // Merge adjacent segments with identical style on same line for speed
                        let can_merge = matches!(
                            cur_segs.last(),
                            Some(LineSeg::Text { style: prev, .. })
                                if prev.font_family == style.font_family
                                    && (prev.font_size_pt - style.font_size_pt).abs() < 0.01
                                    && prev.bold == style.bold
                                    && prev.italic == style.italic
                                    && prev.underline == style.underline
                                    && prev.strike == style.strike
                                    && prev.argb == style.argb
                                    && prev.highlight_argb == style.highlight_argb
                        );
                        if can_merge {
                            if let Some(LineSeg::Text { text: prev_t, width: prev_w, .. }) =
                                cur_segs.last_mut()
                            {
                                prev_t.push_str(token);
                                *prev_w += tw;
                            }
                        } else {
                            cur_segs.push(LineSeg::Text {
                                text: token.to_string(),
                                style: style.clone(),
                                font_bytes: Arc::clone(&font_bytes),
                                width: tw,
                            });
                        }
                        cur_w += tw;
                        cur_h = cur_h.max(seg_h);
                        cur_asc = cur_asc.max(seg_asc);
                    }
                }
            }
        }
    }

    flush(&mut lines, &mut cur_segs, &mut cur_w, &mut cur_h, &mut cur_asc, &mut line_max_w);
    lines
}

fn extract_header_footer_template(
    ctx: &DocxCtx<'_>,
    blocks: &[BlockContent],
) -> Option<HeaderFooterTemplate> {
    let mut out = String::new();
    let mut align = Align::Left;
    let mut font_size_pt = 8.5f32;
    let mut argb = 0xFF6B7280u32;
    let mut got_style = false;

    for b in blocks {
        if let BlockContent::Paragraph(p) = b {
            if !got_style {
                let style_id = p.formatting.as_ref().and_then(|f| f.style_id.as_deref());
                let (mut ps, rs) = ctx.resolve_para_style(style_id);
                if let Some(ppr) = &p.formatting {
                    apply_ppr_with_theme(&mut ps, ppr, Some(&ctx.pkg.theme));
                }
                align = ps.align;
                font_size_pt = rs.font_size_pt.clamp(7.5, 11.0);
                if rs.argb != 0xFF1A1A1A {
                    argb = rs.argb;
                }
                got_style = true;
            }
            let mut line = String::new();
            for pc in &p.content {
                match pc {
                    ParagraphContent::Inline(inline) => {
                        collect_hf_inline_text(inline, &mut line);
                    }
                    ParagraphContent::Tracked(tr) if tr.node_type != "deletion" => {
                        for inline in &tr.content {
                            collect_hf_inline_text(inline, &mut line);
                        }
                    }
                    _ => {}
                }
            }
            let trimmed = line.trim();
            if !trimmed.is_empty() {
                if !out.is_empty() {
                    out.push(' ');
                }
                out.push_str(trimmed);
            }
        }
    }

    if out.is_empty() {
        None
    } else {
        Some(HeaderFooterTemplate {
            template: out,
            align,
            font_size_pt,
            argb,
        })
    }
}

fn collect_hf_inline_text(node: &InlineNode, out: &mut String) {
    match node {
        InlineNode::Run(run) => collect_hf_run_text(run, out),
        InlineNode::Hyperlink(hl) => {
            for child in &hl.children {
                collect_hf_inline_text(child, out);
            }
        }
        InlineNode::SimpleField(sf) => {
            match sf.field_type.to_ascii_uppercase().as_str() {
                "PAGE" => out.push_str("{PAGE}"),
                "NUMPAGES" => out.push_str("{NUMPAGES}"),
                _ => {
                    for run in &sf.content {
                        collect_hf_run_text(run, out);
                    }
                }
            }
        }
        InlineNode::ComplexField(cf) => {
            match cf.field_type.to_ascii_uppercase().as_str() {
                "PAGE" => out.push_str("{PAGE}"),
                "NUMPAGES" => out.push_str("{NUMPAGES}"),
                _ => {
                    for run in &cf.field_result {
                        collect_hf_run_text(run, out);
                    }
                }
            }
        }
        InlineNode::InlineSdt(sdt) => {
            for child in &sdt.content {
                collect_hf_inline_text(child, out);
            }
        }
        InlineNode::Tracked(tr) if tr.node_type != "deletion" => {
            for child in &tr.content {
                collect_hf_inline_text(child, out);
            }
        }
        _ => {}
    }
}

fn collect_hf_run_text(run: &Run, out: &mut String) {
    for item in &run.content {
        match item {
            RunContent::Text { text, .. } => out.push_str(text),
            RunContent::Tab => out.push_str("  "),
            RunContent::NoBreakHyphen => out.push('-'),
            RunContent::InstrText { text } => {
                let up = text.trim().to_ascii_uppercase();
                if up == "PAGE" || up.starts_with("PAGE ") {
                    out.push_str("{PAGE}");
                } else if up == "NUMPAGES" || up.starts_with("NUMPAGES ") {
                    out.push_str("{NUMPAGES}");
                }
            }
            _ => {}
        }
    }
}
