//! Fase 1 (Hardened): Binary format sniffer, safe `fd` -> `mmap` / bounded streaming-temp loader
//! (NO `memfd_create`, deterministic error cleanup), anti-Zip Bomb OPC inspection, and streaming
//! pure-Rust OOXML decryption (Agile AES-CBC + HMAC dataIntegrity + spinCount DoS guard & Standard AES-ECB).

use aes::cipher::{block_padding::NoPadding, BlockModeDecrypt, KeyInit, KeyIvInit};
use base64::Engine as _;
use hmac::{Hmac, Mac};
use memmap2::{Mmap, MmapOptions};
use sha1::Sha1;
use sha2::{Digest, Sha256, Sha384, Sha512};
use std::fs::File;
use std::io::{self, BufWriter, Cursor, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

/// Hard cap on streaming non-seekable pipe/cloud FDs to prevent infinite-pipe disk exhaustion (1 GiB).
const MAX_PIPE_STREAM_BYTES: u64 = 1024 * 1024 * 1024;
/// Hard cap on MS-OFFCRYPTO Agile PBKDF spinCount to prevent CPU DoS (`spinCount = u32::MAX`).
const MAX_OOXML_SPIN_COUNT: u32 = 10_000_000;
/// Hard cap on decrypted OOXML package size (512 MiB).
const MAX_OOXML_DECRYPTED_BYTES: u64 = 512 * 1024 * 1024;

/// Detected document kind for `DocumentRouterActivity` & internal viewer dispatch.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum SniffedKind {
    Unknown = 0,
    Pdf = 1,
    Image = 2,
    Text = 3,
    SheetXlsx = 4,
    SheetXlsb = 5,
    SheetXls = 6,
    SheetOds = 7,
    SheetCsv = 8,
    WordDocx = 9,
    SlidePptx = 10,
    EncryptedOoxml = 11,
}

/// Safe memory-mapped backing that deletes any temporary stream/decrypted file deterministically on Drop.
pub struct SafeMappedFile {
    pub mmap: Option<Mmap>,
    source_path: Option<PathBuf>,
    temp_cleanup: Option<PathBuf>,
}

impl SafeMappedFile {
    pub fn from_path(path: &str) -> io::Result<Self> {
        // Validate regular file BEFORE File::open so FIFOs/device nodes never block the thread!
        let meta = std::fs::metadata(path)?;
        if !meta.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Path is not a regular file",
            ));
        }
        let len = meta.len();
        let file = File::open(path)?;
        if len == 0 {
            return Ok(Self {
                mmap: None,
                source_path: Some(PathBuf::from(path)),
                temp_cleanup: None,
            });
        }
        let mmap = unsafe { MmapOptions::new().map(&file)? };
        Ok(Self {
            mmap: Some(mmap),
            source_path: Some(PathBuf::from(path)),
            temp_cleanup: None,
        })
    }

    /// Maps a seekable raw FD directly (zero-copy!), or streams non-seekable pipes/cloud FDs
    /// into a private temp file inside `cache_dir` (NEVER `memfd_create`) with strict size cap
    /// and deterministic cleanup on partial write failure.
    #[cfg(unix)]
    pub fn from_fd(raw_fd: i32, cache_dir: Option<&Path>) -> io::Result<Self> {
        use std::os::unix::io::FromRawFd;

        if raw_fd < 0 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "Invalid fd"));
        }
        let dup_fd = unsafe { libc::dup(raw_fd) };
        if dup_fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let mut file = unsafe { File::from_raw_fd(dup_fd) };

        if let Ok(meta) = file.metadata() {
            if meta.is_file() && meta.len() > 0 {
                if let Ok(mmap) = unsafe { MmapOptions::new().map(&file) } {
                    return Ok(Self {
                        mmap: Some(mmap),
                        source_path: None,
                        temp_cleanup: None,
                    });
                }
            }
        }

        let (tmp_file, tmp_path) =
            stream_to_private_temp(&mut file, cache_dir, "velox_fd", MAX_PIPE_STREAM_BYTES)?;
        let len = tmp_file.metadata()?.len();
        let mmap = if len > 0 {
            match unsafe { MmapOptions::new().map(&tmp_file) } {
                Ok(m) => Some(m),
                Err(e) => {
                    drop(tmp_file);
                    let _ = std::fs::remove_file(&tmp_path);
                    return Err(e);
                }
            }
        } else {
            None
        };
        Ok(Self {
            mmap,
            source_path: Some(tmp_path.clone()),
            temp_cleanup: Some(tmp_path),
        })
    }

    #[cfg(not(unix))]
    pub fn from_fd(_raw_fd: i32, _cache_dir: Option<&Path>) -> io::Result<Self> {
        Err(io::Error::new(io::ErrorKind::Unsupported, "Unix/Android only"))
    }

    pub fn from_bytes_via_temp(bytes: &[u8], cache_dir: Option<&Path>) -> io::Result<Self> {
        let mut cur = Cursor::new(bytes);
        let (tmp_file, tmp_path) =
            stream_to_private_temp(&mut cur, cache_dir, "velox_dec", MAX_PIPE_STREAM_BYTES)?;
        let len = tmp_file.metadata()?.len();
        let mmap = if len > 0 {
            match unsafe { MmapOptions::new().map(&tmp_file) } {
                Ok(m) => Some(m),
                Err(e) => {
                    drop(tmp_file);
                    let _ = std::fs::remove_file(&tmp_path);
                    return Err(e);
                }
            }
        } else {
            None
        };
        Ok(Self {
            mmap,
            source_path: Some(tmp_path.clone()),
            temp_cleanup: Some(tmp_path),
        })
    }

    pub fn backing_path(&self) -> Option<&Path> {
        self.source_path.as_deref()
    }

    pub fn as_bytes(&self) -> &[u8] {
        self.mmap.as_deref().unwrap_or(&[])
    }
}

