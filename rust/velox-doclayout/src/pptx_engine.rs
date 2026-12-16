//! Fase 5: PowerPoint (`.pptx`, `.ppsx`) pure-Rust engine resolving
//! `Presentation -> SlideMaster -> SlideLayout -> Slide -> Theme`, lowering Shapes,
//! `a:srcRect` cropped Pictures, DrawingML Tables (`a:tbl`/`a:tr`/`a:tc`),
//! OOXML Charts (`duke-office-charts` -> SVG -> `usvg` -> `vello_cpu`),
//! SmartArt (`diagram_drawings`), and Speaker Notes (`slide.notes`) into `DisplayDocument`.

use crate::container::{decrypt_ooxml_to_mapped, is_encrypted_ooxml, DecryptError, SafeMappedFile};
use crate::display::{
    build_text_run_op, parse_css_hex_argb, parse_svg_once, DecodedImageCache, DisplayDocument,
    DisplayPage, DrawOp, LazyImage, PageTextMap, PathCmd, RunFontMeasurer,
    DEFAULT_IMAGE_CACHE_BUDGET_BYTES, DEFAULT_PAGE_GAP_PT,
};
use crate::docx_engine::DocOpenError;
use crate::fonts::{FontBytes, FontStore};
use ooxml_drawingml::{
    resolve_color_value_to_hex_with_theme, ColorValue, GeometryPathCommand, ShapeFill,
    ShapeOutline, Theme,
};
use parking_lot::RwLock;
use pptx_parse::{
    master_for_layout, parse_pptx_with_limits, slide_theme, Bullet, GraphicFrame, GraphicFrameData,
    ParseLimits, Picture, PptxPackage, Shape, ShapeNode, ShapeTransform, Slide, SlideLayout,
    SlideMaster, Table, TextBody, TextCaps,
};
use rayon::prelude::*;
use std::collections::HashMap;
use std::path::Path;
use std::sync::Arc;

const EMU_PER_PT: f64 = 12_700.0;

pub fn open_pptx_path(
    path: &str,
    password: Option<&str>,
    cache_dir: Option<&Path>,
) -> Result<Arc<DisplayDocument>, DocOpenError> {
    let mapped = SafeMappedFile::from_path(path).map_err(|e| DocOpenError::Io(e.to_string()))?;
    open_pptx_bytes(mapped.as_bytes(), password, cache_dir)
}

pub fn open_pptx_fd(
    raw_fd: i32,
    password: Option<&str>,
    cache_dir: Option<&Path>,
) -> Result<Arc<DisplayDocument>, DocOpenError> {
    let mapped =
        SafeMappedFile::from_fd(raw_fd, cache_dir).map_err(|e| DocOpenError::Io(e.to_string()))?;
    open_pptx_bytes(mapped.as_bytes(), password, cache_dir)
}

pub fn open_pptx_bytes(
    raw_bytes: &[u8],
    password: Option<&str>,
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

    let pkg = parse_pptx_with_limits(data, &ParseLimits::default())
        .map_err(|e| DocOpenError::InvalidFormat(format!("PPTX parse error: {e}")))?;

    let media_cache: RwLock<HashMap<String, LazyImage>> = RwLock::new(HashMap::new());
    let image_lru = Arc::new(DecodedImageCache::new(DEFAULT_IMAGE_CACHE_BUDGET_BYTES));
    let slide_w_pt = if pkg.presentation.width_emu > 0 {
        (pkg.presentation.width_emu as f64 / EMU_PER_PT) as f32
    } else {
        960.0 // 16:9 default
    };
    let slide_h_pt = if pkg.presentation.height_emu > 0 {
        (pkg.presentation.height_emu as f64 / EMU_PER_PT) as f32
    } else {
        540.0
    };

    let mut pages: Vec<DisplayPage> = if pkg.slides.len() > 8 {
        pkg.slides
            .par_iter()
            .enumerate()
            .map(|(slide_idx, slide)| {
                lower_single_slide(
                    &pkg,
                    slide_idx,
                    slide,
                    slide_w_pt,
                    slide_h_pt,
                    &media_cache,
                    &image_lru,
                )
            })
            .collect()
    } else {
        pkg.slides
            .iter()
            .enumerate()
            .map(|(slide_idx, slide)| {
                lower_single_slide(
                    &pkg,
                    slide_idx,
                    slide,
                    slide_w_pt,
                    slide_h_pt,
                    &media_cache,
                    &image_lru,
                )
            })
            .collect()
    };

    if pages.is_empty() {
        pages.push(DisplayPage {
            width_pt: slide_w_pt,
            height_pt: slide_h_pt,
            y_offset_pt: 0.0,
            bg_argb: 0xFFFFFFFF,
            ops: Vec::new(),
            text_map: PageTextMap::default(),
            notes: String::new(),
        });
    }

    Ok(Arc::new(DisplayDocument::from_pages(
        pages,
        DEFAULT_PAGE_GAP_PT,
    )))
}

