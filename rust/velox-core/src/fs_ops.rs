//! Direct POSIX filesystem operations: `statvfs`, zero-copy `copy_file_range`, recursive delete,
//! mkdir, rename, move, and file inspection.

use crate::pool::pread_exact_or_eof;
use std::fs::{self, File};
use std::io;
use std::path::Path;

#[derive(Debug, Clone, Copy)]
pub struct StorageSpace {
    pub total_bytes: u64,
    pub available_bytes: u64,
    pub free_bytes: u64,
}

#[derive(Debug, Clone)]
pub struct FileDetails {
    pub path: String,
    pub size: u64,
    pub mtime: i64,
    pub inode: u64,
    pub is_dir: bool,
    pub is_symlink: bool,
    pub mode: u32,
    pub is_binary: bool,
    pub quick_hash_hex: String,
}

/// Queries storage capacity & available bytes via `rustix::fs::statvfs` on Android/Linux.
pub fn storage_space(path: &str) -> io::Result<StorageSpace> {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        let st = rustix::fs::statvfs(path)
            .map_err(|e| io::Error::from_raw_os_error(e.raw_os_error()))?;
        let frsize = if st.f_frsize > 0 {
            st.f_frsize as u64
        } else {
            st.f_bsize as u64
        };
        Ok(StorageSpace {
            total_bytes: (st.f_blocks as u64).saturating_mul(frsize),
            available_bytes: (st.f_bavail as u64).saturating_mul(frsize),
            free_bytes: (st.f_bfree as u64).saturating_mul(frsize),
        })
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    {
        let _ = path;
        Ok(StorageSpace {
            total_bytes: 0,
            available_bytes: 0,
            free_bytes: 0,
        })
    }
}

pub fn create_dir(path: &str) -> io::Result<()> {
    fs::create_dir_all(path)
}

pub fn rename_entry(from: &str, to: &str) -> io::Result<()> {
    fs::rename(from, to)
}

pub fn delete_entry(path: &str) -> io::Result<()> {
    let meta = fs::symlink_metadata(path)?;
    if meta.is_dir() && !meta.file_type().is_symlink() {
        fs::remove_dir_all(path)
    } else {
        fs::remove_file(path)
    }
}

/// Canonicalizes a path even when its leaf (or trailing components) does not yet exist on disk.
fn canonicalize_best_effort(path: &Path) -> Option<std::path::PathBuf> {
    if let Ok(c) = fs::canonicalize(path) {
        return Some(c);
    }
    let mut suffix: Vec<std::ffi::OsString> = Vec::new();
    let mut cur = path;
    while let Some(name) = cur.file_name() {
        suffix.push(name.to_os_string());
        let Some(parent) = cur.parent() else {
            break;
        };
        if parent.as_os_str().is_empty() {
            break;
        }
        if let Ok(mut base) = fs::canonicalize(parent) {
            for comp in suffix.into_iter().rev() {
                base.push(comp);
            }
            return Some(base);
        }
        cur = parent;
    }
    None
}

/// Returns `true` if `dst` is the same path as `src` or a descendant inside `src`.
fn is_same_or_descendant(src: &Path, dst: &Path) -> bool {
    let (Some(c_src), Some(c_dst)) = (
        canonicalize_best_effort(src),
        canonicalize_best_effort(dst),
    ) else {
        return false;
    };
    c_dst == c_src || c_dst.starts_with(&c_src)
}

/// Copies a file or directory recursively. On Linux/Android uses kernel `copy_file_range`
/// for zero-copy same-filesystem transfers, with automatic fallback to buffered copy.
pub fn copy_entry(src: &str, dst: &str) -> io::Result<u64> {
    let src_path = Path::new(src);
    let dst_path = Path::new(dst);
    if is_same_or_descendant(src_path, dst_path) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Destination cannot be the same as or inside the source",
        ));
    }
    let meta = fs::symlink_metadata(src_path)?;
    if meta.file_type().is_symlink() {
        #[cfg(unix)]
        {
            let target = fs::read_link(src_path)?;
            let _ = fs::remove_file(dst_path);
            std::os::unix::fs::symlink(target, dst_path)?;
            return Ok(0);
        }
        #[cfg(not(unix))]
        {
            return Ok(0);
        }
    }
    if meta.is_dir() {
        fs::create_dir_all(dst_path)?;
        let mut total = 0u64;
        for item in fs::read_dir(src_path)? {
            let item = item?;
            let child_src = item.path();
            let child_dst = dst_path.join(item.file_name());
            total += copy_entry(
                &child_src.to_string_lossy(),
                &child_dst.to_string_lossy(),
            )?;
        }
        Ok(total)
    } else {
        copy_single_file(src_path, dst_path)
    }
}

pub fn move_entry(src: &str, dst: &str) -> io::Result<()> {
    let src_path = Path::new(src);
    let dst_path = Path::new(dst);
    if let (Some(c_src), Some(c_dst)) = (
        canonicalize_best_effort(src_path),
        canonicalize_best_effort(dst_path),
    ) {
        if c_src == c_dst {
            return Ok(());
        }
        if c_dst.starts_with(&c_src) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Cannot move directory into itself",
            ));
        }
    }
    match fs::rename(src, dst) {
        Ok(()) => Ok(()),
        Err(e) => {
            #[cfg(unix)]
            let is_exdev = e.raw_os_error() == Some(libc::EXDEV);
            #[cfg(not(unix))]
            let is_exdev = e.kind() == io::ErrorKind::CrossesDevices;
            if is_exdev {
                copy_entry(src, dst)?;
                delete_entry(src)
            } else {
                Err(e)
            }
        }
    }
}

fn copy_single_file(src: &Path, dst: &Path) -> io::Result<u64> {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        let in_file = File::open(src)?;
        let out_file = File::create(dst)?;
        let len = in_file.metadata()?.len();
        let mut copied = 0u64;

        // Try kernel zero-copy `copy_file_range` first
        while copied < len {
            let chunk = ((len - copied) as usize).min(64 * 1024 * 1024);
            match rustix::fs::copy_file_range(&in_file, None, &out_file, None, chunk) {
                Ok(0) => break,
                Ok(n) => copied += n as u64,
                Err(_) => {
                    // Fallback to standard userspace copy if EXDEV/ENOSYS/EOPNOTSUPP
                    drop(in_file);
                    drop(out_file);
                    return fs::copy(src, dst);
                }
            }
        }
        Ok(copied)
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    {
        fs::copy(src, dst)
    }
}

/// Computes fast file metadata + FNV-1a 64-bit sampled fingerprint via `pread64` + binary detection.
pub fn inspect_file(path: &str) -> io::Result<FileDetails> {
    let meta = fs::symlink_metadata(path)?;
    let is_symlink = meta.file_type().is_symlink();
    let is_dir = if is_symlink {
        fs::metadata(path).map(|m| m.is_dir()).unwrap_or(false)
    } else {
        meta.is_dir()
    };

    let mtime = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    #[cfg(unix)]
    let (inode, mode) = {
        use std::os::unix::fs::MetadataExt;
        (meta.ino(), meta.mode())
    };
    #[cfg(not(unix))]
    let (inode, mode) = (0u64, 0u32);

    let size = if is_dir { 0 } else { meta.len() };
    let mut is_binary = false;
    let mut hash: u64 = 0xcbf29ce484222325;

    if !is_dir {
        if let Ok(file) = File::open(path) {
            let mut head = vec![0u8; 8192];
            if let Ok(n) = pread_exact_or_eof(&file, 0, &mut head) {
                is_binary = crate::simd::is_likely_binary(&head[..n]);
                for &b in &head[..n] {
                    hash ^= b as u64;
                    hash = hash.wrapping_mul(0x100000001b3);
                }
            }
            if size > 8192 {
                let mut tail = vec![0u8; 4096];
                let tail_off = size.saturating_sub(4096);
                if let Ok(n) = pread_exact_or_eof(&file, tail_off, &mut tail) {
                    for &b in &tail[..n] {
                        hash ^= b as u64;
                        hash = hash.wrapping_mul(0x100000001b3);
                    }
                }
            }
        }
    }

    Ok(FileDetails {
        path: path.to_string(),
        size,
        mtime,
        inode,
        is_dir,
        is_symlink,
        mode,
        is_binary,
        quick_hash_hex: format!("{hash:016x}"),
    })
}

/// Checks if `/data/media/0` is directly readable (e.g., on rooted devices or permissive setups).
pub fn is_data_media_accessible() -> bool {
    Path::new("/data/media/0").read_dir().is_ok()
}

