//! Struct-of-Arrays (SoA) directory engine backed by direct `getdents64` (`rustix::fs::RawDir`)
//! and lazy `statx` on Android/Linux, with a Zero-Copy `DirectByteBuffer` window wire format.

use crate::pool::UFS_IO_POOL;
use crate::simd::ascii_contains_ignore_case;
use rayon::prelude::*;
use std::io;
use std::path::Path;
use std::time::Instant;

#[cfg(any(target_os = "android", target_os = "linux"))]
use rustix::fd::{AsFd, OwnedFd};

/// File type codes packed into `file_types` and the DirectByteBuffer window.
pub const FTYPE_UNKNOWN: u8 = 0;
pub const FTYPE_FILE: u8 = 1;
pub const FTYPE_DIR: u8 = 2;
pub const FTYPE_SYMLINK: u8 = 3;
pub const FTYPE_OTHER: u8 = 4;

/// Fast extension-derived UI category codes.
pub const CAT_DIR: u8 = 0;
pub const CAT_IMAGE: u8 = 1;
pub const CAT_TEXT: u8 = 2;
pub const CAT_PDF: u8 = 3;
pub const CAT_VIDEO: u8 = 4;
pub const CAT_AUDIO: u8 = 5;
pub const CAT_ARCHIVE: u8 = 6;
pub const CAT_APK: u8 = 7;
pub const CAT_BINARY: u8 = 8;
pub const CAT_SHEET: u8 = 9;
pub const CAT_WORD: u8 = 10;
pub const CAT_SLIDE: u8 = 11;

/// Lazy `statx` state per entry.
pub const STAT_PENDING: u8 = 0;
pub const STAT_READY: u8 = 1;
pub const STAT_ERROR: u8 = 2;

/// Entry flags bitmask.
pub const FLAG_HIDDEN: u8 = 1 << 0;
pub const FLAG_SYMLINK_DIR: u8 = 1 << 1;

/// Wire format constants for Zero-Copy `DirectByteBuffer`.
pub const WINDOW_MAGIC: u32 = 0x564C_5831; // "VLX1"
pub const WINDOW_HEADER_SIZE: usize = 16;
pub const WINDOW_RECORD_STRIDE: usize = 40;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SortMode {
    Name = 0,
    Size = 1,
    Mtime = 2,
    Type = 3,
}

impl SortMode {
    pub fn from_i32(v: i32) -> Self {
        match v {
            1 => Self::Size,
            2 => Self::Mtime,
            3 => Self::Type,
            _ => Self::Name,
        }
    }
}

/// Cache-friendly Struct of Arrays directory snapshot kept entirely in Rust memory.
pub struct DirectorySnapshot {
    pub dir_path: String,
    #[cfg(any(target_os = "android", target_os = "linux"))]
    dir_fd: Option<OwnedFd>,

    // Contiguous NUL-terminated UTF-8 name arena (zero per-entry String allocation + zero-alloc CStr for statx)
    pub name_arena: Vec<u8>,
    pub name_offsets: Vec<u32>,
    pub name_lengths: Vec<u16>,

    pub inodes: Vec<u64>,
    pub file_types: Vec<u8>,
    pub categories: Vec<u8>,
    pub sizes: Vec<u64>,
    pub mtimes: Vec<i64>,
    pub stat_states: Vec<u8>,
    pub flags: Vec<u8>,

    /// Sorted and filtered indirection list into the SoA columns.
    pub visible_order: Vec<u32>,

    /// Double-buffered DirectByteBuffer backing storage exposed to Kotlin via `NewDirectByteBuffer`.
    /// Swapping between slots prevents reallocating the buffer currently read by a previous window.
    pub window_bufs: [Vec<u8>; 2],
    active_window_slot: usize,

    /// Exact duration of the initial `getdents64` directory scan in microseconds.
    pub scan_micros: u64,
    /// Duration of the last sort/filter operation in microseconds.
    pub sort_micros: u64,
    /// Whether hidden (dot) entries were included during scan.
    pub show_hidden: bool,
    /// Last applied sort/filter state.
    pub sort_mode: SortMode,
    pub descending: bool,
    pub folders_first: bool,
    pub filter_lower: Vec<u8>,
}

