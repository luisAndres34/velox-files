//! Supplemental `quick-xml` reader for `.xlsx`/`.xlsm` metadata not exposed by generic tabular readers:
//! - `<workbookPr date1904="1"/>` (1904 date epoch)
//! - `<sheetViews><sheetView><pane xSplit="..." ySplit="..." state="frozen|frozenSplit"/>` (freeze panes)
//! - `<cols><col min="..." max="..." width="..."/>` (explicit column widths)
//! - `<sheetData><row r="..." ht="..."/>` (explicit row heights)

use quick_xml::events::Event;
use quick_xml::Reader;
use std::collections::HashMap;
use std::io::{BufReader, Cursor, Read};
use std::sync::Arc;

#[derive(Debug, Clone, Default)]
pub struct XlsxSheetLayoutMeta {
    pub freeze_rows: u32,
    pub freeze_cols: u32,
    /// Column index (0-based) -> width in dp/approx pixels (Excel char width * 8.2).
    pub col_widths: HashMap<u32, f32>,
    /// Row index (0-based) -> height in points.
    pub row_heights: HashMap<u32, f32>,
    /// Merged cell ranges `[r0, c0, r1, c1]` (0-based inclusive).
    pub merged_regions: Vec<[u32; 4]>,
}

#[derive(Debug, Clone, Default)]
pub struct XlsxWorkbookMeta {
    pub is_1904: bool,
    /// Sheet index (0-based) -> zip target path (`xl/worksheets/sheet1.xml`).
    pub sheet_paths: Vec<String>,
    /// Sheet name (exact & lowercase) -> zip target path (immune to hidden chartsheet index skew!).
    pub sheet_paths_by_name: HashMap<String, String>,
    pub shared_strings_path: Option<String>,
    pub styles_path: Option<String>,
    pub theme_path: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub struct XlsxXfStyle {
    pub style_flags: u8,
    pub align: u8,
    pub text_argb: u32,
    pub fill_argb: u32,
    pub num_fmt: Option<Box<str>>,
}

#[derive(Debug, Default)]
pub struct XlsxSharedResources {
    pub shared_strings: Vec<Arc<str>>,
    pub xfs: Vec<XlsxXfStyle>,
}

fn find_zip_entry_name_ci(archive: &zip::ZipArchive<Cursor<&[u8]>>, target: &str) -> Option<String> {
    let want = target.trim_start_matches('/');
    for name in archive.file_names() {
        if let Ok(name_str) = name {
            if name_str.eq_ignore_ascii_case(want) {
                return Some(name_str.to_string());
            }
        }
    }
    None
}

fn read_zip_entry_ci(
    archive: &mut zip::ZipArchive<Cursor<&[u8]>>,
    target: &str,
    max_bytes: u64,
) -> Option<Vec<u8>> {
    let exact = if archive.by_name(target).is_ok() {
        target.to_string()
    } else {
        find_zip_entry_name_ci(archive, target)?
    };
    let mut f = archive.by_name(&exact).ok()?;
    let mut buf = Vec::new();
    let _ = f.by_ref().take(max_bytes).read_to_end(&mut buf);
    Some(buf)
}

/// Resolves the primary workbook XML path from `_rels/.rels` (supporting non-standard workbook names),
/// falling back to `xl/workbook.xml`.
fn resolve_workbook_xml_path(archive: &mut zip::ZipArchive<Cursor<&[u8]>>) -> String {
    if let Some(buf) = read_zip_entry_ci(archive, "_rels/.rels", 1024 * 1024) {
        let mut r = Reader::from_reader(buf.as_slice());
        let mut eb = Vec::new();
        loop {
            match r.read_event_into(&mut eb) {
                Ok(Event::Empty(e)) | Ok(Event::Start(e)) => {
                    if e.local_name().as_ref() == "Relationship" {
                        let mut rel_type = String::new();
                        let mut target = String::new();
                        for a in e.attributes().flatten() {
                            match a.key.local_name().as_ref() {
                                "Type" => {
                                    rel_type = a
                                        .normalized_value(Default::default())
                                        .unwrap_or_default()
                                        .into_owned()
                                }
                                "Target" => {
                                    target = a
                                        .normalized_value(Default::default())
                                        .unwrap_or_default()
                                        .into_owned()
                                }
                                _ => {}
                            }
                        }
                        if rel_type.contains("officeDocument") && !target.is_empty() {
                            return normalize_rel_target("", &target);
                        }
                    }
                }
                Ok(Event::Eof) | Err(_) => break,
                _ => {}
            }
            eb.clear();
        }
    }
    "xl/workbook.xml".to_string()
}

/// Parses workbook XML + its `.rels` with strict byte caps to resolve 1904 date mode and
/// sheet XML paths keyed by sheet name (immune to chartsheets & non-standard workbook paths).
pub fn parse_xlsx_workbook_meta(zip_bytes: &[u8]) -> XlsxWorkbookMeta {
    let mut meta = XlsxWorkbookMeta::default();
    let Ok(mut archive) = zip::ZipArchive::new(Cursor::new(zip_bytes)) else {
        return meta;
    };

    let wb_path = resolve_workbook_xml_path(&mut archive);
    let (wb_dir, wb_file) = match wb_path.rsplit_once('/') {
        Some((d, f)) => (d.to_string(), f.to_string()),
        None => (String::new(), wb_path.clone()),
    };
    let wb_rels_path = if wb_dir.is_empty() {
        format!("_rels/{wb_file}.rels")
    } else {
        format!("{wb_dir}/_rels/{wb_file}.rels")
    };

    let mut rels: HashMap<String, String> = HashMap::new();
    if let Some(buf) = read_zip_entry_ci(&mut archive, &wb_rels_path, 2 * 1024 * 1024) {
        let mut r = Reader::from_reader(buf.as_slice());
        let mut eb = Vec::new();
        loop {
            match r.read_event_into(&mut eb) {
                Ok(Event::Empty(e)) | Ok(Event::Start(e)) => {
                    if e.local_name().as_ref() == "Relationship" {
                        let mut id = String::new();
                        let mut rel_type = String::new();
                        let mut target = String::new();
                        for a in e.attributes().flatten() {
                            match a.key.local_name().as_ref() {
                                "Id" => {
                                    id = a
                                        .normalized_value(Default::default())
                                        .unwrap_or_default()
                                        .into_owned()
                                }
                                "Type" => {
                                    rel_type = a
                                        .normalized_value(Default::default())
                                        .unwrap_or_default()
                                        .into_owned()
                                }
                                "Target" => {
                                    target = a
                                        .normalized_value(Default::default())
                                        .unwrap_or_default()
                                        .into_owned()
                                }
                                _ => {}
                            }
                        }
                        if !target.is_empty() {
                            let full = normalize_rel_target(&wb_dir, &target);
                            if rel_type.ends_with("/sharedStrings") || rel_type.ends_with("sharedStrings") {
                                meta.shared_strings_path = Some(full.clone());
                            } else if rel_type.ends_with("/styles") || rel_type.ends_with("styles") {
                                meta.styles_path = Some(full.clone());
                            } else if rel_type.ends_with("/theme") || rel_type.ends_with("theme") {
                                meta.theme_path = Some(full.clone());
                            }
                            if !id.is_empty() {
                                rels.insert(id, full);
                            }
                        }
                    }
                }
                Ok(Event::Eof) | Err(_) => break,
                _ => {}
            }
            eb.clear();
        }
    }

    if let Some(buf) = read_zip_entry_ci(&mut archive, &wb_path, 2 * 1024 * 1024) {
        let mut r = Reader::from_reader(buf.as_slice());
        let mut eb = Vec::new();
        loop {
            match r.read_event_into(&mut eb) {
                Ok(Event::Empty(e)) | Ok(Event::Start(e)) => {
                    let ln = e.local_name();
                    if ln.as_ref() == "workbookPr" {
                        for a in e.attributes().flatten() {
                            if a.key.local_name().as_ref() == "date1904" {
                                let v = a.normalized_value(Default::default()).unwrap_or_default();
                                meta.is_1904 = v == "1" || v.eq_ignore_ascii_case("true");
                            }
                        }
                    } else if ln.as_ref() == "sheet" {
                        let mut name = String::new();
                        let mut rid = String::new();
                        for a in e.attributes().flatten() {
                            match a.key.local_name().as_ref() {
                                "name" => {
                                    name = a
                                        .normalized_value(Default::default())
                                        .unwrap_or_default()
                                        .into_owned()
                                }
                                "id" => {
                                    rid = a
                                        .normalized_value(Default::default())
                                        .unwrap_or_default()
                                        .into_owned()
                                }
                                _ => {}
                            }
                        }
                        if let Some(path) = rels.get(&rid) {
                            meta.sheet_paths.push(path.clone());
                            if !name.is_empty() {
                                meta.sheet_paths_by_name.insert(name.clone(), path.clone());
                                meta.sheet_paths_by_name
                                    .insert(name.to_ascii_lowercase(), path.clone());
                            }
                        }
                    }
                }
                Ok(Event::Eof) | Err(_) => break,
                _ => {}
            }
            eb.clear();
        }
    }
    meta
}

/// Validates ZIP entries against Zip Bombs & path traversal (`..` / absolute paths) before
/// handing any `.xlsx`/`.xlsm`/`.xlsb`/`.ods` container to `calamine`.
pub fn validate_zip_container(zip_bytes: &[u8]) -> std::io::Result<()> {
    const MAX_ENTRIES: usize = 4096;
    const MAX_SINGLE_UNCOMPRESSED: u64 = 256 * 1024 * 1024;
    const MAX_TOTAL_UNCOMPRESSED: u64 = 512 * 1024 * 1024;
    const MAX_COMPRESSION_RATIO: u64 = 150;

    let mut archive = zip::ZipArchive::new(Cursor::new(zip_bytes))
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, format!("Bad ZIP: {e}")))?;

    if archive.len() > MAX_ENTRIES {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "ZIP exceeds safe entry count limit",
        ));
    }

    let mut total_uncompressed = 0u64;
    for i in 0..archive.len() {
        let entry = archive.by_index_raw(i).map_err(|e| {
            std::io::Error::new(std::io::ErrorKind::InvalidData, format!("Bad ZIP entry: {e}"))
        })?;
        let name = entry.name().map_err(|e| {
            std::io::Error::new(std::io::ErrorKind::InvalidData, format!("Bad ZIP entry name: {e}"))
        })?;
        if name.starts_with('/')
            || name.starts_with('\\')
            || name.contains("..")
            || name.contains('\0')
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                format!("ZIP path traversal rejected: {name}"),
            ));
        }
        let uncomp = entry.size();
        let comp = entry.compressed_size();
        if uncomp > MAX_SINGLE_UNCOMPRESSED {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "ZIP entry exceeds safe uncompressed size",
            ));
        }
        if entry.compression() != zip::CompressionMethod::Stored
            && comp == 0
            && uncomp > 64 * 1024
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "Suspicious zero-compressed-size Deflated ZIP entry rejected",
            ));
        }
        if uncomp > 512 * 1024 && comp > 0 && (uncomp / comp) > MAX_COMPRESSION_RATIO {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "Suspicious Zip Bomb compression ratio rejected",
            ));
        }
        total_uncompressed = total_uncompressed.saturating_add(uncomp);
        if total_uncompressed > MAX_TOTAL_UNCOMPRESSED {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "ZIP total uncompressed size exceeds safety budget",
            ));
        }
    }
    Ok(())
}