/// Computes fast sampled FNV-1a 64-bit fingerprint using stack buffers via `pread64`.
fn quick_fingerprint(path: &str, size: u64) -> Option<u64> {
    let file = File::open(path).ok()?;
    let mut hash: u64 = 0xcbf29ce484222325;
    let mut head = [0u8; 8192];
    if let Ok(n) = pread_exact_or_eof(&file, 0, &mut head) {
        for &b in &head[..n] {
            hash ^= b as u64;
            hash = hash.wrapping_mul(0x100000001b3);
        }
    }
    if size > 8192 {
        let mut tail = [0u8; 4096];
        let tail_off = size.saturating_sub(4096);
        if let Ok(n) = pread_exact_or_eof(&file, tail_off, &mut tail) {
            for &b in &tail[..n] {
                hash ^= b as u64;
                hash = hash.wrapping_mul(0x100000001b3);
            }
        }
    }
    Some(hash)
}

/// Computes SHA-256 digest of a file directly without SHA-1 or hex string formatting overhead.
pub fn compute_sha256_only(path: &str) -> io::Result<[u8; 32]> {
    use sha2::{Digest as _, Sha256};
    use std::io::Read;

    let mut f = File::open(path)?;
    let mut sha256 = Sha256::new();
    let mut buf = vec![0u8; 128 * 1024];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        sha256.update(&buf[..n]);
    }
    Ok(sha256.finalize().into())
}

/// Computes streaming SHA-1 and SHA-256 hex digests of a file in a single sequential pass.
pub fn compute_file_hashes(path: &str) -> io::Result<(String, String)> {
    use sha1::{Digest as _, Sha1};
    use sha2::Sha256;
    use std::io::Read;

    let mut f = File::open(path)?;
    let mut sha1 = Sha1::new();
    let mut sha256 = Sha256::new();
    let mut buf = vec![0u8; 128 * 1024];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        sha1.update(&buf[..n]);
        sha256.update(&buf[..n]);
    }
    let h1 = sha1.finalize();
    let h2 = sha256.finalize();
    let mut s1 = String::with_capacity(40);
    for b in h1 {
        use std::fmt::Write;
        let _ = write!(&mut s1, "{b:02x}");
    }
    let mut s2 = String::with_capacity(64);
    for b in h2 {
        use std::fmt::Write;
        let _ = write!(&mut s2, "{b:02x}");
    }
    Ok((s1, s2))
}

/// Conflict modes for `copy_entry_safe`: 0 = overwrite, 1 = auto-rename `name (1).ext`, 2 = skip.
pub fn resolve_conflict_path(dst: &Path, conflict_mode: u8) -> Option<std::path::PathBuf> {
    if !dst.exists() || conflict_mode == 0 {
        return Some(dst.to_path_buf());
    }
    if conflict_mode == 2 {
        return None;
    }
    let parent = dst.parent().unwrap_or_else(|| Path::new(""));
    let stem = dst.file_stem().and_then(|s| s.to_str()).unwrap_or("file");
    let ext = dst.extension().and_then(|s| s.to_str());
    for i in 1..=9999u32 {
        let candidate_name = match ext {
            Some(e) if !e.is_empty() => format!("{stem} ({i}).{e}"),
            _ => format!("{stem} ({i})"),
        };
        let cand = parent.join(candidate_name);
        if !cand.exists() {
            return Some(cand);
        }
    }
    None
}

/// Copies a file or directory with conflict resolution and atomic cancel/progress tracking.
pub fn copy_entry_with_progress(
    src: &str,
    dst: &str,
    conflict_mode: u8,
    cancel: &std::sync::atomic::AtomicBool,
    bytes_done: &std::sync::atomic::AtomicU64,
) -> io::Result<u64> {
    copy_entry_with_progress_full(src, dst, conflict_mode, cancel, bytes_done, None)
}

/// Copies a file or directory with conflict resolution and atomic cancel/byte/file progress tracking.
pub fn copy_entry_with_progress_full(
    src: &str,
    dst: &str,
    conflict_mode: u8,
    cancel: &std::sync::atomic::AtomicBool,
    bytes_done: &std::sync::atomic::AtomicU64,
    files_done: Option<&std::sync::atomic::AtomicU64>,
) -> io::Result<u64> {
    use std::sync::atomic::Ordering;
    if cancel.load(Ordering::Acquire) {
        return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
    }
    let src_path = Path::new(src);
    if is_same_or_descendant(src_path, Path::new(dst)) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Destination cannot be the same as or inside the source",
        ));
    }
    let Some(target_dst) = resolve_conflict_path(Path::new(dst), conflict_mode) else {
        return Err(io::Error::new(io::ErrorKind::AlreadyExists, "Skipped"));
    };
    let meta = fs::symlink_metadata(src_path)?;
    if meta.file_type().is_symlink() {
        #[cfg(unix)]
        {
            let target = fs::read_link(src_path)?;
            let _ = fs::remove_file(&target_dst);
            std::os::unix::fs::symlink(target, &target_dst)?;
            if let Some(fd) = files_done {
                fd.fetch_add(1, Ordering::Relaxed);
            }
            return Ok(0);
        }
        #[cfg(not(unix))]
        {
            return Ok(0);
        }
    }
    if meta.is_dir() {
        fs::create_dir_all(&target_dst)?;
        let mut total = 0u64;
        for item in fs::read_dir(src_path)? {
            if cancel.load(Ordering::Acquire) {
                return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
            }
            let item = item?;
            let child_src = item.path();
            let child_dst = target_dst.join(item.file_name());
            match copy_entry_with_progress_full(
                &child_src.to_string_lossy(),
                &child_dst.to_string_lossy(),
                conflict_mode,
                cancel,
                bytes_done,
                files_done,
            ) {
                Ok(n) => total += n,
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
                Err(e) => return Err(e),
            }
        }
        Ok(total)
    } else {
        #[allow(unused_mut)]
        let mut in_f = File::open(src_path)?;
        #[allow(unused_mut)]
        let mut out_f = File::create(&target_dst)?;
        let mut copied = 0u64;

        #[cfg(any(target_os = "android", target_os = "linux"))]
        let mut cfr_ok = true;
        #[cfg(any(target_os = "android", target_os = "linux"))]
        {
            let file_len = meta.len();
            while copied < file_len && cfr_ok {
                if cancel.load(Ordering::Acquire) {
                    let _ = fs::remove_file(&target_dst);
                    return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                }
                let chunk = ((file_len - copied) as usize).min(4 * 1024 * 1024);
                match rustix::fs::copy_file_range(&in_f, None, &out_f, None, chunk) {
                    Ok(0) => {
                        if let Some(fd) = files_done {
                            fd.fetch_add(1, Ordering::Relaxed);
                        }
                        return Ok(copied);
                    }
                    Ok(n) => {
                        copied += n as u64;
                        bytes_done.fetch_add(n as u64, Ordering::Relaxed);
                    }
                    Err(_) => {
                        cfr_ok = false;
                        if copied > 0 {
                            use std::io::{Seek, SeekFrom};
                            in_f.seek(SeekFrom::Start(copied))?;
                            out_f.seek(SeekFrom::Start(copied))?;
                        }
                    }
                }
            }
            if cfr_ok {
                if let Some(fd) = files_done {
                    fd.fetch_add(1, Ordering::Relaxed);
                }
                return Ok(copied);
            }
        }

        let mut buf = vec![0u8; 256 * 1024];
        loop {
            if cancel.load(Ordering::Acquire) {
                let _ = fs::remove_file(&target_dst);
                return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
            }
            let n = io::Read::read(&mut in_f, &mut buf)?;
            if n == 0 {
                break;
            }
            io::Write::write_all(&mut out_f, &buf[..n])?;
            copied += n as u64;
            bytes_done.fetch_add(n as u64, Ordering::Relaxed);
        }
        if let Some(fd) = files_done {
            fd.fetch_add(1, Ordering::Relaxed);
        }
        Ok(copied)
    }
}

