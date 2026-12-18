//! Velox Vault — O(1)-memory streaming Encrypt-then-MAC local file encryption
//! powered by AES-256-CBC + HMAC-SHA256 + PBKDF2-HMAC-SHA256 (100,000 iterations).
//!
//! Format (`VLXV1`):
//! - `[0..8]`   Magic `b"VLXV1\0\0\0"`
//! - `[8..12]`  PBKDF2 iterations (`u32` LE, strictly bounded <= `MAX_KDF_ITERATIONS`)
//! - `[12..28]` Random 16-byte salt
//! - `[28..44]` Random 16-byte IV
//! - `[44..52]` Original plaintext length (`u64` LE)
//! - `[52..N-32]` AES-256-CBC ciphertext (multiple of 16 bytes, PKCS#7 padded)
//! - `[N-32..N]` HMAC-SHA256 tag over bytes `[0..N-32]` (verified BEFORE any decryption!)

use aes::cipher::{BlockCipherDecrypt, BlockCipherEncrypt, KeyInit};
use aes::Aes256;
use hmac::{Hmac, KeyInit as HmacKeyInit, Mac};
use pbkdf2::pbkdf2_hmac;
use sha2::Sha256;
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::Path;

const VAULT_MAGIC: [u8; 8] = *b"VLXV1\0\0\0";
const HEADER_LEN: usize = 52;
const MAC_LEN: usize = 32;
const DEFAULT_KDF_ITERATIONS: u32 = 100_000;
const MAX_KDF_ITERATIONS: u32 = 500_000;

type HmacSha256 = Hmac<Sha256>;

fn derive_keys(password: &str, salt: &[u8; 16], iterations: u32) -> ([u8; 32], [u8; 32]) {
    let mut derived = [0u8; 64];
    pbkdf2_hmac::<Sha256>(password.as_bytes(), salt, iterations, &mut derived);
    let mut enc_key = [0u8; 32];
    let mut mac_key = [0u8; 32];
    enc_key.copy_from_slice(&derived[..32]);
    mac_key.copy_from_slice(&derived[32..]);
    (enc_key, mac_key)
}

fn xor_block(dst: &mut [u8; 16], mask: &[u8; 16]) {
    for i in 0..16 {
        dst[i] ^= mask[i];
    }
}

fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

/// Streams `src_path` through AES-256-CBC + HMAC-SHA256 into `dst_path` in O(1) memory (64 KB buffer).
pub fn vault_encrypt_file(src_path: &str, dst_path: &str, password: &str) -> io::Result<u64> {
    if password.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Password cannot be empty",
        ));
    }
    let meta = fs::metadata(src_path)?;
    if !meta.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Source is not a regular file",
        ));
    }
    let plain_len = meta.len();

    let mut salt = [0u8; 16];
    let mut iv = [0u8; 16];
    getrandom::fill(&mut salt).map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
    getrandom::fill(&mut iv).map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;

    let (enc_key, mac_key) = derive_keys(password, &salt, DEFAULT_KDF_ITERATIONS);
    let cipher = Aes256::new_from_slice(&enc_key)
        .map_err(|_| io::Error::new(io::ErrorKind::Other, "AES key init failed"))?;
    let mut mac = <HmacSha256 as HmacKeyInit>::new_from_slice(&mac_key)
        .map_err(|_| io::Error::new(io::ErrorKind::Other, "HMAC key init failed"))?;

    let dst = Path::new(dst_path);
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp_path = format!("{dst_path}.vlxtmp_{}", std::process::id());

    let write_res: io::Result<u64> = (|| {
        let mut reader = BufReader::with_capacity(64 * 1024, File::open(src_path)?);
        let mut writer = BufWriter::with_capacity(64 * 1024, File::create(&tmp_path)?);

        let mut hdr = [0u8; HEADER_LEN];
        hdr[0..8].copy_from_slice(&VAULT_MAGIC);
        hdr[8..12].copy_from_slice(&DEFAULT_KDF_ITERATIONS.to_le_bytes());
        hdr[12..28].copy_from_slice(&salt);
        hdr[28..44].copy_from_slice(&iv);
        hdr[44..52].copy_from_slice(&plain_len.to_le_bytes());

        writer.write_all(&hdr)?;
        mac.update(&hdr);

        let mut prev_ct = iv;
        let mut read_buf = vec![0u8; 64 * 1024];
        let mut pending = [0u8; 16];
        let mut pending_len = 0usize;

        loop {
            let n = reader.read(&mut read_buf)?;
            if n == 0 {
                break;
            }
            let mut off = 0usize;
            while off < n {
                let take = (16 - pending_len).min(n - off);
                pending[pending_len..pending_len + take]
                    .copy_from_slice(&read_buf[off..off + take]);
                pending_len += take;
                off += take;
                if pending_len == 16 {
                    let mut block = pending;
                    xor_block(&mut block, &prev_ct);
                    cipher.encrypt_block((&mut block).into());
                    writer.write_all(&block)?;
                    mac.update(&block);
                    prev_ct = block;
                    pending_len = 0;
                }
            }
        }

        // PKCS#7 final padding block (1..=16 bytes)
        let pad_byte = (16 - pending_len) as u8;
        for b in &mut pending[pending_len..16] {
            *b = pad_byte;
        }
        let mut final_block = pending;
        xor_block(&mut final_block, &prev_ct);
        cipher.encrypt_block((&mut final_block).into());
        writer.write_all(&final_block)?;
        mac.update(&final_block);

        let tag = mac.finalize().into_bytes();
        writer.write_all(&tag)?;
        writer.flush()?;
        Ok(plain_len)
    })();

    match write_res {
        Ok(n) => {
            fs::rename(&tmp_path, dst)?;
            Ok(n)
        }
        Err(e) => {
            let _ = fs::remove_file(&tmp_path);
            Err(e)
        }
    }
}