fn normalize_rel_target(base_dir: &str, raw: &str) -> String {
    let replaced = raw.replace('\\', "/");
    let mut parts: Vec<&str> = if replaced.starts_with('/') || base_dir.is_empty() {
        Vec::new()
    } else {
        base_dir.split('/').filter(|s| !s.is_empty()).collect()
    };
    for seg in replaced.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                parts.pop();
            }
            s => parts.push(s),
        }
    }
    parts.join("/")
}

#[inline]
fn parse_a1_cell_bytes(bytes: &[u8]) -> Option<(u32, u32)> {
    let mut i = 0usize;
    let mut col = 0u32;
    while i < bytes.len() && bytes[i].is_ascii_alphabetic() {
        let ch = bytes[i].to_ascii_uppercase();
        col = col.checked_mul(26)?.checked_add((ch - b'A') as u32 + 1)?;
        i += 1;
    }
    if col == 0 || i >= bytes.len() {
        return None;
    }
    let mut row = 0u32;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        row = row.checked_mul(10)?.checked_add((bytes[i] - b'0') as u32)?;
        i += 1;
    }
    if i != bytes.len() || row == 0 {
        return None;
    }
    Some((row - 1, col - 1))
}

fn parse_a1_cell_ref(s: &str) -> Option<(u32, u32)> {
    parse_a1_cell_bytes(s.as_bytes())
}

fn parse_merge_ref(ref_str: &str) -> Option<[u32; 4]> {
    let (a, b) = ref_str.split_once(':')?;
    let (r0, c0) = parse_a1_cell_ref(a.trim())?;
    let (r1, c1) = parse_a1_cell_ref(b.trim())?;
    Some([r0.min(r1), c0.min(c1), r0.max(r1), c0.max(c1)])
}

