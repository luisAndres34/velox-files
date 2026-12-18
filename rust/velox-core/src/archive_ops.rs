//! Unified pure-Rust Archive engine (ZIP, TAR.GZ, TAR, 7-Zip) with:
//! - Non-UTF-8 (CP437/Windows) filename tolerance so valid real-world ZIPs always open
//! - Mandatory anti-Zip Bomb & path-traversal security guardrails
//! - Virtual folder browsing, selective entry extraction, atomic ZIP entry removal (Cut out of ZIP),
//!   and configurable compression formats & levels (ZIP Store/Fast/Normal/Max, TAR.GZ, 7z LZMA2).

use flate2::read::GzDecoder;
use flate2::write::GzEncoder;
use flate2::Compression as GzCompression;
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Seek, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

const MAX_ARCHIVE_ENTRIES: usize = 65_536;
const MAX_SINGLE_UNCOMPRESSED: u64 = 2 * 1024 * 1024 * 1024; // 2 GiB
const MAX_TOTAL_UNCOMPRESSED: u64 = 8 * 1024 * 1024 * 1024; // 8 GiB
const MAX_COMPRESSION_RATIO: u64 = 500;

pub const FMT_ZIP: u8 = 0;
pub const FMT_TAR_GZ: u8 = 1;
pub const FMT_SEVEN_Z: u8 = 2;

pub const LEVEL_STORE: u8 = 0;
pub const LEVEL_FAST: u8 = 1;
pub const LEVEL_NORMAL: u8 = 2;
pub const LEVEL_MAX: u8 = 3;

#[derive(Debug, Clone)]
pub struct ArchiveEntryInfo {
    pub name: String,
    pub size: u64,
    pub compressed_size: u64,
    pub is_dir: bool,
    pub encrypted: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ArchiveKind {
    Zip,
    TarGz,
    TarXz,
    TarBz2,
    TarZst,
    Tar,
    SevenZ,
    Rar,
}

fn detect_archive_kind(path: &str) -> ArchiveKind {
    // Check magic bytes first for accuracy
    if let Ok(mut f) = File::open(path) {
        let mut magic = [0u8; 8];
        if let Ok(n) = f.read(&mut magic) {
            if n >= 6 && magic[0..6] == [0x52, 0x61, 0x72, 0x21, 0x1A, 0x07] {
                return ArchiveKind::Rar;
            }
            if n >= 4 && magic[0..4] == [0x52, 0x45, 0x7E, 0x5E] {
                return ArchiveKind::Rar;
            }
            if n >= 6 && magic[0..6] == [0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C] {
                return ArchiveKind::SevenZ;
            }
            if n >= 6 && magic[0..6] == [0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00] {
                return ArchiveKind::TarXz;
            }
            if n >= 4 && magic[0..4] == [0x28, 0xB5, 0x2F, 0xFD] {
                return ArchiveKind::TarZst;
            }
            if n >= 3 && magic[0..3] == [0x42, 0x5A, 0x68] {
                return ArchiveKind::TarBz2;
            }
            if n >= 4 && magic[0..2] == [0x50, 0x4B] {
                return ArchiveKind::Zip;
            }
            if n >= 2 && magic[0] == 0x1F && magic[1] == 0x8B {
                return ArchiveKind::TarGz;
            }
        }
    }
    let lower = path.to_ascii_lowercase();
    if lower.ends_with(".rar") {
        ArchiveKind::Rar
    } else if lower.ends_with(".7z") {
        ArchiveKind::SevenZ
    } else if lower.ends_with(".tar.xz") || lower.ends_with(".txz") {
        ArchiveKind::TarXz
    } else if lower.ends_with(".tar.bz2") || lower.ends_with(".tbz2") || lower.ends_with(".tbz") {
        ArchiveKind::TarBz2
    } else if lower.ends_with(".tar.zst") || lower.ends_with(".tzst") {
        ArchiveKind::TarZst
    } else if lower.ends_with(".tar.gz") || lower.ends_with(".tgz") {
        ArchiveKind::TarGz
    } else if lower.ends_with(".tar") {
        ArchiveKind::Tar
    } else {
        ArchiveKind::Zip
    }
}

fn build_rar_read_options<'a>(password: &'a str) -> rars::ArchiveReadOptions<'a> {
    let pw = if password.is_empty() {
        None
    } else {
        Some(password.as_bytes())
    };
    rars::ArchiveReadOptions::with_optional_password(pw)
        .with_max_header_count(MAX_ARCHIVE_ENTRIES as u64)
        .with_max_member_output_bytes(MAX_SINGLE_UNCOMPRESSED)
        .with_max_total_output_bytes(MAX_TOTAL_UNCOMPRESSED)
        .with_rar3_vm_programs(false)
}

fn map_rar_error(err: rars::error::Error) -> io::Error {
    match err {
        rars::error::Error::NeedPassword | rars::error::Error::WrongPasswordOrCorruptData => {
            io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
        }
        other => {
            let msg = other.to_string();
            let low = msg.to_ascii_lowercase();
            if low.contains("password") || low.contains("encrypted") {
                io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
            } else {
                io::Error::new(io::ErrorKind::InvalidData, msg)
            }
        }
    }
}

/// Internal pointer wrapper used strictly within synchronous `rars::Archive::extract_to_with_options`,
/// where every `Box<dyn Write>` is guaranteed to be dropped before the enclosing function returns.
struct LiveAtomicU64Ptr(*const AtomicU64);
unsafe impl Send for LiveAtomicU64Ptr {}
unsafe impl Sync for LiveAtomicU64Ptr {}

struct LiveAtomicBoolPtr(*const AtomicBool);
unsafe impl Send for LiveAtomicBoolPtr {}
unsafe impl Sync for LiveAtomicBoolPtr {}

struct GuardedArchiveWriter<W: Write> {
    inner: W,
    total_written: std::sync::Arc<AtomicU64>,
    live_bytes: Option<LiveAtomicU64Ptr>,
    live_cancel: Option<LiveAtomicBoolPtr>,
    entry_written: u64,
    max_entry: u64,
    max_total: u64,
}

impl<W: Write> Write for GuardedArchiveWriter<W> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if let Some(ref c) = self.live_cancel {
            // SAFETY: `c.0` borrows `cancel: &AtomicBool` for the duration of the synchronous
            // `extract_to_with_options` call; all writers are dropped before it returns.
            if unsafe { &*c.0 }.load(Ordering::Acquire) {
                return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
            }
        }
        let n = self.inner.write(buf)?;
        self.entry_written = self.entry_written.saturating_add(n as u64);
        let new_total = self
            .total_written
            .fetch_add(n as u64, Ordering::Relaxed)
            .saturating_add(n as u64);
        if let Some(ref bp) = self.live_bytes {
            // SAFETY: `bp.0` borrows `bytes_progress: &AtomicU64` strictly during the synchronous call.
            unsafe { &*bp.0 }.fetch_add(n as u64, Ordering::Relaxed);
        }
        if self.entry_written > self.max_entry || new_total > self.max_total {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Decompressed stream exceeded safety budget",
            ));
        }
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

struct BudgetedRead<R> {
    inner: R,
    bytes_read: u64,
    max_bytes: u64,
}

impl<R: Read> Read for BudgetedRead<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.bytes_read = self.bytes_read.saturating_add(n as u64);
        if self.bytes_read > self.max_bytes {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "TAR decompressed stream exceeded anti-Zip-Bomb budget",
            ));
        }
        Ok(n)
    }
}

fn next_tmp_seq() -> u64 {
    static SEQ: AtomicU64 = AtomicU64::new(1);
    SEQ.fetch_add(1, Ordering::Relaxed)
}

fn open_tar_stream(archive_path: &str, kind: ArchiveKind) -> io::Result<Box<dyn Read>> {
    let file = BufReader::with_capacity(64 * 1024, File::open(archive_path)?);
    let raw: Box<dyn Read> = match kind {
        ArchiveKind::TarGz => Box::new(GzDecoder::new(file)),
        ArchiveKind::TarXz => Box::new(lzma_rust2::XzReader::new(file, true)),
        ArchiveKind::TarBz2 => Box::new(bzip2_rs::DecoderReader::new(file)),
        ArchiveKind::TarZst => {
            let dec = ruzstd::decoding::StreamingDecoder::new(file)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            Box::new(dec)
        }
        _ => Box::new(file),
    };
    Ok(Box::new(BudgetedRead {
        inner: raw,
        bytes_read: 0,
        max_bytes: MAX_TOTAL_UNCOMPRESSED,
    }))
}

