//! Streaming `.csv` / `.tsv` parser with delimiter auto-detection (`,`, `;`, `\t`, `|`)
//! and UTF-8 / Windows-1252 encoding detection, writing directly into the sparse blocked grid.

use crate::{CellEntry, SparseSheet, ALIGN_LEFT, ALIGN_RIGHT, CELL_NUMBER, CELL_TEXT};
use encoding_rs::WINDOWS_1252;
use std::sync::Arc;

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

    // Parallel fast-path for large CSVs (> 2 MB):
    // 1. Unquoted CSVs use SIMD memchr line/delimiter splitting.
    // 2. Quoted CSVs verify quote-parity at chunk boundaries so multi-megabyte exports
    //    (e.g. bank/CRM/SQL dumps with quoted strings) also parse in parallel on all cores!
    if bytes.len() >= 2 * 1024 * 1024 {
        if memchr::memchr(b'"', bytes).is_none() {
            return parse_unquoted_csv_parallel(bytes, delim, sheet_name);
        }
        if let Some(sheet) = try_parse_quoted_csv_parallel(bytes, delim, &sheet_name) {
            return sheet;
        }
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
                display: Arc::from(s),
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
            end = match memchr::memchr(b'\n', &bytes[end..]) {
                Some(rel) => end + rel + 1,
                None => bytes.len(),
            };
        }
        ranges.push((pos, end));
        pos = end;
    }

    // Count rows per chunk in parallel using SIMD memchr_iter
    let row_counts: Vec<u32> = ranges
        .par_iter()
        .map(|&(s, e)| {
            let slice = &bytes[s..e];
            let mut n = memchr::memchr_iter(b'\n', slice).count() as u32;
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
            let chunk = &bytes[s..e];
            let mut local = SparseSheet::new(String::new());
            let mut r = base_row;
            let mut line_start = 0usize;

            let parse_line = |local: &mut SparseSheet, r: u32, raw_line: &[u8]| {
                let line = if raw_line.last() == Some(&b'\r') {
                    &raw_line[..raw_line.len() - 1]
                } else {
                    raw_line
                };
                if line.is_empty() && r >= acc {
                    return;
                }
                let mut col_start = 0usize;
                let mut c_idx = 0u32;
                let emit_field = |local: &mut SparseSheet, r: u32, c: u32, fb: &[u8]| {
                    if fb.is_empty() {
                        return;
                    }
                    let txt = std::str::from_utf8(fb)
                        .map(|v| v.to_string())
                        .unwrap_or_else(|_| String::from_utf8_lossy(fb).into_owned());
                    let is_num = is_likely_number(&txt);
                    local.insert_cell(
                        r,
                        c,
                        CellEntry {
                            display: Arc::from(txt),
                            formula: None,
                            kind: if is_num { CELL_NUMBER } else { CELL_TEXT },
                            align: if is_num { ALIGN_RIGHT } else { ALIGN_LEFT },
                            style_flags: if r == 0 { 1 } else { 0 },
                            text_argb: 0,
                            fill_argb: if r == 0 { 0xFF1F2630 } else { 0 },
                        },
                    );
                };
                for delim_pos in memchr::memchr_iter(delim, line) {
                    emit_field(local, r, c_idx, &line[col_start..delim_pos]);
                    col_start = delim_pos + 1;
                    c_idx += 1;
                }
                emit_field(local, r, c_idx, &line[col_start..]);
            };

            for nl_pos in memchr::memchr_iter(b'\n', chunk) {
                parse_line(&mut local, r, &chunk[line_start..nl_pos]);
                line_start = nl_pos + 1;
                r += 1;
            }
            if line_start < chunk.len() {
                parse_line(&mut local, r, &chunk[line_start..]);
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

/// Parallel RFC-4180 quote-aware CSV parser using quote-parity chunk boundary verification.
/// Splits at `\n` boundaries with even cumulative quote count so chunks never split inside a
/// multi-line quoted cell, counts logical records per chunk in parallel, then parses in parallel.
fn try_parse_quoted_csv_parallel(bytes: &[u8], delim: u8, sheet_name: &str) -> Option<SparseSheet> {
    use rayon::prelude::*;

    const TARGET_CHUNK: usize = 512 * 1024;
    let mut raw_ranges: Vec<(usize, usize)> = Vec::new();
    let mut pos = 0usize;
    while pos < bytes.len() {
        let mut end = (pos + TARGET_CHUNK).min(bytes.len());
        if end < bytes.len() {
            end = match memchr::memchr(b'\n', &bytes[end..]) {
                Some(rel) => end + rel + 1,
                None => bytes.len(),
            };
        }
        raw_ranges.push((pos, end));
        pos = end;
    }
    if raw_ranges.len() < 2 {
        return None;
    }

    // Count quotes per raw chunk in parallel using SIMD memchr_iter
    let parities: Vec<usize> = raw_ranges
        .par_iter()
        .map(|&(s, e)| memchr::memchr_iter(b'"', &bytes[s..e]).count() & 1)
        .collect();

    // Coalesce adjacent chunks whenever cumulative quote parity is odd (inside quoted string)
    let mut ranges: Vec<(usize, usize)> = Vec::with_capacity(raw_ranges.len());
    let mut cur_start = raw_ranges[0].0;
    let mut running_parity = 0usize;
    for (idx, &(s, e)) in raw_ranges.iter().enumerate() {
        if ranges.is_empty() && idx == 0 {
            cur_start = s;
        }
        running_parity ^= parities[idx];
        if running_parity == 0 || idx + 1 == raw_ranges.len() {
            ranges.push((cur_start, e));
            if idx + 1 < raw_ranges.len() {
                cur_start = raw_ranges[idx + 1].0;
            }
        }
    }
    if ranges.len() < 2 || running_parity != 0 {
        return None;
    }

    // Count exact logical rows per verified chunk in parallel using the exact same field-start
    // quoting rule as the parser below. If any chunk contains a mid-field unquoted `"` (which
    // invalidates quote-parity chunk coalescing), abort parallel mode and fall back to sequential.
    let row_counts_opt: Option<Vec<u32>> = ranges
        .par_iter()
        .map(|&(s, e)| {
            let chunk = &bytes[s..e];
            let mut in_quotes = false;
            let mut at_field_start = true;
            let mut rows = 0u32;
            let mut has_content = false;
            let mut i = 0usize;
            while i < chunk.len() {
                let b = chunk[i];
                if in_quotes {
                    has_content = true;
                    if b == b'"' {
                        if i + 1 < chunk.len() && chunk[i + 1] == b'"' {
                            i += 2;
                            continue;
                        }
                        in_quotes = false;
                    }
                } else if b == b'"' {
                    if !at_field_start {
                        // Mid-field quote in an unquoted field violates naive quote parity: use sequential parser
                        return None;
                    }
                    has_content = true;
                    in_quotes = true;
                    at_field_start = false;
                } else if b == delim {
                    has_content = true;
                    at_field_start = true;
                } else if b == b'\n' {
                    rows += 1;
                    has_content = false;
                    at_field_start = true;
                } else if b != b'\r' {
                    has_content = true;
                    at_field_start = false;
                }
                i += 1;
            }
            if in_quotes {
                return None;
            }
            if has_content {
                rows += 1;
            }
            Some(rows)
        })
        .collect();
    let row_counts = row_counts_opt?;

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
            let chunk = &bytes[s..e];
            let mut local = SparseSheet::new(String::new());
            let mut row = base_row;
            let mut col = 0u32;
            let mut i = 0usize;
            let mut field = Vec::with_capacity(128);

            let flush_cell = |local: &mut SparseSheet, r: u32, c: u32, fbuf: &mut Vec<u8>| {
                if !fbuf.is_empty() {
                    let s = String::from_utf8_lossy(fbuf).into_owned();
                    let is_num = is_likely_number(&s);
                    local.insert_cell(
                        r,
                        c,
                        CellEntry {
                            display: Arc::from(s),
                            formula: None,
                            kind: if is_num { CELL_NUMBER } else { CELL_TEXT },
                            align: if is_num { ALIGN_RIGHT } else { ALIGN_LEFT },
                            style_flags: if r == 0 { 1 } else { 0 },
                            text_argb: 0,
                            fill_argb: if r == 0 { 0xFF1F2630 } else { 0 },
                        },
                    );
                    fbuf.clear();
                }
            };

            while i < chunk.len() {
                let b = chunk[i];
                if b == b'"' && field.is_empty() {
                    i += 1;
                    while i < chunk.len() {
                        if chunk[i] == b'"' {
                            if i + 1 < chunk.len() && chunk[i + 1] == b'"' {
                                field.push(b'"');
                                i += 2;
                            } else {
                                i += 1;
                                break;
                            }
                        } else {
                            field.push(chunk[i]);
                            i += 1;
                        }
                    }
                    while i < chunk.len()
                        && chunk[i] != delim
                        && chunk[i] != b'\n'
                        && chunk[i] != b'\r'
                    {
                        i += 1;
                    }
                } else if b == delim {
                    flush_cell(&mut local, row, col, &mut field);
                    col += 1;
                    i += 1;
                } else if b == b'\r' {
                    i += 1;
                } else if b == b'\n' {
                    flush_cell(&mut local, row, col, &mut field);
                    row += 1;
                    col = 0;
                    i += 1;
                } else {
                    field.push(b);
                    i += 1;
                }
            }
            if !field.is_empty() {
                flush_cell(&mut local, row, col, &mut field);
            }
            local
        })
        .collect();

    let mut sheet = SparseSheet::new(sheet_name.to_string());
    for partial in partials {
        sheet.merge_from(partial);
    }
    if sheet.max_row > 0 {
        sheet.freeze_rows = 1;
    }
    Some(sheet)
}