/// Fast recursive byte & file counter used to estimate transfer/compression ETA before execution.
pub fn measure_paths_recursive(
    paths: &[String],
    cancel: &std::sync::atomic::AtomicBool,
) -> (u64, u64) {
    use std::sync::atomic::Ordering;
    let mut total_files = 0u64;
    let mut total_bytes = 0u64;
    let mut stack: Vec<std::path::PathBuf> = Vec::with_capacity(paths.len());
    for p in paths {
        stack.push(std::path::PathBuf::from(p));
    }
    let mut visited = 0usize;
    const MAX_MEASURE: usize = 250_000;

    #[cfg(any(target_os = "android", target_os = "linux"))]
    let mut raw_buf: Vec<std::mem::MaybeUninit<u8>> =
        vec![std::mem::MaybeUninit::uninit(); 32 * 1024];

    while let Some(path) = stack.pop() {
        if cancel.load(Ordering::Acquire) || visited > MAX_MEASURE {
            break;
        }
        let Ok(meta) = fs::symlink_metadata(&path) else {
            continue;
        };
        if meta.file_type().is_symlink() {
            continue;
        }
        if !meta.is_dir() {
            total_files += 1;
            total_bytes = total_bytes.saturating_add(meta.len());
            visited += 1;
            continue;
        }

        #[cfg(any(target_os = "android", target_os = "linux"))]
        {
            use rustix::fd::AsFd;
            use rustix::fs::{open, statat, AtFlags, FileType, Mode, OFlags, RawDir};
            let Ok(fd) = open(
                &path,
                OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
                Mode::empty(),
            ) else {
                continue;
            };
            let dir_str = path.to_string_lossy();
            let dir_base = dir_str.trim_end_matches('/');
            let mut stat_targets: Vec<(std::ffi::CString, String, bool)> = Vec::new();
            {
                let mut raw_dir = RawDir::new(fd.as_fd(), &mut raw_buf);
                while let Some(entry_res) = raw_dir.next() {
                    visited += 1;
                    if visited > MAX_MEASURE || cancel.load(Ordering::Acquire) {
                        break;
                    }
                    let Ok(entry) = entry_res else { break };
                    let nb = entry.file_name().to_bytes();
                    if nb.is_empty() || nb == b"." || nb == b".." {
                        continue;
                    }
                    let ft = entry.file_type();
                    if ft == FileType::Symlink {
                        continue;
                    }
                    let name_str = String::from_utf8_lossy(nb);
                    let p_str = format!("{dir_base}/{name_str}");
                    if ft == FileType::Directory {
                        stack.push(std::path::PathBuf::from(p_str));
                    } else if ft == FileType::RegularFile || ft == FileType::Unknown {
                        if let Ok(c_owned) = std::ffi::CString::new(nb) {
                            stat_targets.push((c_owned, p_str, ft == FileType::Unknown));
                        }
                    }
                }
            }
            let dfd = fd.as_fd();
            for (c_name, p_str, is_unknown) in stat_targets {
                if let Ok(st) = statat(dfd, c_name.as_c_str(), AtFlags::SYMLINK_NOFOLLOW) {
                    if is_unknown {
                        let m = (st.st_mode as u32) & 0o170000;
                        if m == 0o040000 {
                            stack.push(std::path::PathBuf::from(p_str));
                            continue;
                        } else if m != 0o100000 {
                            continue;
                        }
                    }
                    total_files += 1;
                    total_bytes = total_bytes.saturating_add(st.st_size as u64);
                }
            }
        }
        #[cfg(not(any(target_os = "android", target_os = "linux")))]
        {
            let Ok(rd) = fs::read_dir(&path) else {
                continue;
            };
            for item in rd.flatten() {
                visited += 1;
                if visited > MAX_MEASURE || cancel.load(Ordering::Acquire) {
                    break;
                }
                let Ok(ft) = item.file_type() else { continue };
                if ft.is_symlink() {
                    continue;
                }
                if ft.is_dir() {
                    stack.push(item.path());
                } else if ft.is_file() {
                    total_files += 1;
                    total_bytes =
                        total_bytes.saturating_add(item.metadata().map(|m| m.len()).unwrap_or(0));
                }
            }
        }
    }
    (total_files, total_bytes)
}

#[derive(Debug, Clone)]
pub struct StorageAnalysisReport {
    pub total_files: u64,
    pub total_dirs: u64,
    pub total_bytes: u64,
    /// Top immediate subfolders sorted descending by recursive size: `(bytes, path)`.
    pub top_folders: Vec<(u64, String)>,
    /// Largest individual files sorted descending: `(bytes, path)`.
    pub largest_files: Vec<(u64, String)>,
    /// Exact duplicate file groups (same size + same SHA-256): `(file_size, paths)`.
    pub duplicate_groups: Vec<(u64, Vec<String>)>,
    /// Empty subdirectories found under `root` (excluding `root` itself and `.velox_trash`).
    pub empty_dirs: Vec<String>,
    /// APK installer packages sorted descending by size: `(bytes, path)`.
    pub orphan_apks: Vec<(u64, String)>,
}