impl DirectorySnapshot {
    /// Scans `dir_path` using `rustix::fs::RawDir` (`getdents64` with a 256 KB preallocated buffer)
    /// on Android/Linux, populating SoA arrays immediately without per-file `stat()`.
    pub fn scan(dir_path: &str, show_hidden: bool) -> io::Result<Self> {
        let t0 = Instant::now();
        let mut snap = Self {
            dir_path: dir_path.to_string(),
            #[cfg(any(target_os = "android", target_os = "linux"))]
            dir_fd: None,
            name_arena: Vec::with_capacity(64 * 1024),
            name_offsets: Vec::with_capacity(1024),
            name_lengths: Vec::with_capacity(1024),
            inodes: Vec::with_capacity(1024),
            file_types: Vec::with_capacity(1024),
            categories: Vec::with_capacity(1024),
            sizes: Vec::with_capacity(1024),
            mtimes: Vec::with_capacity(1024),
            stat_states: Vec::with_capacity(1024),
            flags: Vec::with_capacity(1024),
            visible_order: Vec::with_capacity(1024),
            window_bufs: [Vec::with_capacity(64 * 1024), Vec::with_capacity(64 * 1024)],
            active_window_slot: 0,
            scan_micros: 0,
            sort_micros: 0,
            show_hidden,
            sort_mode: SortMode::Name,
            descending: false,
            folders_first: true,
            filter_lower: Vec::new(),
        };

        #[cfg(any(target_os = "android", target_os = "linux"))]
        {
            snap.scan_linux_rawdir(dir_path, show_hidden)?;
        }

        #[cfg(not(any(target_os = "android", target_os = "linux")))]
        {
            snap.scan_portable_fallback(dir_path, show_hidden)?;
        }

        let count = snap.inodes.len();
        snap.visible_order.reserve(count);
        for i in 0..count {
            snap.visible_order.push(i as u32);
        }
        snap.scan_micros = t0.elapsed().as_micros() as u64;
        Ok(snap)
    }

    #[cfg(any(target_os = "android", target_os = "linux"))]
    fn scan_linux_rawdir(&mut self, dir_path: &str, show_hidden: bool) -> io::Result<()> {
        use rustix::fs::{open, FileType, Mode, OFlags, RawDir};
        use std::mem::MaybeUninit;

        let fd = open(
            dir_path,
            OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
            Mode::empty(),
        )
        .map_err(|e| io::Error::from_raw_os_error(e.raw_os_error()))?;

        // 256 KB heap buffer for getdents64 — captures thousands of entries per single kernel syscall.
        let mut raw_buf: Vec<MaybeUninit<u8>> = vec![MaybeUninit::uninit(); 256 * 1024];
        {
            let mut raw_dir = RawDir::new(fd.as_fd(), &mut raw_buf);
            while let Some(entry_res) = raw_dir.next() {
                let entry = entry_res
                    .map_err(|e| io::Error::from_raw_os_error(e.raw_os_error()))?;
                let name_bytes = entry.file_name().to_bytes();
                if name_bytes == b"." || name_bytes == b".." || name_bytes.is_empty() {
                    continue;
                }
                let is_hidden = name_bytes[0] == b'.';
                if is_hidden && !show_hidden {
                    continue;
                }

                let ftype = match entry.file_type() {
                    FileType::RegularFile => FTYPE_FILE,
                    FileType::Directory => FTYPE_DIR,
                    FileType::Symlink => FTYPE_SYMLINK,
                    FileType::Unknown => FTYPE_UNKNOWN,
                    _ => FTYPE_OTHER,
                };

                self.push_entry(name_bytes, entry.ino(), ftype, is_hidden);
            }
        }

        self.dir_fd = Some(fd);
        Ok(())
    }

    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    fn scan_portable_fallback(&mut self, dir_path: &str, show_hidden: bool) -> io::Result<()> {
        let rd = std::fs::read_dir(dir_path)?;
        let mut fake_ino = 1u64;
        for entry_res in rd {
            let Ok(entry) = entry_res else { continue };
            let name_os = entry.file_name();
            let name_str = name_os.to_string_lossy();
            let name_bytes = name_str.as_bytes();
            if name_bytes.is_empty() {
                continue;
            }
            let is_hidden = name_bytes[0] == b'.';
            if is_hidden && !show_hidden {
                continue;
            }
            let ftype = match entry.file_type() {
                Ok(ft) if ft.is_dir() => FTYPE_DIR,
                Ok(ft) if ft.is_file() => FTYPE_FILE,
                Ok(ft) if ft.is_symlink() => FTYPE_SYMLINK,
                _ => FTYPE_UNKNOWN,
            };
            self.push_entry(name_bytes, fake_ino, ftype, is_hidden);
            fake_ino += 1;
        }
        Ok(())
    }