impl AsRef<[u8]> for SafeMappedFile {
    fn as_ref(&self) -> &[u8] {
        self.as_bytes()
    }
}

impl Drop for SafeMappedFile {
    fn drop(&mut self) {
        self.mmap = None;
        if let Some(ref p) = self.temp_cleanup {
            let _ = std::fs::remove_file(p);
        }
    }
}

fn create_private_temp_path(cache_dir: Option<&Path>, prefix: &str) -> io::Result<PathBuf> {
    static SEQ: AtomicU64 = AtomicU64::new(1);
    let id = SEQ.fetch_add(1, Ordering::Relaxed);
    let base = cache_dir
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    std::fs::create_dir_all(&base)?;
    Ok(base.join(format!("{prefix}_{}_{id}.tmp", std::process::id())))
}

/// Streams `src` into a private temp file with strict byte cap and automatic unlink on ANY error!
fn stream_to_private_temp<R: Read>(
    src: &mut R,
    cache_dir: Option<&Path>,
    prefix: &str,
    max_bytes: u64,
) -> io::Result<(File, PathBuf)> {
    let path = create_private_temp_path(cache_dir, prefix)?;
    let write_res: io::Result<()> = (|| {
        let mut dst = File::create(&path)?;
        let mut buf = vec![0u8; 256 * 1024];
        let mut total = 0u64;
        loop {
            let n = src.read(&mut buf)?;
            if n == 0 {
                break;
            }
            total = total.saturating_add(n as u64);
            if total > max_bytes {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "Stream exceeded safety size limit",
                ));
            }
            dst.write_all(&buf[..n])?;
        }
        dst.flush()?;
        Ok(())
    })();

    if let Err(e) = write_res {
        let _ = std::fs::remove_file(&path);
        return Err(e);
    }

    match File::open(&path) {
        Ok(ro) => Ok((ro, path)),
        Err(e) => {
            let _ = std::fs::remove_file(&path);
            Err(e)
        }
    }
}