/// Fast storage analyzer & duplicate finder powered by Rust:
/// 1. Walks `root` recursively calculating folder sizes, largest files, empty directories & APKs.
/// 2. Groups files >= 64 KB by exact size -> sampled FNV-1a `pread64` -> full SHA-256 to find exact duplicates.
pub fn analyze_storage(root: &str, top_limit: usize) -> io::Result<StorageAnalysisReport> {
    use std::cmp::Reverse;
    use std::collections::{BinaryHeap, HashMap};
    use std::sync::atomic::{AtomicUsize, Ordering};

    const MAX_SCAN: usize = 150_000;
    const MAX_EMPTY_DIRS: usize = 300;

    #[derive(Default)]
    struct PartialAnalysis {
        total_files: u64,
        total_dirs: u64,
        total_bytes: u64,
        top_folders_map: HashMap<String, u64>,
        largest_heap: BinaryHeap<Reverse<(u64, String)>>,
        by_size: HashMap<u64, Vec<String>>,
        empty_dirs: Vec<String>,
        orphan_apks: Vec<(u64, String)>,
    }

    let walk_analyze_subtree = |initial: Vec<(std::path::PathBuf, Option<String>)>,
                                visited: &AtomicUsize|
     -> PartialAnalysis {
        let mut part = PartialAnalysis {
            largest_heap: BinaryHeap::with_capacity(top_limit + 1),
            ..Default::default()
        };
        let mut stack = initial;

        #[cfg(any(target_os = "android", target_os = "linux"))]
        let mut raw_buf: Vec<std::mem::MaybeUninit<u8>> =
            vec![std::mem::MaybeUninit::uninit(); 64 * 1024];

        while let Some((dir, top_bucket)) = stack.pop() {
            if visited.load(Ordering::Relaxed) > MAX_SCAN {
                break;
            }
            let mut dir_has_children = false;

            #[cfg(any(target_os = "android", target_os = "linux"))]
            {
                use rustix::fd::AsFd;
                use rustix::fs::{open, statat, AtFlags, FileType, Mode, OFlags, RawDir};
                let Ok(fd) = open(
                    &dir,
                    OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
                    Mode::empty(),
                ) else {
                    continue;
                };
                let dir_str = dir.to_string_lossy();
                let dir_base = dir_str.trim_end_matches('/');
                let mut stat_targets: Vec<(std::ffi::CString, String, bool, bool)> = Vec::new();
                {
                    let mut raw_dir = RawDir::new(fd.as_fd(), &mut raw_buf);
                    while let Some(entry_res) = raw_dir.next() {
                        if visited.fetch_add(1, Ordering::Relaxed) > MAX_SCAN {
                            break;
                        }
                        let Ok(entry) = entry_res else { break };
                        let name_c = entry.file_name();
                        let name_bytes = name_c.to_bytes();
                        if name_bytes.is_empty() || name_bytes == b"." || name_bytes == b".." {
                            continue;
                        }
                        dir_has_children = true;
                        if name_bytes == b".velox_trash" {
                            continue;
                        }
                        let ft = entry.file_type();
                        if ft == FileType::Symlink {
                            continue;
                        }
                        let name_str = String::from_utf8_lossy(name_bytes);
                        let mut p_str = String::with_capacity(dir_base.len() + 1 + name_str.len());
                        p_str.push_str(dir_base);
                        p_str.push('/');
                        p_str.push_str(&name_str);

                        if ft == FileType::Directory {
                            part.total_dirs += 1;
                            let bucket = top_bucket.clone().unwrap_or_else(|| p_str.clone());
                            stack.push((std::path::PathBuf::from(p_str), Some(bucket)));
                        } else if ft == FileType::RegularFile || ft == FileType::Unknown {
                            let is_apk =
                                crate::soa::classify_category(name_bytes, crate::soa::FTYPE_FILE)
                                    == crate::soa::CAT_APK;
                            if let Ok(c_owned) = std::ffi::CString::new(name_bytes) {
                                stat_targets.push((c_owned, p_str, ft == FileType::Unknown, is_apk));
                            }
                        }
                    }
                }

                let dfd = fd.as_fd();
                let stat_one = |idx: usize| -> (bool, bool, u64) {
                    let (ref c_name, _, is_unknown, _) = stat_targets[idx];
                    match statat(dfd, c_name.as_c_str(), AtFlags::SYMLINK_NOFOLLOW) {
                        Ok(st) => {
                            if is_unknown {
                                let m = (st.st_mode as u32) & 0o170000;
                                (m == 0o040000, m == 0o100000, st.st_size as u64)
                            } else {
                                (false, true, st.st_size as u64)
                            }
                        }
                        Err(_) => (false, !is_unknown, 0),
                    }
                };

                let results: Vec<(bool, bool, u64)> = if stat_targets.len() > 64 {
                    crate::pool::UFS_IO_POOL.scope_batch(stat_targets.len(), stat_one)
                } else {
                    (0..stat_targets.len()).map(stat_one).collect()
                };

                for ((_, p_str, _, is_apk), (is_dir, is_file, sz)) in
                    stat_targets.into_iter().zip(results.into_iter())
                {
                    if is_dir {
                        part.total_dirs += 1;
                        let bucket = top_bucket.clone().unwrap_or_else(|| p_str.clone());
                        stack.push((std::path::PathBuf::from(p_str), Some(bucket)));
                    } else if is_file {
                        part.total_files += 1;
                        part.total_bytes = part.total_bytes.saturating_add(sz);
                        if let Some(ref b) = top_bucket {
                            *part.top_folders_map.entry(b.clone()).or_insert(0) += sz;
                        }
                        if is_apk {
                            part.orphan_apks.push((sz, p_str.clone()));
                        }
                        if sz > 0 {
                            if part.largest_heap.len() < top_limit {
                                part.largest_heap.push(Reverse((sz, p_str.clone())));
                            } else if let Some(Reverse((min_sz, _))) = part.largest_heap.peek() {
                                if sz > *min_sz {
                                    part.largest_heap.pop();
                                    part.largest_heap.push(Reverse((sz, p_str.clone())));
                                }
                            }
                        }
                        if sz >= 64 * 1024 {
                            part.by_size.entry(sz).or_default().push(p_str);
                        }
                    }
                }
            }
            #[cfg(not(any(target_os = "android", target_os = "linux")))]
            {
                let Ok(rd) = fs::read_dir(&dir) else {
                    continue;
                };
                for item in rd.flatten() {
                    if visited.fetch_add(1, Ordering::Relaxed) > MAX_SCAN {
                        break;
                    }
                    dir_has_children = true;
                    let fname = item.file_name();
                    if fname == ".velox_trash" {
                        continue;
                    }
                    let Ok(ft) = item.file_type() else { continue };
                    if ft.is_symlink() {
                        continue;
                    }
                    let p = item.path();
                    let p_str = p.to_string_lossy().into_owned();
                    if ft.is_dir() {
                        part.total_dirs += 1;
                        let bucket = top_bucket.clone().unwrap_or_else(|| p_str.clone());
                        stack.push((p, Some(bucket)));
                    } else if ft.is_file() {
                        let sz = item.metadata().map(|m| m.len()).unwrap_or(0);
                        part.total_files += 1;
                        part.total_bytes = part.total_bytes.saturating_add(sz);
                        if let Some(ref b) = top_bucket {
                            *part.top_folders_map.entry(b.clone()).or_insert(0) += sz;
                        }
                        let nb = fname.to_string_lossy();
                        if crate::soa::classify_category(nb.as_bytes(), crate::soa::FTYPE_FILE)
                            == crate::soa::CAT_APK
                        {
                            part.orphan_apks.push((sz, p_str.clone()));
                        }
                        if sz > 0 {
                            if part.largest_heap.len() < top_limit {
                                part.largest_heap.push(Reverse((sz, p_str.clone())));
                            } else if let Some(Reverse((min_sz, _))) = part.largest_heap.peek() {
                                if sz > *min_sz {
                                    part.largest_heap.pop();
                                    part.largest_heap.push(Reverse((sz, p_str.clone())));
                                }
                            }
                        }
                        if sz >= 64 * 1024 {
                            part.by_size.entry(sz).or_default().push(p_str);
                        }
                    }
                }
            }

            if !dir_has_children && top_bucket.is_some() && part.empty_dirs.len() < MAX_EMPTY_DIRS {
                part.empty_dirs.push(dir.to_string_lossy().into_owned());
            }
        }
        part
    };

    // Split root's immediate children so every top-level subtree (DCIM, Download, Android, Documents...)
    // scans concurrently across all 6 UFS worker threads!
    let root_path = Path::new(root);
    let visited = AtomicUsize::new(0);
    let mut top_subdirs: Vec<(std::path::PathBuf, Option<String>)> = Vec::new();
    let mut total_files = 0u64;
    let mut total_dirs = 0u64;
    let mut total_bytes = 0u64;
    let mut top_folders_map: HashMap<String, u64> = HashMap::new();
    let mut largest_heap: BinaryHeap<Reverse<(u64, String)>> =
        BinaryHeap::with_capacity(top_limit + 1);
    let mut by_size: HashMap<u64, Vec<String>> = HashMap::new();
    let mut empty_dirs: Vec<String> = Vec::new();
    let mut orphan_apks: Vec<(u64, String)> = Vec::new();

    if let Ok(rd) = fs::read_dir(root_path) {
        for item in rd.flatten() {
            visited.fetch_add(1, Ordering::Relaxed);
            let fname = item.file_name();
            if fname == ".velox_trash" {
                continue;
            }
            let Ok(ft) = item.file_type() else { continue };
            if ft.is_symlink() {
                continue;
            }
            let p = item.path();
            let p_str = p.to_string_lossy().into_owned();
            if ft.is_dir() {
                total_dirs += 1;
                top_subdirs.push((p, Some(p_str)));
            } else if ft.is_file() {
                let sz = item.metadata().map(|m| m.len()).unwrap_or(0);
                total_files += 1;
                total_bytes = total_bytes.saturating_add(sz);
                let nb = fname.to_string_lossy();
                if crate::soa::classify_category(nb.as_bytes(), crate::soa::FTYPE_FILE)
                    == crate::soa::CAT_APK
                {
                    orphan_apks.push((sz, p_str.clone()));
                }
                if sz > 0 {
                    if largest_heap.len() < top_limit {
                        largest_heap.push(Reverse((sz, p_str.clone())));
                    } else if let Some(Reverse((min_sz, _))) = largest_heap.peek() {
                        if sz > *min_sz {
                            largest_heap.pop();
                            largest_heap.push(Reverse((sz, p_str.clone())));
                        }
                    }
                }
                if sz >= 64 * 1024 {
                    by_size.entry(sz).or_default().push(p_str);
                }
            }
        }
    }

    let partials = if top_subdirs.len() > 1 {
        crate::pool::UFS_IO_POOL.scope_batch(top_subdirs.len(), |idx| {
            walk_analyze_subtree(vec![top_subdirs[idx].clone()], &visited)
        })
    } else if !top_subdirs.is_empty() {
        vec![walk_analyze_subtree(top_subdirs, &visited)]
    } else {
        Vec::new()
    };

    for part in partials {
        total_files += part.total_files;
        total_dirs += part.total_dirs;
        total_bytes = total_bytes.saturating_add(part.total_bytes);
        for (k, v) in part.top_folders_map {
            *top_folders_map.entry(k).or_insert(0) += v;
        }
        for Reverse((sz, p)) in part.largest_heap {
            if largest_heap.len() < top_limit {
                largest_heap.push(Reverse((sz, p)));
            } else if let Some(Reverse((min_sz, _))) = largest_heap.peek() {
                if sz > *min_sz {
                    largest_heap.pop();
                    largest_heap.push(Reverse((sz, p)));
                }
            }
        }
        for (sz, paths) in part.by_size {
            by_size.entry(sz).or_default().extend(paths);
        }
        for ed in part.empty_dirs {
            if empty_dirs.len() < MAX_EMPTY_DIRS {
                empty_dirs.push(ed);
            }
        }
        orphan_apks.extend(part.orphan_apks);
    }

    let mut top_folders: Vec<(u64, String)> = top_folders_map
        .into_iter()
        .map(|(p, sz)| (sz, p))
        .collect();
    top_folders.sort_unstable_by(|a, b| b.0.cmp(&a.0));
    top_folders.truncate(top_limit);

    let mut largest_files: Vec<(u64, String)> = largest_heap.into_iter().map(|r| r.0).collect();
    largest_files.sort_unstable_by(|a, b| b.0.cmp(&a.0));

    orphan_apks.sort_unstable_by(|a, b| b.0.cmp(&a.0));
    orphan_apks.truncate((top_limit * 2).max(50));

    empty_dirs.sort_unstable();

    // Stage 2: Parallel exact duplicate detection across UFS_IO_POOL (size -> sampled pread64 -> SHA-256)
    let size_candidates: Vec<(u64, String)> = by_size
        .into_iter()
        .filter(|(_, paths)| paths.len() >= 2)
        .flat_map(|(sz, paths)| paths.into_iter().map(move |p| (sz, p)))
        .collect();

    let quick_results = crate::pool::UFS_IO_POOL.scope_batch(size_candidates.len(), |i| {
        let (sz, ref p) = size_candidates[i];
        quick_fingerprint(p, sz).map(|qh| (sz, qh, p.clone()))
    });

    let mut by_quick: HashMap<(u64, u64), Vec<String>> = HashMap::new();
    for res in quick_results.into_iter().flatten() {
        by_quick.entry((res.0, res.1)).or_default().push(res.2);
    }

    let sha_candidates: Vec<(u64, String)> = by_quick
        .into_iter()
        .filter(|(_, paths)| paths.len() >= 2)
        .flat_map(|((sz, _), paths)| paths.into_iter().map(move |p| (sz, p)))
        .collect();

    let sha_results = crate::pool::UFS_IO_POOL.scope_batch(sha_candidates.len(), |i| {
        let (sz, ref p) = sha_candidates[i];
        compute_sha256_only(p).ok().map(|digest| (sz, digest, p.clone()))
    });

    let mut by_sha: HashMap<(u64, [u8; 32]), Vec<String>> = HashMap::new();
    for res in sha_results.into_iter().flatten() {
        by_sha.entry((res.0, res.1)).or_default().push(res.2);
    }

    let mut duplicate_groups: Vec<(u64, Vec<String>)> = by_sha
        .into_iter()
        .filter(|(_, paths)| paths.len() >= 2)
        .map(|((sz, _), paths)| (sz, paths))
        .collect();
    duplicate_groups.sort_unstable_by(|a, b| (b.0 * b.1.len() as u64).cmp(&(a.0 * a.1.len() as u64)));
    duplicate_groups.truncate(top_limit);

    Ok(StorageAnalysisReport {
        total_files,
        total_dirs,
        total_bytes,
        top_folders,
        largest_files,
        duplicate_groups,
        empty_dirs,
        orphan_apks,
    })
}