fn lower_single_slide(
    pkg: &PptxPackage,
    slide_idx: usize,
    slide: &Slide,
    slide_w_pt: f32,
    slide_h_pt: f32,
    media_cache: &RwLock<HashMap<String, LazyImage>>,
    image_lru: &Arc<DecodedImageCache>,
) -> DisplayPage {
    let layout = slide
        .layout_part_path
        .as_deref()
        .and_then(|lp| pkg.layouts.iter().find(|l| l.part_path == lp));
    let master = layout
        .and_then(|l| master_for_layout(pkg, Some(l)))
        .or_else(|| pkg.masters.first());
    let resolved_theme = slide_theme(pkg, Some(&slide.part_path), slide.layout_part_path.as_deref());
    let theme = Some(&resolved_theme);
    let theme_xml_str = master
        .and_then(|m| m.theme_part_path.as_deref())
        .or_else(|| pkg.themes.first().map(|t| t.part_path.as_str()))
        .and_then(|tp| pkg.part_bytes(tp))
        .and_then(|b| std::str::from_utf8(b).ok());

    let mut ops = Vec::new();
    let mut text_map = PageTextMap::default();

    // 1. Resolve background cascade (Slide -> Layout -> Master -> White)
    let bg_fill = slide
        .background
        .as_ref()
        .or_else(|| layout.and_then(|l| l.background.as_ref()))
        .or_else(|| master.and_then(|m| m.background.as_ref()));
    let bg_argb = bg_fill
        .and_then(|f| resolve_fill_argb(f, theme))
        .unwrap_or(0xFFFFFFFF);

    // Background picture if any
    let bg_pic = slide
        .background_picture
        .as_deref()
        .or_else(|| layout.and_then(|l| l.background_picture.as_deref()))
        .or_else(|| master.and_then(|m| m.background_picture.as_deref()));
    if let Some(bp) = bg_pic {
        if let Some(mp) = &bp.media_part_path {
            if let Some(image) = load_media_image(pkg, mp, media_cache, image_lru) {
                ops.push(DrawOp::RasterImage {
                    x: 0.0,
                    y: 0.0,
                    w: slide_w_pt,
                    h: slide_h_pt,
                    image,
                    crop: [
                        bp.crop.left as f32 / 100_000.0,
                        bp.crop.top as f32 / 100_000.0,
                        bp.crop.right as f32 / 100_000.0,
                        bp.crop.bottom as f32 / 100_000.0,
                    ],
                    rotation_deg: 0.0,
                    flip_h: false,
                    flip_v: false,
                });
            }
        }
    }

    let mut ctx = SlideLowerCtx {
        pkg,
        slide,
        layout,
        master,
        theme,
        theme_xml: theme_xml_str,
        slide_num: (pkg.presentation.first_slide_num as usize + slide_idx),
        media_cache,
        image_lru,
        ops: &mut ops,
        text_map: &mut text_map,
    };

    // 2. Render decorative non-placeholder shapes from Master & Layout if show_master_shapes
    if slide.show_master_shapes {
        if let Some(m) = master {
            for node in &m.shapes {
                if !is_placeholder_node(node) {
                    ctx.lower_node(node, None);
                }
            }
        }
        if let Some(l) = layout {
            for node in &l.shapes {
                if !is_placeholder_node(node) {
                    ctx.lower_node(node, None);
                }
            }
        }
    }

    // 3. Render Slide shapes in z-order
    for node in &slide.shapes {
        ctx.lower_node(node, None);
    }

    // Subtle border around slide canvas
    ops.push(DrawOp::StrokeRect {
        x: 0.0,
        y: 0.0,
        w: slide_w_pt,
        h: slide_h_pt,
        argb: 0x22000000,
        width_pt: 0.75,
        rx: 0.0,
        dashed: false,
    });

    DisplayPage {
        width_pt: slide_w_pt,
        height_pt: slide_h_pt,
        y_offset_pt: 0.0,
        bg_argb,
        ops,
        text_map,
        notes: slide.notes.trim().to_string(),
    }
}

fn is_placeholder_node(node: &ShapeNode) -> bool {
    match node {
        ShapeNode::Shape(s) => s.base.placeholder.is_some(),
        ShapeNode::Picture(p) => p.base.placeholder.is_some(),
        ShapeNode::GraphicFrame(g) => g.base.placeholder.is_some(),
        ShapeNode::Group(g) => g.base.placeholder.is_some(),
    }
}

#[derive(Clone, Copy)]
struct GroupMap {
    parent_x: f64,
    parent_y: f64,
    scale_x: f64,
    scale_y: f64,
    child_x: f64,
    child_y: f64,
}

impl GroupMap {
    fn map_rect(&self, x: f64, y: f64, w: f64, h: f64) -> (f32, f32, f32, f32) {
        let nx = self.parent_x + (x - self.child_x) * self.scale_x;
        let ny = self.parent_y + (y - self.child_y) * self.scale_y;
        let nw = w * self.scale_x;
        let nh = h * self.scale_y;
        (nx as f32, ny as f32, nw as f32, nh as f32)
    }
}

struct SlideLowerCtx<'a> {
    pkg: &'a PptxPackage,
    #[allow(dead_code)]
    slide: &'a Slide,
    layout: Option<&'a SlideLayout>,
    master: Option<&'a SlideMaster>,
    theme: Option<&'a Theme>,
    theme_xml: Option<&'a str>,
    slide_num: usize,
    media_cache: &'a RwLock<HashMap<String, LazyImage>>,
    image_lru: &'a Arc<DecodedImageCache>,
    ops: &'a mut Vec<DrawOp>,
    text_map: &'a mut PageTextMap,
}

impl<'a> SlideLowerCtx<'a> {
    fn resolve_transform(
        &self,
        raw: &ShapeTransform,
        ph: Option<&pptx_parse::Placeholder>,
        gmap: Option<GroupMap>,
    ) -> (f32, f32, f32, f32, f64, bool, bool) {
        let mut t = raw.clone();
        // Inherit transform from Layout or Master placeholder when slide omits geometry
        if (t.width <= 0 || t.height <= 0) && ph.is_some() {
            let ph = ph.unwrap();
            if let Some(inherited) = self.find_placeholder_transform(ph) {
                t = inherited;
            }
        }
        let x_pt = t.x as f64 / EMU_PER_PT;
        let y_pt = t.y as f64 / EMU_PER_PT;
        let w_pt = (t.width as f64 / EMU_PER_PT).max(0.0);
        let h_pt = (t.height as f64 / EMU_PER_PT).max(0.0);
        let (rx, ry, rw, rh) = if let Some(gm) = gmap {
            gm.map_rect(x_pt, y_pt, w_pt, h_pt)
        } else {
            (x_pt as f32, y_pt as f32, w_pt as f32, h_pt as f32)
        };
        (rx, ry, rw, rh, t.rotation_deg, t.flip_h, t.flip_v)
    }