/// Sniffs exact file format from magic bytes + bounded OPC ZIP structure + CFB streams
/// WITHOUT copying the file and WITH anti-Zip Bomb & path-traversal protection!
pub fn sniff_bytes(data: &[u8], filename_hint: &str) -> SniffedKind {
    if data.len() >= 5 && &data[..5] == b"%PDF-" {
        return SniffedKind::Pdf;
    }
    // Image signatures (JPEG, PNG, GIF, WebP, BMP, HEIF/AVIF ftyp)
    if data.len() >= 12 {
        if data[0..3] == [0xFF, 0xD8, 0xFF]
            || data[0..8] == [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]
            || &data[0..6] == b"GIF87a"
            || &data[0..6] == b"GIF89a"
            || (&data[0..4] == b"RIFF" && &data[8..12] == b"WEBP")
            || &data[0..2] == b"BM"
            || (&data[4..8] == b"ftyp"
                && (matches!(
                    &data[8..12],
                    b"heic" | b"heix" | b"hevc" | b"mif1" | b"avif" | b"avis"
                )))
        {
            return SniffedKind::Image;
        }
    }

    // Compound File Binary (`D0 CF 11 E0 A1 B1 1A E1`): Encrypted OOXML or Legacy Excel `.xls`
    if data.len() >= 8 && data[0..8] == [0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1] {
        if let Ok(comp) = cfb::CompoundFile::open(Cursor::new(data)) {
            if comp.exists("EncryptionInfo") && comp.exists("EncryptedPackage") {
                return SniffedKind::EncryptedOoxml;
            }
            if comp.exists("Workbook") || comp.exists("Book") {
                return SniffedKind::SheetXls;
            }
        }
        return SniffedKind::Unknown;
    }

    // ZIP container (`PK\x03\x04`): inspect bounded structure via `ooxml_opc` anti-Zip Bomb guard!
    if data.len() >= 4 && data[0..4] == [0x50, 0x4B, 0x03, 0x04] {
        if let Ok(parts) = ooxml_opc::unzip_parts_where(data, 2 * 1024 * 1024, |name| {
            let l = name.to_ascii_lowercase();
            l == "[content_types].xml"
                || l == "mimetype"
                || l == "word/document.xml"
                || l == "xl/workbook.xml"
                || l == "xl/workbook.bin"
                || l == "ppt/presentation.xml"
        }) {
            let mut has_word = false;
            let mut has_xl_xml = false;
            let mut has_xl_bin = false;
            let mut has_ppt = false;
            let mut is_ods = false;

            for (name, bytes) in &parts {
                let l = name.to_ascii_lowercase();
                if l == "mimetype" {
                    let s = String::from_utf8_lossy(bytes);
                    if s.contains("opendocument.spreadsheet") {
                        is_ods = true;
                    }
                } else if l == "word/document.xml" {
                    has_word = true;
                } else if l == "xl/workbook.xml" {
                    has_xl_xml = true;
                } else if l == "xl/workbook.bin" {
                    has_xl_bin = true;
                } else if l == "ppt/presentation.xml" {
                    has_ppt = true;
                } else if l == "[content_types].xml" {
                    let ct = String::from_utf8_lossy(bytes);
                    if ct.contains("wordprocessingml.document.main") {
                        has_word = true;
                    } else if ct.contains("spreadsheetml.sheet.main")
                        || ct.contains("spreadsheetml.macroEnabled")
                    {
                        has_xl_xml = true;
                    } else if ct.contains("ms-excel.sheet.binary.macroEnabled") {
                        has_xl_bin = true;
                    } else if ct.contains("presentationml.presentation.main")
                        || ct.contains("presentationml.slideshow.main")
                    {
                        has_ppt = true;
                    }
                }
            }

            if has_word {
                return SniffedKind::WordDocx;
            }
            if has_xl_bin {
                return SniffedKind::SheetXlsb;
            }
            if has_xl_xml {
                return SniffedKind::SheetXlsx;
            }
            if has_ppt {
                return SniffedKind::SlidePptx;
            }
            if is_ods {
                return SniffedKind::SheetOds;
            }
        }
        return SniffedKind::Unknown;
    }

    // CSV vs plain text heuristic
    let lower_name = filename_hint.to_ascii_lowercase();
    if lower_name.ends_with(".csv") || lower_name.ends_with(".tsv") {
        return SniffedKind::SheetCsv;
    }

    // Check if likely text (no NUL bytes in first 4 KB)
    let check_len = data.len().min(4096);
    if check_len > 0 && memchr::memchr(0, &data[..check_len]).is_none() {
        return SniffedKind::Text;
    }

    SniffedKind::Unknown
}

pub fn sniff_path(path: &str) -> SniffedKind {
    match SafeMappedFile::from_path(path) {
        Ok(m) => sniff_bytes(m.as_bytes(), path),
        Err(_) => SniffedKind::Unknown,
    }
}

#[cfg(unix)]
pub fn sniff_fd(raw_fd: i32, filename_hint: &str, cache_dir: Option<&Path>) -> SniffedKind {
    match SafeMappedFile::from_fd(raw_fd, cache_dir) {
        Ok(m) => sniff_bytes(m.as_bytes(), filename_hint),
        Err(_) => SniffedKind::Unknown,
    }
}

#[cfg(not(unix))]
pub fn sniff_fd(_raw_fd: i32, _filename_hint: &str, _cache_dir: Option<&Path>) -> SniffedKind {
    SniffedKind::Unknown
}

// ============================================================================
// Pure-Rust Streaming OOXML Decryption (MS-OFFCRYPTO: Agile + HMAC & Standard)
// ============================================================================

#[derive(Debug)]
pub enum DecryptError {
    NotEncrypted,
    WrongPassword,
    IntegrityFailed,
    Unsupported(String),
    Io(io::Error),
}

/// Checks if `data` is a CFB-wrapped encrypted OOXML container (`EncryptionInfo` + `EncryptedPackage`).
pub fn is_encrypted_ooxml(data: &[u8]) -> bool {
    if data.len() < 8 || data[0..8] != [0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1] {
        return false;
    }
    cfb::CompoundFile::open(Cursor::new(data))
        .map(|c| c.exists("EncryptionInfo") && c.exists("EncryptedPackage"))
        .unwrap_or(false)
}