/// Streams `<sheetViews><pane>`, `<cols>`, `<row ht="...">`, and `<mergeCell ref="..."/>`
/// directly from the ZIP entry in a single bounded pass (zero 64 MB Vec<u8> allocation).
pub fn parse_xlsx_sheet_layout(zip_bytes: &[u8], sheet_xml_path: &str) -> XlsxSheetLayoutMeta {
    let mut out = XlsxSheetLayoutMeta::default();
    let Ok(mut archive) = zip::ZipArchive::new(Cursor::new(zip_bytes)) else {
        return out;
    };
    let exact = if archive.by_name(sheet_xml_path).is_ok() {
        sheet_xml_path.to_string()
    } else if let Some(found) = find_zip_entry_name_ci(&archive, sheet_xml_path) {
        found
    } else {
        return out;
    };
    let Ok(zip_file) = archive.by_name(&exact) else {
        return out;
    };
    // Cap streamed XML scan at 64 MB to remain zip-bomb safe without allocating 64 MB in RAM
    let reader = BufReader::with_capacity(64 * 1024, zip_file.take(64 * 1024 * 1024));
    let mut r = Reader::from_reader(reader);
    let mut eb = Vec::with_capacity(1024);

    loop {
        match r.read_event_into(&mut eb) {
            Ok(Event::Empty(e)) | Ok(Event::Start(e)) => {
                match e.local_name().as_ref() {
                    "pane" => {
                        let mut x_split = 0u32;
                        let mut y_split = 0u32;
                        let mut frozen = false;
                        for a in e.attributes().flatten() {
                            let val = a.normalized_value(Default::default()).unwrap_or_default();
                            match a.key.local_name().as_ref() {
                                "xSplit" => x_split = val.parse::<f32>().unwrap_or(0.0) as u32,
                                "ySplit" => y_split = val.parse::<f32>().unwrap_or(0.0) as u32,
                                "state" => {
                                    frozen = val.eq_ignore_ascii_case("frozen")
                                        || val.eq_ignore_ascii_case("frozenSplit")
                                }
                                _ => {}
                            }
                        }
                        if frozen {
                            out.freeze_cols = x_split.min(16);
                            out.freeze_rows = y_split.min(64);
                        }
                    }
                    "col" => {
                        let mut min_c = 0u32;
                        let mut max_c = 0u32;
                        let mut width = 0.0f32;
                        for a in e.attributes().flatten() {
                            let val = a.normalized_value(Default::default()).unwrap_or_default();
                            match a.key.local_name().as_ref() {
                                "min" => min_c = val.parse().unwrap_or(0),
                                "max" => max_c = val.parse().unwrap_or(0),
                                "width" => width = val.parse().unwrap_or(0.0),
                                _ => {}
                            }
                        }
                        if min_c >= 1 && max_c >= min_c && width > 0.5 {
                            // Guard against Excel wide-range cols (e.g. min=10 max=16384)
                            let capped_max = max_c.min(min_c + 512);
                            let px = (width * 8.2).clamp(36.0, 420.0);
                            for c in min_c..=capped_max {
                                out.col_widths.insert(c - 1, px);
                            }
                        }
                    }
                    "row" => {
                        let mut row_1 = 0u32;
                        let mut ht = 0.0f32;
                        for a in e.attributes().flatten() {
                            let val = a.normalized_value(Default::default()).unwrap_or_default();
                            match a.key.local_name().as_ref() {
                                "r" => row_1 = val.parse().unwrap_or(0),
                                "ht" => ht = val.parse().unwrap_or(0.0),
                                _ => {}
                            }
                        }
                        if row_1 >= 1 && ht > 4.0 && out.row_heights.len() < 200_000 {
                            out.row_heights.insert(row_1 - 1, (ht * 1.45).clamp(20.0, 260.0));
                        }
                    }
                    "mergeCell" => {
                        for a in e.attributes().flatten() {
                            if a.key.local_name().as_ref() == "ref" {
                                let val = a.normalized_value(Default::default()).unwrap_or_default();
                                if let Some(rng) = parse_merge_ref(&val) {
                                    out.merged_regions.push(rng);
                                }
                            }
                        }
                    }
                    _ => {}
                }
            }
            Ok(Event::Eof) | Err(_) => break,
            _ => {}
        }
        eb.clear();
    }

    out
}

fn builtin_num_fmt(id: u32) -> Option<&'static str> {
    Some(match id {
        1 => "0",
        2 => "0.00",
        3 => "#,##0",
        4 => "#,##0.00",
        9 => "0%",
        10 => "0.00%",
        11 => "0.00E+00",
        14 => "mm-dd-yy",
        15 => "d-mmm-yy",
        16 => "d-mmm",
        17 => "mmm-yy",
        18 => "h:mm AM/PM",
        19 => "h:mm:ss AM/PM",
        20 => "h:mm",
        21 => "h:mm:ss",
        22 => "m/d/yy h:mm",
        45 => "mm:ss",
        46 => "[h]:mm:ss",
        47 => "mm:ss.0",
        _ => return None,
    })
}

fn parse_argb_hex(hex: &str) -> Option<u32> {
    let clean = hex.trim().trim_start_matches('#');
    if clean.len() == 8 {
        u32::from_str_radix(clean, 16).ok()
    } else if clean.len() == 6 {
        u32::from_str_radix(clean, 16).ok().map(|rgb| 0xFF00_0000 | rgb)
    } else {
        None
    }
}

fn apply_tint(argb: u32, tint: f64) -> u32 {
    if tint.abs() < 1e-6 {
        return argb;
    }
    let a = (argb >> 24) & 0xFF;
    let mut r = ((argb >> 16) & 0xFF) as f64;
    let mut g = ((argb >> 8) & 0xFF) as f64;
    let mut b = (argb & 0xFF) as f64;
    if tint > 0.0 {
        r += (255.0 - r) * tint;
        g += (255.0 - g) * tint;
        b += (255.0 - b) * tint;
    } else {
        let f = 1.0 + tint;
        r *= f;
        g *= f;
        b *= f;
    }
    (a << 24)
        | ((r.clamp(0.0, 255.0).round() as u32) << 16)
        | ((g.clamp(0.0, 255.0).round() as u32) << 8)
        | (b.clamp(0.0, 255.0).round() as u32)
}