fn normalize_entry_name(raw: &str) -> String {
    let mut s = raw.replace('\\', "/");
    while let Some(stripped) = s.strip_prefix("./") {
        s = stripped.to_string();
    }
    s
}

fn validate_entry_path(raw: &str) -> io::Result<PathBuf> {
    let normalized = normalize_entry_name(raw);
    if normalized.contains('\0') || normalized.starts_with('/') {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("Unsafe archive entry path rejected: {raw}"),
        ));
    }
    let mut clean = PathBuf::new();
    for comp in Path::new(&normalized).components() {
        match comp {
            Component::Normal(p) => clean.push(p),
            Component::CurDir => {}
            _ => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("Traversal component rejected: {raw}"),
                ));
            }
        }
    }
    Ok(clean)
}

fn decode_zip_raw_name(raw_bytes: &[u8]) -> String {
    match std::str::from_utf8(raw_bytes) {
        Ok(s) => normalize_entry_name(s),
        Err(_) => normalize_entry_name(&encoding_rs::WINDOWS_1252.decode(raw_bytes).0),
    }
}

fn validate_zip_entry<'a, R: Read>(
    entry: &zip::read::ZipFile<'a, R>,
    total: &mut u64,
) -> io::Result<(String, u64, u64)> {
    let name = decode_zip_raw_name(entry.name_raw());
    let _ = validate_entry_path(&name)?;
    let uncomp = entry.size();
    let comp = entry.compressed_size();
    if uncomp > MAX_SINGLE_UNCOMPRESSED {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Archive entry exceeds safe uncompressed size",
        ));
    }
    if entry.compression() != CompressionMethod::Stored && comp == 0 && uncomp > 256 * 1024 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Suspicious zero-compressed-size Deflated entry rejected",
        ));
    }
    if uncomp > 32 * 1024 * 1024 && comp > 0 && (uncomp / comp) > MAX_COMPRESSION_RATIO {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Suspicious Zip Bomb compression ratio rejected",
        ));
    }
    *total = total.saturating_add(uncomp);
    if *total > MAX_TOTAL_UNCOMPRESSED {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Archive total uncompressed size exceeds safety budget",
        ));
    }
    Ok((name, uncomp, comp))
}

fn check_zip_guards<R: Read + Seek>(archive: &mut ZipArchive<R>) -> io::Result<()> {
    if archive.len() > MAX_ARCHIVE_ENTRIES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Archive exceeds safe entry count limit",
        ));
    }
    let mut total = 0u64;
    for i in 0..archive.len() {
        let entry = archive
            .by_index_raw(i)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        let _ = validate_zip_entry(&entry, &mut total)?;
    }
    Ok(())
}

fn validate_and_collect_zip_entries<R: Read + Seek>(
    archive: &mut ZipArchive<R>,
) -> io::Result<Vec<ArchiveEntryInfo>> {
    if archive.len() > MAX_ARCHIVE_ENTRIES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Archive exceeds safe entry count limit",
        ));
    }
    let mut total = 0u64;
    let mut out = Vec::with_capacity(archive.len());
    for i in 0..archive.len() {
        let entry = archive
            .by_index_raw(i)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        let (name, size, compressed_size) = validate_zip_entry(&entry, &mut total)?;
        if name.is_empty() {
            continue;
        }
        let is_dir = name.ends_with('/');
        let encrypted = entry.encrypted();
        out.push(ArchiveEntryInfo {
            name,
            size,
            compressed_size,
            is_dir,
            encrypted,
        });
    }
    Ok(out)
}

fn matches_prefixes(entry_name: &str, prefixes: &[String]) -> bool {
    if prefixes.is_empty() {
        return true;
    }
    let norm = entry_name.trim_end_matches('/');
    for p in prefixes {
        let pn = p.trim_end_matches('/');
        if pn.is_empty()
            || norm == pn
            || (norm.starts_with(pn) && norm.as_bytes().get(pn.len()) == Some(&b'/'))
        {
            return true;
        }
    }
    false
}

fn is_sevenz_password_err(msg: &str) -> bool {
    let low = msg.to_ascii_lowercase();
    low.contains("password") || low.contains("decrypt") || low.contains("aes") || low.contains("cipher")
}

/// Lists all entries in a ZIP, TAR.GZ, TAR, or 7z archive safely (supports encrypted 7z headers).
pub fn list_archive_entries(archive_path: &str) -> io::Result<Vec<ArchiveEntryInfo>> {
    list_archive_entries_with_password(archive_path, "")
}

/// Lists entries in a ZIP, TAR.GZ, TAR, or 7z archive using an optional `password`.
/// Returns `ErrorKind::PermissionDenied` ("PASSWORD_REQUIRED") when a 7z header is encrypted and password is missing/wrong.
pub fn list_archive_entries_with_password(
    archive_path: &str,
    password: &str,
) -> io::Result<Vec<ArchiveEntryInfo>> {
    let kind = detect_archive_kind(archive_path);
    match kind {
        ArchiveKind::Zip => {
            let file = BufReader::with_capacity(64 * 1024, File::open(archive_path)?);
            let mut archive = ZipArchive::new(file)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            validate_and_collect_zip_entries(&mut archive)
        }
        ArchiveKind::TarGz
        | ArchiveKind::TarXz
        | ArchiveKind::TarBz2
        | ArchiveKind::TarZst
        | ArchiveKind::Tar => {
            let reader = open_tar_stream(archive_path, kind)?;
            let mut tar = tar::Archive::new(reader);
            let mut out = Vec::new();
            for entry_res in tar.entries()? {
                if out.len() >= MAX_ARCHIVE_ENTRIES {
                    break;
                }
                let entry = entry_res?;
                let raw = entry.path()?.to_string_lossy().into_owned();
                let name = normalize_entry_name(&raw);
                if name.is_empty() || validate_entry_path(&name).is_err() {
                    continue;
                }
                let is_dir = entry.header().entry_type().is_dir() || name.ends_with('/');
                out.push(ArchiveEntryInfo {
                    name: if is_dir && !name.ends_with('/') {
                        format!("{name}/")
                    } else {
                        name
                    },
                    size: entry.size(),
                    compressed_size: entry.size(),
                    is_dir,
                    encrypted: false,
                });
            }
            Ok(out)
        }
        ArchiveKind::SevenZ => {
            let pw = if password.is_empty() {
                sevenz_rust2::Password::empty()
            } else {
                sevenz_rust2::Password::from(password)
            };
            let mut reader = sevenz_rust2::ArchiveReader::open(archive_path, pw).map_err(|e| {
                let msg = e.to_string();
                if is_sevenz_password_err(&msg) {
                    io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
                } else {
                    io::Error::new(io::ErrorKind::InvalidData, msg)
                }
            })?;
            let archive = reader.archive();
            if archive.files.len() > MAX_ARCHIVE_ENTRIES {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "7z archive exceeds entry count limit",
                ));
            }
            let has_aes_folder = archive.blocks.iter().any(|b| {
                b.coders
                    .iter()
                    .any(|c| c.encoder_method_id() == sevenz_rust2::EncoderMethod::ID_AES256_SHA256)
            });
            let mut out = Vec::with_capacity(archive.files.len());
            for entry in &archive.files {
                let name = normalize_entry_name(entry.name());
                if name.is_empty() || validate_entry_path(&name).is_err() {
                    continue;
                }
                let is_dir = entry.is_directory();
                out.push(ArchiveEntryInfo {
                    name: if is_dir && !name.ends_with('/') {
                        format!("{name}/")
                    } else {
                        name
                    },
                    size: entry.size(),
                    compressed_size: entry.size(),
                    is_dir,
                    encrypted: !is_dir && has_aes_folder,
                });
            }
            let _ = &mut reader;
            Ok(out)
        }
        ArchiveKind::Rar => {
            let opts = build_rar_read_options(password);
            let archive =
                rars::ArchiveReader::read_path_with_options(archive_path, opts).map_err(map_rar_error)?;
            let mut out = Vec::new();
            let mut count = 0usize;
            for member in archive.members() {
                count += 1;
                if count > MAX_ARCHIVE_ENTRIES {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "RAR archive exceeds entry count limit",
                    ));
                }
                if member.meta.is_redirection {
                    continue;
                }
                let raw_name = member.meta.name_lossy();
                let name = normalize_entry_name(&raw_name);
                if name.is_empty() || validate_entry_path(&name).is_err() {
                    continue;
                }
                let is_dir = member.meta.is_directory;
                out.push(ArchiveEntryInfo {
                    name: if is_dir && !name.ends_with('/') {
                        format!("{name}/")
                    } else {
                        name
                    },
                    size: member.meta.unpacked_size,
                    compressed_size: member.meta.packed_size,
                    is_dir,
                    encrypted: member.meta.is_encrypted,
                });
            }
            Ok(out)
        }
    }
}