/// Decrypts an MS-OFFCRYPTO OOXML package (Agile AES-CBC + HMAC verification or Standard AES-ECB)
/// by **streaming 4 KB segments directly into a private temp file** in `cache_dir` (O(1) RAM,
/// protected against fake `total_size` OOM and `spinCount` CPU DoS).
pub fn decrypt_ooxml_to_mapped(
    data: &[u8],
    password: &str,
    cache_dir: Option<&Path>,
) -> Result<SafeMappedFile, DecryptError> {
    let mut comp = cfb::CompoundFile::open(Cursor::new(data))
        .map_err(|e| DecryptError::Io(io::Error::new(io::ErrorKind::InvalidData, e)))?;
    if !comp.exists("EncryptionInfo") || !comp.exists("EncryptedPackage") {
        return Err(DecryptError::NotEncrypted);
    }

    // Cap EncryptionInfo XML/header stream at 1 MiB to prevent malformed header OOM
    let mut enc_info = Vec::new();
    comp.open_stream("EncryptionInfo")
        .map_err(DecryptError::Io)?
        .take(1024 * 1024)
        .read_to_end(&mut enc_info)
        .map_err(DecryptError::Io)?;

    if enc_info.len() < 8 {
        return Err(DecryptError::Unsupported("Truncated EncryptionInfo stream".into()));
    }

    let ver_major = u16::from_le_bytes([enc_info[0], enc_info[1]]);
    let ver_minor = u16::from_le_bytes([enc_info[2], enc_info[3]]);

    let enc_stream = comp.open_stream("EncryptedPackage").map_err(DecryptError::Io)?;
    let stream_len = enc_stream.len();
    if stream_len < 8 || stream_len > MAX_OOXML_DECRYPTED_BYTES + 4096 {
        return Err(DecryptError::Unsupported(
            "EncryptedPackage size out of safe bounds".into(),
        ));
    }

    let tmp_path = create_private_temp_path(cache_dir, "velox_dec").map_err(DecryptError::Io)?;
    let res = if ver_major == 4 && ver_minor == 4 {
        decrypt_agile_streaming(&enc_info[8..], enc_stream, stream_len, password, &tmp_path)
    } else if (ver_major == 3 || ver_major == 4) && ver_minor == 2 {
        decrypt_standard_streaming(&enc_info[8..], enc_stream, stream_len, password, &tmp_path)
    } else {
        Err(DecryptError::Unsupported(format!(
            "Unsupported MS-OFFCRYPTO version {ver_major}.{ver_minor}"
        )))
    };

    if let Err(e) = res {
        let _ = std::fs::remove_file(&tmp_path);
        return Err(e);
    }

    let ro = match File::open(&tmp_path) {
        Ok(f) => f,
        Err(e) => {
            let _ = std::fs::remove_file(&tmp_path);
            return Err(DecryptError::Io(e));
        }
    };
    let len = ro.metadata().map_err(DecryptError::Io)?.len();
    let mmap = if len > 0 {
        match unsafe { MmapOptions::new().map(&ro) } {
            Ok(m) => Some(m),
            Err(e) => {
                drop(ro);
                let _ = std::fs::remove_file(&tmp_path);
                return Err(DecryptError::Io(e));
            }
        }
    } else {
        None
    };

    Ok(SafeMappedFile {
        mmap,
        source_path: Some(tmp_path.clone()),
        temp_cleanup: Some(tmp_path),
    })
}

#[derive(Debug, Default)]
struct AgileParams {
    key_data_salt: Vec<u8>,
    key_data_hash_alg: String,
    key_data_block_size: usize,
    key_data_key_bits: usize,

    data_integrity_enc_hmac_key: Vec<u8>,
    data_integrity_enc_hmac_val: Vec<u8>,

    pke_salt: Vec<u8>,
    pke_hash_alg: String,
    pke_spin_count: u32,
    pke_key_bits: usize,
    pke_block_size: usize,
    enc_verifier_hash_input: Vec<u8>,
    enc_verifier_hash_value: Vec<u8>,
    enc_key_value: Vec<u8>,
}

fn parse_agile_xml(xml_bytes: &[u8]) -> Result<AgileParams, DecryptError> {
    use quick_xml::events::Event;
    use quick_xml::Reader;

    let mut p = AgileParams::default();
    let mut reader = Reader::from_reader(xml_bytes);
    let mut buf = Vec::new();

    loop {
        match reader.read_event_into(&mut buf) {
            Ok(Event::Empty(e)) | Ok(Event::Start(e)) => {
                let local = e.local_name();
                let name = local.as_ref();
                if name == "keyData" {
                    for attr in e.attributes().flatten() {
                        let k = attr.key.local_name();
                        let v = attr.normalized_value(Default::default()).unwrap_or_default();
                        match k.as_ref() {
                            "saltValue" => p.key_data_salt = b64_dec(&v),
                            "hashAlgorithm" => p.key_data_hash_alg = v.into_owned(),
                            "blockSize" => p.key_data_block_size = v.parse().unwrap_or(16),
                            "keyBits" => p.key_data_key_bits = v.parse().unwrap_or(256),
                            _ => {}
                        }
                    }
                } else if name == "dataIntegrity" {
                    for attr in e.attributes().flatten() {
                        let k = attr.key.local_name();
                        let v = attr.normalized_value(Default::default()).unwrap_or_default();
                        match k.as_ref() {
                            "encryptedHmacKey" => p.data_integrity_enc_hmac_key = b64_dec(&v),
                            "encryptedHmacValue" => p.data_integrity_enc_hmac_val = b64_dec(&v),
                            _ => {}
                        }
                    }
                } else if name == "encryptedKey" {
                    for attr in e.attributes().flatten() {
                        let k = attr.key.local_name();
                        let v = attr.normalized_value(Default::default()).unwrap_or_default();
                        match k.as_ref() {
                            "saltValue" => p.pke_salt = b64_dec(&v),
                            "hashAlgorithm" => p.pke_hash_alg = v.into_owned(),
                            "spinCount" => p.pke_spin_count = v.parse().unwrap_or(100_000),
                            "keyBits" => p.pke_key_bits = v.parse().unwrap_or(256),
                            "blockSize" => p.pke_block_size = v.parse().unwrap_or(16),
                            "encryptedVerifierHashInput" => p.enc_verifier_hash_input = b64_dec(&v),
                            "encryptedVerifierHashValue" => p.enc_verifier_hash_value = b64_dec(&v),
                            "encryptedKeyValue" => p.enc_key_value = b64_dec(&v),
                            _ => {}
                        }
                    }
                }
            }
            Ok(Event::Eof) => break,
            Err(e) => return Err(DecryptError::Unsupported(format!("Bad Agile XML: {e}"))),
            _ => {}
        }
        buf.clear();
    }

    if p.pke_salt.is_empty() || p.enc_key_value.is_empty() || p.key_data_salt.is_empty() {
        return Err(DecryptError::Unsupported("Incomplete Agile XML".into()));
    }
    if p.pke_spin_count > MAX_OOXML_SPIN_COUNT {
        return Err(DecryptError::Unsupported(format!(
            "Excessive spinCount ({}) rejected for DoS protection",
            p.pke_spin_count
        )));
    }
    Ok(p)
}