    #[inline]
    fn push_entry(&mut self, name_bytes: &[u8], ino: u64, ftype: u8, is_hidden: bool) {
        let clipped_len = name_bytes.len().min(u16::MAX as usize - 1);
        let offset = self.name_arena.len() as u32;
        self.name_arena.extend_from_slice(&name_bytes[..clipped_len]);
        self.name_arena.push(0); // NUL terminator so CStr::from_bytes_with_nul is zero-copy!

        self.name_offsets.push(offset);
        self.name_lengths.push(clipped_len as u16);
        self.inodes.push(ino);
        self.file_types.push(ftype);
        self.categories
            .push(classify_category(&name_bytes[..clipped_len], ftype));
        self.sizes.push(0);
        self.mtimes.push(0);
        self.stat_states.push(STAT_PENDING);
        self.flags.push(if is_hidden { FLAG_HIDDEN } else { 0 });
    }

    #[inline]
    pub fn total_count(&self) -> usize {
        self.inodes.len()
    }

    #[inline]
    pub fn visible_count(&self) -> usize {
        self.visible_order.len()
    }

    #[inline]
    pub fn name_bytes(&self, entry_id: usize) -> &[u8] {
        let off = self.name_offsets[entry_id] as usize;
        let len = self.name_lengths[entry_id] as usize;
        &self.name_arena[off..off + len]
    }

    #[inline]
    pub fn name_cstr_bytes(&self, entry_id: usize) -> &[u8] {
        let off = self.name_offsets[entry_id] as usize;
        let len = self.name_lengths[entry_id] as usize;
        &self.name_arena[off..off + len + 1]
    }

    #[inline]
    pub fn is_dir_like(&self, entry_id: usize) -> bool {
        self.file_types[entry_id] == FTYPE_DIR || (self.flags[entry_id] & FLAG_SYMLINK_DIR) != 0
    }

    pub fn full_path_for_entry(&self, entry_id: usize) -> Option<String> {
        if entry_id >= self.inodes.len() {
            return None;
        }
        let name = String::from_utf8_lossy(self.name_bytes(entry_id));
        if self.dir_path.ends_with('/') || self.dir_path.ends_with('\\') {
            Some(format!("{}{}", self.dir_path, name))
        } else {
            Some(format!("{}/{}", self.dir_path, name))
        }
    }

    /// Executes lazy `statx` (with automatic `fstatat` fallback) ONLY on entries in
    /// `[start.saturating_sub(margin) .. (start + count + margin)]` that are still `STAT_PENDING`.
    /// Returns the number of newly stat'd entries.
    pub fn stat_visible_window(&mut self, start: usize, count: usize, margin: usize) -> usize {
        let vis_len = self.visible_order.len();
        if vis_len == 0 || start >= vis_len {
            return 0;
        }
        let from = start.saturating_sub(margin);
        let to = (start.saturating_add(count).saturating_add(margin)).min(vis_len);

        let pending_ids: Vec<u32> = self.visible_order[from..to]
            .iter()
            .copied()
            .filter(|&id| self.stat_states[id as usize] == STAT_PENDING)
            .collect();

        self.stat_entry_ids(&pending_ids)
    }