/// Backward-compatible alias for ZIP listing.
pub fn list_zip_entries(zip_path: &str) -> io::Result<Vec<ArchiveEntryInfo>> {
    list_archive_entries(zip_path)
}

/// Extracts all entries (when `inner_prefixes` is empty) or only selected entries/subfolders
/// from a ZIP, TAR.GZ, TAR, or 7z archive into `dest_dir`.
/// When `strip_prefix` is `Some("sub/dir/")`, strips that prefix so pasted files land directly in `dest_dir`.
pub fn extract_archive_entries(
    archive_path: &str,
    inner_prefixes: &[String],
    strip_prefix: Option<&str>,
    dest_dir: &str,
    cancel: &AtomicBool,
) -> io::Result<(u64, u64)> {
    extract_archive_entries_with_progress(
        archive_path,
        inner_prefixes,
        strip_prefix,
        dest_dir,
        cancel,
        None,
        None,
    )
}

/// Same as `extract_archive_entries` with optional live atomic byte/file progress counters.
pub fn extract_archive_entries_with_progress(
    archive_path: &str,
    inner_prefixes: &[String],
    strip_prefix: Option<&str>,
    dest_dir: &str,
    cancel: &AtomicBool,
    bytes_progress: Option<&AtomicU64>,
    files_progress: Option<&AtomicU64>,
) -> io::Result<(u64, u64)> {
    extract_archive_entries_with_password(
        archive_path,
        inner_prefixes,
        strip_prefix,
        dest_dir,
        "",
        cancel,
        bytes_progress,
        files_progress,
    )
}