fn b64_dec(s: &str) -> Vec<u8> {
    base64::engine::general_purpose::STANDARD
        .decode(s.trim())
        .unwrap_or_default()
}

#[derive(Clone, Copy)]
enum HashKind {
    Sha1,
    Sha256,
    Sha384,
    Sha512,
}

impl HashKind {
    #[inline]
    fn parse(alg: &str) -> Self {
        if alg.eq_ignore_ascii_case("SHA1") || alg.eq_ignore_ascii_case("SHA-1") {
            Self::Sha1
        } else if alg.eq_ignore_ascii_case("SHA256") || alg.eq_ignore_ascii_case("SHA-256") {
            Self::Sha256
        } else if alg.eq_ignore_ascii_case("SHA384") || alg.eq_ignore_ascii_case("SHA-384") {
            Self::Sha384
        } else {
            Self::Sha512
        }
    }

    #[inline]
    fn hash_into(self, parts: &[&[u8]], out: &mut [u8; 64]) -> usize {
        match self {
            Self::Sha1 => {
                let mut h = Sha1::new();
                for p in parts {
                    h.update(p);
                }
                let d = h.finalize();
                out[..20].copy_from_slice(&d);
                20
            }
            Self::Sha256 => {
                let mut h = Sha256::new();
                for p in parts {
                    h.update(p);
                }
                let d = h.finalize();
                out[..32].copy_from_slice(&d);
                32
            }
            Self::Sha384 => {
                let mut h = Sha384::new();
                for p in parts {
                    h.update(p);
                }
                let d = h.finalize();
                out[..48].copy_from_slice(&d);
                48
            }
            Self::Sha512 => {
                let mut h = Sha512::new();
                for p in parts {
                    h.update(p);
                }
                let d = h.finalize();
                out[..64].copy_from_slice(&d);
                64
            }
        }
    }
}

fn hash_alg(alg: &str, parts: &[&[u8]]) -> Vec<u8> {
    let mut buf = [0u8; 64];
    let len = HashKind::parse(alg).hash_into(parts, &mut buf);
    buf[..len].to_vec()
}

enum StreamingHmac {
    Sha1(Hmac<Sha1>),
    Sha256(Hmac<Sha256>),
    Sha384(Hmac<Sha384>),
    Sha512(Hmac<Sha512>),
}

impl StreamingHmac {
    fn new(alg: &str, key: &[u8]) -> Option<Self> {
        match alg.to_ascii_uppercase().as_str() {
            "SHA1" | "SHA-1" => <Hmac<Sha1> as hmac::KeyInit>::new_from_slice(key)
                .ok()
                .map(Self::Sha1),
            "SHA256" | "SHA-256" => <Hmac<Sha256> as hmac::KeyInit>::new_from_slice(key)
                .ok()
                .map(Self::Sha256),
            "SHA384" | "SHA-384" => <Hmac<Sha384> as hmac::KeyInit>::new_from_slice(key)
                .ok()
                .map(Self::Sha384),
            _ => <Hmac<Sha512> as hmac::KeyInit>::new_from_slice(key)
                .ok()
                .map(Self::Sha512),
        }
    }

    fn update(&mut self, data: &[u8]) {
        match self {
            Self::Sha1(m) => m.update(data),
            Self::Sha256(m) => m.update(data),
            Self::Sha384(m) => m.update(data),
            Self::Sha512(m) => m.update(data),
        }
    }

    fn verify_prefix(self, expected: &[u8]) -> bool {
        let computed = match self {
            Self::Sha1(m) => m.finalize().into_bytes().to_vec(),
            Self::Sha256(m) => m.finalize().into_bytes().to_vec(),
            Self::Sha384(m) => m.finalize().into_bytes().to_vec(),
            Self::Sha512(m) => m.finalize().into_bytes().to_vec(),
        };
        if expected.len() < computed.len() {
            return false;
        }
        // Constant-time comparison
        let mut diff = 0u8;
        for (a, b) in computed.iter().zip(expected.iter()) {
            diff |= a ^ b;
        }
        diff == 0
    }
}