    /// Stats all remaining pending entries (used only if user explicitly sorts by Size or Date).
    pub fn stat_all_pending(&mut self) -> usize {
        let pending_ids: Vec<u32> = (0..self.stat_states.len())
            .filter(|&i| self.stat_states[i] == STAT_PENDING)
            .map(|i| i as u32)
            .collect();
        self.stat_entry_ids(&pending_ids)
    }

    fn stat_entry_ids(&mut self, ids: &[u32]) -> usize {
        if ids.is_empty() {
            return 0;
        }

        let name_arena = &self.name_arena;
        let name_offsets = &self.name_offsets;
        let name_lengths = &self.name_lengths;
        let orig_types = &self.file_types;
        let dir_path = &self.dir_path;
        #[cfg(any(target_os = "android", target_os = "linux"))]
        let dir_fd = self.dir_fd.as_ref().map(|f| f.as_fd());

        let results: Vec<StatResult> = UFS_IO_POOL.scope_batch(ids.len(), |i| {
            let id = ids[i];
            let idx = id as usize;
            let off = name_offsets[idx] as usize;
            let len = name_lengths[idx] as usize;
            let orig_type = orig_types[idx];

            #[cfg(any(target_os = "android", target_os = "linux"))]
            {
                if let Some(dfd) = dir_fd {
                    let cstr_bytes = &name_arena[off..off + len + 1];
                    if let Ok(cstr) = std::ffi::CStr::from_bytes_with_nul(cstr_bytes) {
                        return stat_one_linux(dfd, cstr, id, orig_type);
                    }
                }
            }

            // Portable fallback (host tests or if dir_fd missing)
            let name = String::from_utf8_lossy(&name_arena[off..off + len]);
            let full = Path::new(dir_path).join(name.as_ref());
            match std::fs::symlink_metadata(&full) {
                Ok(meta) => {
                    let mtime = meta
                        .modified()
                        .ok()
                        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                        .map(|d| d.as_secs() as i64)
                        .unwrap_or(0);
                    let mut ftype = orig_type;
                    let mut symlink_dir = false;
                    if meta.file_type().is_symlink() {
                        ftype = FTYPE_SYMLINK;
                        if let Ok(target_meta) = std::fs::metadata(&full) {
                            symlink_dir = target_meta.is_dir();
                        }
                    } else if meta.is_dir() {
                        ftype = FTYPE_DIR;
                    } else if meta.is_file() {
                        ftype = FTYPE_FILE;
                    }
                    StatResult {
                        id,
                        size: if ftype == FTYPE_DIR { 0 } else { meta.len() },
                        mtime,
                        ino: 0,
                        ftype,
                        symlink_dir,
                        ok: true,
                    }
                }
                Err(_) => StatResult {
                    id,
                    size: 0,
                    mtime: 0,
                    ino: 0,
                    ftype: orig_type,
                    symlink_dir: false,
                    ok: false,
                },
            }
        });

        let mut updated = 0usize;
        for r in results {
            let idx = r.id as usize;
            if r.ok {
                self.sizes[idx] = r.size;
                self.mtimes[idx] = r.mtime;
                if r.ino != 0 {
                    self.inodes[idx] = r.ino;
                }
                if r.ftype != FTYPE_UNKNOWN {
                    self.file_types[idx] = r.ftype;
                    if r.ftype == FTYPE_DIR || r.symlink_dir {
                        self.categories[idx] = CAT_DIR;
                    } else if self.categories[idx] == CAT_DIR {
                        self.categories[idx] =
                            classify_category(self.name_bytes(idx), r.ftype);
                    }
                }
                if r.symlink_dir {
                    self.flags[idx] |= FLAG_SYMLINK_DIR;
                }
                self.stat_states[idx] = STAT_READY;
                updated += 1;
            } else {
                self.stat_states[idx] = STAT_ERROR;
            }
        }
        updated
    }