/// Bucket indices for Dashboard Categories:
/// 0 = Images, 1 = Videos, 2 = Audio, 3 = Documents (PDF/Office/Text),
/// 4 = Archives, 5 = APKs, 6 = Other.
pub const BUCKET_IMAGES: usize = 0;
pub const BUCKET_VIDEOS: usize = 1;
pub const BUCKET_AUDIO: usize = 2;
pub const BUCKET_DOCS: usize = 3;
pub const BUCKET_ARCHIVES: usize = 4;
pub const BUCKET_APKS: usize = 5;
pub const BUCKET_OTHER: usize = 6;

#[inline]
pub fn category_to_bucket(cat: u8) -> usize {
    use crate::soa::*;
    match cat {
        CAT_IMAGE => BUCKET_IMAGES,
        CAT_VIDEO => BUCKET_VIDEOS,
        CAT_AUDIO => BUCKET_AUDIO,
        CAT_PDF | CAT_SHEET | CAT_WORD | CAT_SLIDE | CAT_TEXT => BUCKET_DOCS,
        CAT_ARCHIVE => BUCKET_ARCHIVES,
        CAT_APK => BUCKET_APKS,
        _ => BUCKET_OTHER,
    }
}

#[derive(Debug, Clone, Default)]
pub struct CategorySummary {
    pub counts: [u64; 7],
    pub bytes: [u64; 7],
    pub recent_7d_count: u64,
    pub recent_7d_bytes: u64,
}

#[inline]
fn should_skip_category_dir(name_bytes: &[u8], full_path: &str) -> bool {
    if name_bytes == b".velox_trash"
        || name_bytes == b".thumbnails"
        || name_bytes == b".Trash"
        || name_bytes == b".cache"
    {
        return true;
    }
    full_path.ends_with("/Android/data") || full_path.ends_with("/Android/obb")
}

fn now_unix_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// Scans `root` recursively (parallel `statat` on `UFS_IO_POOL`) to compute per-category counts,
/// byte totals, and recent-7-day file stats for the Inicio Dashboard.
pub fn scan_storage_categories(root: &str) -> io::Result<CategorySummary> {
    use std::sync::atomic::{AtomicUsize, Ordering};

    let mut summary = CategorySummary::default();
    let recent_cutoff = now_unix_secs().saturating_sub(7 * 86_400);
    let visited = AtomicUsize::new(0);
    const MAX_SCAN: usize = 150_000;

    let walk_cat_subtree = |start_dir: std::path::PathBuf| -> CategorySummary {
        let mut local = CategorySummary::default();
        let mut stack = vec![start_dir];

        #[cfg(any(target_os = "android", target_os = "linux"))]
        let mut raw_buf: Vec<std::mem::MaybeUninit<u8>> =
            vec![std::mem::MaybeUninit::uninit(); 64 * 1024];

        while let Some(dir) = stack.pop() {
            if visited.load(Ordering::Relaxed) > MAX_SCAN {
                break;
            }
            #[cfg(any(target_os = "android", target_os = "linux"))]
            {
                use rustix::fd::AsFd;
                use rustix::fs::{open, statat, AtFlags, FileType, Mode, OFlags, RawDir};
                let Ok(fd) = open(
                    &dir,
                    OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
                    Mode::empty(),
                ) else {
                    continue;
                };
                let dir_str = dir.to_string_lossy();
                let dir_base = dir_str.trim_end_matches('/');
                let mut stat_targets: Vec<(std::ffi::CString, String, bool, usize)> = Vec::new();
                {
                    let mut raw_dir = RawDir::new(fd.as_fd(), &mut raw_buf);
                    while let Some(entry_res) = raw_dir.next() {
                        if visited.fetch_add(1, Ordering::Relaxed) > MAX_SCAN {
                            break;
                        }
                        let Ok(entry) = entry_res else { break };
                        let nb = entry.file_name().to_bytes();
                        if nb.is_empty() || nb == b"." || nb == b".." {
                            continue;
                        }
                        let ft = entry.file_type();
                        if ft == FileType::Symlink {
                            continue;
                        }
                        let name_str = String::from_utf8_lossy(nb);
                        let mut p_str = String::with_capacity(dir_base.len() + 1 + name_str.len());
                        p_str.push_str(dir_base);
                        p_str.push('/');
                        p_str.push_str(&name_str);

                        if ft == FileType::Directory {
                            if !should_skip_category_dir(nb, &p_str) {
                                stack.push(std::path::PathBuf::from(p_str));
                            }
                        } else if ft == FileType::RegularFile || ft == FileType::Unknown {
                            let cat = crate::soa::classify_category(nb, crate::soa::FTYPE_FILE);
                            let bucket = category_to_bucket(cat);
                            if let Ok(c_owned) = std::ffi::CString::new(nb) {
                                stat_targets.push((c_owned, p_str, ft == FileType::Unknown, bucket));
                            }
                        }
                    }
                }

                let dfd = fd.as_fd();
                let stat_one = |idx: usize| -> (bool, bool, u64, i64) {
                    let (ref c_name, _, is_unknown, _) = stat_targets[idx];
                    match statat(dfd, c_name.as_c_str(), AtFlags::SYMLINK_NOFOLLOW) {
                        Ok(st) => {
                            if is_unknown {
                                let m = (st.st_mode as u32) & 0o170000;
                                (m == 0o040000, m == 0o100000, st.st_size as u64, st.st_mtime as i64)
                            } else {
                                (false, true, st.st_size as u64, st.st_mtime as i64)
                            }
                        }
                        Err(_) => (false, !is_unknown, 0, 0),
                    }
                };

                let results: Vec<(bool, bool, u64, i64)> = if stat_targets.len() > 64 {
                    crate::pool::UFS_IO_POOL.scope_batch(stat_targets.len(), stat_one)
                } else {
                    (0..stat_targets.len()).map(stat_one).collect()
                };

                for ((c_name, p_str, _, bucket), (is_dir, is_file, sz, mtime)) in
                    stat_targets.into_iter().zip(results.into_iter())
                {
                    if is_dir {
                        if !should_skip_category_dir(c_name.as_bytes(), &p_str) {
                            stack.push(std::path::PathBuf::from(p_str));
                        }
                    } else if is_file {
                        local.counts[bucket] += 1;
                        local.bytes[bucket] = local.bytes[bucket].saturating_add(sz);
                        if mtime >= recent_cutoff {
                            local.recent_7d_count += 1;
                            local.recent_7d_bytes = local.recent_7d_bytes.saturating_add(sz);
                        }
                    }
                }
            }
            #[cfg(not(any(target_os = "android", target_os = "linux")))]
            {
                let Ok(rd) = fs::read_dir(&dir) else {
                    continue;
                };
                for item in rd.flatten() {
                    if visited.fetch_add(1, Ordering::Relaxed) > MAX_SCAN {
                        break;
                    }
                    let Ok(ft) = item.file_type() else { continue };
                    if ft.is_symlink() {
                        continue;
                    }
                    let p = item.path();
                    let p_str = p.to_string_lossy().into_owned();
                    let fname = item.file_name();
                    let nb_cow = fname.to_string_lossy();
                    let nb = nb_cow.as_bytes();
                    if ft.is_dir() {
                        if !should_skip_category_dir(nb, &p_str) {
                            stack.push(p);
                        }
                    } else if ft.is_file() {
                        let cat = crate::soa::classify_category(nb, crate::soa::FTYPE_FILE);
                        let bucket = category_to_bucket(cat);
                        let meta = item.metadata().ok();
                        let sz = meta.as_ref().map(|m| m.len()).unwrap_or(0);
                        let mtime = meta
                            .and_then(|m| m.modified().ok())
                            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                            .map(|d| d.as_secs() as i64)
                            .unwrap_or(0);
                        local.counts[bucket] += 1;
                        local.bytes[bucket] = local.bytes[bucket].saturating_add(sz);
                        if mtime >= recent_cutoff {
                            local.recent_7d_count += 1;
                            local.recent_7d_bytes = local.recent_7d_bytes.saturating_add(sz);
                        }
                    }
                }
            }
        }
        local
    };

    let mut top_subdirs: Vec<std::path::PathBuf> = Vec::new();
    if let Ok(rd) = fs::read_dir(root) {
        for item in rd.flatten() {
            visited.fetch_add(1, Ordering::Relaxed);
            let Ok(ft) = item.file_type() else { continue };
            if ft.is_symlink() {
                continue;
            }
            let p = item.path();
            let p_str = p.to_string_lossy().into_owned();
            let fname = item.file_name();
            let nb_cow = fname.to_string_lossy();
            let nb = nb_cow.as_bytes();
            if ft.is_dir() {
                if !should_skip_category_dir(nb, &p_str) {
                    top_subdirs.push(p);
                }
            } else if ft.is_file() {
                let cat = crate::soa::classify_category(nb, crate::soa::FTYPE_FILE);
                let bucket = category_to_bucket(cat);
                let meta = item.metadata().ok();
                let sz = meta.as_ref().map(|m| m.len()).unwrap_or(0);
                let mtime = meta
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_secs() as i64)
                    .unwrap_or(0);
                summary.counts[bucket] += 1;
                summary.bytes[bucket] = summary.bytes[bucket].saturating_add(sz);
                if mtime >= recent_cutoff {
                    summary.recent_7d_count += 1;
                    summary.recent_7d_bytes = summary.recent_7d_bytes.saturating_add(sz);
                }
            }
        }
    }

    let partials = if top_subdirs.len() > 1 {
        crate::pool::UFS_IO_POOL.scope_batch(top_subdirs.len(), |idx| {
            walk_cat_subtree(top_subdirs[idx].clone())
        })
    } else if !top_subdirs.is_empty() {
        vec![walk_cat_subtree(top_subdirs.remove(0))]
    } else {
        Vec::new()
    };

    for p in partials {
        for i in 0..7 {
            summary.counts[i] += p.counts[i];
            summary.bytes[i] = summary.bytes[i].saturating_add(p.bytes[i]);
        }
        summary.recent_7d_count += p.recent_7d_count;
        summary.recent_7d_bytes = summary.recent_7d_bytes.saturating_add(p.recent_7d_bytes);
    }

    Ok(summary)
}

