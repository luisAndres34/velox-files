//! Instant multi-GB Text & Hex viewer backed by `memmap2` + parallel ARM NEON (`memchr` + `rayon`).
//!
//! Features:
//! - Direct POSIX paths AND Zero-Copy `content://` raw File Descriptors (`open_fd`) with pipe fallback.
//! - Sparse NEON checkpoint line indexing (every 64 lines) with accurate line resolution even while
//!   background indexing is still in progress.
//! - Unlimited-result cancelable search retained natively in Rust (`AtomicU64` generation token)
//!   supporting Unicode case-folding, accent-insensitivity ("cancion" matches "Canción"), whole-word,
//!   and full Regular Expressions (`regex`), returning exact substring spans for per-word highlighting!

use crate::simd::{count_newlines_simd, is_likely_binary};
use crate::unicode_search::{
    is_whole_word_bytes, is_whole_word_match, normalize_query, normalize_with_byte_map,
};
use memchr::{memchr_iter, memmem};
use memmap2::{Mmap, MmapOptions};
use parking_lot::RwLock;
use rayon::prelude::*;
use regex::bytes::RegexBuilder;
use std::fs::File;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Instant;

const CHECKPOINT_STRIDE: usize = 64;
const INITIAL_SYNC_BYTES: usize = 2 * 1024 * 1024;

struct LineIndex {
    /// Sorted `(line_number, byte_offset)` checkpoints (single-pass parallel indexed).
    checkpoints: Vec<(u64, u64)>,
    total_lines: u64,
    indexed_bytes: u64,
    complete: bool,
    index_micros: u64,
}

#[derive(Debug, Clone, Copy)]
pub struct TextSearchHit {
    pub byte_offset: u64,
    pub match_byte_len: u32,
    pub line_number: u64,
    /// UTF-16 code unit offset of match start within the line (ready for Android Canvas drawText!).
    pub col_char_start: u32,
    /// UTF-16 code unit offset of match end within the line.
    pub col_char_end: u32,
}

struct SearchState {
    generation: u64,
    hits: Vec<TextSearchHit>,
    complete: bool,
}

enum BackingBytes {
    Mmap(Mmap),
    Shared(Arc<dyn AsRef<[u8]> + Send + Sync>),
}

impl std::ops::Deref for BackingBytes {
    type Target = [u8];

    #[inline]
    fn deref(&self) -> &[u8] {
        match self {
            Self::Mmap(m) => m.as_ref(),
            Self::Shared(s) => (**s).as_ref(),
        }
    }
}

pub struct MappedDocument {
    pub path: String,
    pub file_size: u64,
    pub is_binary: bool,
    pub open_micros: u64,
    mmap: Option<Arc<BackingBytes>>,
    index: Arc<RwLock<LineIndex>>,
    cancel: Arc<AtomicBool>,
    indexed_progress_bytes: Arc<AtomicU64>,
    search_gen: Arc<AtomicU64>,
    search_state: Arc<RwLock<SearchState>>,
    temp_cleanup: Option<PathBuf>,
}