    /// Filters and sorts `visible_order` in parallel using `rayon` (`ipnsort` via `par_sort_unstable`)
    /// and `radsort` for huge numeric sort keys (Size / Mtime).
    pub fn apply_sort_and_filter(
        &mut self,
        sort_mode: SortMode,
        descending: bool,
        folders_first: bool,
        filter: &str,
    ) {
        let t0 = Instant::now();
        self.sort_mode = sort_mode;
        self.descending = descending;
        self.folders_first = folders_first;
        self.filter_lower = filter.trim().to_ascii_lowercase().into_bytes();

        // If sorting by size or mtime, ensure pending entries have statx metadata populated.
        if matches!(sort_mode, SortMode::Size | SortMode::Mtime) {
            self.stat_all_pending();
        }

        let total = self.inodes.len();
        if self.filter_lower.is_empty() {
            self.visible_order.clear();
            self.visible_order.extend(0..total as u32);
        } else {
            let needle = &self.filter_lower;
            let name_arena = &self.name_arena;
            let name_offsets = &self.name_offsets;
            let name_lengths = &self.name_lengths;

            self.visible_order = (0..total as u32)
                .into_par_iter()
                .filter(|&id| {
                    let idx = id as usize;
                    let off = name_offsets[idx] as usize;
                    let len = name_lengths[idx] as usize;
                    ascii_contains_ignore_case(&name_arena[off..off + len], needle)
                })
                .collect();
        }

        let count = self.visible_order.len();
        if count <= 1 {
            self.sort_micros = t0.elapsed().as_micros() as u64;
            return;
        }

        // Fast-path radix sort (`radsort`) for large directories sorted by numeric key (Size/Mtime).
        if count >= 4096 && matches!(sort_mode, SortMode::Size | SortMode::Mtime) {
            let file_types = &self.file_types;
            let flags = &self.flags;
            let sizes = &self.sizes;
            let mtimes = &self.mtimes;

            if folders_first {
                let mut dirs = Vec::new();
                let mut files = Vec::new();
                for &id in &self.visible_order {
                    let idx = id as usize;
                    if file_types[idx] == FTYPE_DIR || (flags[idx] & FLAG_SYMLINK_DIR) != 0 {
                        dirs.push(id);
                    } else {
                        files.push(id);
                    }
                }
                if sort_mode == SortMode::Size {
                    radsort::sort_by_key(&mut files, |&id| {
                        let v = sizes[id as usize];
                        if descending { u64::MAX - v } else { v }
                    });
                } else {
                    radsort::sort_by_key(&mut dirs, |&id| {
                        let k = (mtimes[id as usize] as u64) ^ (1u64 << 63);
                        if descending { u64::MAX - k } else { k }
                    });
                    radsort::sort_by_key(&mut files, |&id| {
                        let k = (mtimes[id as usize] as u64) ^ (1u64 << 63);
                        if descending { u64::MAX - k } else { k }
                    });
                }
                self.visible_order.clear();
                self.visible_order.extend_from_slice(&dirs);
                self.visible_order.extend_from_slice(&files);
            } else if sort_mode == SortMode::Size {
                radsort::sort_by_key(&mut self.visible_order, |&id| {
                    let v = sizes[id as usize];
                    if descending { u64::MAX - v } else { v }
                });
            } else {
                radsort::sort_by_key(&mut self.visible_order, |&id| {
                    let k = (mtimes[id as usize] as u64) ^ (1u64 << 63);
                    if descending { u64::MAX - k } else { k }
                });
            }
            self.sort_micros = t0.elapsed().as_micros() as u64;
            return;
        }

        // Parallel `ipnsort` (`rayon::par_sort_unstable_by`) over compact u32 indices.
        let name_arena = &self.name_arena;
        let name_offsets = &self.name_offsets;
        let name_lengths = &self.name_lengths;
        let file_types = &self.file_types;
        let categories = &self.categories;
        let sizes = &self.sizes;
        let mtimes = &self.mtimes;
        let flags = &self.flags;

        self.visible_order.par_sort_unstable_by(|&a, &b| {
            let ia = a as usize;
            let ib = b as usize;

            if folders_first {
                let da = file_types[ia] == FTYPE_DIR || (flags[ia] & FLAG_SYMLINK_DIR) != 0;
                let db = file_types[ib] == FTYPE_DIR || (flags[ib] & FLAG_SYMLINK_DIR) != 0;
                if da != db {
                    return if da {
                        std::cmp::Ordering::Less
                    } else {
                        std::cmp::Ordering::Greater
                    };
                }
            }

            let ord = match sort_mode {
                SortMode::Name => {
                    let na = &name_arena
                        [name_offsets[ia] as usize..name_offsets[ia] as usize + name_lengths[ia] as usize];
                    let nb = &name_arena
                        [name_offsets[ib] as usize..name_offsets[ib] as usize + name_lengths[ib] as usize];
                    cmp_ascii_ignore_case(na, nb)
                }
                SortMode::Size => sizes[ia].cmp(&sizes[ib]).then_with(|| {
                    let na = &name_arena
                        [name_offsets[ia] as usize..name_offsets[ia] as usize + name_lengths[ia] as usize];
                    let nb = &name_arena
                        [name_offsets[ib] as usize..name_offsets[ib] as usize + name_lengths[ib] as usize];
                    cmp_ascii_ignore_case(na, nb)
                }),
                SortMode::Mtime => mtimes[ia].cmp(&mtimes[ib]).then_with(|| {
                    let na = &name_arena
                        [name_offsets[ia] as usize..name_offsets[ia] as usize + name_lengths[ia] as usize];
                    let nb = &name_arena
                        [name_offsets[ib] as usize..name_offsets[ib] as usize + name_lengths[ib] as usize];
                    cmp_ascii_ignore_case(na, nb)
                }),
                SortMode::Type => categories[ia].cmp(&categories[ib]).then_with(|| {
                    let na = &name_arena
                        [name_offsets[ia] as usize..name_offsets[ia] as usize + name_lengths[ia] as usize];
                    let nb = &name_arena
                        [name_offsets[ib] as usize..name_offsets[ib] as usize + name_lengths[ib] as usize];
                    cmp_ascii_ignore_case(na, nb)
                }),
            };

            if descending {
                ord.reverse()
            } else {
                ord
            }
        });

        self.sort_micros = t0.elapsed().as_micros() as u64;
    }