/// Lists files for a specific category bucket (`0..=6`) or Recents (`filter_bucket == -1`, last `recent_days` days).
/// Returns `(mtime_secs, size_bytes, cat_code, full_path)` sorted descending by `mtime_secs`.
pub fn list_category_files(
    root: &str,
    filter_bucket: i32,
    recent_days: u32,
    limit: usize,
) -> io::Result<Vec<(i64, u64, u8, String)>> {
    use std::sync::atomic::{AtomicUsize, Ordering};

    let recent_cutoff = if filter_bucket < 0 {
        now_unix_secs().saturating_sub(recent_days.max(1) as i64 * 86_400)
    } else {
        i64::MIN
    };
    let mut matches: Vec<(i64, u64, u8, String)> = Vec::new();
    let visited = AtomicUsize::new(0);
    const MAX_SCAN: usize = 150_000;

    let walk_list_subtree = |start_dir: std::path::PathBuf| -> Vec<(i64, u64, u8, String)> {
        let mut local: Vec<(i64, u64, u8, String)> = Vec::new();
        let mut stack = vec![start_dir];

        #[cfg(any(target_os = "android", target_os = "linux"))]
        let mut raw_buf: Vec<std::mem::MaybeUninit<u8>> =
            vec![std::mem::MaybeUninit::uninit(); 64 * 1024];

        while let Some(dir) = stack.pop() {
            if visited.load(Ordering::Relaxed) > MAX_SCAN {
                break;
            }
            #[cfg(any(target_os = "android", target_os = "linux"))]
            {
                use rustix::fd::AsFd;
                use rustix::fs::{open, statat, AtFlags, FileType, Mode, OFlags, RawDir};
                let Ok(fd) = open(
                    &dir,
                    OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
                    Mode::empty(),
                ) else {
                    continue;
                };
                let dir_str = dir.to_string_lossy();
                let dir_base = dir_str.trim_end_matches('/');
                let mut stat_targets: Vec<(std::ffi::CString, String, bool, u8, bool)> = Vec::new();
                {
                    let mut raw_dir = RawDir::new(fd.as_fd(), &mut raw_buf);
                    while let Some(entry_res) = raw_dir.next() {
                        if visited.fetch_add(1, Ordering::Relaxed) > MAX_SCAN {
                            break;
                        }
                        let Ok(entry) = entry_res else { break };
                        let nb = entry.file_name().to_bytes();
                        if nb.is_empty() || nb == b"." || nb == b".." {
                            continue;
                        }
                        let ft = entry.file_type();
                        if ft == FileType::Symlink {
                            continue;
                        }
                        let name_str = String::from_utf8_lossy(nb);
                        let mut p_str = String::with_capacity(dir_base.len() + 1 + name_str.len());
                        p_str.push_str(dir_base);
                        p_str.push('/');
                        p_str.push_str(&name_str);

                        if ft == FileType::Directory {
                            if !should_skip_category_dir(nb, &p_str) {
                                stack.push(std::path::PathBuf::from(p_str));
                            }
                        } else if ft == FileType::RegularFile || ft == FileType::Unknown {
                            if filter_bucket < 0 && nb.first() == Some(&b'.') {
                                continue;
                            }
                            let cat = crate::soa::classify_category(nb, crate::soa::FTYPE_FILE);
                            let bucket = category_to_bucket(cat) as i32;
                            let wants_file = filter_bucket < 0 || bucket == filter_bucket;
                            if wants_file || ft == FileType::Unknown {
                                if let Ok(c_owned) = std::ffi::CString::new(nb) {
                                    stat_targets.push((
                                        c_owned,
                                        p_str,
                                        ft == FileType::Unknown,
                                        cat,
                                        wants_file,
                                    ));
                                }
                            }
                        }
                    }
                }

                let dfd = fd.as_fd();
                let stat_one = |idx: usize| -> (bool, bool, u64, i64) {
                    let (ref c_name, _, is_unknown, _, _) = stat_targets[idx];
                    match statat(dfd, c_name.as_c_str(), AtFlags::SYMLINK_NOFOLLOW) {
                        Ok(st) => {
                            if is_unknown {
                                let m = (st.st_mode as u32) & 0o170000;
                                (m == 0o040000, m == 0o100000, st.st_size as u64, st.st_mtime as i64)
                            } else {
                                (false, true, st.st_size as u64, st.st_mtime as i64)
                            }
                        }
                        Err(_) => (false, !is_unknown, 0, 0),
                    }
                };

                let results: Vec<(bool, bool, u64, i64)> = if stat_targets.len() > 64 {
                    crate::pool::UFS_IO_POOL.scope_batch(stat_targets.len(), stat_one)
                } else {
                    (0..stat_targets.len()).map(stat_one).collect()
                };

                for ((c_name, p_str, _, cat, wants_file), (is_dir, is_file, sz, mtime)) in
                    stat_targets.into_iter().zip(results.into_iter())
                {
                    if is_dir {
                        if !should_skip_category_dir(c_name.as_bytes(), &p_str) {
                            stack.push(std::path::PathBuf::from(p_str));
                        }
                    } else if is_file && wants_file && mtime >= recent_cutoff {
                        local.push((mtime, sz, cat, p_str));
                    }
                }
            }
            #[cfg(not(any(target_os = "android", target_os = "linux")))]
            {
                let Ok(rd) = fs::read_dir(&dir) else {
                    continue;
                };
                for item in rd.flatten() {
                    if visited.fetch_add(1, Ordering::Relaxed) > MAX_SCAN {
                        break;
                    }
                    let Ok(ft) = item.file_type() else { continue };
                    if ft.is_symlink() {
                        continue;
                    }
                    let p = item.path();
                    let p_str = p.to_string_lossy().into_owned();
                    let fname = item.file_name();
                    let nb_cow = fname.to_string_lossy();
                    let nb = nb_cow.as_bytes();
                    if ft.is_dir() {
                        if !should_skip_category_dir(nb, &p_str) {
                            stack.push(p);
                        }
                    } else if ft.is_file() {
                        if filter_bucket < 0 && nb.first() == Some(&b'.') {
                            continue;
                        }
                        let cat = crate::soa::classify_category(nb, crate::soa::FTYPE_FILE);
                        let bucket = category_to_bucket(cat) as i32;
                        if filter_bucket >= 0 && bucket != filter_bucket {
                            continue;
                        }
                        let meta = item.metadata().ok();
                        let sz = meta.as_ref().map(|m| m.len()).unwrap_or(0);
                        let mtime = meta
                            .and_then(|m| m.modified().ok())
                            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                            .map(|d| d.as_secs() as i64)
                            .unwrap_or(0);
                        if mtime >= recent_cutoff {
                            local.push((mtime, sz, cat, p_str));
                        }
                    }
                }
            }
        }
        local
    };

    let mut top_subdirs: Vec<std::path::PathBuf> = Vec::new();
    if let Ok(rd) = fs::read_dir(root) {
        for item in rd.flatten() {
            visited.fetch_add(1, Ordering::Relaxed);
            let Ok(ft) = item.file_type() else { continue };
            if ft.is_symlink() {
                continue;
            }
            let p = item.path();
            let p_str = p.to_string_lossy().into_owned();
            let fname = item.file_name();
            let nb_cow = fname.to_string_lossy();
            let nb = nb_cow.as_bytes();
            if ft.is_dir() {
                if !should_skip_category_dir(nb, &p_str) {
                    top_subdirs.push(p);
                }
            } else if ft.is_file() {
                if filter_bucket < 0 && nb.first() == Some(&b'.') {
                    continue;
                }
                let cat = crate::soa::classify_category(nb, crate::soa::FTYPE_FILE);
                let bucket = category_to_bucket(cat) as i32;
                if filter_bucket >= 0 && bucket != filter_bucket {
                    continue;
                }
                let meta = item.metadata().ok();
                let sz = meta.as_ref().map(|m| m.len()).unwrap_or(0);
                let mtime = meta
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_secs() as i64)
                    .unwrap_or(0);
                if mtime >= recent_cutoff {
                    matches.push((mtime, sz, cat, p_str));
                }
            }
        }
    }

    let partials = if top_subdirs.len() > 1 {
        crate::pool::UFS_IO_POOL.scope_batch(top_subdirs.len(), |idx| {
            walk_list_subtree(top_subdirs[idx].clone())
        })
    } else if !top_subdirs.is_empty() {
        vec![walk_list_subtree(top_subdirs.remove(0))]
    } else {
        Vec::new()
    };

    for part in partials {
        matches.extend(part);
    }

    matches.sort_unstable_by(|a, b| b.0.cmp(&a.0));
    matches.truncate(limit.clamp(10, 5000));
    Ok(matches)
}