    fn find_placeholder_transform(
        &self,
        ph: &pptx_parse::Placeholder,
    ) -> Option<ShapeTransform> {
        let search_shapes = |shapes: &[ShapeNode]| -> Option<ShapeTransform> {
            for node in shapes {
                let base = match node {
                    ShapeNode::Shape(s) => &s.base,
                    ShapeNode::Picture(p) => &p.base,
                    ShapeNode::GraphicFrame(g) => &g.base,
                    ShapeNode::Group(g) => &g.base,
                };
                if let Some(other) = &base.placeholder {
                    if ph.matches(other) && base.transform.width > 0 && base.transform.height > 0 {
                        return Some(base.transform.clone());
                    }
                }
            }
            None
        };
        if let Some(l) = self.layout {
            if let Some(t) = search_shapes(&l.shapes) {
                return Some(t);
            }
        }
        if let Some(m) = self.master {
            if let Some(t) = search_shapes(&m.shapes) {
                return Some(t);
            }
        }
        None
    }

    fn lower_node(&mut self, node: &ShapeNode, gmap: Option<GroupMap>) {
        match node {
            ShapeNode::Shape(sh) => {
                if !sh.base.hidden {
                    self.lower_shape(sh, gmap);
                }
            }
            ShapeNode::Picture(pic) => {
                if !pic.base.hidden {
                    self.lower_picture(pic, gmap);
                }
            }
            ShapeNode::GraphicFrame(gf) => {
                if !gf.base.hidden {
                    self.lower_graphic_frame(gf, gmap);
                }
            }
            ShapeNode::Group(grp) => {
                if grp.base.hidden {
                    return;
                }
                let (gx, gy, gw, gh, _, _, _) =
                    self.resolve_transform(&grp.base.transform, grp.base.placeholder.as_ref(), gmap);
                let cx = grp.base.transform.child_x.unwrap_or(0) as f64 / EMU_PER_PT;
                let cy = grp.base.transform.child_y.unwrap_or(0) as f64 / EMU_PER_PT;
                let cw = (grp.base.transform.child_width.unwrap_or(grp.base.transform.width) as f64
                    / EMU_PER_PT)
                    .max(1.0);
                let ch = (grp.base.transform.child_height.unwrap_or(grp.base.transform.height)
                    as f64
                    / EMU_PER_PT)
                    .max(1.0);
                let child_map = GroupMap {
                    parent_x: gx as f64,
                    parent_y: gy as f64,
                    scale_x: gw as f64 / cw,
                    scale_y: gh as f64 / ch,
                    child_x: cx,
                    child_y: cy,
                };
                for child in &grp.children {
                    self.lower_node(child, Some(child_map));
                }
            }
        }
    }