    /// Packs the visible viewport `[start .. start + count]` into the inactive double-buffer slot
    /// in little-endian Zero-Copy wire format. Returns `(ptr, byte_len, packed_row_count)`.
    pub fn pack_visible_window(&mut self, start: usize, count: usize) -> (*mut u8, usize, usize) {
        let total = self.visible_order.len();
        let actual_start = start.min(total);
        let actual_end = actual_start.saturating_add(count).min(total);
        let rows = actual_end - actual_start;

        let mut string_bytes = 0usize;
        for &id in &self.visible_order[actual_start..actual_end] {
            string_bytes += self.name_lengths[id as usize] as usize;
        }

        let header_and_records = WINDOW_HEADER_SIZE + rows * WINDOW_RECORD_STRIDE;
        let total_bytes = header_and_records + string_bytes;

        self.active_window_slot ^= 1;
        let buf = &mut self.window_bufs[self.active_window_slot];
        buf.clear();
        if buf.capacity() < total_bytes {
            buf.reserve(total_bytes - buf.capacity());
        }

        // Header (16 bytes)
        buf.extend_from_slice(&WINDOW_MAGIC.to_le_bytes());
        buf.extend_from_slice(&(rows as u32).to_le_bytes());
        buf.extend_from_slice(&(total as u32).to_le_bytes());
        buf.extend_from_slice(&(WINDOW_RECORD_STRIDE as u32).to_le_bytes());

        // Records (40 bytes each)
        let mut cur_str_off = header_and_records as u32;
        for &id in &self.visible_order[actual_start..actual_end] {
            let idx = id as usize;
            let name_len = self.name_lengths[idx];
            buf.extend_from_slice(&id.to_le_bytes()); // 0..4
            buf.extend_from_slice(&self.inodes[idx].to_le_bytes()); // 4..12
            buf.extend_from_slice(&self.sizes[idx].to_le_bytes()); // 12..20
            buf.extend_from_slice(&self.mtimes[idx].to_le_bytes()); // 20..28
            buf.extend_from_slice(&cur_str_off.to_le_bytes()); // 28..32
            buf.extend_from_slice(&name_len.to_le_bytes()); // 32..34
            buf.push(self.file_types[idx]); // 34
            buf.push(self.categories[idx]); // 35
            buf.push(self.stat_states[idx]); // 36
            buf.push(self.flags[idx]); // 37
            buf.extend_from_slice(&0u16.to_le_bytes()); // 38..40
            cur_str_off += name_len as u32;
        }

        // Packed UTF-8 string pool
        for &id in &self.visible_order[actual_start..actual_end] {
            let idx = id as usize;
            let off = self.name_offsets[idx] as usize;
            let len = self.name_lengths[idx] as usize;
            buf.extend_from_slice(&self.name_arena[off..off + len]);
        }

        (buf.as_mut_ptr(), buf.len(), rows)
    }