/// Computes the iterated base hash `H_final` ONCE with zero heap allocations inside the spin loop.
fn agile_derive_base_hash(password: &str, salt: &[u8], kind: HashKind, spin_count: u32) -> ([u8; 64], usize) {
    let utf16_pw: Vec<u8> = password
        .encode_utf16()
        .flat_map(|u| u.to_le_bytes())
        .collect();
    let mut cur = [0u8; 64];
    let mut next = [0u8; 64];
    let mut len = kind.hash_into(&[salt, &utf16_pw], &mut cur);
    for i in 0..spin_count {
        let iter_le = i.to_le_bytes();
        len = kind.hash_into(&[&iter_le, &cur[..len]], &mut next);
        cur[..len].copy_from_slice(&next[..len]);
    }
    (cur, len)
}

fn agile_key_from_base(
    base_hash: &[u8],
    kind: HashKind,
    block_key: &[u8],
    key_bytes: usize,
) -> Vec<u8> {
    let mut out = [0u8; 64];
    let len = kind.hash_into(&[base_hash, block_key], &mut out);
    let mut key = out[..len].to_vec();
    if key.len() < key_bytes {
        key.resize(key_bytes, 0x36);
    } else {
        key.truncate(key_bytes);
    }
    key
}

fn aes_cbc_decrypt(key: &[u8], iv: &[u8], data: &[u8]) -> Result<Vec<u8>, DecryptError> {
    let mut buf = data.to_vec();
    if buf.len() % 16 != 0 {
        let pad = 16 - (buf.len() % 16);
        buf.resize(buf.len() + pad, 0);
    }
    let mut iv16 = [0u8; 16];
    let n = iv.len().min(16);
    iv16[..n].copy_from_slice(&iv[..n]);

    match key.len() {
        16 => {
            let dec = cbc::Decryptor::<aes::Aes128>::new_from_slices(key, &iv16)
                .map_err(|_| DecryptError::Unsupported("Bad AES-128 key".into()))?;
            dec.decrypt_padded::<NoPadding>(&mut buf)
                .map_err(|_| DecryptError::WrongPassword)?;
            Ok(buf)
        }
        24 => {
            let dec = cbc::Decryptor::<aes::Aes192>::new_from_slices(key, &iv16)
                .map_err(|_| DecryptError::Unsupported("Bad AES-192 key".into()))?;
            dec.decrypt_padded::<NoPadding>(&mut buf)
                .map_err(|_| DecryptError::WrongPassword)?;
            Ok(buf)
        }
        32 => {
            let dec = cbc::Decryptor::<aes::Aes256>::new_from_slices(key, &iv16)
                .map_err(|_| DecryptError::Unsupported("Bad AES-256 key".into()))?;
            dec.decrypt_padded::<NoPadding>(&mut buf)
                .map_err(|_| DecryptError::WrongPassword)?;
            Ok(buf)
        }
        bits => Err(DecryptError::Unsupported(format!(
            "Unsupported AES key size: {} bits",
            bits * 8
        ))),
    }
}

fn read_exact_or_eof<R: Read>(r: &mut R, buf: &mut [u8]) -> io::Result<usize> {
    let mut total = 0usize;
    while total < buf.len() {
        let n = r.read(&mut buf[total..])?;
        if n == 0 {
            break;
        }
        total += n;
    }
    Ok(total)
}