impl MappedDocument {
    pub fn open(path: &str) -> io::Result<Self> {
        let meta = std::fs::metadata(path)?;
        if !meta.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Path is not a regular file",
            ));
        }
        let file = File::open(path)?;
        Self::open_file_inner(file, path.to_string(), None)
    }

    pub fn open_shared_bytes(
        bytes: Arc<dyn AsRef<[u8]> + Send + Sync>,
        label: String,
    ) -> io::Result<Self> {
        let t0 = Instant::now();
        let file_size = (*bytes).as_ref().len() as u64;
        let backing = if file_size > 0 {
            Some(Arc::new(BackingBytes::Shared(bytes)))
        } else {
            None
        };
        Self::open_backing_inner(backing, file_size, label, None, t0)
    }

    #[cfg(unix)]
    pub fn open_fd(raw_fd: i32, fallback_cache_dir: Option<&Path>) -> io::Result<Self> {
        use std::os::unix::io::FromRawFd;

        if raw_fd < 0 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "Invalid file descriptor"));
        }
        let dup_fd = unsafe { libc::dup(raw_fd) };
        if dup_fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let mut file = unsafe { File::from_raw_fd(dup_fd) };

        if let Ok(meta) = file.metadata() {
            if meta.is_file() {
                if let Ok(doc) = Self::open_file_inner(file, format!("fd://{raw_fd}"), None) {
                    return Ok(doc);
                }
                let dup2 = unsafe { libc::dup(raw_fd) };
                if dup2 < 0 {
                    return Err(io::Error::last_os_error());
                }
                file = unsafe { File::from_raw_fd(dup2) };
            }
        }

        let (temp_file, temp_path) = stream_fd_to_temp_file(&mut file, fallback_cache_dir)?;
        Self::open_file_inner(temp_file, format!("fd://{raw_fd}"), Some(temp_path))
    }

    #[cfg(not(unix))]
    pub fn open_fd(_raw_fd: i32, _fallback_cache_dir: Option<&Path>) -> io::Result<Self> {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "open_fd is only supported on Unix/Android",
        ))
    }

    fn open_file_inner(
        file: File,
        label: String,
        temp_cleanup: Option<PathBuf>,
    ) -> io::Result<Self> {
        let t0 = Instant::now();
        let file_size = file.metadata()?.len();

        let mmap = if file_size > 0 {
            let map = unsafe { MmapOptions::new().map(&file)? };
            #[cfg(unix)]
            {
                let _ = map.advise(memmap2::Advice::Sequential);
            }
            Some(Arc::new(BackingBytes::Mmap(map)))
        } else {
            None
        };

        Self::open_backing_inner(mmap, file_size, label, temp_cleanup, t0)
    }

    fn open_backing_inner(
        mmap: Option<Arc<BackingBytes>>,
        file_size: u64,
        label: String,
        temp_cleanup: Option<PathBuf>,
        t0: Instant,
    ) -> io::Result<Self> {

        let is_binary = mmap
            .as_ref()
            .map(|m| is_likely_binary(&m[..m.len().min(8192)]))
            .unwrap_or(false);

        let initial_index = if let Some(ref map) = mmap {
            let sync_len = map.len().min(INITIAL_SYNC_BYTES);
            build_checkpoints_slice(&map[..sync_len], sync_len == map.len(), t0)
        } else {
            LineIndex {
                checkpoints: vec![(0, 0)],
                total_lines: 1,
                indexed_bytes: 0,
                complete: true,
                index_micros: t0.elapsed().as_micros() as u64,
            }
        };

        let needs_bg = !initial_index.complete;
        let indexed_progress = Arc::new(AtomicU64::new(initial_index.indexed_bytes));
        let index = Arc::new(RwLock::new(initial_index));
        let cancel = Arc::new(AtomicBool::new(false));
        let open_micros = t0.elapsed().as_micros() as u64;

        if needs_bg {
            if let Some(map_arc) = mmap.clone() {
                let index_arc = index.clone();
                let cancel_arc = cancel.clone();
                let progress_arc = indexed_progress.clone();
                let _ = std::thread::Builder::new()
                    .name("velox-neon-indexer".to_string())
                    .spawn(move || {
                        let bg_t0 = Instant::now();
                        if let Some(full) =
                            build_checkpoints_parallel(&map_arc, &cancel_arc, &progress_arc, bg_t0)
                        {
                            *index_arc.write() = full;
                        }
                    });
            }
        }

        Ok(Self {
            path: label,
            file_size,
            is_binary,
            open_micros,
            mmap,
            index,
            cancel,
            indexed_progress_bytes: indexed_progress,
            search_gen: Arc::new(AtomicU64::new(0)),
            search_state: Arc::new(RwLock::new(SearchState {
                generation: 0,
                hits: Vec::new(),
                complete: true,
            })),
            temp_cleanup,
        })
    }

    pub fn line_count(&self) -> u64 {
        self.index.read().total_lines
    }

    pub fn is_index_complete(&self) -> bool {
        self.index.read().complete
    }

    pub fn index_micros(&self) -> u64 {
        self.index.read().index_micros
    }

    pub fn indexed_bytes(&self) -> u64 {
        self.indexed_progress_bytes.load(Ordering::Relaxed)
    }

    /// Reads `[start_line .. start_line + count]` directly from `mmap`.
    /// Passing `max_line_bytes = 0` disables artificial truncation (capped only at 512 KB safety guard).
    pub fn read_lines(&self, start_line: u64, count: usize, max_line_bytes: usize) -> Vec<String> {
        let Some(ref map) = self.mmap else {
            return if start_line == 0 && count > 0 {
                vec![String::new()]
            } else {
                Vec::new()
            };
        };
        if count == 0 {
            return Vec::new();
        }
        let effective_cap = if max_line_bytes == 0 {
            512 * 1024
        } else {
            max_line_bytes
        };

        let (cp_line, cp_offset, total_lines) = {
            let idx = self.index.read();
            if start_line >= idx.total_lines {
                return Vec::new();
            }
            let cp_idx = idx
                .checkpoints
                .partition_point(|&(ln, _)| ln <= start_line)
                .saturating_sub(1);
            let (cp_ln, cp_off) = idx.checkpoints.get(cp_idx).copied().unwrap_or((0, 0));
            (cp_ln, cp_off as usize, idx.total_lines)
        };

        let data: &[u8] = &map[..];
        let mut cur_off = cp_offset.min(data.len());
        let mut cur_line = cp_line;

        while cur_line < start_line && cur_off < data.len() {
            match memchr::memchr(b'\n', &data[cur_off..]) {
                Some(rel) => {
                    cur_off += rel + 1;
                    cur_line += 1;
                }
                None => {
                    cur_off = data.len();
                    break;
                }
            }
        }

        let to_read = count.min((total_lines.saturating_sub(start_line)) as usize);
        let mut out = Vec::with_capacity(to_read);

        for _ in 0..to_read {
            if cur_off > data.len() {
                break;
            }
            if cur_off == data.len() {
                if out.is_empty() && start_line + 1 == total_lines {
                    out.push(String::new());
                }
                break;
            }
            let line_end = match memchr::memchr(b'\n', &data[cur_off..]) {
                Some(rel) => cur_off + rel,
                None => data.len(),
            };
            let mut slice = &data[cur_off..line_end];
            if slice.last() == Some(&b'\r') {
                slice = &slice[..slice.len() - 1];
            }
            let clamped = if slice.len() > effective_cap {
                let mut end = effective_cap;
                // Avoid slicing in the middle of a multi-byte UTF-8 sequence (which would cause
                // `from_utf8` to fail and misdecode the entire line as Windows-1252).
                let mut start_of_last = end;
                while start_of_last > 0 && (slice[start_of_last - 1] & 0xC0) == 0x80 {
                    start_of_last -= 1;
                }
                if start_of_last > 0 {
                    let lead = slice[start_of_last - 1];
                    let expected_len = if lead < 0x80 {
                        1
                    } else if lead & 0xE0 == 0xC0 {
                        2
                    } else if lead & 0xF0 == 0xE0 {
                        3
                    } else if lead & 0xF8 == 0xF0 {
                        4
                    } else {
                        1
                    };
                    if (start_of_last - 1) + expected_len > end {
                        end = start_of_last - 1;
                    }
                }
                &slice[..end]
            } else {
                slice
            };
            let decoded = match std::str::from_utf8(clamped) {
                Ok(s) => s.to_string(),
                Err(_) => encoding_rs::WINDOWS_1252.decode(clamped).0.into_owned(),
            };
            out.push(decoded);
            cur_off = if line_end < data.len() {
                line_end + 1
            } else {
                data.len() + 1
            };
        }
        out
    }

    pub fn read_raw_slice(&self, offset: u64, len: usize) -> Vec<u8> {
        let Some(ref map) = self.mmap else {
            return Vec::new();
        };
        let off = (offset as usize).min(map.len());
        let end = off.saturating_add(len).min(map.len());
        map[off..end].to_vec()
    }

    /// Cancels any active search immediately (e.g. when user clears the search box).
    pub fn cancel_search(&self) {
        let search_gen = self.search_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let mut st = self.search_state.write();
        st.generation = search_gen;
        st.hits.clear();
        st.complete = true;
    }

    /// Starts an asynchronous, cooperatively cancelable, unlimited-count search across the entire
    /// memory-mapped file. Supports:
    /// - Case-sensitive or Unicode case-folded + accent-insensitive ("cancion" == "Canción")
    /// - Whole-word boundary matching
    /// - Full Regular Expressions (`regex`)
    /// Returns the `search_gen` token for live status polling and hit retrieval.
    pub fn start_search_async(
        &self,
        query: String,
        case_sensitive: bool,
        whole_word: bool,
        is_regex: bool,
        ignore_accents: bool,
    ) -> u64 {
        let search_gen = self.search_gen.fetch_add(1, Ordering::AcqRel) + 1;
        {
            let mut st = self.search_state.write();
            st.generation = search_gen;
            st.hits.clear();
            st.complete = query.is_empty() || self.mmap.is_none();
        }
        if query.is_empty() {
            return search_gen;
        }
        let Some(map_arc) = self.mmap.clone() else {
            return search_gen;
        };

        let gen_atomic = self.search_gen.clone();
        let state_arc = self.search_state.clone();
        let index_arc = self.index.clone();
        let doc_cancel = self.cancel.clone();

        let _ = std::thread::Builder::new()
            .name("velox-text-search".to_string())
            .spawn(move || {
                run_document_search(
                    &map_arc,
                    &index_arc,
                    &gen_atomic,
                    &doc_cancel,
                    &state_arc,
                    search_gen,
                    &query,
                    case_sensitive,
                    whole_word,
                    is_regex,
                    ignore_accents,
                );
            });

        search_gen
    }

    /// Synchronous convenience search (used by unit tests).
    pub fn search_sync(
        &self,
        query: &str,
        case_sensitive: bool,
        whole_word: bool,
        is_regex: bool,
        ignore_accents: bool,
    ) -> Vec<TextSearchHit> {
        let Some(ref map) = self.mmap else {
            return Vec::new();
        };
        let search_gen = self.search_gen.fetch_add(1, Ordering::AcqRel) + 1;
        {
            let mut st = self.search_state.write();
            st.generation = search_gen;
            st.hits.clear();
            st.complete = false;
        }
        run_document_search(
            map,
            &self.index,
            &self.search_gen,
            &self.cancel,
            &self.search_state,
            search_gen,
            query,
            case_sensitive,
            whole_word,
            is_regex,
            ignore_accents,
        );
        self.search_state.read().hits.clone()
    }

    pub fn get_search_status(&self, search_gen: u64) -> (usize, bool) {
        let st = self.search_state.read();
        if st.generation != search_gen {
            return (0, true);
        }
        (st.hits.len(), st.complete)
    }

    pub fn get_search_hit(&self, search_gen: u64, index: usize) -> Option<TextSearchHit> {
        let st = self.search_state.read();
        if st.generation != search_gen {
            return None;
        }
        st.hits.get(index).copied()
    }

    /// Returns all search highlights falling inside `[start_line .. start_line + line_count)`
    /// as flat tuples `(line_number, col_char_start, col_char_end, is_active)` via binary search!
    pub fn get_line_highlights(
        &self,
        search_gen: u64,
        start_line: u64,
        line_count: u64,
        active_hit_index: i64,
    ) -> Vec<i64> {
        let st = self.search_state.read();
        if st.generation != search_gen || st.hits.is_empty() || line_count == 0 {
            return Vec::new();
        }
        let end_line = start_line.saturating_add(line_count);
        let first_idx = st.hits.partition_point(|h| h.line_number < start_line);
        let mut out = Vec::new();
        for (offset_i, hit) in st.hits[first_idx..].iter().enumerate() {
            if hit.line_number >= end_line {
                break;
            }
            let global_i = (first_idx + offset_i) as i64;
            out.push(hit.line_number as i64);
            out.push(hit.col_char_start as i64);
            out.push(hit.col_char_end as i64);
            out.push(if global_i == active_hit_index { 1 } else { 0 });
        }
        out
    }
}