/// Password-aware extraction with anti-Zip Bomb guardrails and live atomic byte/file progress.
/// Returns `ErrorKind::PermissionDenied` ("PASSWORD_REQUIRED") when a ZIP/7z requires or rejects password.
#[allow(clippy::too_many_arguments)]
pub fn extract_archive_entries_with_password(
    archive_path: &str,
    inner_prefixes: &[String],
    strip_prefix: Option<&str>,
    dest_dir: &str,
    password: &str,
    cancel: &AtomicBool,
    bytes_progress: Option<&AtomicU64>,
    files_progress: Option<&AtomicU64>,
) -> io::Result<(u64, u64)> {
    let dest_root = Path::new(dest_dir);
    fs::create_dir_all(dest_root)?;
    let canon_root = fs::canonicalize(dest_root)?;
    let strip = strip_prefix
        .map(|s| normalize_entry_name(s))
        .unwrap_or_default();

    let compute_target = |raw_name: &str| -> io::Result<Option<PathBuf>> {
        let norm = normalize_entry_name(raw_name);
        if !matches_prefixes(&norm, inner_prefixes) {
            return Ok(None);
        }
        let rel_str = if !strip.is_empty() {
            norm.strip_prefix(&strip).unwrap_or(&norm)
        } else {
            &norm
        };
        let rel = validate_entry_path(rel_str)?;
        if rel.as_os_str().is_empty() {
            return Ok(None);
        }
        let target = canon_root.join(&rel);
        if !target.starts_with(&canon_root) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Path traversal outside destination rejected",
            ));
        }
        Ok(Some(target))
    };

    let mut files_done = 0u64;
    let mut bytes_done = 0u64;
    let mut buf = vec![0u8; 64 * 1024];

    let kind = detect_archive_kind(archive_path);
    match kind {
        ArchiveKind::Zip => {
            let file = BufReader::with_capacity(64 * 1024, File::open(archive_path)?);
            let mut archive = ZipArchive::new(file)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            check_zip_guards(&mut archive)?;

            for i in 0..archive.len() {
                if cancel.load(Ordering::Acquire) {
                    return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                }
                let (norm_name, is_encrypted) = {
                    let raw = archive
                        .by_index_raw(i)
                        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
                    (decode_zip_raw_name(raw.name_raw()), raw.encrypted())
                };
                let Some(target) = compute_target(&norm_name)? else {
                    continue;
                };
                if norm_name.ends_with('/') {
                    fs::create_dir_all(&target)?;
                    continue;
                }
                if is_encrypted && password.is_empty() {
                    return Err(io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED"));
                }
                let mut entry = if is_encrypted {
                    archive.by_index_decrypt(i, password.as_bytes()).map_err(|e| match e {
                        zip::result::ZipError::InvalidPassword
                        | zip::result::ZipError::UnsupportedArchive(_) => {
                            io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
                        }
                        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
                    })?
                } else {
                    archive.by_index(i).map_err(|e| match e {
                        zip::result::ZipError::InvalidPassword => {
                            io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
                        }
                        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
                    })?
                };
                if let Some(parent) = target.parent() {
                    fs::create_dir_all(parent)?;
                }
                let mut out_file = BufWriter::with_capacity(64 * 1024, File::create(&target)?);
                let mut entry_written = 0u64;
                loop {
                    if cancel.load(Ordering::Acquire) {
                        drop(out_file);
                        let _ = fs::remove_file(&target);
                        return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                    }
                    let n = match entry.read(&mut buf) {
                        Ok(n) => n,
                        Err(e) => {
                            drop(out_file);
                            let _ = fs::remove_file(&target);
                            if is_encrypted {
                                return Err(io::Error::new(
                                    io::ErrorKind::PermissionDenied,
                                    "PASSWORD_REQUIRED",
                                ));
                            }
                            return Err(e);
                        }
                    };
                    if n == 0 {
                        break;
                    }
                    entry_written = entry_written.saturating_add(n as u64);
                    bytes_done = bytes_done.saturating_add(n as u64);
                    if let Some(bp) = bytes_progress {
                        bp.fetch_add(n as u64, Ordering::Relaxed);
                    }
                    if entry_written > MAX_SINGLE_UNCOMPRESSED
                        || bytes_done > MAX_TOTAL_UNCOMPRESSED
                    {
                        drop(out_file);
                        let _ = fs::remove_file(&target);
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "Decompressed stream exceeded safety budget",
                        ));
                    }
                    out_file.write_all(&buf[..n])?;
                }
                out_file.flush()?;
                files_done += 1;
                if let Some(fp) = files_progress {
                    fp.fetch_add(1, Ordering::Relaxed);
                }
            }
            Ok((files_done, bytes_done))
        }
        ArchiveKind::TarGz
        | ArchiveKind::TarXz
        | ArchiveKind::TarBz2
        | ArchiveKind::TarZst
        | ArchiveKind::Tar => {
            let reader = open_tar_stream(archive_path, kind)?;
            let mut tar = tar::Archive::new(reader);
            for entry_res in tar.entries()? {
                if cancel.load(Ordering::Acquire) {
                    return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                }
                let mut entry = entry_res?;
                let raw = entry.path()?.to_string_lossy().into_owned();
                let is_dir = entry.header().entry_type().is_dir() || raw.ends_with('/');
                let Some(target) = compute_target(&raw)? else {
                    continue;
                };
                if is_dir {
                    fs::create_dir_all(&target)?;
                    continue;
                }
                if let Some(parent) = target.parent() {
                    fs::create_dir_all(parent)?;
                }
                let mut out_file = BufWriter::with_capacity(64 * 1024, File::create(&target)?);
                let mut entry_written = 0u64;
                loop {
                    if cancel.load(Ordering::Acquire) {
                        drop(out_file);
                        let _ = fs::remove_file(&target);
                        return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                    }
                    let n = entry.read(&mut buf)?;
                    if n == 0 {
                        break;
                    }
                    entry_written = entry_written.saturating_add(n as u64);
                    bytes_done = bytes_done.saturating_add(n as u64);
                    if let Some(bp) = bytes_progress {
                        bp.fetch_add(n as u64, Ordering::Relaxed);
                    }
                    if entry_written > MAX_SINGLE_UNCOMPRESSED
                        || bytes_done > MAX_TOTAL_UNCOMPRESSED
                    {
                        drop(out_file);
                        let _ = fs::remove_file(&target);
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "Decompressed stream exceeded safety budget",
                        ));
                    }
                    out_file.write_all(&buf[..n])?;
                }
                out_file.flush()?;
                files_done += 1;
                if let Some(fp) = files_progress {
                    fp.fetch_add(1, Ordering::Relaxed);
                }
            }
            Ok((files_done, bytes_done))
        }
        ArchiveKind::SevenZ => {
            let pw = if password.is_empty() {
                sevenz_rust2::Password::empty()
            } else {
                sevenz_rust2::Password::from(password)
            };
            let mut reader = sevenz_rust2::ArchiveReader::open(archive_path, pw).map_err(|e| {
                let msg = e.to_string();
                if is_sevenz_password_err(&msg) {
                    io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
                } else {
                    io::Error::new(io::ErrorKind::InvalidData, msg)
                }
            })?;

            let has_aes = reader.archive().blocks.iter().any(|b| {
                b.coders
                    .iter()
                    .any(|c| c.encoder_method_id() == sevenz_rust2::EncoderMethod::ID_AES256_SHA256)
            });
            if has_aes && password.is_empty() {
                return Err(io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED"));
            }

            reader
                .for_each_entries(|entry, data_reader| {
                    if cancel.load(Ordering::Acquire) {
                        return Ok(false);
                    }
                    let norm = normalize_entry_name(entry.name());
                    let target_opt = compute_target(&norm)
                        .map_err(|e| sevenz_rust2::Error::Other(e.to_string().into()))?;
                    let Some(target) = target_opt else {
                        let _ = io::copy(data_reader, &mut io::sink());
                        return Ok(true);
                    };
                    if entry.is_directory() {
                        fs::create_dir_all(&target)?;
                        return Ok(true);
                    }
                    if let Some(parent) = target.parent() {
                        fs::create_dir_all(parent)?;
                    }
                    let mut out_file = BufWriter::with_capacity(64 * 1024, File::create(&target)?);
                    let mut entry_written = 0u64;
                    loop {
                        if cancel.load(Ordering::Acquire) {
                            drop(out_file);
                            let _ = fs::remove_file(&target);
                            return Ok(false);
                        }
                        let n = data_reader.read(&mut buf)?;
                        if n == 0 {
                            break;
                        }
                        entry_written = entry_written.saturating_add(n as u64);
                        bytes_done = bytes_done.saturating_add(n as u64);
                        if let Some(bp) = bytes_progress {
                            bp.fetch_add(n as u64, Ordering::Relaxed);
                        }
                        if entry_written > MAX_SINGLE_UNCOMPRESSED
                            || bytes_done > MAX_TOTAL_UNCOMPRESSED
                        {
                            drop(out_file);
                            let _ = fs::remove_file(&target);
                            return Err(sevenz_rust2::Error::Other(
                                "Decompressed stream exceeded safety budget".into(),
                            ));
                        }
                        out_file.write_all(&buf[..n])?;
                    }
                    out_file.flush()?;
                    files_done += 1;
                    if let Some(fp) = files_progress {
                        fp.fetch_add(1, Ordering::Relaxed);
                    }
                    Ok(true)
                })
                .map_err(|e| {
                    let msg = e.to_string();
                    if is_sevenz_password_err(&msg) || (has_aes && password.is_empty()) {
                        io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
                    } else {
                        io::Error::new(io::ErrorKind::InvalidData, msg)
                    }
                })?;
            if cancel.load(Ordering::Acquire) {
                return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
            }
            Ok((files_done, bytes_done))
        }
        ArchiveKind::Rar => {
            let archive = rars::ArchiveReader::read_path_with_options(
                archive_path,
                build_rar_read_options(password),
            )
            .map_err(map_rar_error)?;
            // Anti-Zip Bomb pre-check across RAR headers
            let mut declared_total = 0u64;
            let mut any_encrypted = false;
            let mut count = 0usize;
            for m in archive.members() {
                count += 1;
                if count > MAX_ARCHIVE_ENTRIES {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "RAR archive exceeds entry count limit",
                    ));
                }
                if m.meta.is_redirection {
                    continue;
                }
                let uncomp = m.meta.unpacked_size;
                let comp = m.meta.packed_size;
                if uncomp > MAX_SINGLE_UNCOMPRESSED {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "RAR entry exceeds safe uncompressed size",
                    ));
                }
                if comp > 0 && uncomp > 10 * 1024 * 1024 && (uncomp / comp) > MAX_COMPRESSION_RATIO {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "RAR compression ratio exceeded safety limit",
                    ));
                }
                declared_total = declared_total.saturating_add(uncomp);
                if declared_total > MAX_TOTAL_UNCOMPRESSED {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "RAR total size exceeded safety limit",
                    ));
                }
                if m.meta.is_encrypted {
                    any_encrypted = true;
                }
            }
            if any_encrypted && password.is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "PASSWORD_REQUIRED",
                ));
            }

            let total_written = std::sync::Arc::new(AtomicU64::new(0));
            let extracted_files = AtomicU64::new(0);
            let live_bp_raw = bytes_progress.map(|bp| bp as *const AtomicU64);
            let live_cancel_raw = cancel as *const AtomicBool;
            archive
                .extract_to_with_options(build_rar_read_options(password), |entry_meta| {
                    if cancel.load(Ordering::Acquire) {
                        return Err(rars::error::Error::Cancelled);
                    }
                    let raw_name = entry_meta.name_lossy();
                    let norm = normalize_entry_name(&raw_name);
                    let target_opt = compute_target(&norm).map_err(rars::error::Error::from)?;
                    let Some(target) = target_opt else {
                        return Ok(Box::new(io::sink()));
                    };
                    if entry_meta.is_directory {
                        fs::create_dir_all(&target).map_err(rars::error::Error::from)?;
                        return Ok(Box::new(io::sink()));
                    }
                    if let Some(parent) = target.parent() {
                        fs::create_dir_all(parent).map_err(rars::error::Error::from)?;
                    }
                    let out_file = BufWriter::with_capacity(
                        64 * 1024,
                        File::create(&target).map_err(rars::error::Error::from)?,
                    );
                    extracted_files.fetch_add(1, Ordering::Relaxed);
                    if let Some(fp) = files_progress {
                        fp.fetch_add(1, Ordering::Relaxed);
                    }
                    Ok(Box::new(GuardedArchiveWriter {
                        inner: out_file,
                        total_written: std::sync::Arc::clone(&total_written),
                        live_bytes: live_bp_raw.map(LiveAtomicU64Ptr),
                        live_cancel: Some(LiveAtomicBoolPtr(live_cancel_raw)),
                        entry_written: 0,
                        max_entry: MAX_SINGLE_UNCOMPRESSED,
                        max_total: MAX_TOTAL_UNCOMPRESSED,
                    }))
                })
                .map_err(|e| {
                    if cancel.load(Ordering::Acquire) {
                        io::Error::new(io::ErrorKind::Interrupted, "Cancelled")
                    } else {
                        map_rar_error(e)
                    }
                })?;

            let final_written = total_written.load(Ordering::Relaxed);
            if cancel.load(Ordering::Acquire) {
                return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
            }
            Ok((extracted_files.load(Ordering::Relaxed), final_written))
        }
    }
}