fn parse_xlsx_theme_colors(
    archive: &mut zip::ZipArchive<Cursor<&[u8]>>,
    theme_path: &str,
) -> [u32; 12] {
    // Office default theme fallback [lt1, dk1, lt2, dk2, accent1..6, hlink, folHlink]
    let mut scheme = [
        0xFFFFFFFF, 0xFF000000, 0xFFE7E6E6, 0xFF44546A, 0xFF4472C4, 0xFFED7D31, 0xFFA5A5A5,
        0xFFFFC000, 0xFF5B9BD5, 0xFF70AD47, 0xFF0563C1, 0xFF954F72,
    ];
    let Some(buf) = read_zip_entry_ci(archive, theme_path, 1024 * 1024) else {
        return scheme;
    };
    let mut r = Reader::from_reader(buf.as_slice());
    let mut eb = Vec::new();
    let mut slot: Option<usize> = None;
    loop {
        match r.read_event_into(&mut eb) {
            Ok(Event::Start(e)) | Ok(Event::Empty(e)) => {
                let ln = e.local_name();
                let name = ln.as_ref();
                match name {
                    "lt1" => slot = Some(0),
                    "dk1" => slot = Some(1),
                    "lt2" => slot = Some(2),
                    "dk2" => slot = Some(3),
                    "accent1" => slot = Some(4),
                    "accent2" => slot = Some(5),
                    "accent3" => slot = Some(6),
                    "accent4" => slot = Some(7),
                    "accent5" => slot = Some(8),
                    "accent6" => slot = Some(9),
                    "hlink" => slot = Some(10),
                    "folHlink" => slot = Some(11),
                    "srgbClr" | "sysClr" => {
                        if let Some(idx) = slot {
                            for a in e.attributes().flatten() {
                                let k = a.key.local_name();
                                if k.as_ref() == "val" || k.as_ref() == "lastClr" {
                                    let v = a.normalized_value(Default::default()).unwrap_or_default();
                                    if let Some(c) = parse_argb_hex(&v) {
                                        scheme[idx] = c;
                                    }
                                }
                            }
                        }
                    }
                    _ => {}
                }
            }
            Ok(Event::End(e)) => {
                let ln = e.local_name();
                if matches!(
                    ln.as_ref(),
                    "lt1" | "dk1" | "lt2" | "dk2" | "accent1" | "accent2" | "accent3"
                        | "accent4" | "accent5" | "accent6" | "hlink" | "folHlink"
                ) {
                    slot = None;
                }
            }
            Ok(Event::Eof) | Err(_) => break,
            _ => {}
        }
        eb.clear();
    }
    scheme
}

fn indexed_color(idx: usize) -> u32 {
    const PALETTE: &[u32] = &[
        0xFF000000, 0xFFFFFFFF, 0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFFFFFF00, 0xFFFF00FF, 0xFF00FFFF,
        0xFF000000, 0xFFFFFFFF, 0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFFFFFF00, 0xFFFF00FF, 0xFF00FFFF,
        0xFF800000, 0xFF008000, 0xFF000080, 0xFF808000, 0xFF800080, 0xFF008080, 0xFFC0C0C0, 0xFF808080,
        0xFF9999FF, 0xFF993366, 0xFFFFFFCC, 0xFFCCFFFF, 0xFF660066, 0xFFFF8080, 0xFF0066CC, 0xFFCCCCFF,
        0xFF000080, 0xFFFF00FF, 0xFFFFFF00, 0xFF00FFFF, 0xFF800080, 0xFF800000, 0xFF008080, 0xFF0000FF,
        0xFF00CCFF, 0xFFCCFFFF, 0xFFCCFFCC, 0xFFFFFF99, 0xFF99CCFF, 0xFFFF99CC, 0xFFCC99FF, 0xFFFFCC99,
        0xFF3366FF, 0xFF33CCCC, 0xFF99CC00, 0xFFFFCC00, 0xFFFF9900, 0xFFFF6600, 0xFF666699, 0xFF969696,
        0xFF003366, 0xFF339966, 0xFF003300, 0xFF333300, 0xFF993300, 0xFF993366, 0xFF333399, 0xFF333333,
    ];
    PALETTE.get(idx).copied().unwrap_or(0)
}