/// Verifies HMAC-SHA256 in O(1) streaming memory BEFORE decrypting `src_path` into `dst_path`.
/// Returns `ErrorKind::PermissionDenied` if password is wrong or file was tampered with.
pub fn vault_decrypt_file(src_path: &str, dst_path: &str, password: &str) -> io::Result<u64> {
    if password.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "BAD_PASSWORD",
        ));
    }
    let mut f = File::open(src_path)?;
    let total_len = f.metadata()?.len();
    if total_len < (HEADER_LEN + 16 + MAC_LEN) as u64 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Truncated vault file",
        ));
    }
    let ct_len = total_len - (HEADER_LEN + MAC_LEN) as u64;
    if ct_len % 16 != 0 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Corrupt vault ciphertext length",
        ));
    }

    let mut hdr = [0u8; HEADER_LEN];
    f.read_exact(&mut hdr)?;
    if hdr[0..8] != VAULT_MAGIC {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Not a Velox Vault file",
        ));
    }
    let iterations = u32::from_le_bytes(hdr[8..12].try_into().unwrap());
    if iterations == 0 || iterations > MAX_KDF_ITERATIONS {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Vault KDF iteration count outside safety bounds",
        ));
    }
    let mut salt = [0u8; 16];
    let mut iv = [0u8; 16];
    salt.copy_from_slice(&hdr[12..28]);
    iv.copy_from_slice(&hdr[28..44]);
    let expected_plain_len = u64::from_le_bytes(hdr[44..52].try_into().unwrap());

    let (enc_key, mac_key) = derive_keys(password, &salt, iterations);

    // Pass 1: Verify HMAC-SHA256 over header + ciphertext in 64 KB chunks
    let mut mac = <HmacSha256 as HmacKeyInit>::new_from_slice(&mac_key)
        .map_err(|_| io::Error::new(io::ErrorKind::Other, "HMAC key init failed"))?;
    mac.update(&hdr);

    let mut buf = vec![0u8; 64 * 1024];
    let mut rem = ct_len;
    while rem > 0 {
        let want = (rem as usize).min(buf.len());
        f.read_exact(&mut buf[..want])?;
        mac.update(&buf[..want]);
        rem -= want as u64;
    }
    let mut stored_tag = [0u8; MAC_LEN];
    f.read_exact(&mut stored_tag)?;
    let computed_tag = mac.finalize().into_bytes();
    if !ct_eq(&stored_tag, &computed_tag) {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "BAD_PASSWORD",
        ));
    }

    // Pass 2: Authenticated decryption in 64 KB streaming chunks
    f.seek(SeekFrom::Start(HEADER_LEN as u64))?;
    let cipher = Aes256::new_from_slice(&enc_key)
        .map_err(|_| io::Error::new(io::ErrorKind::Other, "AES key init failed"))?;

    let dst = Path::new(dst_path);
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent)?;
    }
    static TMP_SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
    let seq = TMP_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let tmp_path = format!("{dst_path}.vlxdec_{}_{seq}", std::process::id());

    let dec_res: io::Result<u64> = (|| {
        let mut writer = BufWriter::with_capacity(64 * 1024, File::create(&tmp_path)?);
        let mut prev_ct = iv;
        let mut written = 0u64;
        let mut rem_ct = ct_len;
        let total_blocks = ct_len / 16;
        let mut block_idx = 0u64;

        while rem_ct > 0 {
            // Read multiples of 16 bytes
            let chunk_bytes = (rem_ct as usize).min(64 * 1024);
            let aligned = chunk_bytes - (chunk_bytes % 16);
            f.read_exact(&mut buf[..aligned])?;
            rem_ct -= aligned as u64;

            for blk in buf[..aligned].chunks_exact(16) {
                let mut ct_block = [0u8; 16];
                ct_block.copy_from_slice(blk);
                let mut pt_block = ct_block;
                cipher.decrypt_block((&mut pt_block).into());
                xor_block(&mut pt_block, &prev_ct);
                prev_ct = ct_block;

                let is_last_block = block_idx + 1 == total_blocks;
                block_idx += 1;
                if is_last_block {
                    let pad = pt_block[15] as usize;
                    if pad == 0 || pad > 16 || !pt_block[16 - pad..].iter().all(|&b| b == pad as u8)
                    {
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "Invalid PKCS#7 padding",
                        ));
                    }
                    let keep = 16 - pad;
                    if keep > 0 {
                        writer.write_all(&pt_block[..keep])?;
                        written += keep as u64;
                    }
                } else {
                    writer.write_all(&pt_block)?;
                    written += 16;
                }
            }
        }
        writer.flush()?;
        if written != expected_plain_len {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Decrypted length mismatch",
            ));
        }
        Ok(written)
    })();

    match dec_res {
        Ok(n) => {
            fs::rename(&tmp_path, dst)?;
            Ok(n)
        }
        Err(e) => {
            let _ = fs::remove_file(&tmp_path);
            Err(e)
        }
    }
}