/// Extracts a SINGLE entry from a ZIP, TAR.GZ, TAR, or 7z directly into `dest_file`
/// for instant direct preview in Velox viewers without extracting the whole archive.
pub fn extract_single_entry_to_file(
    archive_path: &str,
    inner_path: &str,
    dest_file: &str,
    password: &str,
    cancel: &AtomicBool,
) -> io::Result<u64> {
    let want = normalize_entry_name(inner_path);
    let _ = validate_entry_path(&want)?;
    let dst = Path::new(dest_file);
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent)?;
    }

    let mut buf = vec![0u8; 64 * 1024];
    let kind = detect_archive_kind(archive_path);
    match kind {
        ArchiveKind::Zip => {
            let file = BufReader::with_capacity(64 * 1024, File::open(archive_path)?);
            let mut archive = ZipArchive::new(file)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            check_zip_guards(&mut archive)?;

            for i in 0..archive.len() {
                let (norm_name, is_encrypted) = {
                    let raw = archive
                        .by_index_raw(i)
                        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
                    (decode_zip_raw_name(raw.name_raw()), raw.encrypted())
                };
                if norm_name != want {
                    continue;
                }
                if is_encrypted && password.is_empty() {
                    return Err(io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED"));
                }
                let mut entry = if is_encrypted {
                    archive.by_index_decrypt(i, password.as_bytes()).map_err(|e| match e {
                        zip::result::ZipError::InvalidPassword
                        | zip::result::ZipError::UnsupportedArchive(_) => {
                            io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
                        }
                        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
                    })?
                } else {
                    archive
                        .by_index(i)
                        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?
                };
                let mut out_file = BufWriter::with_capacity(64 * 1024, File::create(dst)?);
                let mut written = 0u64;
                loop {
                    if cancel.load(Ordering::Acquire) {
                        drop(out_file);
                        let _ = fs::remove_file(dst);
                        return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                    }
                    let n = match entry.read(&mut buf) {
                        Ok(n) => n,
                        Err(e) => {
                            drop(out_file);
                            let _ = fs::remove_file(dst);
                            if is_encrypted {
                                return Err(io::Error::new(
                                    io::ErrorKind::PermissionDenied,
                                    "PASSWORD_REQUIRED",
                                ));
                            }
                            return Err(e);
                        }
                    };
                    if n == 0 {
                        break;
                    }
                    written = written.saturating_add(n as u64);
                    if written > MAX_SINGLE_UNCOMPRESSED {
                        drop(out_file);
                        let _ = fs::remove_file(dst);
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "Entry exceeded safe uncompressed budget",
                        ));
                    }
                    out_file.write_all(&buf[..n])?;
                }
                out_file.flush()?;
                return Ok(written);
            }
            Err(io::Error::new(io::ErrorKind::NotFound, "Entry not found"))
        }
        ArchiveKind::TarGz
        | ArchiveKind::TarXz
        | ArchiveKind::TarBz2
        | ArchiveKind::TarZst
        | ArchiveKind::Tar => {
            let reader = open_tar_stream(archive_path, kind)?;
            let mut tar = tar::Archive::new(reader);
            for entry_res in tar.entries()? {
                let mut entry = entry_res?;
                let raw = normalize_entry_name(&entry.path()?.to_string_lossy());
                if raw != want {
                    continue;
                }
                let mut out_file = BufWriter::with_capacity(64 * 1024, File::create(dst)?);
                let mut written = 0u64;
                loop {
                    if cancel.load(Ordering::Acquire) {
                        drop(out_file);
                        let _ = fs::remove_file(dst);
                        return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                    }
                    let n = entry.read(&mut buf)?;
                    if n == 0 {
                        break;
                    }
                    written = written.saturating_add(n as u64);
                    if written > MAX_SINGLE_UNCOMPRESSED {
                        drop(out_file);
                        let _ = fs::remove_file(dst);
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "Entry exceeded safe uncompressed budget",
                        ));
                    }
                    out_file.write_all(&buf[..n])?;
                }
                out_file.flush()?;
                return Ok(written);
            }
            Err(io::Error::new(io::ErrorKind::NotFound, "Entry not found"))
        }
        ArchiveKind::SevenZ => {
            let pw = if password.is_empty() {
                sevenz_rust2::Password::empty()
            } else {
                sevenz_rust2::Password::from(password)
            };
            let mut reader = sevenz_rust2::ArchiveReader::open(archive_path, pw).map_err(|e| {
                let msg = e.to_string();
                if is_sevenz_password_err(&msg) {
                    io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
                } else {
                    io::Error::new(io::ErrorKind::InvalidData, msg)
                }
            })?;
            let has_aes = reader.archive().blocks.iter().any(|b| {
                b.coders
                    .iter()
                    .any(|c| c.encoder_method_id() == sevenz_rust2::EncoderMethod::ID_AES256_SHA256)
            });
            if has_aes && password.is_empty() {
                return Err(io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED"));
            }

            let mut found = false;
            let mut written = 0u64;
            reader
                .for_each_entries(|entry, data_reader| {
                    if cancel.load(Ordering::Acquire) {
                        return Ok(false);
                    }
                    let norm = normalize_entry_name(entry.name());
                    if norm != want {
                        let _ = io::copy(data_reader, &mut io::sink());
                        return Ok(true);
                    }
                    let mut out_file = BufWriter::with_capacity(64 * 1024, File::create(dst)?);
                    loop {
                        if cancel.load(Ordering::Acquire) {
                            drop(out_file);
                            let _ = fs::remove_file(dst);
                            return Err(sevenz_rust2::Error::Other("Cancelled".into()));
                        }
                        let n = data_reader.read(&mut buf)?;
                        if n == 0 {
                            break;
                        }
                        written = written.saturating_add(n as u64);
                        if written > MAX_SINGLE_UNCOMPRESSED {
                            drop(out_file);
                            let _ = fs::remove_file(dst);
                            return Err(sevenz_rust2::Error::Other(
                                "Entry exceeded safe uncompressed budget".into(),
                            ));
                        }
                        out_file.write_all(&buf[..n])?;
                    }
                    out_file.flush()?;
                    found = true;
                    Ok(false) // stop early once extracted!
                })
                .map_err(|e| {
                    let msg = e.to_string();
                    if is_sevenz_password_err(&msg) || (has_aes && password.is_empty()) {
                        io::Error::new(io::ErrorKind::PermissionDenied, "PASSWORD_REQUIRED")
                    } else {
                        io::Error::new(io::ErrorKind::InvalidData, msg)
                    }
                })?;
            if found {
                Ok(written)
            } else {
                Err(io::Error::new(io::ErrorKind::NotFound, "Entry not found"))
            }
        }
        ArchiveKind::Rar => {
            let archive = rars::ArchiveReader::read_path_with_options(
                archive_path,
                build_rar_read_options(password),
            )
            .map_err(map_rar_error)?;
            let found = AtomicBool::new(false);
            let total_written = std::sync::Arc::new(AtomicU64::new(0));
            let live_cancel_raw = cancel as *const AtomicBool;
            let extract_res = archive.extract_to_with_options(
                build_rar_read_options(password),
                |entry_meta| {
                    // Stop immediately once our single target entry has been extracted!
                    if found.load(Ordering::Acquire) || cancel.load(Ordering::Acquire) {
                        return Err(rars::error::Error::Cancelled);
                    }
                    if entry_meta.is_directory {
                        return Ok(Box::new(io::sink()));
                    }
                    let raw_name = entry_meta.name_lossy();
                    let norm = normalize_entry_name(&raw_name);
                    if norm != want {
                        return Ok(Box::new(io::sink()));
                    }
                    let out_file = BufWriter::with_capacity(
                        64 * 1024,
                        File::create(dst).map_err(rars::error::Error::from)?,
                    );
                    found.store(true, Ordering::Release);
                    Ok(Box::new(GuardedArchiveWriter {
                        inner: out_file,
                        total_written: std::sync::Arc::clone(&total_written),
                        live_bytes: None,
                        live_cancel: Some(LiveAtomicBoolPtr(live_cancel_raw)),
                        entry_written: 0,
                        max_entry: MAX_SINGLE_UNCOMPRESSED,
                        max_total: MAX_SINGLE_UNCOMPRESSED,
                    }))
                },
            );

            match extract_res {
                Ok(()) => {}
                Err(rars::error::Error::Cancelled)
                    if found.load(Ordering::Acquire) && !cancel.load(Ordering::Acquire) =>
                {
                    // Intentional early-stop right after target entry finished writing & flushing
                }
                Err(e) => {
                    if cancel.load(Ordering::Acquire) {
                        let _ = fs::remove_file(dst);
                        return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                    }
                    return Err(map_rar_error(e));
                }
            }

            if found.load(Ordering::Acquire) {
                Ok(total_written.load(Ordering::Relaxed))
            } else {
                Err(io::Error::new(io::ErrorKind::NotFound, "Entry not found"))
            }
        }
    }
}

pub fn extract_zip_to_dir(
    zip_path: &str,
    dest_dir: &str,
    cancel: &AtomicBool,
) -> io::Result<(u64, u64)> {
    extract_archive_entries(zip_path, &[], None, dest_dir, cancel)
}

