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

/// Copies a file or directory recursively. On Linux/Android uses kernel `copy_file_range`
/// for zero-copy same-filesystem transfers, with automatic fallback to buffered copy.
pub fn copy_entry(src: &str, dst: &str) -> io::Result<u64> {
    let src_path = Path::new(src);
    let dst_path = Path::new(dst);
    let meta = fs::symlink_metadata(src_path)?;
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
    match fs::rename(src, dst) {
        Ok(()) => Ok(()),
        Err(_) => {
            copy_entry(src, dst)?;
            delete_entry(src)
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