/// Parallel ripgrep-style content search across text/code/log files in `root`.
/// Returns `(1-based line_no, snippet, full_path)`.
pub fn grep_folder_content(
    root: &str,
    query: &str,
    case_sensitive: bool,
    max_results: usize,
) -> io::Result<Vec<(u64, String, String)>> {
    use rayon::prelude::*;
    use std::io::{BufRead, BufReader};
    use std::sync::atomic::{AtomicUsize, Ordering};

    if query.is_empty() {
        return Ok(Vec::new());
    }
    let needle = if case_sensitive {
        query.to_string()
    } else {
        query.to_lowercase()
    };
    let needle_is_ascii = needle.is_ascii();
    let needle_bytes = needle.as_bytes();

    // Stage 1: Collect candidate text/code files <= 16 MB (RawDir on Android/Linux for fast getdents64)
    const MAX_FILE_BYTES: u64 = 16 * 1024 * 1024;
    const MAX_FILES: usize = 30_000;
    let mut candidates: Vec<String> = Vec::new();
    let mut stack = vec![Path::new(root).to_path_buf()];
    #[cfg(any(target_os = "android", target_os = "linux"))]
    let mut raw_buf: Vec<std::mem::MaybeUninit<u8>> =
        vec![std::mem::MaybeUninit::uninit(); 64 * 1024];

    while let Some(dir) = stack.pop() {
        if candidates.len() >= MAX_FILES {
            break;
        }
        #[cfg(any(target_os = "android", target_os = "linux"))]
        {
            use rustix::fd::AsFd;
            use rustix::fs::{open, statat, AtFlags, FileType, Mode, OFlags, RawDir};
            let Ok(fd) = open(
                &dir,
                OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
                Mode::empty(),
            ) else {
                continue;
            };
            let dir_str = dir.to_string_lossy();
            let dir_base = dir_str.trim_end_matches('/');
            let mut raw_dir = RawDir::new(fd.as_fd(), &mut raw_buf);
            while let Some(entry_res) = raw_dir.next() {
                if candidates.len() >= MAX_FILES {
                    break;
                }
                let Ok(entry) = entry_res else { break };
                let nb = entry.file_name().to_bytes();
                if nb.is_empty() || nb == b"." || nb == b".." || nb == b".git" {
                    continue;
                }
                let ft = entry.file_type();
                if ft == FileType::Symlink {
                    continue;
                }
                let name_str = String::from_utf8_lossy(nb);
                let mut p_str = String::with_capacity(dir_base.len() + 1 + name_str.len());
                p_str.push_str(dir_base);
                p_str.push('/');
                p_str.push_str(&name_str);
                if ft == FileType::Directory {
                    if !should_skip_category_dir(nb, &p_str) {
                        stack.push(std::path::PathBuf::from(p_str));
                    }
                } else if ft == FileType::RegularFile || ft == FileType::Unknown {
                    let cat = crate::soa::classify_category(nb, crate::soa::FTYPE_FILE);
                    if cat == crate::soa::CAT_TEXT
                        || nb.ends_with(b".csv")
                        || nb.ends_with(b".tsv")
                    {
                        if let Ok(c_name) = std::ffi::CString::new(nb) {
                            if let Ok(st) =
                                statat(fd.as_fd(), c_name.as_c_str(), AtFlags::SYMLINK_NOFOLLOW)
                            {
                                let sz = st.st_size as u64;
                                if sz > 0 && sz <= MAX_FILE_BYTES {
                                    candidates.push(p_str);
                                }
                            }
                        }
                    }
                }
            }
        }
        #[cfg(not(any(target_os = "android", target_os = "linux")))]
        {
            let Ok(rd) = fs::read_dir(&dir) else { continue };
            for item in rd.flatten() {
                if candidates.len() >= MAX_FILES {
                    break;
                }
                let Ok(ft) = item.file_type() else { continue };
                if ft.is_symlink() {
                    continue;
                }
                let p = item.path();
                let fname = item.file_name();
                let nb = fname.to_string_lossy();
                if ft.is_dir() {
                    if !should_skip_category_dir(nb.as_bytes(), &p.to_string_lossy())
                        && nb != ".git"
                    {
                        stack.push(p);
                    }
                } else if ft.is_file() {
                    let cat = crate::soa::classify_category(nb.as_bytes(), crate::soa::FTYPE_FILE);
                    if cat == crate::soa::CAT_TEXT || nb.ends_with(".csv") || nb.ends_with(".tsv") {
                        if let Ok(m) = item.metadata() {
                            if m.len() > 0 && m.len() <= MAX_FILE_BYTES {
                                candidates.push(p.to_string_lossy().into_owned());
                            }
                        }
                    }
                }
            }
        }
    }

    // Stage 2: Parallel scan with Rayon + zero-alloc SIMD ASCII search + early exit
    let limit = max_results.clamp(10, 1000);
    let found_total = AtomicUsize::new(0);
    let results: Vec<Vec<(u64, String, String)>> = candidates
        .par_iter()
        .map(|path_str| {
            if found_total.load(Ordering::Relaxed) >= limit {
                return Vec::new();
            }
            let Ok(f) = File::open(path_str) else {
                return Vec::new();
            };
            let mut reader = BufReader::with_capacity(32 * 1024, f);
            let mut line_buf = Vec::with_capacity(256);
            let mut line_no = 0u64;
            let mut hits = Vec::new();

            loop {
                if found_total.load(Ordering::Relaxed) >= limit || hits.len() >= 12 {
                    break;
                }
                line_buf.clear();
                let Ok(n) = reader.read_until(b'\n', &mut line_buf) else {
                    break;
                };
                if n == 0 {
                    break;
                }
                line_no += 1;
                if line_no == 1 && crate::simd::is_likely_binary(&line_buf) {
                    break;
                }
                let matched = if case_sensitive {
                    memchr::memmem::find(&line_buf, needle_bytes).is_some()
                } else if needle_is_ascii && line_buf.is_ascii() {
                    crate::simd::ascii_contains_ignore_case(&line_buf, needle_bytes)
                } else {
                    String::from_utf8_lossy(&line_buf)
                        .to_lowercase()
                        .contains(&needle)
                };
                if matched {
                    let text = String::from_utf8_lossy(&line_buf);
                    let clean: String = text
                        .trim()
                        .replace(['\r', '\n', '|'], " ")
                        .chars()
                        .take(140)
                        .collect();
                    hits.push((line_no, clean, path_str.clone()));
                    found_total.fetch_add(1, Ordering::Relaxed);
                }
            }
            hits
        })
        .collect();

    let mut flat: Vec<(u64, String, String)> = results.into_iter().flatten().collect();
    flat.truncate(limit);
    Ok(flat)
}