/// Removes selected entries from a `.zip` archive atomically using `raw_copy_file`
/// (used when cutting a file/folder out of a ZIP and moving it elsewhere).
pub fn delete_zip_entries(
    zip_path: &str,
    inner_prefixes: &[String],
    cancel: &AtomicBool,
) -> io::Result<u64> {
    if inner_prefixes.is_empty() {
        return Ok(0);
    }
    let src_file = BufReader::with_capacity(64 * 1024, File::open(zip_path)?);
    let mut archive = ZipArchive::new(src_file)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    check_zip_guards(&mut archive)?;

    let tmp_path = format!("{zip_path}.velox_tmp_{}_{}", std::process::id(), next_tmp_seq());
    let mut removed = 0u64;
    let write_res: io::Result<()> = (|| {
        let out_file = BufWriter::with_capacity(64 * 1024, File::create(&tmp_path)?);
        let mut zw = ZipWriter::new(out_file);
        for i in 0..archive.len() {
            if cancel.load(Ordering::Acquire) {
                return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
            }
            let entry = archive
                .by_index_raw(i)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            let norm_name = decode_zip_raw_name(entry.name_raw());
            if matches_prefixes(&norm_name, inner_prefixes) {
                removed += 1;
                continue;
            }
            zw.raw_copy_file(entry)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
        }
        let buf_out = zw
            .finish()
            .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
        let mut inner = buf_out;
        inner.flush()?;
        Ok(())
    })();

    if let Err(e) = write_res {
        let _ = fs::remove_file(&tmp_path);
        return Err(e);
    }
    drop(archive);
    fs::rename(&tmp_path, zip_path)?;
    Ok(removed)
}

/// Atomically adds/pastes local files or directories INTO an existing `.zip` under `inner_prefix`.
pub fn add_paths_to_zip(
    zip_path: &str,
    src_paths: &[String],
    inner_prefix: &str,
    level: u8,
    cancel: &AtomicBool,
) -> io::Result<(u64, u64)> {
    add_paths_to_zip_with_progress(zip_path, src_paths, inner_prefix, level, cancel, None, None)
}

/// Atomically adds/pastes local files or directories INTO an existing `.zip` with live atomic progress.
pub fn add_paths_to_zip_with_progress(
    zip_path: &str,
    src_paths: &[String],
    inner_prefix: &str,
    level: u8,
    cancel: &AtomicBool,
    bytes_done: Option<&AtomicU64>,
    files_done: Option<&AtomicU64>,
) -> io::Result<(u64, u64)> {
    if src_paths.is_empty() {
        return Ok((0, 0));
    }
    let clean_prefix = normalize_entry_name(inner_prefix);
    let prefix_dir = if clean_prefix.is_empty() {
        String::new()
    } else if clean_prefix.ends_with('/') {
        clean_prefix
    } else {
        format!("{clean_prefix}/")
    };
    if !prefix_dir.is_empty() {
        let _ = validate_entry_path(&prefix_dir)?;
    }

    let canon_zip = fs::canonicalize(zip_path).ok();
    let filtered_srcs: Vec<String> = src_paths
        .iter()
        .filter(|sp| {
            let Some(ref cz) = canon_zip else { return true };
            match fs::canonicalize(sp) {
                Ok(cs) => cs != *cz && !cz.starts_with(&cs),
                Err(_) => true,
            }
        })
        .cloned()
        .collect();
    if filtered_srcs.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Cannot add an archive into itself",
        ));
    }

    let src_file = BufReader::with_capacity(64 * 1024, File::open(zip_path)?);
    let mut archive = ZipArchive::new(src_file)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    check_zip_guards(&mut archive)?;

    let opts = match level {
        LEVEL_STORE => SimpleFileOptions::default().compression_method(CompressionMethod::Stored),
        LEVEL_FAST => SimpleFileOptions::default()
            .compression_method(CompressionMethod::Deflated)
            .compression_level(Some(1)),
        LEVEL_MAX => SimpleFileOptions::default()
            .compression_method(CompressionMethod::Deflated)
            .compression_level(Some(9)),
        _ => SimpleFileOptions::default()
            .compression_method(CompressionMethod::Deflated)
            .compression_level(Some(6)),
    };

    let tmp_path = format!("{zip_path}.velox_add_{}_{}", std::process::id(), next_tmp_seq());
    let mut files_added = 0u64;
    let mut bytes_added = 0u64;
    let mut buf = vec![0u8; 64 * 1024];

    // Collect top-level names being added (only for existing paths) so we avoid deleting entries
    // whose replacement source does not exist on disk.
    let mut incoming_prefixes: Vec<String> = Vec::with_capacity(filtered_srcs.len());
    for sp in &filtered_srcs {
        let p = Path::new(sp);
        if !p.exists() {
            continue;
        }
        if let Some(bn) = p.file_name().and_then(|s| s.to_str()) {
            incoming_prefixes.push(format!("{prefix_dir}{bn}"));
        }
    }

    fn add_rec<W: Write + Seek>(
        zw: &mut ZipWriter<W>,
        opts: SimpleFileOptions,
        path: &Path,
        entry_name: &str,
        cancel: &AtomicBool,
        bytes_done: Option<&AtomicU64>,
        files_done: Option<&AtomicU64>,
        buf: &mut [u8],
        files_added: &mut u64,
        bytes_added: &mut u64,
    ) -> io::Result<()> {
        if cancel.load(Ordering::Acquire) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
        }
        let meta = fs::symlink_metadata(path)?;
        if meta.file_type().is_symlink() {
            return Ok(());
        }
        if meta.is_dir() {
            let d = format!("{}/", entry_name.trim_end_matches('/'));
            zw.add_directory(d.clone(), opts)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
            for item in fs::read_dir(path)? {
                let item = item?;
                let child = item.path();
                let nm = item.file_name().to_string_lossy().into_owned();
                add_rec(
                    zw, opts, &child, &format!("{d}{nm}"), cancel, bytes_done, files_done, buf,
                    files_added, bytes_added,
                )?;
            }
        } else {
            zw.start_file(entry_name, opts)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
            let mut f = File::open(path)?;
            loop {
                if cancel.load(Ordering::Acquire) {
                    return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                }
                let n = f.read(buf)?;
                if n == 0 {
                    break;
                }
                zw.write_all(&buf[..n])?;
                *bytes_added = bytes_added.saturating_add(n as u64);
                if let Some(bd) = bytes_done {
                    bd.fetch_add(n as u64, Ordering::Relaxed);
                }
            }
            *files_added += 1;
            if let Some(fd) = files_done {
                fd.fetch_add(1, Ordering::Relaxed);
            }
        }
        Ok(())
    }

    let write_res: io::Result<()> = (|| {
        let out_file = BufWriter::with_capacity(64 * 1024, File::create(&tmp_path)?);
        let mut zw = ZipWriter::new(out_file);
        for i in 0..archive.len() {
            if cancel.load(Ordering::Acquire) {
                return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
            }
            let entry = archive
                .by_index_raw(i)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            let norm_name = decode_zip_raw_name(entry.name_raw());
            if matches_prefixes(&norm_name, &incoming_prefixes) {
                continue;
            }
            zw.raw_copy_file(entry)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
        }
        for sp in &filtered_srcs {
            let p = Path::new(sp);
            if !p.exists() {
                continue;
            }
            let base = p.file_name().and_then(|s| s.to_str()).unwrap_or("file");
            let entry_name = format!("{prefix_dir}{base}");
            let _ = validate_entry_path(&entry_name)?;
            add_rec(
                &mut zw, opts, p, &entry_name, cancel, bytes_done, files_done, &mut buf,
                &mut files_added, &mut bytes_added,
            )?;
        }
        let mut inner = zw
            .finish()
            .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
        inner.flush()?;
        Ok(())
    })();

    if let Err(e) = write_res {
        let _ = fs::remove_file(&tmp_path);
        return Err(e);
    }
    drop(archive);
    fs::rename(&tmp_path, zip_path)?;
    Ok((files_added, bytes_added))
}