fn decrypt_agile_streaming<R: Read>(
    xml_bytes: &[u8],
    mut enc_stream: R,
    stream_len: u64,
    password: &str,
    dst_path: &Path,
) -> Result<(), DecryptError> {
    const BK_VERIFIER_INPUT: [u8; 8] = [0xFE, 0xA7, 0xD2, 0x76, 0x3B, 0x4B, 0x9E, 0x79];
    const BK_VERIFIER_VALUE: [u8; 8] = [0xD7, 0xAA, 0x0F, 0x6D, 0x30, 0x61, 0x34, 0x4E];
    const BK_ENCRYPTED_KEY: [u8; 8] = [0x14, 0x6E, 0x0B, 0xE7, 0xAB, 0xAC, 0xD0, 0xD6];
    const BK_HMAC_KEY: [u8; 8] = [0x5F, 0xB2, 0xAD, 0x01, 0x0C, 0xB9, 0xE1, 0xF6];
    const BK_HMAC_VALUE: [u8; 8] = [0xA0, 0x67, 0x7F, 0x02, 0xB2, 0x2C, 0x84, 0x33];

    let p = parse_agile_xml(xml_bytes)?;
    let key_bytes = p.pke_key_bits / 8;

    // 1. Compute base iterated hash ONCE (3x faster, zero heap allocations in spin loop)
    let pke_kind = HashKind::parse(&p.pke_hash_alg);
    let (base_buf, base_len) = agile_derive_base_hash(password, &p.pke_salt, pke_kind, p.pke_spin_count);
    let base_hash = &base_buf[..base_len];

    // Verify password against encryptedVerifierHashInput / Value
    let k_in = agile_key_from_base(base_hash, pke_kind, &BK_VERIFIER_INPUT, key_bytes);
    let k_val = agile_key_from_base(base_hash, pke_kind, &BK_VERIFIER_VALUE, key_bytes);

    let dec_in = aes_cbc_decrypt(&k_in, &p.pke_salt, &p.enc_verifier_hash_input)?;
    let dec_val = aes_cbc_decrypt(&k_val, &p.pke_salt, &p.enc_verifier_hash_value)?;
    let expected_hash = hash_alg(&p.pke_hash_alg, &[&dec_in[..p.pke_salt.len().min(dec_in.len())]]);
    let cmp_len = expected_hash.len().min(dec_val.len());
    if cmp_len == 0 || expected_hash[..cmp_len] != dec_val[..cmp_len] {
        return Err(DecryptError::WrongPassword);
    }

    // 2. Decrypt secret document key using the already-computed base hash
    let k_secret = agile_key_from_base(base_hash, pke_kind, &BK_ENCRYPTED_KEY, key_bytes);
    let mut doc_key = aes_cbc_decrypt(&k_secret, &p.pke_salt, &p.enc_key_value)?;
    doc_key.truncate(p.key_data_key_bits / 8);

    // 3. Prepare optional streaming HMAC integrity verifier (`dataIntegrity`)
    let mut hmac_verifier: Option<(StreamingHmac, Vec<u8>)> =
        if !p.data_integrity_enc_hmac_key.is_empty() && !p.data_integrity_enc_hmac_val.is_empty() {
            let mut iv_key = hash_alg(&p.key_data_hash_alg, &[&p.key_data_salt, &BK_HMAC_KEY]);
            iv_key.resize(p.key_data_block_size, 0x36);
            let mut iv_val = hash_alg(&p.key_data_hash_alg, &[&p.key_data_salt, &BK_HMAC_VALUE]);
            iv_val.resize(p.key_data_block_size, 0x36);
            let hmac_key = aes_cbc_decrypt(&doc_key, &iv_key, &p.data_integrity_enc_hmac_key)?;
            let expected_hmac = aes_cbc_decrypt(&doc_key, &iv_val, &p.data_integrity_enc_hmac_val)?;
            let hash_len = hash_alg(&p.key_data_hash_alg, &[b""]).len();
            let trimmed_key = &hmac_key[..hash_len.min(hmac_key.len())];
            StreamingHmac::new(&p.key_data_hash_alg, trimmed_key).map(|m| (m, expected_hmac))
        } else {
            None
        };

    // 4. Read & validate 8-byte total_size header BEFORE allocating or writing anything!
    let mut size_hdr = [0u8; 8];
    enc_stream.read_exact(&mut size_hdr).map_err(DecryptError::Io)?;
    let total_size = u64::from_le_bytes(size_hdr);
    let payload_len = stream_len.saturating_sub(8);
    if total_size > payload_len || total_size > MAX_OOXML_DECRYPTED_BYTES {
        return Err(DecryptError::Unsupported(format!(
            "Invalid EncryptedPackage length header ({total_size} > stream {payload_len})"
        )));
    }
    if let Some((ref mut mac, _)) = hmac_verifier {
        mac.update(&size_hdr);
    }

    // 5. Stream 4096-byte segments directly into private temp file (O(1) RAM!)
    let mut writer = BufWriter::with_capacity(64 * 1024, File::create(dst_path).map_err(DecryptError::Io)?);
    let mut seg_buf = [0u8; 4096];
    let mut seg_idx: u32 = 0;
    let mut written: u64 = 0;

    loop {
        let n = read_exact_or_eof(&mut enc_stream, &mut seg_buf).map_err(DecryptError::Io)?;
        if n == 0 {
            break;
        }
        let chunk = &seg_buf[..n];
        if let Some((ref mut mac, _)) = hmac_verifier {
            mac.update(chunk);
        }
        let mut iv = hash_alg(
            &p.key_data_hash_alg,
            &[&p.key_data_salt, &seg_idx.to_le_bytes()],
        );
        if iv.len() < p.key_data_block_size {
            iv.resize(p.key_data_block_size, 0x36);
        } else {
            iv.truncate(p.key_data_block_size);
        }
        let plain = aes_cbc_decrypt(&doc_key, &iv, chunk)?;
        let rem = (total_size - written).min(plain.len() as u64) as usize;
        if rem > 0 {
            writer.write_all(&plain[..rem]).map_err(DecryptError::Io)?;
            written += rem as u64;
        }
        seg_idx += 1;
    }
    writer.flush().map_err(DecryptError::Io)?;

    if let Some((mac, expected_hmac)) = hmac_verifier {
        if !mac.verify_prefix(&expected_hmac) {
            return Err(DecryptError::IntegrityFailed);
        }
    }

    Ok(())
}