/// Line-by-line diff between two text files (LCS-based, capped at 3000 lines per file for fast mobile UX).
/// Returns `(op: '=' | '-' | '+', line_a, line_b, text)`.
pub fn diff_text_files(
    path_a: &str,
    path_b: &str,
    max_lines: usize,
) -> io::Result<Vec<(char, usize, usize, String)>> {
    use std::io::{BufRead, BufReader};
    let cap = max_lines.clamp(50, 3000);
    const MAX_BYTES_PER_FILE: usize = 8 * 1024 * 1024;
    let read_lines = |p: &str| -> io::Result<Vec<String>> {
        let f = File::open(p)?;
        let mut reader = BufReader::with_capacity(32 * 1024, f);
        let mut out = Vec::with_capacity(cap.min(512));
        let mut buf = Vec::with_capacity(256);
        let mut total_bytes = 0usize;
        while out.len() < cap && total_bytes < MAX_BYTES_PER_FILE {
            buf.clear();
            let n = reader.read_until(b'\n', &mut buf)?;
            if n == 0 {
                break;
            }
            total_bytes += n;
            while buf.last().copied() == Some(b'\n') || buf.last().copied() == Some(b'\r') {
                buf.pop();
            }
            out.push(String::from_utf8_lossy(&buf).into_owned());
        }
        Ok(out)
    };
    let a = read_lines(path_a)?;
    let b = read_lines(path_b)?;

    // Trim common prefix & suffix so LCS DP only runs on the changed middle window
    let mut prefix = 0usize;
    while prefix < a.len() && prefix < b.len() && a[prefix] == b[prefix] {
        prefix += 1;
    }
    let mut suffix = 0usize;
    while suffix < (a.len() - prefix)
        && suffix < (b.len() - prefix)
        && a[a.len() - 1 - suffix] == b[b.len() - 1 - suffix]
    {
        suffix += 1;
    }

    let mid_a = &a[prefix..a.len() - suffix];
    let mid_b = &b[prefix..b.len() - suffix];

    let mut out = Vec::with_capacity(a.len() + b.len());
    for i in 0..prefix {
        out.push(('=', i + 1, i + 1, a[i].clone()));
    }

    // Standard LCS DP when middle diff fits comfortably in RAM (<= 1200 x 1200)
    if mid_a.len() * mid_b.len() <= 1_440_000 {
        let m = mid_a.len();
        let n = mid_b.len();
        let mut dp = vec![0u32; (m + 1) * (n + 1)];
        let stride = n + 1;
        for i in (0..m).rev() {
            for j in (0..n).rev() {
                dp[i * stride + j] = if mid_a[i] == mid_b[j] {
                    dp[(i + 1) * stride + (j + 1)] + 1
                } else {
                    dp[(i + 1) * stride + j].max(dp[i * stride + (j + 1)])
                };
            }
        }
        let mut i = 0usize;
        let mut j = 0usize;
        while i < m && j < n {
            if mid_a[i] == mid_b[j] {
                out.push(('=', prefix + i + 1, prefix + j + 1, mid_a[i].clone()));
                i += 1;
                j += 1;
            } else if dp[(i + 1) * stride + j] >= dp[i * stride + (j + 1)] {
                out.push(('-', prefix + i + 1, 0, mid_a[i].clone()));
                i += 1;
            } else {
                out.push(('+', 0, prefix + j + 1, mid_b[j].clone()));
                j += 1;
            }
        }
        while i < m {
            out.push(('-', prefix + i + 1, 0, mid_a[i].clone()));
            i += 1;
        }
        while j < n {
            out.push(('+', 0, prefix + j + 1, mid_b[j].clone()));
            j += 1;
        }
    } else {
        for (i, line) in mid_a.iter().enumerate() {
            out.push(('-', prefix + i + 1, 0, line.clone()));
        }
        for (j, line) in mid_b.iter().enumerate() {
            out.push(('+', 0, prefix + j + 1, line.clone()));
        }
    }

    for k in 0..suffix {
        let la = a.len() - suffix + k + 1;
        let lb = b.len() - suffix + k + 1;
        out.push(('=', la, lb, a[la - 1].clone()));
    }
    Ok(out)
}

/// Compares two directories recursively by size (or exact SHA-256 when `use_sha256` is true).
/// Returns rows: `"SAME|<count>"`, `"ONLY_A|<size>|<rel>"`, `"ONLY_B|<size>|<rel>"`, `"MOD|<sizeA>|<sizeB>|<rel>"`.
pub fn diff_directories(dir_a: &str, dir_b: &str, use_sha256: bool) -> io::Result<Vec<String>> {
    use std::collections::BTreeMap;

    fn collect_tree(root: &str) -> io::Result<BTreeMap<String, (u64, String)>> {
        let root_p = Path::new(root);
        let mut map = BTreeMap::new();
        let mut stack = vec![(root_p.to_path_buf(), String::new())];
        let mut count = 0usize;
        while let Some((dir, rel_prefix)) = stack.pop() {
            if count > 50_000 {
                break;
            }
            let Ok(rd) = fs::read_dir(&dir) else { continue };
            for item in rd.flatten() {
                let Ok(ft) = item.file_type() else { continue };
                if ft.is_symlink() {
                    continue;
                }
                let name = item.file_name().to_string_lossy().into_owned();
                if name == ".velox_trash" {
                    continue;
                }
                let rel = if rel_prefix.is_empty() {
                    name
                } else {
                    format!("{rel_prefix}/{name}")
                };
                let full = item.path();
                if ft.is_dir() {
                    stack.push((full, rel));
                } else if ft.is_file() {
                    let sz = item.metadata().map(|m| m.len()).unwrap_or(0);
                    map.insert(rel, (sz, full.to_string_lossy().into_owned()));
                    count += 1;
                }
            }
        }
        Ok(map)
    }

    let map_a = collect_tree(dir_a)?;
    let map_b = collect_tree(dir_b)?;

    let mut same_count = 0u64;
    let mut rows = Vec::new();
    let mut sha_pairs: Vec<(&str, u64, &str, &str)> = Vec::new();

    for (rel, (sz_a, full_a)) in &map_a {
        match map_b.get(rel) {
            None => rows.push(format!("ONLY_A|{sz_a}|{rel}")),
            Some((sz_b, full_b)) => {
                if sz_a != sz_b {
                    rows.push(format!("MOD|{sz_a}|{sz_b}|{rel}"));
                } else if use_sha256 {
                    sha_pairs.push((rel.as_str(), *sz_a, full_a.as_str(), full_b.as_str()));
                } else {
                    same_count += 1;
                }
            }
        }
    }

    if !sha_pairs.is_empty() {
        let hash_matches = crate::pool::UFS_IO_POOL.scope_batch(sha_pairs.len(), |i| {
            let (_, _, fa, fb) = sha_pairs[i];
            let ha = compute_sha256_only(fa).ok();
            let hb = compute_sha256_only(fb).ok();
            ha.is_some() && ha == hb
        });
        for ((rel, sz, _, _), matched) in sha_pairs.into_iter().zip(hash_matches) {
            if matched {
                same_count += 1;
            } else {
                rows.push(format!("MOD|{sz}|{sz}|{rel}"));
            }
        }
    }

    for (rel, (sz_b, _)) in &map_b {
        if !map_a.contains_key(rel) {
            rows.push(format!("ONLY_B|{sz_b}|{rel}"));
        }
    }
    rows.insert(0, format!("SAME|{same_count}"));
    Ok(rows)
}