/// Atomically renames a file or directory prefix inside an existing `.zip` archive.
pub fn rename_zip_entry(
    zip_path: &str,
    old_inner: &str,
    new_inner: &str,
    cancel: &AtomicBool,
) -> io::Result<u64> {
    let old_norm = normalize_entry_name(old_inner);
    let new_norm = normalize_entry_name(new_inner);
    let _ = validate_entry_path(&old_norm)?;
    let _ = validate_entry_path(&new_norm)?;
    if old_norm.is_empty() || new_norm.is_empty() || old_norm == new_norm {
        return Ok(0);
    }

    let src_file = BufReader::with_capacity(64 * 1024, File::open(zip_path)?);
    let mut archive = ZipArchive::new(src_file)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    check_zip_guards(&mut archive)?;

    let old_trim = old_norm.trim_end_matches('/');
    let new_trim = new_norm.trim_end_matches('/');
    let tmp_path = format!("{zip_path}.velox_ren_{}_{}", std::process::id(), next_tmp_seq());
    let mut renamed = 0u64;

    let write_res: io::Result<()> = (|| {
        let out_file = BufWriter::with_capacity(64 * 1024, File::create(&tmp_path)?);
        let mut zw = ZipWriter::new(out_file);
        for i in 0..archive.len() {
            if cancel.load(Ordering::Acquire) {
                return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
            }
            let entry = archive
                .by_index_raw(i)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
            let norm = decode_zip_raw_name(entry.name_raw());
            let norm_trim = norm.trim_end_matches('/');
            let replaced = if norm_trim == old_trim {
                Some(if norm.ends_with('/') {
                    format!("{new_trim}/")
                } else {
                    new_trim.to_string()
                })
            } else if norm.starts_with(old_trim) && norm.as_bytes().get(old_trim.len()) == Some(&b'/') {
                Some(format!("{new_trim}{}", &norm[old_trim.len()..]))
            } else {
                None
            };
            if let Some(target_name) = replaced {
                renamed += 1;
                zw.raw_copy_file_rename(entry, target_name)
                    .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
            } else {
                zw.raw_copy_file(entry)
                    .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
            }
        }
        let mut inner = zw
            .finish()
            .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
        inner.flush()?;
        Ok(())
    })();

    if let Err(e) = write_res {
        let _ = fs::remove_file(&tmp_path);
        return Err(e);
    }
    drop(archive);
    fs::rename(&tmp_path, zip_path)?;
    Ok(renamed)
}

struct ProgressReader<'a, R: Read> {
    inner: R,
    cancel: &'a AtomicBool,
    bytes_progress: Option<&'a AtomicU64>,
}

impl<'a, R: Read> Read for ProgressReader<'a, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.cancel.load(Ordering::Acquire) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
        }
        let n = self.inner.read(buf)?;
        if n > 0 {
            if let Some(bp) = self.bytes_progress {
                bp.fetch_add(n as u64, Ordering::Relaxed);
            }
        }
        Ok(n)
    }
}

/// Compresses files/directories into ZIP (Store/Fast/Normal/Max), TAR.GZ, or 7-Zip (`.7z`).
pub fn compress_paths(
    src_paths: &[String],
    dest_path: &str,
    format: u8,
    level: u8,
    cancel: &AtomicBool,
) -> io::Result<(u64, u64)> {
    compress_paths_with_progress(src_paths, dest_path, format, level, cancel, None, None)
}

/// Same as `compress_paths` with optional live atomic byte/file progress counters.
pub fn compress_paths_with_progress(
    src_paths: &[String],
    dest_path: &str,
    format: u8,
    level: u8,
    cancel: &AtomicBool,
    bytes_progress: Option<&AtomicU64>,
    files_progress: Option<&AtomicU64>,
) -> io::Result<(u64, u64)> {
    compress_paths_with_password(
        src_paths,
        dest_path,
        format,
        level,
        "",
        cancel,
        bytes_progress,
        files_progress,
    )
}

/// Password-aware compression supporting AES-256 for both ZIP and 7z, plus TAR.GZ.
#[allow(clippy::too_many_arguments)]
pub fn compress_paths_with_password(
    src_paths: &[String],
    dest_path: &str,
    format: u8,
    level: u8,
    password: &str,
    cancel: &AtomicBool,
    bytes_progress: Option<&AtomicU64>,
    files_progress: Option<&AtomicU64>,
) -> io::Result<(u64, u64)> {
    let res = match format {
        FMT_TAR_GZ => {
            compress_tar_gz(src_paths, dest_path, level, cancel, bytes_progress, files_progress)
        }
        FMT_SEVEN_Z => compress_seven_z(
            src_paths,
            dest_path,
            password,
            cancel,
            bytes_progress,
            files_progress,
        ),
        _ => compress_zip(
            src_paths,
            dest_path,
            level,
            password,
            cancel,
            bytes_progress,
            files_progress,
        ),
    };
    if res.is_err() && cancel.load(Ordering::Acquire) {
        let _ = fs::remove_file(dest_path);
    }
    res
}

pub fn compress_paths_to_zip(
    src_paths: &[String],
    dest_zip: &str,
    cancel: &AtomicBool,
) -> io::Result<(u64, u64)> {
    compress_zip(src_paths, dest_zip, LEVEL_NORMAL, "", cancel, None, None)
}

fn is_precompressed_extension(path: &Path) -> bool {
    let Some(ext) = path.extension().and_then(|e| e.to_str()) else {
        return false;
    };
    matches!(
        ext.to_ascii_lowercase().as_str(),
        "jpg"
            | "jpeg"
            | "png"
            | "webp"
            | "gif"
            | "heic"
            | "heif"
            | "avif"
            | "mp4"
            | "mkv"
            | "webm"
            | "mov"
            | "m4v"
            | "3gp"
            | "mp3"
            | "aac"
            | "m4a"
            | "ogg"
            | "opus"
            | "flac"
            | "zip"
            | "7z"
            | "rar"
            | "gz"
            | "tgz"
            | "xz"
            | "bz2"
            | "zst"
            | "apk"
            | "aab"
            | "jar"
            | "pdf"
            | "docx"
            | "xlsx"
            | "pptx"
    )
}

fn compress_zip(
    src_paths: &[String],
    dest_zip: &str,
    level: u8,
    password: &str,
    cancel: &AtomicBool,
    bytes_progress: Option<&AtomicU64>,
    files_progress: Option<&AtomicU64>,
) -> io::Result<(u64, u64)> {
    let out_file = BufWriter::with_capacity(64 * 1024, File::create(dest_zip)?);
    let canon_dest = fs::canonicalize(dest_zip).ok();
    let mut zw = ZipWriter::new(out_file);
    let base_opts = match level {
        LEVEL_STORE => SimpleFileOptions::default().compression_method(CompressionMethod::Stored),
        LEVEL_FAST => SimpleFileOptions::default()
            .compression_method(CompressionMethod::Deflated)
            .compression_level(Some(1)),
        LEVEL_MAX => SimpleFileOptions::default()
            .compression_method(CompressionMethod::Deflated)
            .compression_level(Some(9)),
        _ => SimpleFileOptions::default()
            .compression_method(CompressionMethod::Deflated)
            .compression_level(Some(6)),
    };
    let opts = if !password.is_empty() {
        base_opts.with_aes_encryption(zip::AesMode::Aes256, password)
    } else {
        base_opts
    };
    let store_base = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
    let store_opts = if !password.is_empty() {
        store_base.with_aes_encryption(zip::AesMode::Aes256, password)
    } else {
        store_base
    };
    let smart_store = level == LEVEL_FAST || level == LEVEL_NORMAL;
    let mut files_done = 0u64;
    let mut bytes_done = 0u64;
    let mut buf = vec![0u8; 64 * 1024];

    #[allow(clippy::too_many_arguments)]
    fn add_recursive<'a, W: Write + Seek>(
        zw: &mut ZipWriter<W>,
        opts: zip::write::FileOptions<'a, '_, ()>,
        store_opts: zip::write::FileOptions<'a, '_, ()>,
        smart_store: bool,
        dir_opts: SimpleFileOptions,
        path: &Path,
        prefix: &str,
        canon_dest: Option<&Path>,
        cancel: &AtomicBool,
        bytes_progress: Option<&AtomicU64>,
        files_progress: Option<&AtomicU64>,
        buf: &mut [u8],
        files_done: &mut u64,
        bytes_done: &mut u64,
    ) -> io::Result<()> {
        if cancel.load(Ordering::Acquire) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
        }
        if let Some(cd) = canon_dest {
            if let Ok(cp) = fs::canonicalize(path) {
                if cp == cd {
                    return Ok(());
                }
            }
        }
        let meta = fs::symlink_metadata(path)?;
        if meta.file_type().is_symlink() {
            return Ok(());
        }
        if meta.is_dir() {
            let dir_entry = format!("{prefix}/");
            zw.add_directory(dir_entry, dir_opts)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
            for item in fs::read_dir(path)? {
                let item = item?;
                let child = item.path();
                let name = item.file_name().to_string_lossy().into_owned();
                let child_prefix = format!("{prefix}/{name}");
                add_recursive(
                    zw,
                    opts,
                    store_opts,
                    smart_store,
                    dir_opts,
                    &child,
                    &child_prefix,
                    canon_dest,
                    cancel,
                    bytes_progress,
                    files_progress,
                    buf,
                    files_done,
                    bytes_done,
                )?;
            }
        } else {
            let file_opts = if smart_store && is_precompressed_extension(path) {
                store_opts
            } else {
                opts
            };
            zw.start_file(prefix, file_opts)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
            let mut f = File::open(path)?;
            loop {
                if cancel.load(Ordering::Acquire) {
                    return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
                }
                let n = f.read(buf)?;
                if n == 0 {
                    break;
                }
                zw.write_all(&buf[..n])?;
                *bytes_done = bytes_done.saturating_add(n as u64);
                if let Some(bp) = bytes_progress {
                    bp.fetch_add(n as u64, Ordering::Relaxed);
                }
            }
            *files_done += 1;
            if let Some(fp) = files_progress {
                fp.fetch_add(1, Ordering::Relaxed);
            }
        }
        Ok(())
    }

    for sp in src_paths {
        let p = Path::new(sp);
        if !p.exists() {
            continue;
        }
        let base_name = p
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("file")
            .to_string();
        add_recursive(
            &mut zw,
            opts,
            store_opts,
            smart_store,
            base_opts,
            p,
            &base_name,
            canon_dest.as_deref(),
            cancel,
            bytes_progress,
            files_progress,
            &mut buf,
            &mut files_done,
            &mut bytes_done,
        )?;
    }

    let mut buf_out = zw
        .finish()
        .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
    buf_out.flush()?;
    Ok((files_done, bytes_done))
}