    fn lower_shape(&mut self, sh: &Shape, gmap: Option<GroupMap>) {
        let (x, y, w, h, rot, flip_h, flip_v) =
            self.resolve_transform(&sh.base.transform, sh.base.placeholder.as_ref(), gmap);
        if w <= 0.2 && h <= 0.2 {
            return;
        }

        // 1. Resolve Fill & Stroke
        let fill_argb = sh
            .fill
            .as_ref()
            .and_then(|f| resolve_fill_argb(f, self.theme))
            .or_else(|| {
                sh.style
                    .as_deref()
                    .filter(|st| !st.fill_disabled)
                    .and_then(|st| st.fill.as_ref())
                    .and_then(|r| resolve_color_argb(r.color.as_ref(), self.theme))
            });

        let (stroke_argb, stroke_w, stroke_dash) = resolve_outline(sh.outline.as_ref(), self.theme)
            .or_else(|| {
                sh.style
                    .as_deref()
                    .filter(|st| !st.line_disabled)
                    .and_then(|st| st.line.as_ref())
                    .and_then(|r| resolve_color_argb(r.color.as_ref(), self.theme))
                    .map(|c| (c, 1.0f32, false))
            })
            .map(|(c, sw, d)| (Some(c), sw, d))
            .unwrap_or((None, 0.0, false));

        // 2. Picture fill inside shape
        if let Some(pf) = sh.picture_fill.as_deref() {
            if let Some(mp) = &pf.media_part_path {
                if let Some(image) = load_media_image(self.pkg, mp, self.media_cache, self.image_lru) {
                    self.ops.push(DrawOp::RasterImage {
                        x,
                        y,
                        w,
                        h,
                        image,
                        crop: [
                            pf.crop.left as f32 / 100_000.0,
                            pf.crop.top as f32 / 100_000.0,
                            pf.crop.right as f32 / 100_000.0,
                            pf.crop.bottom as f32 / 100_000.0,
                        ],
                        rotation_deg: rot,
                        flip_h,
                        flip_v,
                    });
                }
            }
        }

        // 3. Shape geometry
        let xform = shape_affine(x as f64, y as f64, w as f64, h as f64, rot, flip_h, flip_v);
        if !sh.paths.is_empty() {
            for cp in &sh.paths {
                let mut cmds = Vec::with_capacity(cp.commands.len());
                for c in &cp.commands {
                    match *c {
                        GeometryPathCommand::Move { x: px, y: py } => {
                            cmds.push(PathCmd::MoveTo(x as f64 + px * w as f64, y as f64 + py * h as f64))
                        }
                        GeometryPathCommand::Line { x: px, y: py } => {
                            cmds.push(PathCmd::LineTo(x as f64 + px * w as f64, y as f64 + py * h as f64))
                        }
                        GeometryPathCommand::Quad { cpx, cpy, x: px, y: py } => cmds.push(PathCmd::QuadTo(
                            x as f64 + cpx * w as f64,
                            y as f64 + cpy * h as f64,
                            x as f64 + px * w as f64,
                            y as f64 + py * h as f64,
                        )),
                        GeometryPathCommand::Cubic { cp1x, cp1y, cp2x, cp2y, x: px, y: py } => {
                            cmds.push(PathCmd::CurveTo(
                                x as f64 + cp1x * w as f64,
                                y as f64 + cp1y * h as f64,
                                x as f64 + cp2x * w as f64,
                                y as f64 + cp2y * h as f64,
                                x as f64 + px * w as f64,
                                y as f64 + py * h as f64,
                            ))
                        }
                        GeometryPathCommand::Close => cmds.push(PathCmd::Close),
                    }
                }
                self.ops.push(DrawOp::Path {
                    commands: cmds,
                    fill_argb: if cp.no_fill { None } else { fill_argb },
                    stroke_argb: if cp.no_stroke { None } else { stroke_argb },
                    stroke_width_pt: stroke_w,
                    transform: xform,
                });
            }
        } else if sh.geometry == "line" || sh.geometry == "straightConnector1" {
            if let Some(sc) = stroke_argb {
                self.ops.push(DrawOp::Line {
                    x0: x,
                    y0: y,
                    x1: x + w,
                    y1: y + h,
                    argb: sc,
                    width_pt: stroke_w.max(0.75),
                    dashed: stroke_dash,
                });
            }
        } else if sh.geometry == "ellipse" {
            let cmds = ellipse_path_cmds(x as f64, y as f64, w as f64, h as f64);
            self.ops.push(DrawOp::Path {
                commands: cmds,
                fill_argb,
                stroke_argb,
                stroke_width_pt: stroke_w,
                transform: xform,
            });
        } else if sh.geometry == "triangle" || sh.geometry == "rtTriangle" {
            let cmds = vec![
                PathCmd::MoveTo(x as f64 + w as f64 * 0.5, y as f64),
                PathCmd::LineTo((x + w) as f64, (y + h) as f64),
                PathCmd::LineTo(x as f64, (y + h) as f64),
                PathCmd::Close,
            ];
            self.ops.push(DrawOp::Path {
                commands: cmds,
                fill_argb,
                stroke_argb,
                stroke_width_pt: stroke_w,
                transform: xform,
            });
        } else if sh.geometry == "rightArrow" {
            let head_x = x as f64 + w as f64 * 0.65;
            let body_t = y as f64 + h as f64 * 0.25;
            let body_b = y as f64 + h as f64 * 0.75;
            let cmds = vec![
                PathCmd::MoveTo(x as f64, body_t),
                PathCmd::LineTo(head_x, body_t),
                PathCmd::LineTo(head_x, y as f64),
                PathCmd::LineTo((x + w) as f64, y as f64 + h as f64 * 0.5),
                PathCmd::LineTo(head_x, (y + h) as f64),
                PathCmd::LineTo(head_x, body_b),
                PathCmd::LineTo(x as f64, body_b),
                PathCmd::Close,
            ];
            self.ops.push(DrawOp::Path {
                commands: cmds,
                fill_argb,
                stroke_argb,
                stroke_width_pt: stroke_w,
                transform: xform,
            });
        } else {
            let rx = if sh.geometry.to_ascii_lowercase().contains("round") {
                (w.min(h) * 0.14).clamp(3.0, 24.0)
            } else {
                0.0
            };
            if rot.abs() > 0.01 {
                let cmds = vec![
                    PathCmd::MoveTo(x as f64, y as f64),
                    PathCmd::LineTo((x + w) as f64, y as f64),
                    PathCmd::LineTo((x + w) as f64, (y + h) as f64),
                    PathCmd::LineTo(x as f64, (y + h) as f64),
                    PathCmd::Close,
                ];
                self.ops.push(DrawOp::Path {
                    commands: cmds,
                    fill_argb,
                    stroke_argb,
                    stroke_width_pt: stroke_w,
                    transform: xform,
                });
            } else {
                if let Some(fill) = fill_argb {
                    self.ops.push(DrawOp::FillRect {
                        x,
                        y,
                        w,
                        h,
                        argb: fill,
                        rx,
                    });
                }
                if let Some(sc) = stroke_argb {
                    self.ops.push(DrawOp::StrokeRect {
                        x,
                        y,
                        w,
                        h,
                        argb: sc,
                        width_pt: stroke_w,
                        rx,
                        dashed: stroke_dash,
                    });
                }
            }
        }

        // 4. TextBody inside shape
        if let Some(tb) = &sh.text {
            let is_title = sh
                .base
                .placeholder
                .as_ref()
                .and_then(|p| p.placeholder_type.as_deref())
                .map(|t| matches!(t, "title" | "ctrTitle" | "subTitle"))
                .unwrap_or(false);
            let default_size = if is_title { 28.0 } else { 16.0 };
            let default_color = sh
                .style
                .as_deref()
                .and_then(|st| st.font_color.as_ref())
                .and_then(|c| resolve_color_argb(Some(c), self.theme))
                .unwrap_or_else(|| {
                    if let Some(bg) = fill_argb {
                        if is_dark_argb(bg) {
                            0xFFFFFFFF
                        } else {
                            0xFF1A1A1A
                        }
                    } else {
                        0xFF1A1A1A
                    }
                });

            self.lower_text_body(tb, x, y, w, h, default_size, default_color, is_title);
        }
    }

    fn lower_picture(&mut self, pic: &Picture, gmap: Option<GroupMap>) {
        let (x, y, w, h, rot, flip_h, flip_v) =
            self.resolve_transform(&pic.base.transform, pic.base.placeholder.as_ref(), gmap);
        if w <= 0.2 || h <= 0.2 {
            return;
        }
        let Some(mp) = pic.media_part_path.as_deref() else {
            return;
        };

        // Check if SVG media
        if mp.to_ascii_lowercase().ends_with(".svg") {
            if let Some(bytes) = find_media_bytes(self.pkg, mp) {
                let xml = String::from_utf8_lossy(bytes);
                self.ops.push(DrawOp::Svg {
                    x,
                    y,
                    w,
                    h,
                    parsed: parse_svg_once(&xml).map(Arc::new),
                });
            }
            return;
        }

        if let Some(image) = load_media_image(self.pkg, mp, self.media_cache, self.image_lru) {
            self.ops.push(DrawOp::RasterImage {
                x,
                y,
                w,
                h,
                image,
                // `PictureCrop` is in thousandths of a percent (`100_000` = 100%)
                crop: [
                    pic.crop.left as f32 / 100_000.0,
                    pic.crop.top as f32 / 100_000.0,
                    pic.crop.right as f32 / 100_000.0,
                    pic.crop.bottom as f32 / 100_000.0,
                ],
                rotation_deg: rot,
                flip_h,
                flip_v,
            });
        }

        if let Some((sc, sw, dashed)) = resolve_outline(pic.outline.as_ref(), self.theme) {
            self.ops.push(DrawOp::StrokeRect {
                x,
                y,
                w,
                h,
                argb: sc,
                width_pt: sw,
                rx: 0.0,
                dashed,
            });
        }
    }