    /// Safe slice variant for copying into a JVM-owned DirectByteBuffer (zero UAF risk).
    pub fn pack_visible_window_slice(&mut self, start: usize, count: usize) -> &[u8] {
        let _ = self.pack_visible_window(start, count);
        &self.window_bufs[self.active_window_slot]
    }
}

#[derive(Clone, Copy)]
struct StatResult {
    id: u32,
    size: u64,
    mtime: i64,
    ino: u64,
    ftype: u8,
    symlink_dir: bool,
    ok: bool,
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn stat_one_linux(
    dfd: rustix::fd::BorrowedFd<'_>,
    name: &std::ffi::CStr,
    id: u32,
    orig_type: u8,
) -> StatResult {
    use rustix::fs::{statat, statx, AtFlags, StatxFlags};

    let mask = StatxFlags::SIZE | StatxFlags::MTIME | StatxFlags::TYPE | StatxFlags::INO;
    match statx(dfd, name, AtFlags::SYMLINK_NOFOLLOW, mask) {
        Ok(st) => {
            let mode_type = (st.stx_mode as u32) & 0o170000;
            let mut ftype = match mode_type {
                0o040000 => FTYPE_DIR,
                0o100000 => FTYPE_FILE,
                0o120000 => FTYPE_SYMLINK,
                _ => orig_type,
            };
            let mut symlink_dir = false;
            if ftype == FTYPE_SYMLINK {
                if let Ok(target) = statx(dfd, name, AtFlags::empty(), StatxFlags::TYPE) {
                    if ((target.stx_mode as u32) & 0o170000) == 0o040000 {
                        symlink_dir = true;
                    }
                }
            } else if ftype == FTYPE_UNKNOWN {
                ftype = FTYPE_OTHER;
            }
            StatResult {
                id,
                size: if ftype == FTYPE_DIR { 0 } else { st.stx_size },
                mtime: st.stx_mtime.tv_sec,
                ino: st.stx_ino,
                ftype,
                symlink_dir,
                ok: true,
            }
        }
        Err(rustix::io::Errno::NOSYS) => {
            // Automatic fallback to fstatat on older Android kernels lacking statx
            match statat(dfd, name, AtFlags::SYMLINK_NOFOLLOW) {
                Ok(st) => {
                    let mode_type = (st.st_mode as u32) & 0o170000;
                    let ftype = match mode_type {
                        0o040000 => FTYPE_DIR,
                        0o100000 => FTYPE_FILE,
                        0o120000 => FTYPE_SYMLINK,
                        _ => orig_type,
                    };
                    let mut symlink_dir = false;
                    if ftype == FTYPE_SYMLINK {
                        if let Ok(target) = statat(dfd, name, AtFlags::empty()) {
                            if ((target.st_mode as u32) & 0o170000) == 0o040000 {
                                symlink_dir = true;
                            }
                        }
                    }
                    StatResult {
                        id,
                        size: if ftype == FTYPE_DIR {
                            0
                        } else {
                            st.st_size as u64
                        },
                        mtime: st.st_mtime as i64,
                        ino: st.st_ino as u64,
                        ftype,
                        symlink_dir,
                        ok: true,
                    }
                }
                Err(_) => StatResult {
                    id,
                    size: 0,
                    mtime: 0,
                    ino: 0,
                    ftype: orig_type,
                    symlink_dir: false,
                    ok: false,
                },
            }
        }
        Err(_) => StatResult {
            id,
            size: 0,
            mtime: 0,
            ino: 0,
            ftype: orig_type,
            symlink_dir: false,
            ok: false,
        },
    }
}

#[inline]
fn cmp_ascii_ignore_case(a: &[u8], b: &[u8]) -> std::cmp::Ordering {
    let min_len = a.len().min(b.len());
    for i in 0..min_len {
        let ca = a[i].to_ascii_lowercase();
        let cb = b[i].to_ascii_lowercase();
        if ca != cb {
            return ca.cmp(&cb);
        }
    }
    a.len().cmp(&b.len())
}

/// Zero-allocation fast extension classifier operating directly on raw filename bytes.
#[inline]
pub fn classify_category(name: &[u8], ftype: u8) -> u8 {
    if ftype == FTYPE_DIR {
        return CAT_DIR;
    }
    let Some(dot_pos) = name.iter().rposition(|&b| b == b'.') else {
        return CAT_BINARY;
    };
    let ext = &name[dot_pos + 1..];
    if ext.is_empty() || ext.len() > 8 {
        return CAT_BINARY;
    }
    let mut lower = [0u8; 8];
    for (i, &b) in ext.iter().enumerate() {
        lower[i] = b.to_ascii_lowercase();
    }
    match &lower[..ext.len()] {
        b"jpg" | b"jpeg" | b"png" | b"webp" | b"gif" | b"bmp" | b"ico" | b"heic" | b"heif"
        | b"avif" | b"dng" | b"jxl" | b"tif" | b"tiff" => CAT_IMAGE,

        b"pdf" => CAT_PDF,

        b"xlsx" | b"xlsm" | b"xlsb" | b"xls" | b"ods" | b"csv" | b"tsv" => CAT_SHEET,

        b"docx" => CAT_WORD,

        b"pptx" | b"ppsx" => CAT_SLIDE,

        b"txt" | b"log" | b"json" | b"jsonl" | b"xml" | b"yaml" | b"yml"
        | b"toml" | b"ini" | b"cfg" | b"conf" | b"md" | b"rs" | b"kt" | b"kts" | b"java"
        | b"c" | b"h" | b"cpp" | b"hpp" | b"cc" | b"py" | b"js" | b"ts" | b"tsx" | b"jsx"
        | b"html" | b"htm" | b"css" | b"scss" | b"sh" | b"bash" | b"zsh" | b"sql" | b"go"
        | b"swift" | b"dart" | b"gradle" | b"pro" | b"prop" | b"env" | b"gitignore" | b"svg" => {
            CAT_TEXT
        }

        b"mp4" | b"mkv" | b"webm" | b"avi" | b"mov" | b"m4v" | b"3gp" | b"flv" | b"m2ts" => {
            CAT_VIDEO
        }

        b"mp3" | b"flac" | b"wav" | b"ogg" | b"opus" | b"m4a" | b"aac" | b"wma" => CAT_AUDIO,

        b"zip" | b"tar" | b"gz" | b"tgz" | b"xz" | b"bz2" | b"7z" | b"rar" | b"zst" | b"lz4" => {
            CAT_ARCHIVE
        }

        b"apk" | b"apks" | b"xapk" | b"aab" => CAT_APK,

        _ => CAT_BINARY,
    }
}