fn decrypt_standard_streaming<R: Read>(
    header_bytes: &[u8],
    mut enc_stream: R,
    stream_len: u64,
    password: &str,
    dst_path: &Path,
) -> Result<(), DecryptError> {
    if header_bytes.len() < 40 {
        return Err(DecryptError::Unsupported("Short Standard header".into()));
    }
    let header_size = u32::from_le_bytes(header_bytes[0..4].try_into().unwrap()) as usize;
    let key_bits = u32::from_le_bytes(header_bytes[20..24].try_into().unwrap()) as usize;
    let key_bytes = (key_bits / 8).max(16);

    let verifier_off = 4usize.saturating_add(header_size);
    if header_bytes.len() < verifier_off.saturating_add(72) {
        return Err(DecryptError::Unsupported("Short Standard verifier".into()));
    }
    let salt = &header_bytes[verifier_off + 4..verifier_off + 20];
    let enc_verifier = &header_bytes[verifier_off + 20..verifier_off + 36];
    let enc_verifier_hash = &header_bytes[verifier_off + 40..verifier_off + 72];

    let utf16_pw: Vec<u8> = password
        .encode_utf16()
        .flat_map(|u| u.to_le_bytes())
        .collect();
    let mut h = hash_alg("SHA1", &[salt, &utf16_pw]);
    for i in 0..50_000u32 {
        h = hash_alg("SHA1", &[&i.to_le_bytes(), &h]);
    }
    let h_final = hash_alg("SHA1", &[&h, &0u32.to_le_bytes()]);
    let mut x1 = [0x36u8; 64];
    let mut x2 = [0x5Cu8; 64];
    for (i, &b) in h_final.iter().enumerate() {
        x1[i] ^= b;
        x2[i] ^= b;
    }
    let mut derived = hash_alg("SHA1", &[&x1]);
    derived.extend_from_slice(&hash_alg("SHA1", &[&x2]));
    derived.truncate(key_bytes);

    let dec_v = aes_ecb_decrypt(&derived, enc_verifier)?;
    let dec_vh = aes_ecb_decrypt(&derived, enc_verifier_hash)?;
    let expected = hash_alg("SHA1", &[&dec_v[..16]]);
    if dec_vh.len() < 20 || expected[..20] != dec_vh[..20] {
        return Err(DecryptError::WrongPassword);
    }

    let mut size_hdr = [0u8; 8];
    enc_stream.read_exact(&mut size_hdr).map_err(DecryptError::Io)?;
    let total_size = u64::from_le_bytes(size_hdr);
    let payload_len = stream_len.saturating_sub(8);
    if total_size > payload_len || total_size > MAX_OOXML_DECRYPTED_BYTES {
        return Err(DecryptError::Unsupported(format!(
            "Invalid Standard EncryptedPackage length header ({total_size} > stream {payload_len})"
        )));
    }

    // Stream 64 KB chunks (multiple of 16) straight to private temp file
    let mut writer = BufWriter::with_capacity(64 * 1024, File::create(dst_path).map_err(DecryptError::Io)?);
    let mut chunk_buf = vec![0u8; 64 * 1024];
    let mut written: u64 = 0;

    loop {
        let n = read_exact_or_eof(&mut enc_stream, &mut chunk_buf).map_err(DecryptError::Io)?;
        if n == 0 {
            break;
        }
        let plain = aes_ecb_decrypt(&derived, &chunk_buf[..n])?;
        let rem = (total_size - written).min(plain.len() as u64) as usize;
        if rem > 0 {
            writer.write_all(&plain[..rem]).map_err(DecryptError::Io)?;
            written += rem as u64;
        }
    }
    writer.flush().map_err(DecryptError::Io)?;
    Ok(())
}

fn aes_ecb_decrypt(key: &[u8], data: &[u8]) -> Result<Vec<u8>, DecryptError> {
    let mut buf = data.to_vec();
    if buf.len() % 16 != 0 {
        let pad = 16 - (buf.len() % 16);
        buf.resize(buf.len() + pad, 0);
    }
    match key.len() {
        16 => {
            let dec = ecb::Decryptor::<aes::Aes128>::new_from_slice(key)
                .map_err(|_| DecryptError::Unsupported("Bad AES-128 key".into()))?;
            dec.decrypt_padded::<NoPadding>(&mut buf)
                .map_err(|_| DecryptError::WrongPassword)?;
            Ok(buf)
        }
        24 => {
            let dec = ecb::Decryptor::<aes::Aes192>::new_from_slice(key)
                .map_err(|_| DecryptError::Unsupported("Bad AES-192 key".into()))?;
            dec.decrypt_padded::<NoPadding>(&mut buf)
                .map_err(|_| DecryptError::WrongPassword)?;
            Ok(buf)
        }
        32 => {
            let dec = ecb::Decryptor::<aes::Aes256>::new_from_slice(key)
                .map_err(|_| DecryptError::Unsupported("Bad AES-256 key".into()))?;
            dec.decrypt_padded::<NoPadding>(&mut buf)
                .map_err(|_| DecryptError::WrongPassword)?;
            Ok(buf)
        }
        _ => Err(DecryptError::Unsupported("Unsupported AES ECB key".into())),
    }
}