    fn lower_graphic_frame(&mut self, gf: &GraphicFrame, gmap: Option<GroupMap>) {
        let (x, y, w, h, _, _, _) =
            self.resolve_transform(&gf.base.transform, gf.base.placeholder.as_ref(), gmap);
        if w <= 0.2 || h <= 0.2 {
            return;
        }

        match &gf.data {
            GraphicFrameData::Table(tbl) => {
                self.lower_table(tbl, x, y, w, h);
            }
            GraphicFrameData::Chart { part_path, .. } => {
                self.lower_chart(part_path.as_deref(), x, y, w, h);
            }
            GraphicFrameData::Diagram {
                drawing_part_path, ..
            } => {
                self.lower_diagram(drawing_part_path.as_deref(), x, y, w, h);
            }
            GraphicFrameData::Unknown { picture, .. } => {
                if let Some(pic) = picture.as_deref() {
                    self.lower_picture(pic, gmap);
                }
            }
        }
    }

    /// Explicit DrawingML `a:tbl` / `a:tr` / `a:tc` lowering with spans, fills, borders & searchable cell text.
    fn lower_table(&mut self, tbl: &Table, x: f32, y: f32, w: f32, h: f32) {
        if tbl.rows.is_empty() {
            return;
        }
        let num_cols = tbl
            .grid
            .len()
            .max(tbl.rows.iter().map(|r| r.cells.len()).max().unwrap_or(1))
            .max(1);

        let col_widths: Vec<f32> = if !tbl.grid.is_empty() {
            let raw: Vec<f32> = tbl
                .grid
                .iter()
                .map(|&emu| ((emu as f64 / EMU_PER_PT) as f32).max(12.0))
                .collect();
            let sum: f32 = raw.iter().sum::<f32>().max(1.0);
            let scale = w / sum;
            raw.into_iter().map(|cw| cw * scale).collect()
        } else {
            vec![w / num_cols as f32; num_cols]
        };

        let raw_row_heights: Vec<f32> = tbl
            .rows
            .iter()
            .map(|r| {
                if r.height > 0 {
                    ((r.height as f64 / EMU_PER_PT) as f32).max(16.0)
                } else {
                    (h / tbl.rows.len() as f32).max(18.0)
                }
            })
            .collect();
        let sum_h: f32 = raw_row_heights.iter().sum::<f32>().max(1.0);
        let h_scale = if sum_h > h * 1.15 { h / sum_h } else { 1.0 };
        let row_heights: Vec<f32> = raw_row_heights.into_iter().map(|rh| rh * h_scale).collect();

        // Precompute cumulative X & Y coordinates
        let mut col_xs = Vec::with_capacity(col_widths.len() + 1);
        let mut acc_x = x;
        for &cw in &col_widths {
            col_xs.push(acc_x);
            acc_x += cw;
        }
        col_xs.push(acc_x);

        let mut row_ys = Vec::with_capacity(row_heights.len() + 1);
        let mut acc_y = y;
        for &rh in &row_heights {
            row_ys.push(acc_y);
            acc_y += rh;
        }
        row_ys.push(acc_y);

        let accent1 = self
            .theme
            .and_then(|t| t.color_scheme.get("accent1"))
            .and_then(|hex| parse_css_hex_argb(hex))
            .unwrap_or(0xFF2F5597);

        for (r_idx, row) in tbl.rows.iter().enumerate() {
            for (c_idx, cell) in row.cells.iter().enumerate() {
                if cell.merged || c_idx >= col_widths.len() {
                    continue;
                }
                let c_end = (c_idx + cell.grid_span.max(1) as usize).min(col_widths.len());
                let r_end = (r_idx + cell.row_span.max(1) as usize).min(row_heights.len());

                let cx = col_xs[c_idx];
                let cy = row_ys[r_idx];
                let cw = (col_xs[c_end] - cx).max(1.0);
                let ch = (row_ys[r_end] - cy).max(1.0);

                // Cell fill (explicit -> table header/band style fallback)
                let is_header = r_idx == 0 && tbl.properties.first_row;
                let bg = cell
                    .fill
                    .as_ref()
                    .and_then(|f| resolve_fill_argb(f, self.theme))
                    .unwrap_or_else(|| {
                        if is_header {
                            accent1
                        } else if tbl.properties.band_row && r_idx % 2 == 1 {
                            0xFFEDF2F7
                        } else {
                            0xFFFFFFFF
                        }
                    });

                self.ops.push(DrawOp::FillRect {
                    x: cx,
                    y: cy,
                    w: cw,
                    h: ch,
                    argb: bg,
                    rx: 0.0,
                });

                // Cell borders
                let default_border = (0xFFCBD5E1u32, 0.75f32, false);
                let b_top = resolve_outline(cell.borders.top.as_ref(), self.theme).unwrap_or(default_border);
                let b_bot = resolve_outline(cell.borders.bottom.as_ref(), self.theme).unwrap_or(default_border);
                let b_left = resolve_outline(cell.borders.left.as_ref(), self.theme).unwrap_or(default_border);
                let b_right = resolve_outline(cell.borders.right.as_ref(), self.theme).unwrap_or(default_border);

                self.ops.push(DrawOp::Line {
                    x0: cx,
                    y0: cy,
                    x1: cx + cw,
                    y1: cy,
                    argb: b_top.0,
                    width_pt: b_top.1,
                    dashed: b_top.2,
                });
                self.ops.push(DrawOp::Line {
                    x0: cx,
                    y0: cy + ch,
                    x1: cx + cw,
                    y1: cy + ch,
                    argb: b_bot.0,
                    width_pt: b_bot.1,
                    dashed: b_bot.2,
                });
                self.ops.push(DrawOp::Line {
                    x0: cx,
                    y0: cy,
                    x1: cx,
                    y1: cy + ch,
                    argb: b_left.0,
                    width_pt: b_left.1,
                    dashed: b_left.2,
                });
                self.ops.push(DrawOp::Line {
                    x0: cx + cw,
                    y0: cy,
                    x1: cx + cw,
                    y1: cy + ch,
                    argb: b_right.0,
                    width_pt: b_right.1,
                    dashed: b_right.2,
                });

                let text_color = if is_dark_argb(bg) {
                    0xFFFFFFFF
                } else {
                    0xFF1A1A1A
                };
                self.lower_text_body(&cell.text, cx, cy, cw, ch, 12.0, text_color, is_header);
            }
        }
    }