/// Parses `sharedStrings.xml` and `styles.xml` ONCE per workbook in a single pass each.
pub fn parse_xlsx_shared_resources(
    zip_bytes: &[u8],
    meta: &XlsxWorkbookMeta,
) -> Arc<XlsxSharedResources> {
    let mut res = XlsxSharedResources::default();
    let Ok(mut archive) = zip::ZipArchive::new(Cursor::new(zip_bytes)) else {
        return Arc::new(res);
    };

    // 1. sharedStrings.xml (bounded to 64 MB read to preserve anti-Zip Bomb guarantee)
    let ss_path = meta
        .shared_strings_path
        .as_deref()
        .unwrap_or("xl/sharedStrings.xml");
    let ss_entry = if archive.by_name(ss_path).is_ok() {
        Some(ss_path.to_string())
    } else {
        find_zip_entry_name_ci(&archive, ss_path)
    };
    if let Some(entry_name) = ss_entry {
        if let Ok(zf) = archive.by_name(&entry_name) {
            let reader = BufReader::with_capacity(64 * 1024, zf.take(64 * 1024 * 1024));
            let mut r = Reader::from_reader(reader);
            let mut eb = Vec::with_capacity(1024);
            let mut cur = String::new();
            let mut in_si = false;
            let mut in_rph = false;
            let mut in_t = false;
            loop {
                match r.read_event_into(&mut eb) {
                    Ok(Event::Start(e)) => match e.local_name().as_ref() {
                        "si" => {
                            in_si = true;
                            cur.clear();
                        }
                        "rPh" => in_rph = true,
                        "t" if in_si && !in_rph => in_t = true,
                        _ => {}
                    },
                    Ok(Event::Empty(e)) => {
                        if e.local_name().as_ref() == "si" {
                            res.shared_strings.push(Arc::from(""));
                        }
                    }
                    Ok(Event::Text(t)) if in_t => {
                        cur.push_str(t.as_ref());
                    }
                    Ok(Event::GeneralRef(g)) if in_t => {
                        if let Ok(Some(c)) = g.resolve_char_ref() {
                            cur.push(c);
                        } else {
                            match g.as_ref() {
                                "lt" => cur.push('<'),
                                "gt" => cur.push('>'),
                                "amp" => cur.push('&'),
                                "quot" => cur.push('"'),
                                "apos" => cur.push('\''),
                                _ => {}
                            }
                        }
                    }
                    Ok(Event::CData(c)) if in_t => {
                        cur.push_str(c.as_ref());
                    }
                    Ok(Event::End(e)) => match e.local_name().as_ref() {
                        "t" => in_t = false,
                        "rPh" => in_rph = false,
                        "si" => {
                            in_si = false;
                            res.shared_strings.push(cur.as_str().into());
                            cur.clear();
                        }
                        _ => {}
                    },
                    Ok(Event::Eof) | Err(_) => break,
                    _ => {}
                }
                eb.clear();
            }
        }
    }

    // 2. styles.xml
    let theme_path = meta.theme_path.as_deref().unwrap_or("xl/theme/theme1.xml");
    let theme_colors = parse_xlsx_theme_colors(&mut archive, theme_path);
    let styles_path = meta.styles_path.as_deref().unwrap_or("xl/styles.xml");
    if let Some(sbuf) = read_zip_entry_ci(&mut archive, styles_path, 16 * 1024 * 1024) {
        let mut r = Reader::from_reader(sbuf.as_slice());
        let mut eb = Vec::with_capacity(512);
        let mut custom_fmts: HashMap<u32, String> = HashMap::new();
        let mut fonts: Vec<(u8, u32)> = Vec::new();
        let mut fills: Vec<u32> = Vec::new();

        let mut in_fonts = false;
        let mut cur_font: Option<(u8, u32)> = None;
        let mut in_fills = false;
        let mut cur_fill: Option<(bool, u32)> = None; // (solid, argb)
        let mut in_cellxfs = false;
        let mut cur_xf: Option<(u32, usize, usize, u8)> = None;

        let parse_color_attrs = |e: &quick_xml::events::BytesStart<'_>| -> u32 {
            let mut rgb: Option<u32> = None;
            let mut theme: Option<usize> = None;
            let mut indexed: Option<usize> = None;
            let mut tint: f64 = 0.0;
            for a in e.attributes().flatten() {
                let val = a.normalized_value(Default::default()).unwrap_or_default();
                match a.key.local_name().as_ref() {
                    "rgb" => rgb = parse_argb_hex(&val),
                    "theme" => theme = val.parse().ok(),
                    "indexed" => indexed = val.parse().ok(),
                    "tint" => tint = val.parse().unwrap_or(0.0),
                    _ => {}
                }
            }
            let base = rgb
                .or_else(|| theme.and_then(|t| theme_colors.get(t).copied()))
                .or_else(|| indexed.map(indexed_color))
                .unwrap_or(0);
            if base != 0 {
                apply_tint(base, tint)
            } else {
                0
            }
        };

        loop {
            match r.read_event_into(&mut eb) {
                Ok(Event::Start(e)) => {
                    let is_empty = false;
                    let _ = is_empty;
                    match e.local_name().as_ref() {
                        "fonts" => in_fonts = true,
                        "font" if in_fonts => cur_font = Some((0, 0)),
                        "b" if cur_font.is_some() => {
                            if let Some(ref mut f) = cur_font {
                                f.0 |= crate::STYLE_BOLD;
                            }
                        }
                        "i" if cur_font.is_some() => {
                            if let Some(ref mut f) = cur_font {
                                f.0 |= crate::STYLE_ITALIC;
                            }
                        }
                        "color" if cur_font.is_some() => {
                            if let Some(ref mut f) = cur_font {
                                f.1 = parse_color_attrs(&e);
                            }
                        }
                        "fills" => in_fills = true,
                        "fill" if in_fills => cur_fill = Some((false, 0)),
                        "patternFill" if cur_fill.is_some() => {
                            let mut solid = false;
                            for a in e.attributes().flatten() {
                                if a.key.local_name().as_ref() == "patternType" {
                                    let v = a.normalized_value(Default::default()).unwrap_or_default();
                                    solid = v.eq_ignore_ascii_case("solid");
                                }
                            }
                            if let Some(ref mut fl) = cur_fill {
                                fl.0 = solid;
                            }
                        }
                        "fgColor" if cur_fill.is_some() => {
                            if let Some(ref mut fl) = cur_fill {
                                fl.1 = parse_color_attrs(&e);
                            }
                        }
                        "cellXfs" => in_cellxfs = true,
                        "xf" if in_cellxfs => {
                            let mut num_fmt_id = 0u32;
                            let mut font_id = 0usize;
                            let mut fill_id = 0usize;
                            for a in e.attributes().flatten() {
                                let v = a.normalized_value(Default::default()).unwrap_or_default();
                                match a.key.local_name().as_ref() {
                                    "numFmtId" => num_fmt_id = v.parse().unwrap_or(0),
                                    "fontId" => font_id = v.parse().unwrap_or(0),
                                    "fillId" => fill_id = v.parse().unwrap_or(0),
                                    _ => {}
                                }
                            }
                            cur_xf = Some((num_fmt_id, font_id, fill_id, 255));
                        }
                        "alignment" if cur_xf.is_some() => {
                            for a in e.attributes().flatten() {
                                if a.key.local_name().as_ref() == "horizontal" {
                                    let v = a.normalized_value(Default::default()).unwrap_or_default();
                                    if let Some(ref mut xf) = cur_xf {
                                        xf.3 = match v.as_ref() {
                                            "center" | "centerContinuous" => crate::ALIGN_CENTER,
                                            "right" => crate::ALIGN_RIGHT,
                                            "left" => crate::ALIGN_LEFT,
                                            _ => 255,
                                        };
                                    }
                                }
                            }
                        }
                        _ => {}
                    }
                }
                Ok(Event::Empty(e)) => match e.local_name().as_ref() {
                    "numFmt" => {
                        let mut id = 0u32;
                        let mut code = String::new();
                        for a in e.attributes().flatten() {
                            let v = a.normalized_value(Default::default()).unwrap_or_default();
                            match a.key.local_name().as_ref() {
                                "numFmtId" => id = v.parse().unwrap_or(0),
                                "formatCode" => code = v.into_owned(),
                                _ => {}
                            }
                        }
                        if !code.is_empty() {
                            custom_fmts.insert(id, code);
                        }
                    }
                    "font" if in_fonts => fonts.push((0, 0)),
                    "b" if cur_font.is_some() => {
                        let disabled = e.attributes().flatten().any(|a| {
                            a.key.local_name().as_ref() == "val"
                                && matches!(a.normalized_value(Default::default()).ok().as_deref(), Some("0" | "false"))
                        });
                        if !disabled {
                            if let Some(ref mut f) = cur_font {
                                f.0 |= crate::STYLE_BOLD;
                            }
                        }
                    }
                    "i" if cur_font.is_some() => {
                        let disabled = e.attributes().flatten().any(|a| {
                            a.key.local_name().as_ref() == "val"
                                && matches!(a.normalized_value(Default::default()).ok().as_deref(), Some("0" | "false"))
                        });
                        if !disabled {
                            if let Some(ref mut f) = cur_font {
                                f.0 |= crate::STYLE_ITALIC;
                            }
                        }
                    }
                    "color" if cur_font.is_some() => {
                        if let Some(ref mut f) = cur_font {
                            f.1 = parse_color_attrs(&e);
                        }
                    }
                    "fill" if in_fills => fills.push(0),
                    "patternFill" if cur_fill.is_some() => {
                        let mut solid = false;
                        for a in e.attributes().flatten() {
                            if a.key.local_name().as_ref() == "patternType" {
                                let v = a.normalized_value(Default::default()).unwrap_or_default();
                                solid = v.eq_ignore_ascii_case("solid");
                            }
                        }
                        if let Some(ref mut fl) = cur_fill {
                            fl.0 = solid;
                        }
                    }
                    "fgColor" if cur_fill.is_some() => {
                        if let Some(ref mut fl) = cur_fill {
                            fl.1 = parse_color_attrs(&e);
                        }
                    }
                    "alignment" if cur_xf.is_some() => {
                        for a in e.attributes().flatten() {
                            if a.key.local_name().as_ref() == "horizontal" {
                                let v = a.normalized_value(Default::default()).unwrap_or_default();
                                if let Some(ref mut xf) = cur_xf {
                                    xf.3 = match v.as_ref() {
                                        "center" | "centerContinuous" => crate::ALIGN_CENTER,
                                        "right" => crate::ALIGN_RIGHT,
                                        "left" => crate::ALIGN_LEFT,
                                        _ => 255,
                                    };
                                }
                            }
                        }
                    }
                    "xf" if in_cellxfs => {
                        let mut num_fmt_id = 0u32;
                        let mut font_id = 0usize;
                        let mut fill_id = 0usize;
                        for a in e.attributes().flatten() {
                            let v = a.normalized_value(Default::default()).unwrap_or_default();
                            match a.key.local_name().as_ref() {
                                "numFmtId" => num_fmt_id = v.parse().unwrap_or(0),
                                "fontId" => font_id = v.parse().unwrap_or(0),
                                "fillId" => fill_id = v.parse().unwrap_or(0),
                                _ => {}
                            }
                        }
                        let (style_flags, text_argb) = fonts.get(font_id).copied().unwrap_or((0, 0));
                        let fill_argb = fills.get(fill_id).copied().unwrap_or(0);
                        let num_fmt = custom_fmts
                            .get(&num_fmt_id)
                            .map(|s| s.as_str().into())
                            .or_else(|| builtin_num_fmt(num_fmt_id).map(Into::into));
                        res.xfs.push(XlsxXfStyle {
                            style_flags,
                            align: 255,
                            text_argb,
                            fill_argb,
                            num_fmt,
                        });
                    }
                    _ => {}
                },
                Ok(Event::End(e)) => match e.local_name().as_ref() {
                    "fonts" => in_fonts = false,
                    "font" => {
                        if let Some(f) = cur_font.take() {
                            fonts.push(f);
                        }
                    }
                    "fills" => in_fills = false,
                    "fill" => {
                        if let Some((solid, argb)) = cur_fill.take() {
                            fills.push(if solid { argb } else { 0 });
                        }
                    }
                    "cellXfs" => in_cellxfs = false,
                    "xf" => {
                        if let Some((num_fmt_id, font_id, fill_id, align)) = cur_xf.take() {
                            let (style_flags, text_argb) =
                                fonts.get(font_id).copied().unwrap_or((0, 0));
                            let fill_argb = fills.get(fill_id).copied().unwrap_or(0);
                            let num_fmt = custom_fmts
                                .get(&num_fmt_id)
                                .map(|s| s.as_str().into())
                                .or_else(|| builtin_num_fmt(num_fmt_id).map(Into::into));
                            res.xfs.push(XlsxXfStyle {
                                style_flags,
                                align,
                                text_argb,
                                fill_argb,
                                num_fmt,
                            });
                        }
                    }
                    _ => {}
                },
                Ok(Event::Eof) | Err(_) => break,
                _ => {}
            }
            eb.clear();
        }
    }

    Arc::new(res)
}

