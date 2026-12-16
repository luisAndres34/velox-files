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

#[inline]
fn is_likely_number(s: &str) -> bool {
    let trimmed = s.trim();
    let Some(&first) = trimmed.as_bytes().first() else {
        return false;
    };
    if !matches!(first, b'0'..=b'9' | b'-' | b'+' | b'.') {
        return false;
    }
    trimmed.parse::<f64>().is_ok()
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

    // Parallel fast-path for large unquoted CSVs (> 2 MB) using newline-aligned rayon chunks
    if bytes.len() >= 2 * 1024 * 1024 && !bytes.contains(&b'"') {
        return parse_unquoted_csv_parallel(bytes, delim, sheet_name);
    }

    let mut sheet = SparseSheet::new(sheet_name);
    let mut row = 0u32;
    let mut col = 0u32;
    let mut i = 0usize;
    let mut field = Vec::with_capacity(128);

    let flush_cell = |sheet: &mut SparseSheet, r: u32, c: u32, fbuf: &mut Vec<u8>| {
        if !fbuf.is_empty() {
            let s = String::from_utf8_lossy(fbuf).into_owned();
            let is_num = is_likely_number(&s);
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

fn parse_unquoted_csv_parallel(bytes: &[u8], delim: u8, sheet_name: String) -> SparseSheet {
    use rayon::prelude::*;

    const TARGET_CHUNK: usize = 512 * 1024;
    let mut ranges: Vec<(usize, usize)> = Vec::new();
    let mut pos = 0usize;
    while pos < bytes.len() {
        let mut end = (pos + TARGET_CHUNK).min(bytes.len());
        if end < bytes.len() {
            while end < bytes.len() && bytes[end] != b'\n' {
                end += 1;
            }
            if end < bytes.len() {
                end += 1;
            }
        }
        ranges.push((pos, end));
        pos = end;
    }

    // Count rows per chunk in parallel so each chunk knows its exact global starting row
    let row_counts: Vec<u32> = ranges
        .par_iter()
        .map(|&(s, e)| {
            let slice = &bytes[s..e];
            let mut n = slice.iter().filter(|&&b| b == b'\n').count() as u32;
            if e == bytes.len() && !slice.is_empty() && *slice.last().unwrap() != b'\n' {
                n += 1;
            }
            n
        })
        .collect();

    let mut start_rows = Vec::with_capacity(ranges.len());
    let mut acc = 0u32;
    for &cnt in &row_counts {
        start_rows.push(acc);
        acc = acc.saturating_add(cnt);
    }

    let partials: Vec<SparseSheet> = ranges
        .par_iter()
        .zip(start_rows.par_iter())
        .map(|(&(s, e), &base_row)| {
            let mut local = SparseSheet::new(String::new());
            let mut r = base_row;
            for raw_line in bytes[s..e].split(|&b| b == b'\n') {
                let line = if raw_line.last() == Some(&b'\r') {
                    &raw_line[..raw_line.len() - 1]
                } else {
                    raw_line
                };
                if line.is_empty() && r >= acc {
                    continue;
                }
                for (c_idx, field_bytes) in line.split(|&b| b == delim).enumerate() {
                    if field_bytes.is_empty() {
                        continue;
                    }
                    let txt = std::str::from_utf8(field_bytes)
                        .map(|v| v.to_string())
                        .unwrap_or_else(|_| String::from_utf8_lossy(field_bytes).into_owned());
                    let is_num = is_likely_number(&txt);
                    local.insert_cell(
                        r,
                        c_idx as u32,
                        CellEntry {
                            display: txt.into_boxed_str(),
                            formula: None,
                            kind: if is_num { CELL_NUMBER } else { CELL_TEXT },
                            align: if is_num { ALIGN_RIGHT } else { ALIGN_LEFT },
                            style_flags: if r == 0 { 1 } else { 0 },
                            text_argb: 0,
                            fill_argb: if r == 0 { 0xFF1F2630 } else { 0 },
                        },
                    );
                }
                r += 1;
            }
            local
        })
        .collect();

    let mut sheet = SparseSheet::new(sheet_name);
    for partial in partials {
        sheet.merge_from(partial);
    }
    if sheet.max_row > 0 {
        sheet.freeze_rows = 1;
    }
    sheet
}