fn compress_tar_gz(
    src_paths: &[String],
    dest_path: &str,
    level: u8,
    cancel: &AtomicBool,
    bytes_progress: Option<&AtomicU64>,
    files_progress: Option<&AtomicU64>,
) -> io::Result<(u64, u64)> {
    let out_file = BufWriter::with_capacity(64 * 1024, File::create(dest_path)?);
    let canon_dest = fs::canonicalize(dest_path).ok();
    let gz_lvl = match level {
        LEVEL_STORE => GzCompression::none(),
        LEVEL_FAST => GzCompression::fast(),
        LEVEL_MAX => GzCompression::best(),
        _ => GzCompression::default(),
    };
    let enc = GzEncoder::new(out_file, gz_lvl);
    let mut tar = tar::Builder::new(enc);
    let mut files_done = 0u64;
    let mut bytes_done = 0u64;

    #[allow(clippy::too_many_arguments)]
    fn add_tar<W: Write>(
        tar: &mut tar::Builder<GzEncoder<W>>,
        path: &Path,
        prefix: &str,
        canon_dest: Option<&Path>,
        cancel: &AtomicBool,
        bytes_progress: Option<&AtomicU64>,
        files_progress: Option<&AtomicU64>,
        files_done: &mut u64,
        bytes_done: &mut u64,
    ) -> io::Result<()> {
        if cancel.load(Ordering::Acquire) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
        }
        if let Some(cd) = canon_dest {
            if let Ok(cp) = fs::canonicalize(path) {
                if cp == cd {
                    return Ok(());
                }
            }
        }
        let meta = fs::symlink_metadata(path)?;
        if meta.file_type().is_symlink() {
            return Ok(());
        }
        if meta.is_dir() {
            tar.append_dir(prefix, path)?;
            for item in fs::read_dir(path)? {
                let item = item?;
                let child = item.path();
                let name = item.file_name().to_string_lossy().into_owned();
                add_tar(
                    tar,
                    &child,
                    &format!("{prefix}/{name}"),
                    canon_dest,
                    cancel,
                    bytes_progress,
                    files_progress,
                    files_done,
                    bytes_done,
                )?;
            }
        } else {
            let f = File::open(path)?;
            let len = meta.len();
            let mut header = tar::Header::new_gnu();
            header.set_size(len);
            header.set_mode(0o644);
            header.set_cksum();
            let reader = ProgressReader {
                inner: BufReader::with_capacity(64 * 1024, f),
                cancel,
                bytes_progress,
            };
            tar.append_data(&mut header, prefix, reader)?;
            *files_done += 1;
            *bytes_done = bytes_done.saturating_add(len);
            if let Some(fp) = files_progress {
                fp.fetch_add(1, Ordering::Relaxed);
            }
        }
        Ok(())
    }

    for sp in src_paths {
        let p = Path::new(sp);
        if !p.exists() {
            continue;
        }
        let base_name = p
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("file")
            .to_string();
        add_tar(
            &mut tar,
            p,
            &base_name,
            canon_dest.as_deref(),
            cancel,
            bytes_progress,
            files_progress,
            &mut files_done,
            &mut bytes_done,
        )?;
    }

    let enc = tar.into_inner()?;
    let mut buf_out = enc.finish()?;
    buf_out.flush()?;
    Ok((files_done, bytes_done))
}

fn compress_seven_z(
    src_paths: &[String],
    dest_path: &str,
    password: &str,
    cancel: &AtomicBool,
    bytes_progress: Option<&AtomicU64>,
    files_progress: Option<&AtomicU64>,
) -> io::Result<(u64, u64)> {
    let mut sz = sevenz_rust2::ArchiveWriter::create(dest_path)
        .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
    let canon_dest = fs::canonicalize(dest_path).ok();
    if !password.is_empty() {
        let aes = sevenz_rust2::EncoderConfiguration::new(sevenz_rust2::EncoderMethod::AES256_SHA256)
            .with_options(sevenz_rust2::encoder_options::EncoderOptions::Aes(
                sevenz_rust2::encoder_options::AesEncoderOptions::new(
                    sevenz_rust2::Password::from(password),
                ),
            ));
        let lzma2 = sevenz_rust2::EncoderConfiguration::new(sevenz_rust2::EncoderMethod::LZMA2);
        sz.set_content_methods(vec![aes, lzma2]);
    }
    let mut files_done = 0u64;
    let mut bytes_done = 0u64;

    #[allow(clippy::too_many_arguments)]
    fn add_7z(
        sz: &mut sevenz_rust2::ArchiveWriter<File>,
        path: &Path,
        prefix: &str,
        canon_dest: Option<&Path>,
        cancel: &AtomicBool,
        bytes_progress: Option<&AtomicU64>,
        files_progress: Option<&AtomicU64>,
        files_done: &mut u64,
        bytes_done: &mut u64,
    ) -> io::Result<()> {
        if cancel.load(Ordering::Acquire) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "Cancelled"));
        }
        if let Some(cd) = canon_dest {
            if let Ok(cp) = fs::canonicalize(path) {
                if cp == cd {
                    return Ok(());
                }
            }
        }
        let meta = fs::symlink_metadata(path)?;
        if meta.file_type().is_symlink() {
            return Ok(());
        }
        if meta.is_dir() {
            let entry = sevenz_rust2::ArchiveEntry::new_directory(prefix);
            sz.push_archive_entry::<&[u8]>(entry, None)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
            for item in fs::read_dir(path)? {
                let item = item?;
                let child = item.path();
                let name = item.file_name().to_string_lossy().into_owned();
                add_7z(
                    sz,
                    &child,
                    &format!("{prefix}/{name}"),
                    canon_dest,
                    cancel,
                    bytes_progress,
                    files_progress,
                    files_done,
                    bytes_done,
                )?;
            }
        } else {
            let entry = sevenz_rust2::ArchiveEntry::from_path(path, prefix.to_string());
            let f = ProgressReader {
                inner: BufReader::with_capacity(64 * 1024, File::open(path)?),
                cancel,
                bytes_progress,
            };
            let len = meta.len();
            sz.push_archive_entry(entry, Some(f))
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
            *files_done += 1;
            *bytes_done = bytes_done.saturating_add(len);
            if let Some(fp) = files_progress {
                fp.fetch_add(1, Ordering::Relaxed);
            }
        }
        Ok(())
    }

    for sp in src_paths {
        let p = Path::new(sp);
        if !p.exists() {
            continue;
        }
        let base_name = p
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("file")
            .to_string();
        add_7z(
            &mut sz,
            p,
            &base_name,
            canon_dest.as_deref(),
            cancel,
            bytes_progress,
            files_progress,
            &mut files_done,
            &mut bytes_done,
        )?;
    }

    sz.finish()
        .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
    Ok((files_done, bytes_done))
}