/// Streams `<pane>`, `<cols>`, `<row>`, `<c>` (`<f>`, `<v>`, `<is>`), and `<mergeCell>`
/// in ONE single bounded `quick-xml` pass over `sheet_xml_path` (replacing 4 separate unzips!).
pub fn stream_xlsx_sheet_single_pass(
    zip_bytes: &[u8],
    sheet_xml_path: &str,
    sheet_name: String,
    shared: &XlsxSharedResources,
    is_1904: bool,
) -> Option<crate::SparseSheet> {
    let mut archive = zip::ZipArchive::new(Cursor::new(zip_bytes)).ok()?;
    let exact = if archive.by_name(sheet_xml_path).is_ok() {
        sheet_xml_path.to_string()
    } else {
        find_zip_entry_name_ci(&archive, sheet_xml_path)?
    };
    let zip_file = archive.by_name(&exact).ok()?;
    let reader = BufReader::with_capacity(64 * 1024, zip_file.take(128 * 1024 * 1024));
    let mut r = Reader::from_reader(reader);
    let mut eb = Vec::with_capacity(1024);

    let mut sheet = crate::SparseSheet::new(sheet_name);
    let mut cur_row: u32 = 0;
    let mut cur_col: u32 = 0;

    #[derive(Clone, Copy, PartialEq, Eq)]
    enum CellKindTag {
        Num,
        SharedStr,
        InlineStr,
        Str,
        Bool,
        Error,
    }
    #[derive(Clone, Copy, PartialEq, Eq)]
    enum SubTag {
        None,
        Formula,
        Value,
        Inline,
    }

    let mut in_cell = false;
    let mut cell_r: u32 = 0;
    let mut cell_c: u32 = 0;
    let mut cell_s: usize = 0;
    let mut cell_has_s = false;
    let mut cell_t = CellKindTag::Num;
    let mut sub_tag = SubTag::None;
    let mut in_is = false;
    let mut in_is_rph = false;
    let mut in_is_t = false;
    let mut val_buf = String::new();
    let mut fml_buf = String::new();
    let mut is_buf = String::new();
    let mut has_f = false;
    let arc_true: Arc<str> = Arc::from("TRUE");
    let arc_false: Arc<str> = Arc::from("FALSE");

    let finalize_cell = |sheet: &mut crate::SparseSheet,
                         cr: u32,
                         cc: u32,
                         cs: usize,
                         has_s: bool,
                         ct: CellKindTag,
                         v: &str,
                         f: &str,
                         is_str: &str,
                         has_f_tag: bool| {
        let xf = if has_s { shared.xfs.get(cs) } else { None };
        let formula = if has_f_tag && !f.is_empty() {
            Some(format!("={f}").into_boxed_str())
        } else {
            None
        };
        let fmt_code = xf.and_then(|x| x.num_fmt.as_deref());

        let (display, kind, default_align): (Arc<str>, u8, u8) = match ct {
            CellKindTag::SharedStr => {
                if let Ok(idx) = v.trim().parse::<usize>() {
                    if let Some(s) = shared.shared_strings.get(idx) {
                        (Arc::clone(s), crate::CELL_TEXT, crate::ALIGN_LEFT)
                    } else {
                        return;
                    }
                } else if let Some(ref fm) = formula {
                    (Arc::from(fm.as_ref()), crate::CELL_FORMULA, crate::ALIGN_LEFT)
                } else {
                    return;
                }
            }
            CellKindTag::InlineStr => {
                if !is_str.is_empty() {
                    (Arc::from(is_str), crate::CELL_TEXT, crate::ALIGN_LEFT)
                } else if !v.is_empty() {
                    (Arc::from(v), crate::CELL_TEXT, crate::ALIGN_LEFT)
                } else if let Some(ref fm) = formula {
                    (Arc::from(fm.as_ref()), crate::CELL_FORMULA, crate::ALIGN_LEFT)
                } else {
                    return;
                }
            }
            CellKindTag::Str => {
                if !v.is_empty() {
                    (Arc::from(v), crate::CELL_TEXT, crate::ALIGN_LEFT)
                } else if let Some(ref fm) = formula {
                    (Arc::from(fm.as_ref()), crate::CELL_FORMULA, crate::ALIGN_LEFT)
                } else {
                    return;
                }
            }
            CellKindTag::Bool => {
                let b = v.trim() == "1" || v.trim().eq_ignore_ascii_case("true");
                (
                    if b { Arc::clone(&arc_true) } else { Arc::clone(&arc_false) },
                    crate::CELL_BOOL,
                    crate::ALIGN_CENTER,
                )
            }
            CellKindTag::Error => (Arc::from(v), crate::CELL_ERROR, crate::ALIGN_CENTER),
            CellKindTag::Num => {
                let vt = v.trim();
                if vt.is_empty() {
                    if let Some(ref fm) = formula {
                        (Arc::from(fm.as_ref()), crate::CELL_FORMULA, crate::ALIGN_LEFT)
                    } else {
                        return;
                    }
                } else if let Ok(num) = vt.parse::<f64>() {
                    (
                        Arc::from(crate::numfmt::format_number_with_fmt(num, fmt_code, is_1904)),
                        crate::CELL_NUMBER,
                        crate::ALIGN_RIGHT,
                    )
                } else {
                    (Arc::from(vt), crate::CELL_TEXT, crate::ALIGN_LEFT)
                }
            }
        };

        let (style_flags, custom_align, text_argb, fill_argb) = xf
            .map(|x| (x.style_flags, x.align, x.text_argb, x.fill_argb))
            .unwrap_or((0, 255, 0, 0));
        let align = if custom_align == 255 {
            default_align
        } else {
            custom_align
        };

        sheet.insert_cell(
            cr,
            cc,
            crate::CellEntry {
                display,
                formula,
                kind,
                align,
                style_flags,
                text_argb,
                fill_argb,
            },
        );
    };

    loop {
        match r.read_event_into(&mut eb) {
            Ok(Event::Start(e)) => match e.local_name().as_ref() {
                "pane" => {
                    let mut x_split = 0u32;
                    let mut y_split = 0u32;
                    let mut frozen = false;
                    for a in e.attributes().flatten() {
                        let val = a.normalized_value(Default::default()).unwrap_or_default();
                        match a.key.local_name().as_ref() {
                            "xSplit" => x_split = val.parse::<f32>().unwrap_or(0.0) as u32,
                            "ySplit" => y_split = val.parse::<f32>().unwrap_or(0.0) as u32,
                            "state" => {
                                frozen = val.eq_ignore_ascii_case("frozen")
                                    || val.eq_ignore_ascii_case("frozenSplit")
                            }
                            _ => {}
                        }
                    }
                    if frozen {
                        sheet.freeze_cols = x_split.min(16);
                        sheet.freeze_rows = y_split.min(64);
                    }
                }
                "col" => {
                    let mut min_c = 0u32;
                    let mut max_c = 0u32;
                    let mut width = 0.0f32;
                    for a in e.attributes().flatten() {
                        let val = a.normalized_value(Default::default()).unwrap_or_default();
                        match a.key.local_name().as_ref() {
                            "min" => min_c = val.parse().unwrap_or(0),
                            "max" => max_c = val.parse().unwrap_or(0),
                            "width" => width = val.parse().unwrap_or(0.0),
                            _ => {}
                        }
                    }
                    if min_c >= 1 && max_c >= min_c && width > 0.5 {
                        let capped_max = max_c.min(min_c + 512);
                        let px = (width * 8.2).clamp(36.0, 420.0);
                        for c in min_c..=capped_max {
                            sheet.col_widths.insert(c - 1, px);
                        }
                    }
                }
                "row" => {
                    let mut row_1 = 0u32;
                    let mut ht = 0.0f32;
                    for a in e.attributes().flatten() {
                        let raw: &str = a.value.as_ref();
                        match a.key.local_name().as_ref() {
                            "r" => row_1 = raw.parse().unwrap_or(0),
                            "ht" => ht = raw.parse().unwrap_or(0.0),
                            _ => {}
                        }
                    }
                    if row_1 >= 1 {
                        cur_row = row_1 - 1;
                    }
                    cur_col = 0;
                    if row_1 >= 1 && ht > 4.0 && sheet.row_heights.len() < 200_000 {
                        sheet.row_heights.insert(row_1 - 1, (ht * 1.45).clamp(20.0, 260.0));
                    }
                }
                "c" => {
                    in_cell = true;
                    cell_r = cur_row;
                    cell_c = cur_col;
                    cell_s = 0;
                    cell_has_s = false;
                    cell_t = CellKindTag::Num;
                    sub_tag = SubTag::None;
                    in_is = false;
                    in_is_rph = false;
                    in_is_t = false;
                    val_buf.clear();
                    fml_buf.clear();
                    is_buf.clear();
                    has_f = false;
                    for a in e.attributes().flatten() {
                        let raw: &str = a.value.as_ref();
                        match a.key.local_name().as_ref() {
                            "r" => {
                                if let Some((rr, cc)) = parse_a1_cell_bytes(raw.as_bytes()) {
                                    cell_r = rr;
                                    cell_c = cc;
                                }
                            }
                            "s" => {
                                if let Ok(idx) = raw.parse::<usize>() {
                                    cell_s = idx;
                                    cell_has_s = true;
                                }
                            }
                            "t" => {
                                cell_t = match raw {
                                    "s" => CellKindTag::SharedStr,
                                    "inlineStr" => CellKindTag::InlineStr,
                                    "str" => CellKindTag::Str,
                                    "b" => CellKindTag::Bool,
                                    "e" => CellKindTag::Error,
                                    _ => CellKindTag::Num,
                                };
                            }
                            _ => {}
                        }
                    }
                    cur_col = cell_c + 1;
                }
                "f" if in_cell => {
                    sub_tag = SubTag::Formula;
                    has_f = true;
                }
                "v" if in_cell => {
                    sub_tag = SubTag::Value;
                }
                "is" if in_cell => {
                    in_is = true;
                    in_is_rph = false;
                    in_is_t = false;
                }
                "rPh" if in_is => {
                    in_is_rph = true;
                }
                "t" if in_is && !in_is_rph => {
                    in_is_t = true;
                    sub_tag = SubTag::Inline;
                }
                _ => {}
            },
            Ok(Event::Empty(e)) => match e.local_name().as_ref() {
                "pane" => {
                    let mut x_split = 0u32;
                    let mut y_split = 0u32;
                    let mut frozen = false;
                    for a in e.attributes().flatten() {
                        let val = a.normalized_value(Default::default()).unwrap_or_default();
                        match a.key.local_name().as_ref() {
                            "xSplit" => x_split = val.parse::<f32>().unwrap_or(0.0) as u32,
                            "ySplit" => y_split = val.parse::<f32>().unwrap_or(0.0) as u32,
                            "state" => {
                                frozen = val.eq_ignore_ascii_case("frozen")
                                    || val.eq_ignore_ascii_case("frozenSplit")
                            }
                            _ => {}
                        }
                    }
                    if frozen {
                        sheet.freeze_cols = x_split.min(16);
                        sheet.freeze_rows = y_split.min(64);
                    }
                }
                "col" => {
                    let mut min_c = 0u32;
                    let mut max_c = 0u32;
                    let mut width = 0.0f32;
                    for a in e.attributes().flatten() {
                        let val = a.normalized_value(Default::default()).unwrap_or_default();
                        match a.key.local_name().as_ref() {
                            "min" => min_c = val.parse().unwrap_or(0),
                            "max" => max_c = val.parse().unwrap_or(0),
                            "width" => width = val.parse().unwrap_or(0.0),
                            _ => {}
                        }
                    }
                    if min_c >= 1 && max_c >= min_c && width > 0.5 {
                        let capped_max = max_c.min(min_c + 512);
                        let px = (width * 8.2).clamp(36.0, 420.0);
                        for c in min_c..=capped_max {
                            sheet.col_widths.insert(c - 1, px);
                        }
                    }
                }
                "mergeCell" => {
                    for a in e.attributes().flatten() {
                        if a.key.local_name().as_ref() == "ref" {
                            let val = a.normalized_value(Default::default()).unwrap_or_default();
                            if let Some(rng) = parse_merge_ref(&val) {
                                sheet.merged_regions.push(rng);
                            }
                        }
                    }
                }
                "row" => {
                    let mut row_1 = 0u32;
                    let mut ht = 0.0f32;
                    for a in e.attributes().flatten() {
                        let raw: &str = a.value.as_ref();
                        match a.key.local_name().as_ref() {
                            "r" => row_1 = raw.parse().unwrap_or(0),
                            "ht" => ht = raw.parse().unwrap_or(0.0),
                            _ => {}
                        }
                    }
                    if row_1 >= 1 {
                        cur_row = row_1 - 1;
                        if ht > 4.0 && sheet.row_heights.len() < 200_000 {
                            sheet.row_heights.insert(row_1 - 1, (ht * 1.45).clamp(20.0, 260.0));
                        }
                    }
                    cur_col = 0;
                }
                "c" => {
                    // Empty `<c/>` has no value or formula; still advance `cur_col` if `r` is omitted
                    let mut had_ref = false;
                    for a in e.attributes().flatten() {
                        if a.key.local_name().as_ref() == "r" {
                            let raw: &str = a.value.as_ref();
                            if let Some((_, cc)) = parse_a1_cell_bytes(raw.as_bytes()) {
                                cur_col = cc + 1;
                                had_ref = true;
                            }
                        }
                    }
                    if !had_ref {
                        cur_col = cur_col.saturating_add(1);
                    }
                }
                _ => {}
            },
            Ok(Event::Text(t)) if in_cell && sub_tag != SubTag::None => {
                let s = t.as_ref();
                match sub_tag {
                    SubTag::Formula => fml_buf.push_str(s),
                    SubTag::Value => val_buf.push_str(s),
                    SubTag::Inline => {
                        if in_is && in_is_t && !in_is_rph {
                            is_buf.push_str(s);
                        }
                    }
                    SubTag::None => {}
                }
            }
            Ok(Event::GeneralRef(g)) if in_cell && sub_tag != SubTag::None => {
                if sub_tag == SubTag::Inline && !(in_is && in_is_t && !in_is_rph) {
                    eb.clear();
                    continue;
                }
                let target = match sub_tag {
                    SubTag::Formula => &mut fml_buf,
                    SubTag::Value => &mut val_buf,
                    SubTag::Inline => &mut is_buf,
                    SubTag::None => &mut val_buf,
                };
                if let Ok(Some(c)) = g.resolve_char_ref() {
                    target.push(c);
                } else {
                    match g.as_ref() {
                        "lt" => target.push('<'),
                        "gt" => target.push('>'),
                        "amp" => target.push('&'),
                        "quot" => target.push('"'),
                        "apos" => target.push('\''),
                        _ => {}
                    }
                }
            }
            Ok(Event::CData(c)) if in_cell && sub_tag != SubTag::None => {
                let s = c.as_ref();
                match sub_tag {
                    SubTag::Formula => fml_buf.push_str(s),
                    SubTag::Value => val_buf.push_str(s),
                    SubTag::Inline => {
                        if in_is && in_is_t && !in_is_rph {
                            is_buf.push_str(s);
                        }
                    }
                    SubTag::None => {}
                }
            }
            Ok(Event::End(e)) => match e.local_name().as_ref() {
                "f" | "v" if in_cell => sub_tag = SubTag::None,
                "t" if in_is => {
                    in_is_t = false;
                    if sub_tag == SubTag::Inline {
                        sub_tag = SubTag::None;
                    }
                }
                "rPh" if in_is => in_is_rph = false,
                "is" if in_cell => {
                    in_is = false;
                    in_is_rph = false;
                    in_is_t = false;
                    if sub_tag == SubTag::Inline {
                        sub_tag = SubTag::None;
                    }
                }
                "c" if in_cell => {
                    in_cell = false;
                    in_is = false;
                    in_is_rph = false;
                    in_is_t = false;
                    sub_tag = SubTag::None;
                    finalize_cell(
                        &mut sheet,
                        cell_r,
                        cell_c,
                        cell_s,
                        cell_has_s,
                        cell_t,
                        &val_buf,
                        &fml_buf,
                        &is_buf,
                        has_f,
                    );
                }
                "row" => cur_row += 1,
                _ => {}
            },
            Ok(Event::Eof) | Err(_) => break,
            _ => {}
        }
        eb.clear();
    }

    Some(sheet)
}
