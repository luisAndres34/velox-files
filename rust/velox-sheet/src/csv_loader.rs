//! Streaming `.csv` / `.tsv` parser with delimiter auto-detection (`,`, `;`, `\t`, `|`)
//! and UTF-8 / Windows-1252 encoding detection, writing directly into the sparse blocked grid.

use crate::{CellEntry, SparseSheet, ALIGN_LEFT, ALIGN_RIGHT, CELL_NUMBER, CELL_TEXT};
use encoding_rs::WINDOWS_1252;

pub fn detect_csv_delimiter(sample: &[u8]) -> u8 {
    let check = &sample[..sample.len().min(8192)];
    let candidates = [b',', b';', b'\t', b'|'];
    let mut best = b',';
    let mut best_score = 0usize;

    for &delim in &candidates {
        let mut counts = Vec::new();
        let mut in_quotes = false;
        let mut cur = 0usize;
        for &b in check {
            if b == b'"' {
                in_quotes = !in_quotes;
            } else if !in_quotes && b == delim {
                cur += 1;
            } else if !in_quotes && b == b'\n' {
                counts.push(cur);
                cur = 0;
                if counts.len() >= 12 {
                    break;
                }
            }
        }
        if cur > 0 {
            counts.push(cur);
        }
        let non_zero: Vec<usize> = counts.into_iter().filter(|&c| c > 0).collect();
        if non_zero.is_empty() {
            continue;
        }
        let first = non_zero[0];
        let consistent = non_zero.iter().filter(|&&c| c == first).count();
        let score = consistent * 100 + first * 5;
        if score > best_score {
            best_score = score;
            best = delim;
        }
    }
    best
}

pub fn parse_csv_into_sheet(raw: &[u8], sheet_name: String) -> SparseSheet {
    // Strip UTF-8 BOM if present; fall back cleanly to Windows-1252 for legacy Latin CSV exports
    let slice = if raw.len() >= 3 && raw[0] == 0xEF && raw[1] == 0xBB && raw[2] == 0xBF {
        &raw[3..]
    } else {
        raw
    };
    let text_cow = match std::str::from_utf8(slice) {
        Ok(s) => std::borrow::Cow::Borrowed(s),
        Err(_) => WINDOWS_1252.decode(slice).0,
    };
    let bytes = text_cow.as_bytes();
    let delim = detect_csv_delimiter(bytes);

    let mut sheet = SparseSheet::new(sheet_name);
    let mut row = 0u32;
    let mut col = 0u32;
    let mut i = 0usize;
    let mut field = Vec::with_capacity(128);

    let flush_cell = |sheet: &mut SparseSheet, r: u32, c: u32, fbuf: &mut Vec<u8>| {
        if !fbuf.is_empty() {
            let s = String::from_utf8_lossy(fbuf).into_owned();
            let is_num = s.trim().parse::<f64>().is_ok();
            let entry = CellEntry {
                display: s.into_boxed_str(),
                formula: None,
                kind: if is_num { CELL_NUMBER } else { CELL_TEXT },
                align: if is_num { ALIGN_RIGHT } else { ALIGN_LEFT },
                style_flags: if r == 0 { 1 } else { 0 }, // bold header row heuristic
                text_argb: 0,
                fill_argb: if r == 0 { 0xFF1F2630 } else { 0 },
            };
            sheet.insert_cell(r, c, entry);
            fbuf.clear();
        }
    };

    while i < bytes.len() {
        let b = bytes[i];
        if b == b'"' && field.is_empty() {
            // Quoted field
            i += 1;
            while i < bytes.len() {
                if bytes[i] == b'"' {
                    if i + 1 < bytes.len() && bytes[i + 1] == b'"' {
                        field.push(b'"');
                        i += 2;
                    } else {
                        i += 1;
                        break;
                    }
                } else {
                    field.push(bytes[i]);
                    i += 1;
                }
            }
            // Skip until delimiter or newline
            while i < bytes.len() && bytes[i] != delim && bytes[i] != b'\n' && bytes[i] != b'\r' {
                i += 1;
            }
        } else if b == delim {
            flush_cell(&mut sheet, row, col, &mut field);
            col += 1;
            i += 1;
        } else if b == b'\r' {
            i += 1;
        } else if b == b'\n' {
            flush_cell(&mut sheet, row, col, &mut field);
            row += 1;
            col = 0;
            i += 1;
        } else {
            field.push(b);
            i += 1;
        }
    }
    if !field.is_empty() {
        flush_cell(&mut sheet, row, col, &mut field);
    }
    if sheet.max_row > 0 {
        sheet.freeze_rows = 1; // Freeze CSV header row cleanly
    }
    sheet
}