    /// Lowers OOXML chart XML via `duke-office-charts` -> SVG -> `usvg` + `vello_cpu` AND indexes labels!
    fn lower_chart(&mut self, part_path: Option<&str>, x: f32, y: f32, w: f32, h: f32) {
        let Some(pp) = part_path else {
            return;
        };
        let Some(xml_bytes) = self.pkg.part_bytes(pp) else {
            return;
        };
        let Ok(chart_xml) = std::str::from_utf8(xml_bytes) else {
            return;
        };

        let opts = duke_office_charts::RenderOptions {
            width: Some(w as f64),
            height: Some(h as f64),
            theme_xml: self.theme_xml,
            font_family: Some("sans-serif"),
            ..Default::default()
        };

        match duke_office_charts::render_chart(chart_xml, &opts) {
            Some(rendered) => {
                // Index chart title, series names & point labels into PageTextMap so chart text is searchable!
                if let Some(title) = &rendered.data.title {
                    for ch in title.chars() {
                        self.text_map.push_char(ch, [x, y, x + w, y + h]);
                    }
                    self.text_map.push_space_if_needed();
                }
                for s in &rendered.data.series {
                    if let Some(name) = &s.name {
                        for ch in name.chars() {
                            self.text_map.push_char(ch, [x, y, x + w, y + h]);
                        }
                        self.text_map.push_space_if_needed();
                    }
                    for pt in &s.points {
                        if let Some(lbl) = &pt.label {
                            for ch in lbl.chars() {
                                self.text_map.push_char(ch, [x, y, x + w, y + h]);
                            }
                            self.text_map.push_space_if_needed();
                        }
                    }
                }
                self.ops.push(DrawOp::Svg {
                    x,
                    y,
                    w,
                    h,
                    parsed: parse_svg_once(&rendered.svg).map(Arc::new),
                });
            }
            None => {
                // Subtle frame fallback if chart XML is malformed
                self.ops.push(DrawOp::FillRect {
                    x,
                    y,
                    w,
                    h,
                    argb: 0xFFF8FAFC,
                    rx: 4.0,
                });
                self.ops.push(DrawOp::StrokeRect {
                    x,
                    y,
                    w,
                    h,
                    argb: 0xFFCBD5E1,
                    width_pt: 0.75,
                    rx: 4.0,
                    dashed: true,
                });
            }
        }
    }