impl Drop for MappedDocument {
    fn drop(&mut self) {
        self.cancel.store(true, Ordering::Release);
        self.search_gen.fetch_add(1, Ordering::AcqRel);
        self.mmap = None;
        if let Some(ref tmp) = self.temp_cleanup {
            let _ = std::fs::remove_file(tmp);
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn run_document_search(
    data: &[u8],
    index_lock: &RwLock<LineIndex>,
    gen_atomic: &AtomicU64,
    doc_cancel: &AtomicBool,
    state_lock: &RwLock<SearchState>,
    search_gen: u64,
    query: &str,
    case_sensitive: bool,
    whole_word: bool,
    is_regex: bool,
    ignore_accents: bool,
) {
    let is_cancelled = || {
        doc_cancel.load(Ordering::Relaxed) || gen_atomic.load(Ordering::Acquire) != search_gen
    };

    if query.is_empty() || data.is_empty() {
        let mut st = state_lock.write();
        if st.generation == search_gen {
            st.complete = true;
        }
        return;
    }

    // Build regex matcher if regex mode requested
    let compiled_regex = if is_regex {
        let pattern = if whole_word {
            format!(r"\b(?:{query})\b")
        } else {
            query.to_string()
        };
        match RegexBuilder::new(&pattern)
            .case_insensitive(!case_sensitive)
            .multi_line(true)
            .build()
        {
            Ok(re) => Some(re),
            Err(_) => {
                let mut st = state_lock.write();
                if st.generation == search_gen {
                    st.complete = true;
                }
                return;
            }
        }
    } else {
        None
    };

    // Fast ASCII exact-literal path when case_sensitive && !is_regex && !ignore_accents
    let fast_literal = !is_regex && case_sensitive && !ignore_accents;
    let ascii_nocase_candidate = !is_regex && !case_sensitive && query.is_ascii();
    let norm_needle = if !is_regex && !fast_literal {
        normalize_query(query, case_sensitive, ignore_accents)
    } else {
        String::new()
    };

    // Process in 2 MB line-aligned chunks sequentially-pushed for instant streaming UI updates,
    // while parallelizing batches of chunks on `rayon` for multi-GB throughput!
    const CHUNK_BYTES: usize = 2 * 1024 * 1024;
    const PAR_BATCH_CHUNKS: usize = 8; // 16 MB per parallel wave

    let mut boundaries = vec![0usize];
    let mut cursor = CHUNK_BYTES;
    while cursor < data.len() {
        let split = match memchr::memchr(b'\n', &data[cursor..]) {
            Some(rel) => (cursor + rel + 1).min(data.len()),
            None => data.len(),
        };
        boundaries.push(split);
        if split >= data.len() {
            break;
        }
        cursor = split + CHUNK_BYTES;
    }
    if *boundaries.last().unwrap() < data.len() {
        boundaries.push(data.len());
    }

    let num_chunks = boundaries.len() - 1;
    let mut chunk_idx = 0;

    // Track exact running line count across chunks so even if background NEON indexing
    // has only finished the first 2 MB, EVERY hit's line_number is 100% exact!
    let mut chunk_start_line: u64 = 0;

    while chunk_idx < num_chunks {
        if is_cancelled() {
            return;
        }
        let batch_end = (chunk_idx + PAR_BATCH_CHUNKS).min(num_chunks);
        let batch_slices: Vec<(usize, usize)> = (chunk_idx..batch_end)
            .map(|i| (boundaries[i], boundaries[i + 1]))
            .collect();

        // Count newlines per chunk in this wave in parallel using ARM NEON
        let nl_counts: Vec<u64> = batch_slices
            .par_iter()
            .map(|&(s, e)| count_newlines_simd(&data[s..e]) as u64)
            .collect();

        let mut wave_start_lines = Vec::with_capacity(batch_slices.len());
        let mut running = chunk_start_line;
        for &c in &nl_counts {
            wave_start_lines.push(running);
            running += c;
        }
        chunk_start_line = running;

        // Search all chunks in this wave in parallel
        let wave_hits: Vec<Vec<TextSearchHit>> = batch_slices
            .par_iter()
            .enumerate()
            .map(|(bi, &(s, e))| {
                if is_cancelled() {
                    return Vec::new();
                }
                let slice = &data[s..e];
                let base_line = wave_start_lines[bi];
                if let Some(ref re) = compiled_regex {
                    search_chunk_regex(slice, s, base_line, re, &is_cancelled)
                } else if fast_literal {
                    search_chunk_fast_literal(
                        slice,
                        s,
                        base_line,
                        query.as_bytes(),
                        whole_word,
                        &is_cancelled,
                    )
                } else if ascii_nocase_candidate && slice.is_ascii() {
                    search_chunk_ascii_nocase(
                        slice,
                        s,
                        base_line,
                        query.as_bytes(),
                        whole_word,
                        &is_cancelled,
                    )
                } else {
                    search_chunk_unicode(
                        slice,
                        s,
                        base_line,
                        &norm_needle,
                        case_sensitive,
                        whole_word,
                        ignore_accents,
                        &is_cancelled,
                    )
                }
            })
            .collect();

        if is_cancelled() {
            return;
        }

        // Stream wave hits into shared search_state in exact file order
        {
            let mut st = state_lock.write();
            if st.generation != search_gen {
                return;
            }
            for part in wave_hits {
                st.hits.extend_from_slice(&part);
            }
        }

        chunk_idx = batch_end;
    }

    // Ensure index_lock is referenced cleanly (kept for future fast-skip optimizations)
    let _ = index_lock;

    let mut st = state_lock.write();
    if st.generation == search_gen {
        st.complete = true;
    }
}

fn search_chunk_fast_literal<F: Fn() -> bool>(
    slice: &[u8],
    chunk_global_offset: usize,
    base_line: u64,
    needle: &[u8],
    whole_word: bool,
    is_cancelled: &F,
) -> Vec<TextSearchHit> {
    let finder = memmem::Finder::new(needle);
    let mut hits = Vec::new();
    let mut cur_line = base_line;
    let mut cur_line_start = 0usize;
    let mut last_u16_line = u64::MAX;
    let mut last_u16_byte = 0usize;
    let mut last_u16_col = 0u32;
    let mut iter_count = 0usize;

    for pos in finder.find_iter(slice) {
        iter_count += 1;
        if iter_count % 256 == 0 && is_cancelled() {
            break;
        }
        let end = pos + needle.len();
        if whole_word && !is_whole_word_bytes(slice, pos, end) {
            continue;
        }
        advance_line_cursor(slice, pos, &mut cur_line, &mut cur_line_start);
        let line_slice = &slice[cur_line_start..];
        let rel_s = pos - cur_line_start;
        let rel_e = end - cur_line_start;
        let (c0, c1) = utf16_col_span_incremental(
            line_slice,
            cur_line,
            rel_s,
            rel_e,
            &mut last_u16_line,
            &mut last_u16_byte,
            &mut last_u16_col,
        );
        hits.push(TextSearchHit {
            byte_offset: (chunk_global_offset + pos) as u64,
            match_byte_len: needle.len() as u32,
            line_number: cur_line,
            col_char_start: c0,
            col_char_end: c1,
        });
    }
    hits
}

/// Zero-allocation SIMD `memchr2` case-insensitive search for pure-ASCII chunks & queries.
/// Works even when `ignore_accents == true` because an ASCII chunk has no diacritics!
fn search_chunk_ascii_nocase<F: Fn() -> bool>(
    slice: &[u8],
    chunk_global_offset: usize,
    base_line: u64,
    needle: &[u8],
    whole_word: bool,
    is_cancelled: &F,
) -> Vec<TextSearchHit> {
    if needle.is_empty() || needle.len() > slice.len() {
        return Vec::new();
    }
    let first_lo = needle[0].to_ascii_lowercase();
    let first_hi = needle[0].to_ascii_uppercase();
    let mut hits = Vec::new();
    let mut cur_line = base_line;
    let mut cur_line_start = 0usize;
    let mut pos = 0usize;
    let mut iter_count = 0usize;

    while pos + needle.len() <= slice.len() {
        let rel = if first_lo == first_hi {
            memchr::memchr(first_lo, &slice[pos..slice.len() - needle.len() + 1])
        } else {
            memchr::memchr2(first_lo, first_hi, &slice[pos..slice.len() - needle.len() + 1])
        };
        let Some(r) = rel else {
            break;
        };
        let cand = pos + r;
        iter_count += 1;
        if (iter_count & 0xFF) == 0 && is_cancelled() {
            break;
        }
        let end = cand + needle.len();
        if slice[cand..end].eq_ignore_ascii_case(needle) {
            if !whole_word || is_whole_word_bytes(slice, cand, end) {
                advance_line_cursor(slice, cand, &mut cur_line, &mut cur_line_start);
                let c0 = (cand - cur_line_start) as u32;
                let c1 = (end - cur_line_start) as u32;
                hits.push(TextSearchHit {
                    byte_offset: (chunk_global_offset + cand) as u64,
                    match_byte_len: needle.len() as u32,
                    line_number: cur_line,
                    col_char_start: c0,
                    col_char_end: c1,
                });
                pos = end;
                continue;
            }
        }
        pos = cand + 1;
    }
    hits
}

fn search_chunk_regex<F: Fn() -> bool>(
    slice: &[u8],
    chunk_global_offset: usize,
    base_line: u64,
    re: &regex::bytes::Regex,
    is_cancelled: &F,
) -> Vec<TextSearchHit> {
    let mut hits = Vec::new();
    let mut cur_line = base_line;
    let mut cur_line_start = 0usize;
    let mut last_u16_line = u64::MAX;
    let mut last_u16_byte = 0usize;
    let mut last_u16_col = 0u32;
    let mut iter_count = 0usize;

    for m in re.find_iter(slice) {
        iter_count += 1;
        if iter_count % 128 == 0 && is_cancelled() {
            break;
        }
        if m.is_empty() {
            continue;
        }
        let pos = m.start();
        let end = m.end();
        advance_line_cursor(slice, pos, &mut cur_line, &mut cur_line_start);
        let line_slice = &slice[cur_line_start..];
        let rel_s = pos - cur_line_start;
        let rel_e = end - cur_line_start;
        let (c0, c1) = utf16_col_span_incremental(
            line_slice,
            cur_line,
            rel_s,
            rel_e,
            &mut last_u16_line,
            &mut last_u16_byte,
            &mut last_u16_col,
        );
        hits.push(TextSearchHit {
            byte_offset: (chunk_global_offset + pos) as u64,
            match_byte_len: (end - pos) as u32,
            line_number: cur_line,
            col_char_start: c0,
            col_char_end: c1,
        });
    }
    hits
}

#[allow(clippy::too_many_arguments)]
fn search_chunk_unicode<F: Fn() -> bool>(
    slice: &[u8],
    chunk_global_offset: usize,
    base_line: u64,
    norm_needle: &str,
    case_sensitive: bool,
    whole_word: bool,
    ignore_accents: bool,
    is_cancelled: &F,
) -> Vec<TextSearchHit> {
    if norm_needle.is_empty() {
        return Vec::new();
    }
    let needle_bytes = norm_needle.as_bytes();
    let needle_ascii = norm_needle.is_ascii();
    let first_lo = needle_bytes[0].to_ascii_lowercase();
    let first_hi = if case_sensitive { first_lo } else { needle_bytes[0].to_ascii_uppercase() };
    let finder = memmem::Finder::new(needle_bytes);
    let mut hits = Vec::new();
    let mut line_num = base_line;
    let mut line_start = 0usize;

    while line_start < slice.len() {
        if (line_num & 0x3FF) == 0 && is_cancelled() {
            break;
        }
        let line_end = match memchr::memchr(b'\n', &slice[line_start..]) {
            Some(rel) => line_start + rel,
            None => slice.len(),
        };
        let mut raw_line = &slice[line_start..line_end];
        if raw_line.last() == Some(&b'\r') {
            raw_line = &raw_line[..raw_line.len() - 1];
        }

        if !raw_line.is_empty() {
            if needle_ascii && raw_line.is_ascii() {
                if raw_line.len() >= needle_bytes.len() {
                    let mut pos = 0usize;
                    while pos + needle_bytes.len() <= raw_line.len() {
                        let hay = &raw_line[pos..raw_line.len() - needle_bytes.len() + 1];
                        let rel = if case_sensitive {
                            memchr::memchr(needle_bytes[0], hay)
                        } else if first_lo == first_hi {
                            memchr::memchr(first_lo, hay)
                        } else {
                            memchr::memchr2(first_lo, first_hi, hay)
                        };
                        let Some(r) = rel else {
                            break;
                        };
                        let cand = pos + r;
                        let end = cand + needle_bytes.len();
                        let matched = if case_sensitive {
                            &raw_line[cand..end] == needle_bytes
                        } else {
                            raw_line[cand..end].eq_ignore_ascii_case(needle_bytes)
                        };
                        if matched && (!whole_word || is_whole_word_bytes(raw_line, cand, end)) {
                            hits.push(TextSearchHit {
                                byte_offset: (chunk_global_offset + line_start + cand) as u64,
                                match_byte_len: needle_bytes.len() as u32,
                                line_number: line_num,
                                col_char_start: cand as u32,
                                col_char_end: end as u32,
                            });
                            pos = end;
                        } else {
                            pos = cand + 1;
                        }
                    }
                }
            } else {
                // Bound RAM on ultra-long single-line files (e.g. 80 MB minified JSON):
                // scan in overlapping 512 KB UTF-8 windows instead of normalizing the entire line at once!
                const MAX_WINDOW_BYTES: usize = 512 * 1024;
                let overlap = (norm_needle.len() * 4).clamp(64, 16 * 1024);
                let mut win_start = 0usize;
                let mut prev_emitted_end = 0usize;
                let mut prefix_utf16_acc = 0u32;
                let mut prefix_utf16_byte = 0usize;

                while win_start < raw_line.len() {
                    if is_cancelled() {
                        return hits;
                    }
                    let mut win_end = (win_start + MAX_WINDOW_BYTES).min(raw_line.len());
                    // Align win_end to UTF-8 char boundary
                    while win_end < raw_line.len() && (raw_line[win_end] & 0xC0) == 0x80 {
                        win_end += 1;
                    }
                    let win_slice = &raw_line[win_start..win_end];
                    let line_str = String::from_utf8_lossy(win_slice);
                    // Map byte offsets in `line_str` back to raw byte offsets in `win_slice`
                    // when lossy replacement (1 invalid byte -> 3-byte U+FFFD) occurred.
                    let lossy_to_raw: Option<Vec<usize>> = match &line_str {
                        std::borrow::Cow::Borrowed(_) => None,
                        std::borrow::Cow::Owned(owned) => {
                            let mut map = Vec::with_capacity(owned.len() + 1);
                            let mut raw_off = 0usize;
                            for chunk in win_slice.utf8_chunks() {
                                let v_len = chunk.valid().len();
                                for i in 0..v_len {
                                    map.push(raw_off + i);
                                }
                                raw_off += v_len;
                                let inv_len = chunk.invalid().len();
                                if inv_len > 0 {
                                    // `from_utf8_lossy` replaces each invalid chunk with 3-byte U+FFFD
                                    map.push(raw_off);
                                    map.push(raw_off);
                                    map.push(raw_off);
                                    raw_off += inv_len;
                                }
                            }
                            map.push(raw_off);
                            Some(map)
                        }
                    };
                    let map_to_raw = |lossy_off: usize| -> usize {
                        match &lossy_to_raw {
                            None => lossy_off.min(win_slice.len()),
                            Some(m) => m.get(lossy_off).copied().unwrap_or(win_slice.len()),
                        }
                    };
                    let (norm_line, byte_map) =
                        normalize_with_byte_map(&line_str, case_sensitive, ignore_accents);
                    let norm_bytes = norm_line.as_bytes();
                    let mut search_from = 0usize;
                    while search_from + norm_needle.len() <= norm_bytes.len() {
                        let Some(rel) = finder.find(&norm_bytes[search_from..]) else {
                            break;
                        };
                        let n_start = search_from + rel;
                        let n_end = n_start + norm_needle.len();
                        if !whole_word || is_whole_word_match(&norm_line, n_start, n_end) {
                            let orig_start = (win_start + map_to_raw(byte_map[n_start])).min(raw_line.len());
                            let orig_end = (win_start + map_to_raw(byte_map[n_end])).clamp(orig_start, raw_line.len());
                            // Deduplicate hits that fall inside the overlap zone with the previous window
                            if orig_start >= prev_emitted_end {
                                if orig_start > prefix_utf16_byte {
                                    prefix_utf16_acc += String::from_utf8_lossy(
                                        &raw_line[prefix_utf16_byte..orig_start],
                                    )
                                    .encode_utf16()
                                    .count() as u32;
                                    prefix_utf16_byte = orig_start;
                                }
                                let match_u16 = String::from_utf8_lossy(
                                    &raw_line[orig_start..orig_end],
                                )
                                .encode_utf16()
                                .count() as u32;
                                hits.push(TextSearchHit {
                                    byte_offset: (chunk_global_offset + line_start + orig_start) as u64,
                                    match_byte_len: (orig_end.saturating_sub(orig_start)) as u32,
                                    line_number: line_num,
                                    col_char_start: prefix_utf16_acc,
                                    col_char_end: prefix_utf16_acc + match_u16,
                                });
                                prev_emitted_end = orig_end.max(orig_start + 1);
                            }
                            search_from = n_end.max(n_start + 1);
                        } else {
                            search_from = n_start + 1;
                        }
                    }
                    if win_end >= raw_line.len() {
                        break;
                    }
                    let mut next_start = win_end.saturating_sub(overlap);
                    while next_start < win_end && (raw_line[next_start] & 0xC0) == 0x80 {
                        next_start += 1;
                    }
                    win_start = next_start.max(win_start + 1);
                }
            }
        }

        line_num += 1;
        line_start = if line_end < slice.len() {
            line_end + 1
        } else {
            slice.len()
        };
    }

    hits
}

/// Advances `(cur_line, cur_line_start)` forward to the line containing `pos` using NEON `memchr`.
#[inline]
fn advance_line_cursor(slice: &[u8], pos: usize, cur_line: &mut u64, cur_line_start: &mut usize) {
    if pos > *cur_line_start {
        let sub = &slice[*cur_line_start..pos];
        let nl_count = count_newlines_simd(sub);
        if nl_count > 0 {
            *cur_line += nl_count as u64;
            if let Some(last_nl) = memchr::memrchr(b'\n', sub) {
                *cur_line_start = *cur_line_start + last_nl + 1;
            }
        }
    }
}

/// Incrementally computes UTF-16 code unit offsets `(start, end)` within a line slice in O(L)
/// amortized time across matches on the same line, avoiding O(M·L) rescans on long lines.
#[inline]
fn utf16_col_span_incremental(
    line_bytes: &[u8],
    cur_line: u64,
    start_byte: usize,
    end_byte: usize,
    last_line: &mut u64,
    last_byte: &mut usize,
    last_col: &mut u32,
) -> (u32, u32) {
    let s = start_byte.min(line_bytes.len());
    let e = end_byte.clamp(s, line_bytes.len());
    if *last_line != cur_line || s < *last_byte {
        *last_line = cur_line;
        *last_byte = 0;
        *last_col = 0;
    }
    if s > *last_byte {
        *last_col += String::from_utf8_lossy(&line_bytes[*last_byte..s])
            .encode_utf16()
            .count() as u32;
        *last_byte = s;
    }
    let c0 = *last_col;
    let c1 = c0
        + String::from_utf8_lossy(&line_bytes[s..e])
            .encode_utf16()
            .count() as u32;
    (c0, c1)
}

#[cfg(unix)]
pub(crate) fn stream_fd_to_temp_file(
    src: &mut File,
    cache_dir: Option<&Path>,
) -> io::Result<(File, PathBuf)> {
    use std::io::{Read, Seek, SeekFrom, Write};

    const MAX_STREAM_BYTES: u64 = 2 * 1024 * 1024 * 1024; // 2 GiB safety guard against infinite pipes
    static TMP_SEQ: AtomicU64 = AtomicU64::new(1);
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let base_dir = cache_dir
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    std::fs::create_dir_all(&base_dir)?;
    let tmp_path = base_dir.join(format!("velox_stream_{}_{seq}.tmp", std::process::id()));

    let write_res: io::Result<()> = (|| {
        let mut dst = File::create(&tmp_path)?;
        let mut buf = vec![0u8; 256 * 1024];
        let _ = src.seek(SeekFrom::Start(0));
        let mut total = 0u64;
        loop {
            let n = src.read(&mut buf)?;
            if n == 0 {
                break;
            }
            total = total.saturating_add(n as u64);
            if total > MAX_STREAM_BYTES {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "Stream exceeded safety limit",
                ));
            }
            dst.write_all(&buf[..n])?;
        }
        dst.flush()?;
        Ok(())
    })();

    if let Err(e) = write_res {
        let _ = std::fs::remove_file(&tmp_path);
        return Err(e);
    }

    match File::open(&tmp_path) {
        Ok(ro) => Ok((ro, tmp_path)),
        Err(e) => {
            let _ = std::fs::remove_file(&tmp_path);
            Err(e)
        }
    }
}

fn build_checkpoints_slice(slice: &[u8], is_complete: bool, t0: Instant) -> LineIndex {
    let mut checkpoints = vec![(0u64, 0u64)];
    let mut nl_count = 0u64;
    for pos in memchr_iter(b'\n', slice) {
        nl_count += 1;
        if (nl_count as usize) % CHECKPOINT_STRIDE == 0 && pos + 1 <= slice.len() {
            checkpoints.push((nl_count, (pos + 1) as u64));
        }
    }
    let total_lines = if slice.is_empty() {
        1
    } else if is_complete && slice.last() == Some(&b'\n') {
        nl_count
    } else {
        nl_count + 1
    };
    LineIndex {
        checkpoints,
        total_lines: total_lines.max(1),
        indexed_bytes: slice.len() as u64,
        complete: is_complete,
        index_micros: t0.elapsed().as_micros() as u64,
    }
}

/// Single-pass parallel NEON checkpoint builder: scans each 4 MB chunk ONCE, emitting
/// `(local_nl, byte_offset)` checkpoints and shifting by chunk line prefix sums afterward.
fn build_checkpoints_parallel(
    data: &[u8],
    cancel: &AtomicBool,
    progress: &AtomicU64,
    t0: Instant,
) -> Option<LineIndex> {
    const CHUNK: usize = 4 * 1024 * 1024;
    let num_chunks = data.len().div_ceil(CHUNK);

    let per_chunk: Vec<(u64, Vec<(u64, u64)>)> = (0..num_chunks)
        .into_par_iter()
        .map(|ci| {
            if cancel.load(Ordering::Relaxed) {
                return (0u64, Vec::new());
            }
            let s = ci * CHUNK;
            let e = (s + CHUNK).min(data.len());
            let mut local_cps = Vec::new();
            let mut local_nl = 0u64;
            for rel in memchr_iter(b'\n', &data[s..e]) {
                local_nl += 1;
                if (local_nl as usize) % CHECKPOINT_STRIDE == 0 {
                    local_cps.push((local_nl, (s + rel + 1) as u64));
                }
            }
            progress.fetch_add((e - s) as u64, Ordering::Relaxed);
            (local_nl, local_cps)
        })
        .collect();

    if cancel.load(Ordering::Relaxed) {
        return None;
    }

    let total_nl: u64 = per_chunk.iter().map(|(cnt, _)| *cnt).sum();
    let mut checkpoints = Vec::with_capacity((total_nl as usize / CHECKPOINT_STRIDE) + num_chunks + 2);
    checkpoints.push((0, 0));

    let mut running = 0u64;
    for (cnt, local_cps) in per_chunk {
        for (local_ln, off) in local_cps {
            checkpoints.push((running + local_ln, off));
        }
        running += cnt;
    }

    let total_lines = if data.is_empty() {
        1
    } else if data.last() == Some(&b'\n') {
        total_nl.max(1)
    } else {
        total_nl + 1
    };

    progress.store(data.len() as u64, Ordering::Release);
    Some(LineIndex {
        checkpoints,
        total_lines,
        indexed_bytes: data.len() as u64,
        complete: true,
        index_micros: t0.elapsed().as_micros() as u64,
    })
}
