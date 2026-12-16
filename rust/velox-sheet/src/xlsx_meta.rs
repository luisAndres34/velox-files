//! Supplemental `quick-xml` reader for `.xlsx`/`.xlsm` metadata not exposed by generic tabular readers:
//! - `<workbookPr date1904="1"/>` (1904 date epoch)
//! - `<sheetViews><sheetView><pane xSplit="..." ySplit="..." state="frozen|frozenSplit"/>` (freeze panes)
//! - `<cols><col min="..." max="..." width="..."/>` (explicit column widths)
//! - `<sheetData><row r="..." ht="..."/>` (explicit row heights)

use quick_xml::events::Event;
use quick_xml::Reader;
use std::collections::HashMap;
use std::io::{BufReader, Cursor, Read};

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
                        let mut target = String::new();
                        for a in e.attributes().flatten() {
                            match a.key.local_name().as_ref() {
                                "Id" => {
                                    id = a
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
                        if !id.is_empty() && !target.is_empty() {
                            let full = normalize_rel_target(&wb_dir, &target);
                            rels.insert(id, full);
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
        if uncomp > 10 * 1024 * 1024 && comp > 0 && (uncomp / comp) > MAX_COMPRESSION_RATIO {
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

fn parse_a1_cell_ref(s: &str) -> Option<(u32, u32)> {
    let bytes = s.as_bytes();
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
    let row: u32 = s[i..].parse().ok()?;
    if row == 0 {
        return None;
    }
    Some((row - 1, col - 1))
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