    /// Lowers SmartArt (`ppt/diagrams/drawing#.xml`) shapes and text into the frame box.
    fn lower_diagram(&mut self, drawing_path: Option<&str>, x: f32, y: f32, w: f32, h: f32) {
        let Some(dp) = drawing_path else {
            return;
        };
        let Some(diag) = self.pkg.diagram_drawings.iter().find(|d| d.part_path == dp) else {
            return;
        };
        let (ext_w, ext_h) = diag
            .synthesis_extent
            .map(|[ew, eh]| ((ew as f64 / EMU_PER_PT).max(1.0), (eh as f64 / EMU_PER_PT).max(1.0)))
            .unwrap_or((w as f64, h as f64));
        let gm = GroupMap {
            parent_x: x as f64,
            parent_y: y as f64,
            scale_x: w as f64 / ext_w,
            scale_y: h as f64 / ext_h,
            child_x: 0.0,
            child_y: 0.0,
        };
        for node in &diag.shapes {
            self.lower_node(node, Some(gm));
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn lower_text_body(
        &mut self,
        tb: &TextBody,
        x: f32,
        y: f32,
        w: f32,
        h: f32,
        default_size_pt: f32,
        default_color: u32,
        default_bold: bool,
    ) {
        let pad_l = tb
            .inset_left
            .map(|v| (v as f64 / EMU_PER_PT) as f32)
            .unwrap_or(6.0)
            .clamp(2.0, w * 0.3);
        let pad_r = tb
            .inset_right
            .map(|v| (v as f64 / EMU_PER_PT) as f32)
            .unwrap_or(6.0)
            .clamp(2.0, w * 0.3);
        let pad_t = tb
            .inset_top
            .map(|v| (v as f64 / EMU_PER_PT) as f32)
            .unwrap_or(4.0)
            .clamp(2.0, h * 0.3);
        let pad_b = tb
            .inset_bottom
            .map(|v| (v as f64 / EMU_PER_PT) as f32)
            .unwrap_or(4.0)
            .clamp(2.0, h * 0.3);

        let inner_w = (w - pad_l - pad_r).max(12.0);
        let inner_h = (h - pad_t - pad_b).max(12.0);

        struct PptLine {
            runs: Vec<PptRunSeg>,
            align: String,
            width: f32,
            height: f32,
            ascent: f32,
            indent: f32,
        }
        struct PptRunSeg {
            text: String,
            font_bytes: Arc<FontBytes>,
            size_pt: f32,
            underline: bool,
            strike: bool,
            argb: u32,
            width: f32,
        }

        let mut all_lines: Vec<PptLine> = Vec::new();
        let mut auto_num_counter = 1u32;

        for para in &tb.paragraphs {
            let align = para
                .properties
                .alignment
                .clone()
                .unwrap_or_else(|| "l".to_string());
            let level_indent = (para.properties.level as f32 * 14.0).min(inner_w * 0.4);
            let bullet_prefix = match &para.properties.bullet {
                Some(Bullet::Character { value }) if !value.is_empty() => format!("{value} "),
                Some(Bullet::AutoNumber { start_at, restart, .. }) => {
                    if *restart {
                        auto_num_counter = (*start_at).max(1);
                    }
                    let s = format!("{auto_num_counter}. ");
                    auto_num_counter += 1;
                    s
                }
                _ => String::new(),
            };

            let line_max_w = (inner_w - level_indent).max(16.0);
            let mut cur_runs: Vec<PptRunSeg> = Vec::new();
            let mut cur_w = 0.0f32;
            let mut cur_h = 0.0f32;
            let mut cur_asc = 0.0f32;

            let p_def = para.properties.default_run.as_ref();

            // Collect styled run chunks
            let mut raw_chunks: Vec<(String, String, f32, bool, bool, bool, bool, u32)> = Vec::new();
            if !bullet_prefix.is_empty() && !para.runs.is_empty() {
                let first_sz = para
                    .runs
                    .first()
                    .and_then(|r| r.properties.font_size_pt)
                    .or_else(|| p_def.and_then(|d| d.font_size_pt))
                    .map(|v| v as f32)
                    .unwrap_or(default_size_pt);
                let b_col = match &para.properties.bullet_color {
                    Some(pptx_parse::BulletColor::Color(cv)) => {
                        resolve_color_argb(Some(cv), self.theme).unwrap_or(default_color)
                    }
                    _ => default_color,
                };
                raw_chunks.push((
                    bullet_prefix,
                    "sans-serif".to_string(),
                    first_sz,
                    false,
                    false,
                    false,
                    false,
                    b_col,
                ));
            }

            for run in &para.runs {
                if run.line_break {
                    raw_chunks.push((
                        "\n".to_string(),
                        "sans-serif".to_string(),
                        default_size_pt,
                        false,
                        false,
                        false,
                        false,
                        default_color,
                    ));
                    continue;
                }
                let mut text = if run.field_type.as_deref() == Some("slidenum") {
                    self.slide_num.to_string()
                } else {
                    run.text.clone()
                };
                if text.is_empty() {
                    continue;
                }
                if run.properties.caps == Some(TextCaps::All) {
                    text = text.to_uppercase();
                }
                let size_pt = run
                    .properties
                    .font_size_pt
                    .or_else(|| p_def.and_then(|d| d.font_size_pt))
                    .map(|v| v as f32)
                    .unwrap_or(default_size_pt)
                    .clamp(6.0, 120.0);
                let bold = run
                    .properties
                    .bold
                    .or_else(|| p_def.and_then(|d| d.bold))
                    .unwrap_or(default_bold);
                let italic = run
                    .properties
                    .italic
                    .or_else(|| p_def.and_then(|d| d.italic))
                    .unwrap_or(false);
                let underline = run
                    .properties
                    .underline
                    .as_deref()
                    .map(|u| u != "none")
                    .unwrap_or(false);
                let strike = run
                    .properties
                    .strike
                    .as_deref()
                    .map(|s| s != "noStrike")
                    .unwrap_or(false);
                let family = run
                    .properties
                    .font_family
                    .clone()
                    .or_else(|| p_def.and_then(|d| d.font_family.clone()))
                    .unwrap_or_else(|| "Calibri".to_string());
                let argb = resolve_color_argb(run.properties.color.as_ref(), self.theme)
                    .or_else(|| {
                        p_def.and_then(|d| resolve_color_argb(d.color.as_ref(), self.theme))
                    })
                    .unwrap_or(default_color);
                raw_chunks.push((text, family, size_pt, bold, italic, underline, strike, argb));
            }

            if raw_chunks.is_empty() {
                all_lines.push(PptLine {
                    runs: Vec::new(),
                    align,
                    width: 0.0,
                    height: default_size_pt * 0.7,
                    ascent: default_size_pt * 0.5,
                    indent: level_indent,
                });
                continue;
            }

            for (text, family, size_pt, bold, italic, underline, strike, argb) in raw_chunks {
                if text == "\n" {
                    all_lines.push(PptLine {
                        runs: std::mem::take(&mut cur_runs),
                        align: align.clone(),
                        width: cur_w,
                        height: cur_h.max(size_pt * 1.24),
                        ascent: cur_asc.max(size_pt * 0.9),
                        indent: level_indent,
                    });
                    cur_w = 0.0;
                    cur_h = 0.0;
                    cur_asc = 0.0;
                    continue;
                }

                let font_bytes = FontStore::global().resolve_face(&family, bold, italic);
                let measurer = RunFontMeasurer::new(&font_bytes, size_pt);
                let lh = size_pt * 1.24;
                let asc = size_pt * 0.9;

                // Word-level wrapping
                let mut pos = 0usize;
                let bytes = text.as_bytes();
                while pos < text.len() {
                    let mut end = pos;
                    while end < bytes.len() && bytes[end] != b' ' {
                        end += 1;
                    }
                    while end < bytes.len() && bytes[end] == b' ' {
                        end += 1;
                    }
                    while end < text.len() && !text.is_char_boundary(end) {
                        end += 1;
                    }
                    let tok = &text[pos..end];
                    pos = end;

                    let tw = measurer.measure_str(tok);
                    if cur_w > 0.0 && cur_w + tw > line_max_w {
                        all_lines.push(PptLine {
                            runs: std::mem::take(&mut cur_runs),
                            align: align.clone(),
                            width: cur_w,
                            height: cur_h.max(lh),
                            ascent: cur_asc.max(asc),
                            indent: level_indent,
                        });
                        cur_w = 0.0;
                        cur_h = 0.0;
                        cur_asc = 0.0;
                    }
                    cur_runs.push(PptRunSeg {
                        text: tok.to_string(),
                        font_bytes: Arc::clone(&font_bytes),
                        size_pt,
                        underline,
                        strike,
                        argb,
                        width: tw,
                    });
                    cur_w += tw;
                    cur_h = cur_h.max(lh);
                    cur_asc = cur_asc.max(asc);
                }
            }

            if !cur_runs.is_empty() {
                all_lines.push(PptLine {
                    runs: cur_runs,
                    align,
                    width: cur_w,
                    height: cur_h.max(default_size_pt * 1.24),
                    ascent: cur_asc.max(default_size_pt * 0.9),
                    indent: level_indent,
                });
            }
        }

        // Compute vertical anchor (`t`, `ctr`, `b`)
        let total_text_h: f32 = all_lines.iter().map(|l| l.height).sum();
        let mut cy = match tb.anchor.as_deref() {
            Some("ctr") => y + pad_t + ((inner_h - total_text_h).max(0.0) * 0.5),
            Some("b") => y + pad_t + (inner_h - total_text_h).max(0.0),
            _ => y + pad_t,
        };

        for line in all_lines {
            let line_x = match line.align.as_str() {
                "ctr" => x + pad_l + line.indent + ((inner_w - line.indent - line.width).max(0.0) * 0.5),
                "r" => x + pad_l + line.indent + (inner_w - line.indent - line.width).max(0.0),
                _ => x + pad_l + line.indent,
            };
            let baseline_y = cy + line.ascent;
            let mut pen_x = line_x;

            for seg in line.runs {
                self.ops.push(build_text_run_op(
                    pen_x,
                    baseline_y,
                    seg.text,
                    &seg.font_bytes,
                    seg.size_pt,
                    seg.underline,
                    seg.strike,
                    seg.argb,
                    [1.0, 0.0, 0.0, 1.0, 0.0, 0.0],
                    Some((
                        self.text_map,
                        baseline_y - seg.size_pt * 0.85,
                        baseline_y + seg.size_pt * 0.25,
                    )),
                ));
                pen_x += seg.width;
            }
            self.text_map.push_space_if_needed();
            cy += line.height;
        }
        self.text_map.push_newline_if_needed();
    }
}

// ============================================================================
// DrawingML Color, Outline, Media & Geometry Helpers
// ============================================================================

fn resolve_color_argb(color: Option<&ColorValue>, theme: Option<&Theme>) -> Option<u32> {
    let col = color?;
    let hex = resolve_color_value_to_hex_with_theme(Some(col), theme)?;
    let mut argb = parse_css_hex_argb(&hex)?;
    if let Some(a) = col.alpha {
        let alpha_byte = (a.clamp(0.0, 1.0) * 255.0).round() as u32;
        argb = (alpha_byte << 24) | (argb & 0x00FF_FFFF);
    }
    Some(argb)
}

fn resolve_fill_argb(fill: &ShapeFill, theme: Option<&Theme>) -> Option<u32> {
    match fill.fill_type.as_str() {
        "none" | "noFill" => None,
        "gradient" | "gradFill" => fill
            .gradient
            .as_ref()
            .and_then(|g| g.stops.first())
            .and_then(|s| resolve_color_argb(Some(&s.color), theme)),
        _ => resolve_color_argb(fill.color.as_ref(), theme),
    }
}

fn resolve_outline(
    outline: Option<&ShapeOutline>,
    theme: Option<&Theme>,
) -> Option<(u32, f32, bool)> {
    let o = outline?;
    let col = resolve_color_argb(o.color.as_ref(), theme)?;
    let w_pt = o
        .width
        .map(|w| if w > 100.0 { (w / EMU_PER_PT) as f32 } else { w as f32 })
        .unwrap_or(1.0)
        .clamp(0.5, 12.0);
    let dashed = o
        .style
        .as_deref()
        .map(|s| s != "solid" && !s.is_empty())
        .unwrap_or(false);
    Some((col, w_pt, dashed))
}

fn is_dark_argb(argb: u32) -> bool {
    let r = ((argb >> 16) & 0xFF) as f32;
    let g = ((argb >> 8) & 0xFF) as f32;
    let b = (argb & 0xFF) as f32;
    let lum = 0.299 * r + 0.587 * g + 0.114 * b;
    lum < 128.0
}

fn find_media_bytes<'a>(pkg: &'a PptxPackage, part_path: &str) -> Option<&'a [u8]> {
    if let Some(m) = pkg.media.iter().find(|m| m.part_path == part_path) {
        return Some(m.bytes.as_slice());
    }
    pkg.part_bytes(part_path)
}

fn load_media_image(
    pkg: &PptxPackage,
    part_path: &str,
    cache: &RwLock<HashMap<String, LazyImage>>,
    image_lru: &Arc<DecodedImageCache>,
) -> Option<LazyImage> {
    if let Some(img) = cache.read().get(part_path) {
        return Some(img.clone());
    }
    let bytes = find_media_bytes(pkg, part_path)?;
    let img = LazyImage::from_bytes_with_cache(bytes, Arc::clone(image_lru));
    let stored = cache
        .write()
        .entry(part_path.to_string())
        .or_insert_with(|| img)
        .clone();
    Some(stored)
}

fn shape_affine(
    x: f64,
    y: f64,
    w: f64,
    h: f64,
    rotation_deg: f64,
    flip_h: bool,
    flip_v: bool,
) -> [f64; 6] {
    if rotation_deg.abs() < 0.01 && !flip_h && !flip_v {
        return [1.0, 0.0, 0.0, 1.0, 0.0, 0.0];
    }
    let cx = x + w * 0.5;
    let cy = y + h * 0.5;
    let mut a = kurbo::Affine::translate((cx, cy));
    if rotation_deg.abs() >= 0.01 {
        a *= kurbo::Affine::rotate(rotation_deg.to_radians());
    }
    if flip_h || flip_v {
        a *= kurbo::Affine::scale_non_uniform(
            if flip_h { -1.0 } else { 1.0 },
            if flip_v { -1.0 } else { 1.0 },
        );
    }
    a *= kurbo::Affine::translate((-cx, -cy));
    a.as_coeffs()
}

fn ellipse_path_cmds(x: f64, y: f64, w: f64, h: f64) -> Vec<PathCmd> {
    let rx = w * 0.5;
    let ry = h * 0.5;
    let cx = x + rx;
    let cy = y + ry;
    const K: f64 = 0.552284749831;
    let kx = rx * K;
    let ky = ry * K;
    vec![
        PathCmd::MoveTo(cx, cy - ry),
        PathCmd::CurveTo(cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy),
        PathCmd::CurveTo(cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry),
        PathCmd::CurveTo(cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy),
        PathCmd::CurveTo(cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry),
        PathCmd::Close,
    ]
}
