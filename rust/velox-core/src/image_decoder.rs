//! Ultra-fast native image decoder & thumbnail generator.
//!
//! - **JPEG**: `zune-jpeg` (pure-Rust SIMD IDCT)
//! - **PNG**: `png` (`image-png`, NEON-optimized in-place unfiltering)
//! - **WebP/GIF/BMP/ICO**: `image` crate (0.25+)
//! - **HEIF/AVIF & Zero-Copy GPU HardwareBitmap (Android API 29+/30+)**: Direct NDK `AImageDecoder`
//!   + `AHardwareBuffer` (`libjnigraphics.so` + `libandroid.so`) from either POSIX path OR raw `fd`!
//! - **Packed Thumbnail Cache**: non-blocking batched `redb` (`Durability::None`) + `lz4_flex`.

use crate::thumb_cache::ThumbnailCache;
use std::fs::File;
use std::io::{self, Read};
use std::time::Instant;

#[derive(Debug, Clone)]
pub struct DecodedImage {
    pub width: u32,
    pub height: u32,
    pub orig_width: u32,
    pub orig_height: u32,
    pub rgba: Vec<u8>,
    pub decoder_name: &'static str,
    pub decode_micros: u64,
    pub from_cache: bool,
}

/// Computes the `(inode, mtime_secs, size_bytes)` cache key tuple for `ThumbnailCache`.
#[allow(unused_variables)]
#[inline]
pub fn cache_key_from_metadata(path: &str, meta: &std::fs::Metadata) -> (u64, i64, u64) {
    let size = meta.len();
    let mtime = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    #[cfg(unix)]
    let inode = {
        use std::os::unix::fs::MetadataExt;
        // Mix st_dev into inode so identical inodes across internal storage and SD/USB never collide!
        meta.ino() ^ (meta.dev().rotate_left(32))
    };
    #[cfg(not(unix))]
    let inode = {
        let mut h = 0xcbf29ce484222325u64;
        for b in path.as_bytes() {
            h ^= *b as u64;
            h = h.wrapping_mul(0x100000001b3);
        }
        h
    };
    (inode, mtime, size)
}

/// Returns `(inode, mtime_secs, size_bytes)` for `path` for persistent `redb` thumbnail lookups.
#[inline]
pub fn file_cache_key_meta(path: &str) -> io::Result<(u64, i64, u64)> {
    let meta = std::fs::metadata(path)?;
    Ok(cache_key_from_metadata(path, &meta))
}

/// Decodes a thumbnail (checking `redb` + `lz4_flex` cache first) or full image bounded by `max_dim`.
pub fn decode_image_or_thumb(
    path: &str,
    max_dim: u32,
    use_cache: bool,
    cache: Option<&ThumbnailCache>,
) -> io::Result<DecodedImage> {
    let t0 = Instant::now();
    let meta = std::fs::metadata(path)?;
    let (inode, mtime, size) = cache_key_from_metadata(path, &meta);

    if use_cache {
        if let Some(c) = cache {
            if let Some(hit) = c.get(inode, mtime, size, max_dim) {
                return Ok(DecodedImage {
                    width: hit.width,
                    height: hit.height,
                    orig_width: hit.width,
                    orig_height: hit.height,
                    rgba: hit.rgba,
                    decoder_name: "redb+lz4_flex",
                    decode_micros: t0.elapsed().as_micros() as u64,
                    from_cache: true,
                });
            }
        }
    }

    if size > 96 * 1024 * 1024 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Image exceeds 96 MB limit",
        ));
    }

    let file = File::open(path)?;

    // Fast path for small thumbnails (max_dim <= 256):
    // 1. Pread only the first 64 KB to extract an embedded EXIF IFD1 JPEG thumbnail (< 0.3 ms, ~80 KB RAM).
    // 2. On Android API 30+, use AImageDecoder_setTargetSize (1/8 DCT scaling without decoding 50 MP).
    if max_dim > 0 && max_dim <= 256 {
        let mut head = [0u8; 64 * 1024];
        if let Ok(n) = crate::pool::pread_exact_or_eof(&file, 0, &mut head) {
            if n >= 12 && head[0] == 0xFF && head[1] == 0xD8 && head[2] == 0xFF {
                let main_orient = extract_exif_orientation(&head[..n]);
                if let Some(exif_jpeg) = extract_exif_jpeg_thumb(&head[..n]) {
                    if let Ok(mut decoded) = decode_jpeg_zune(exif_jpeg, max_dim) {
                        if main_orient > 1 {
                            let (ow, oh, orgba) = apply_exif_orientation(
                                decoded.rgba,
                                decoded.width,
                                decoded.height,
                                main_orient,
                            );
                            decoded.width = ow;
                            decoded.height = oh;
                            decoded.rgba = orgba;
                        }
                        decoded.decoder_name = "exif-thumb+zune";
                        decoded.decode_micros = t0.elapsed().as_micros() as u64;
                        if use_cache {
                            if let Some(c) = cache {
                                let _ = c.put(
                                    inode,
                                    mtime,
                                    size,
                                    max_dim,
                                    decoded.width,
                                    decoded.height,
                                    &decoded.rgba,
                                );
                            }
                        }
                        return Ok(decoded);
                    }
                }
            }
        }

        #[cfg(target_os = "android")]
        {
            use std::os::unix::io::AsRawFd;
            if let Ok(mut decoded) =
                android_ndk_decode::decode_fd_via_aimagedecoder_rgba(file.as_raw_fd(), max_dim)
            {
                decoded.decode_micros = t0.elapsed().as_micros() as u64;
                if use_cache {
                    if let Some(c) = cache {
                        let _ = c.put(
                            inode,
                            mtime,
                            size,
                            max_dim,
                            decoded.width,
                            decoded.height,
                            &decoded.rgba,
                        );
                    }
                }
                return Ok(decoded);
            }
        }
    }

    let mut file = file;
    let _ = std::io::Seek::seek(&mut file, std::io::SeekFrom::Start(0));
    let mut raw = Vec::with_capacity(size as usize);
    file.read_to_end(&mut raw)?;

    let mut decoded = decode_bytes_fast(&raw, max_dim, Some(path), None)?;
    decoded.decode_micros = t0.elapsed().as_micros() as u64;

    if use_cache && max_dim <= 512 {
        if let Some(c) = cache {
            let _ = c.put(
                inode,
                mtime,
                size,
                max_dim,
                decoded.width,
                decoded.height,
                &decoded.rgba,
            );
        }
    }

    Ok(decoded)
}

/// Decodes an image directly from an Android `ParcelFileDescriptor` raw `fd` without copying to cache.
#[cfg(unix)]
pub fn decode_image_fd_rgba(raw_fd: i32, max_dim: u32) -> io::Result<DecodedImage> {
    use std::io::{Seek, SeekFrom};
    use std::os::unix::io::FromRawFd;

    if raw_fd < 0 {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "Invalid fd"));
    }
    let t0 = Instant::now();
    let dup_fd = unsafe { libc::dup(raw_fd) };
    if dup_fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut file = unsafe { File::from_raw_fd(dup_fd) };
    let _ = file.seek(SeekFrom::Start(0));

    let mut raw = Vec::new();
    file.by_ref().take(96 * 1024 * 1024).read_to_end(&mut raw)?;

    let mut decoded = decode_bytes_fast(&raw, max_dim, None, Some(raw_fd))?;
    decoded.decode_micros = t0.elapsed().as_micros() as u64;
    Ok(decoded)
}

#[cfg(not(unix))]
pub fn decode_image_fd_rgba(_raw_fd: i32, _max_dim: u32) -> io::Result<DecodedImage> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "decode_image_fd_rgba is only supported on Unix/Android",
    ))
}

/// Decodes an image directly from an in-memory/mmap byte slice (used by staged handoff tokens).
pub fn decode_image_bytes_rgba(raw: &[u8], max_dim: u32) -> io::Result<DecodedImage> {
    if raw.len() > 96 * 1024 * 1024 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Image exceeds 96 MB limit",
        ));
    }
    let t0 = Instant::now();
    let mut decoded = decode_bytes_fast(raw, max_dim, None, None)?;
    decoded.decode_micros = t0.elapsed().as_micros() as u64;
    Ok(decoded)
}

fn decode_bytes_fast(
    raw: &[u8],
    max_dim: u32,
    path: Option<&str>,
    raw_fd: Option<i32>,
) -> io::Result<DecodedImage> {
    if raw.len() < 8 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "File too small to be an image",
        ));
    }

    // 1. Magic-byte dispatch: JPEG (FF D8 FF) -> `zune-jpeg` SIMD decoder
    if raw[0] == 0xFF && raw[1] == 0xD8 && raw[2] == 0xFF {
        if let Ok(img) = decode_jpeg_zune(raw, max_dim) {
            return Ok(img);
        }
    }

    // 2. Magic-byte dispatch: PNG (89 50 4E 47) -> `png` (`image-png` NEON unfilter)
    if raw[0..8] == [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A] {
        if let Ok(img) = decode_png_fast(raw, max_dim) {
            return Ok(img);
        }
    }

    // 3. Other formats (WebP, GIF, BMP, ICO) -> `image` crate
    if let Ok(img) = decode_generic_image(raw, max_dim) {
        return Ok(img);
    }

    // 4. Exotic Android formats (HEIF/HEIC/AVIF/DNG) -> Android NDK `AImageDecoder`
    #[cfg(target_os = "android")]
    {
        if let Some(fd) = raw_fd {
            if let Ok(img) = android_ndk_decode::decode_fd_via_aimagedecoder_rgba(fd, max_dim) {
                return Ok(img);
            }
        }
        if let Some(p) = path {
            if let Ok(img) = android_ndk_decode::decode_via_aimagedecoder_rgba(p, max_dim) {
                return Ok(img);
            }
        }
    }

    let _ = (path, raw_fd);
    Err(io::Error::new(
        io::ErrorKind::InvalidData,
        "Unsupported image format",
    ))
}

/// Extracts an embedded EXIF IFD1 JPEG thumbnail slice from the first ~64 KB of a JPEG file.
/// Zero heap allocations, strictly bounds-checked.
pub fn extract_exif_jpeg_thumb(data: &[u8]) -> Option<&[u8]> {
    if data.len() < 16 || data[0] != 0xFF || data[1] != 0xD8 {
        return None;
    }
    let mut pos = 2usize;
    while pos + 4 <= data.len() {
        if data[pos] != 0xFF {
            return None;
        }
        let marker = data[pos + 1];
        if marker == 0xDA || marker == 0xD9 {
            return None;
        }
        if marker == 0xFF {
            pos += 1;
            continue;
        }
        let seg_len = u16::from_be_bytes([data[pos + 2], data[pos + 3]]) as usize;
        if seg_len < 2 || pos + 2 + seg_len > data.len() {
            return None;
        }
        let seg = &data[pos + 4..pos + 2 + seg_len];
        if marker == 0xE1 && seg.len() >= 14 && &seg[0..6] == b"Exif\0\0" {
            let tiff = &seg[6..];
            let le = match &tiff[0..2] {
                b"II" => true,
                b"MM" => false,
                _ => return None,
            };
            let rd_u16 = |off: usize| -> Option<u16> {
                let b: [u8; 2] = tiff.get(off..off + 2)?.try_into().ok()?;
                Some(if le { u16::from_le_bytes(b) } else { u16::from_be_bytes(b) })
            };
            let rd_u32 = |off: usize| -> Option<u32> {
                let b: [u8; 4] = tiff.get(off..off + 4)?.try_into().ok()?;
                Some(if le { u32::from_le_bytes(b) } else { u32::from_be_bytes(b) })
            };
            if rd_u16(2)? != 42 {
                return None;
            }
            let ifd0 = rd_u32(4)? as usize;
            let n0 = rd_u16(ifd0)? as usize;
            let ifd1_ptr_off = ifd0.checked_add(2)?.checked_add(n0.checked_mul(12)?)?;
            let ifd1 = rd_u32(ifd1_ptr_off)? as usize;
            if ifd1 == 0 || ifd1 >= tiff.len() {
                return None;
            }
            let n1 = rd_u16(ifd1)? as usize;
            let mut thumb_off: Option<usize> = None;
            let mut thumb_len: Option<usize> = None;
            for i in 0..n1.min(64) {
                let e = ifd1.checked_add(2)?.checked_add(i * 12)?;
                let tag = rd_u16(e)?;
                let val = rd_u32(e + 8)? as usize;
                match tag {
                    0x0201 => thumb_off = Some(val),
                    0x0202 => thumb_len = Some(val),
                    _ => {}
                }
            }
            let (off, len) = (thumb_off?, thumb_len?);
            if len >= 128 && off.checked_add(len)? <= tiff.len() {
                let slice = &tiff[off..off + len];
                if slice.len() >= 3 && slice[0] == 0xFF && slice[1] == 0xD8 && slice[2] == 0xFF {
                    return Some(slice);
                }
            }
            return None;
        }
        pos += 2 + seg_len;
    }
    None
}

/// Parses EXIF IFD0 Orientation tag (`0x0112`, values 1..=8) from the first ~64 KB of a JPEG.
pub fn extract_exif_orientation(data: &[u8]) -> u16 {
    if data.len() < 16 || data[0] != 0xFF || data[1] != 0xD8 {
        return 1;
    }
    let mut pos = 2usize;
    while pos + 4 <= data.len() {
        if data[pos] != 0xFF {
            return 1;
        }
        let marker = data[pos + 1];
        if marker == 0xDA || marker == 0xD9 {
            return 1;
        }
        if marker == 0xFF {
            pos += 1;
            continue;
        }
        let seg_len = u16::from_be_bytes([data[pos + 2], data[pos + 3]]) as usize;
        if seg_len < 2 || pos + 2 + seg_len > data.len() {
            return 1;
        }
        let seg = &data[pos + 4..pos + 2 + seg_len];
        if marker == 0xE1 && seg.len() >= 14 && &seg[0..6] == b"Exif\0\0" {
            let tiff = &seg[6..];
            let le = match &tiff[0..2] {
                b"II" => true,
                b"MM" => false,
                _ => return 1,
            };
            let rd_u16 = |off: usize| -> Option<u16> {
                let b: [u8; 2] = tiff.get(off..off + 2)?.try_into().ok()?;
                Some(if le { u16::from_le_bytes(b) } else { u16::from_be_bytes(b) })
            };
            let rd_u32 = |off: usize| -> Option<u32> {
                let b: [u8; 4] = tiff.get(off..off + 4)?.try_into().ok()?;
                Some(if le { u32::from_le_bytes(b) } else { u32::from_be_bytes(b) })
            };
            if rd_u16(2) != Some(42) {
                return 1;
            }
            let Some(ifd0) = rd_u32(4).map(|v| v as usize) else {
                return 1;
            };
            let Some(n0) = rd_u16(ifd0).map(|v| v as usize) else {
                return 1;
            };
            for i in 0..n0.min(128) {
                let Some(e) = ifd0.checked_add(2).and_then(|v| v.checked_add(i * 12)) else {
                    break;
                };
                if rd_u16(e) == Some(0x0112) {
                    if let Some(orient) = rd_u16(e + 8) {
                        if (1..=8).contains(&orient) {
                            return orient;
                        }
                    }
                    return 1;
                }
            }
            return 1;
        }
        pos += 2 + seg_len;
    }
    1
}

/// Applies EXIF orientation (1..=8) to an RGBA8888 pixel buffer.
pub fn apply_exif_orientation(rgba: Vec<u8>, w: u32, h: u32, orientation: u16) -> (u32, u32, Vec<u8>) {
    if orientation <= 1 || orientation > 8 || w == 0 || h == 0 {
        return (w, h, rgba);
    }
    let uw = w as usize;
    let uh = h as usize;
    if rgba.len() < uw * uh * 4 {
        return (w, h, rgba);
    }
    let swap_dims = matches!(orientation, 5 | 6 | 7 | 8);
    let (dw, dh) = if swap_dims { (uh, uw) } else { (uw, uh) };
    let mut out = vec![0u8; dw * dh * 4];
    for y in 0..uh {
        for x in 0..uw {
            let (dx, dy) = match orientation {
                2 => (uw - 1 - x, y),
                3 => (uw - 1 - x, uh - 1 - y),
                4 => (x, uh - 1 - y),
                5 => (y, x),
                6 => (uh - 1 - y, x),
                7 => (uh - 1 - y, uw - 1 - x),
                8 => (y, uw - 1 - x),
                _ => (x, y),
            };
            let sp = (y * uw + x) * 4;
            let dp = (dy * dw + dx) * 4;
            out[dp..dp + 4].copy_from_slice(&rgba[sp..sp + 4]);
        }
    }
    (dw as u32, dh as u32, out)
}

const MAX_DECODED_RGBA_BYTES: u64 = 256 * 1024 * 1024;

#[inline]
fn check_image_dimensions(w: u32, h: u32) -> io::Result<()> {
    if w == 0 || h == 0 || w > 32768 || h > 32768 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Image dimensions exceed safe limits",
        ));
    }
    let rgba_bytes = (w as u64).saturating_mul(h as u64).saturating_mul(4);
    if rgba_bytes > MAX_DECODED_RGBA_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Decoded image exceeds maximum pixel budget",
        ));
    }
    Ok(())
}

fn decode_jpeg_zune(raw: &[u8], max_dim: u32) -> io::Result<DecodedImage> {
    use std::io::Cursor;
    use zune_jpeg::zune_core::colorspace::ColorSpace;
    use zune_jpeg::zune_core::options::DecoderOptions;
    use zune_jpeg::JpegDecoder;

    let orientation = extract_exif_orientation(&raw[..raw.len().min(65536)]);
    let options = DecoderOptions::default().jpeg_set_out_colorspace(ColorSpace::RGBA);
    let mut decoder = JpegDecoder::new_with_options(Cursor::new(raw), options);
    decoder
        .decode_headers()
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, format!("{e:?}")))?;
    let info = decoder
        .info()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "Missing JPEG header"))?;
    let raw_w = info.width as u32;
    let raw_h = info.height as u32;
    check_image_dimensions(raw_w, raw_h)?;
    let pixels = decoder
        .decode()
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, format!("{e:?}")))?;
    let (w0, h0, scaled) = maybe_downscale_rgba(pixels, raw_w, raw_h, max_dim);
    let (w, h, rgba) = apply_exif_orientation(scaled, w0, h0, orientation);
    let (orig_w, orig_h) = if matches!(orientation, 5 | 6 | 7 | 8) {
        (raw_h, raw_w)
    } else {
        (raw_w, raw_h)
    };
    Ok(DecodedImage {
        width: w,
        height: h,
        orig_width: orig_w,
        orig_height: orig_h,
        rgba,
        decoder_name: "zune-jpeg (SIMD)",
        decode_micros: 0,
        from_cache: false,
    })
}

fn decode_png_fast(raw: &[u8], max_dim: u32) -> io::Result<DecodedImage> {
    let mut decoder = png::Decoder::new(std::io::Cursor::new(raw));
    decoder.set_transformations(png::Transformations::EXPAND | png::Transformations::STRIP_16);
    let mut reader = decoder
        .read_info()
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    check_image_dimensions(reader.info().width, reader.info().height)?;
    let buf_size = reader
        .output_buffer_size()
        .filter(|&sz| sz as u64 <= MAX_DECODED_RGBA_BYTES)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "Invalid PNG buffer size"))?;
    let mut buf = vec![0u8; buf_size];
    let info = reader
        .next_frame(&mut buf)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    let bytes = &buf[..info.buffer_size()];
    let orig_w = info.width;
    let orig_h = info.height;

    let rgba_full = match info.color_type {
        png::ColorType::Rgba => bytes.to_vec(),
        png::ColorType::Rgb => {
            let px_count = (orig_w as usize) * (orig_h as usize);
            let mut out = Vec::with_capacity(px_count * 4);
            for chunk in bytes.chunks_exact(3) {
                out.extend_from_slice(&[chunk[0], chunk[1], chunk[2], 255]);
            }
            out
        }
        png::ColorType::GrayscaleAlpha => {
            let px_count = (orig_w as usize) * (orig_h as usize);
            let mut out = Vec::with_capacity(px_count * 4);
            for chunk in bytes.chunks_exact(2) {
                out.extend_from_slice(&[chunk[0], chunk[0], chunk[0], chunk[1]]);
            }
            out
        }
        png::ColorType::Grayscale => {
            let px_count = (orig_w as usize) * (orig_h as usize);
            let mut out = Vec::with_capacity(px_count * 4);
            for &g in bytes {
                out.extend_from_slice(&[g, g, g, 255]);
            }
            out
        }
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Unsupported PNG color type",
            ))
        }
    };

    let (w, h, rgba) = maybe_downscale_rgba(rgba_full, orig_w, orig_h, max_dim);
    Ok(DecodedImage {
        width: w,
        height: h,
        orig_width: orig_w,
        orig_height: orig_h,
        rgba,
        decoder_name: "image-png (NEON)",
        decode_micros: 0,
        from_cache: false,
    })
}

fn decode_generic_image(raw: &[u8], max_dim: u32) -> io::Result<DecodedImage> {
    let reader = image::ImageReader::new(std::io::Cursor::new(raw))
        .with_guessed_format()
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    let (dim_w, dim_h) = reader
        .into_dimensions()
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    check_image_dimensions(dim_w, dim_h)?;
    let dyn_img = image::load_from_memory(raw)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    let orig_w = dyn_img.width();
    let orig_h = dyn_img.height();
    let rgba_img = dyn_img.to_rgba8();
    let (w, h, rgba) = maybe_downscale_rgba(rgba_img.into_raw(), orig_w, orig_h, max_dim);
    Ok(DecodedImage {
        width: w,
        height: h,
        orig_width: orig_w,
        orig_height: orig_h,
        rgba,
        decoder_name: "image-rs (WebP/GIF/BMP)",
        decode_micros: 0,
        from_cache: false,
    })
}

pub fn maybe_downscale_rgba(
    rgba: Vec<u8>,
    orig_w: u32,
    orig_h: u32,
    max_dim: u32,
) -> (u32, u32, Vec<u8>) {
    if max_dim == 0 || (orig_w <= max_dim && orig_h <= max_dim) {
        return (orig_w, orig_h, rgba);
    }
    let (dst_w, dst_h) = if orig_w >= orig_h {
        let h = ((orig_h as u64 * max_dim as u64) / orig_w as u64).max(1) as u32;
        (max_dim, h)
    } else {
        let w = ((orig_w as u64 * max_dim as u64) / orig_h as u64).max(1) as u32;
        (w, max_dim)
    };

    let mut out = vec![0u8; (dst_w as usize) * (dst_h as usize) * 4];
    let ow = orig_w as usize;
    let oh = orig_h as usize;
    let dw = dst_w as usize;
    let dh = dst_h as usize;

    for dy in 0..dh {
        let sy0 = (dy * oh) / dh;
        let sy1 = (((dy + 1) * oh + dh - 1) / dh).clamp(sy0 + 1, oh);
        let row_out = dy * dw * 4;
        let step_y = ((sy1 - sy0) / 4).max(1);

        for dx in 0..dw {
            let sx0 = (dx * ow) / dw;
            let sx1 = (((dx + 1) * ow + dw - 1) / dw).clamp(sx0 + 1, ow);

            let mut r = 0u32;
            let mut g = 0u32;
            let mut b = 0u32;
            let mut a = 0u32;
            let mut count = 0u32;

            let step_x = ((sx1 - sx0) / 4).max(1);
            let mut sy = sy0;
            while sy < sy1 {
                let row_in = sy * ow * 4;
                let mut sx = sx0;
                while sx < sx1 {
                    let off = row_in + sx * 4;
                    r += rgba[off] as u32;
                    g += rgba[off + 1] as u32;
                    b += rgba[off + 2] as u32;
                    a += rgba[off + 3] as u32;
                    count += 1;
                    sx += step_x;
                }
                sy += step_y;
            }
            let dst_off = row_out + dx * 4;
            if count > 0 {
                out[dst_off] = (r / count) as u8;
                out[dst_off + 1] = (g / count) as u8;
                out[dst_off + 2] = (b / count) as u8;
                out[dst_off + 3] = (a / count) as u8;
            }
        }
    }

    (dst_w, dst_h, out)
}

/// Android NDK zero-copy `AImageDecoder` + `AHardwareBuffer` module (supports both POSIX paths and raw FDs).
#[cfg(target_os = "android")]
pub mod android_ndk_decode {
    use super::DecodedImage;
    use jni::sys::{jobject, JNIEnv as RawJNIEnv};
    use std::ffi::{c_char, c_int, c_void, CStr};
    use std::fs::File;
    use std::io;
    use std::os::unix::io::{AsRawFd, FromRawFd};
    use std::ptr;

    #[repr(C)]
    struct AImageDecoder {
        _private: [u8; 0],
    }
    #[repr(C)]
    struct AImageDecoderHeaderInfo {
        _private: [u8; 0],
    }
    #[repr(C)]
    struct AHardwareBuffer {
        _private: [u8; 0],
    }

    #[repr(C)]
    struct AHardwareBuffer_Desc {
        width: u32,
        height: u32,
        layers: u32,
        format: u32,
        usage: u64,
        stride: u32,
        rfu0: u32,
        rfu1: u64,
    }

    const AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM: u32 = 1;
    const AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN: u64 = 3 << 4;
    const AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE: u64 = 1 << 8;
    const ANDROID_BITMAP_FORMAT_RGBA_8888: c_int = 1;

    type FnCreateFromFd = unsafe extern "C" fn(c_int, *mut *mut AImageDecoder) -> c_int;
    type FnGetHeaderInfo =
        unsafe extern "C" fn(*const AImageDecoder) -> *const AImageDecoderHeaderInfo;
    type FnGetWidth = unsafe extern "C" fn(*const AImageDecoderHeaderInfo) -> i32;
    type FnGetHeight = unsafe extern "C" fn(*const AImageDecoderHeaderInfo) -> i32;
    type FnSetTargetSize = unsafe extern "C" fn(*mut AImageDecoder, i32, i32) -> c_int;
    type FnSetBitmapFormat = unsafe extern "C" fn(*mut AImageDecoder, c_int) -> c_int;
    type FnDecodeImage =
        unsafe extern "C" fn(*mut AImageDecoder, *mut c_void, usize, usize) -> c_int;
    type FnDelete = unsafe extern "C" fn(*mut AImageDecoder);

    type FnAhbAllocate =
        unsafe extern "C" fn(*const AHardwareBuffer_Desc, *mut *mut AHardwareBuffer) -> c_int;
    type FnAhbDescribe = unsafe extern "C" fn(*const AHardwareBuffer, *mut AHardwareBuffer_Desc);
    type FnAhbLock = unsafe extern "C" fn(
        *mut AHardwareBuffer,
        u64,
        i32,
        *const c_void,
        *mut *mut c_void,
    ) -> c_int;
    type FnAhbUnlock = unsafe extern "C" fn(*mut AHardwareBuffer, *mut i32) -> c_int;
    type FnAhbRelease = unsafe extern "C" fn(*mut AHardwareBuffer);
    type FnAhbToJava = unsafe extern "C" fn(*mut RawJNIEnv, *mut AHardwareBuffer) -> jobject;

    #[repr(C)]
    pub struct AndroidBitmapInfo {
        pub width: u32,
        pub height: u32,
        pub stride: u32,
        pub format: i32,
        pub flags: u32,
    }

    type FnBitmapGetInfo =
        unsafe extern "C" fn(*mut RawJNIEnv, jobject, *mut AndroidBitmapInfo) -> c_int;
    type FnBitmapLockPixels =
        unsafe extern "C" fn(*mut RawJNIEnv, jobject, *mut *mut c_void) -> c_int;
    type FnBitmapUnlockPixels = unsafe extern "C" fn(*mut RawJNIEnv, jobject) -> c_int;

    struct NdkImageApi {
        ahb_alloc: Option<FnAhbAllocate>,
        ahb_desc: Option<FnAhbDescribe>,
        ahb_lock: Option<FnAhbLock>,
        ahb_unlock: Option<FnAhbUnlock>,
        ahb_release: Option<FnAhbRelease>,
        ahb_to_java: Option<FnAhbToJava>,
        aid_create_fd: Option<FnCreateFromFd>,
        aid_get_header: Option<FnGetHeaderInfo>,
        aid_get_w: Option<FnGetWidth>,
        aid_get_h: Option<FnGetHeight>,
        aid_set_size: Option<FnSetTargetSize>,
        aid_set_fmt: Option<FnSetBitmapFormat>,
        aid_decode: Option<FnDecodeImage>,
        aid_delete: Option<FnDelete>,
        bmp_get_info: Option<FnBitmapGetInfo>,
        bmp_lock: Option<FnBitmapLockPixels>,
        bmp_unlock: Option<FnBitmapUnlockPixels>,
    }

    unsafe impl Send for NdkImageApi {}
    unsafe impl Sync for NdkImageApi {}

    static NDK_API: std::sync::OnceLock<NdkImageApi> = std::sync::OnceLock::new();

    unsafe fn sym<T>(handle: *mut c_void, name: &[u8]) -> Option<T> {
        if handle.is_null() {
            return None;
        }
        unsafe {
            let ptr = libc::dlsym(handle, name.as_ptr() as *const c_char);
            if ptr.is_null() {
                None
            } else {
                Some(std::mem::transmute_copy(&ptr))
            }
        }
    }

    fn ndk_api() -> &'static NdkImageApi {
        NDK_API.get_or_init(|| unsafe {
            let lib_android = libc::dlopen(
                CStr::from_bytes_with_nul(b"libandroid.so\0")
                    .unwrap()
                    .as_ptr(),
                libc::RTLD_NOW,
            );
            let lib_gfx = libc::dlopen(
                CStr::from_bytes_with_nul(b"libjnigraphics.so\0")
                    .unwrap()
                    .as_ptr(),
                libc::RTLD_NOW,
            );
            NdkImageApi {
                ahb_alloc: sym(lib_android, b"AHardwareBuffer_allocate\0"),
                ahb_desc: sym(lib_android, b"AHardwareBuffer_describe\0"),
                ahb_lock: sym(lib_android, b"AHardwareBuffer_lock\0"),
                ahb_unlock: sym(lib_android, b"AHardwareBuffer_unlock\0"),
                ahb_release: sym(lib_android, b"AHardwareBuffer_release\0"),
                ahb_to_java: sym(lib_android, b"AHardwareBuffer_toHardwareBuffer\0"),
                aid_create_fd: sym(lib_gfx, b"AImageDecoder_createFromFd\0"),
                aid_get_header: sym(lib_gfx, b"AImageDecoder_getHeaderInfo\0"),
                aid_get_w: sym(lib_gfx, b"AImageDecoderHeaderInfo_getWidth\0"),
                aid_get_h: sym(lib_gfx, b"AImageDecoderHeaderInfo_getHeight\0"),
                aid_set_size: sym(lib_gfx, b"AImageDecoder_setTargetSize\0"),
                aid_set_fmt: sym(lib_gfx, b"AImageDecoder_setAndroidBitmapFormat\0"),
                aid_decode: sym(lib_gfx, b"AImageDecoder_decodeImage\0"),
                aid_delete: sym(lib_gfx, b"AImageDecoder_delete\0"),
                bmp_get_info: sym(lib_gfx, b"AndroidBitmap_getInfo\0"),
                bmp_lock: sym(lib_gfx, b"AndroidBitmap_lockPixels\0"),
                bmp_unlock: sym(lib_gfx, b"AndroidBitmap_unlockPixels\0"),
            }
        })
    }

    /// Copies RGBA8888 pixels directly into an Android `Bitmap` via `AndroidBitmap_lockPixels`,
    /// eliminating `Vec -> jbyteArray -> copyPixelsFromBuffer` copies and GC spikes.
    pub unsafe fn copy_rgba_into_android_bitmap(
        env_raw: *mut RawJNIEnv,
        bitmap: jobject,
        src_rgba: &[u8],
        src_w: u32,
        src_h: u32,
    ) -> bool {
        if bitmap.is_null() || src_w == 0 || src_h == 0 {
            return false;
        }
        let api = ndk_api();
        let (Some(get_info), Some(lock), Some(unlock)) =
            (api.bmp_get_info, api.bmp_lock, api.bmp_unlock)
        else {
            return false;
        };
        unsafe {
            let mut info: AndroidBitmapInfo = std::mem::zeroed();
            if get_info(env_raw, bitmap, &mut info) != 0 {
                return false;
            }
            if info.format != ANDROID_BITMAP_FORMAT_RGBA_8888
                || info.width < src_w
                || info.height < src_h
            {
                return false;
            }
            let src_stride = (src_w as usize) * 4;
            if src_rgba.len() < src_stride * (src_h as usize) {
                return false;
            }
            let mut dst_ptr: *mut c_void = ptr::null_mut();
            if lock(env_raw, bitmap, &mut dst_ptr) != 0 || dst_ptr.is_null() {
                return false;
            }
            let dst_base = dst_ptr as *mut u8;
            let dst_stride = info.stride as usize;
            if dst_stride == src_stride {
                ptr::copy_nonoverlapping(src_rgba.as_ptr(), dst_base, src_stride * (src_h as usize));
            } else {
                for y in 0..src_h as usize {
                    ptr::copy_nonoverlapping(
                        src_rgba.as_ptr().add(y * src_stride),
                        dst_base.add(y * dst_stride),
                        src_stride,
                    );
                }
            }
            let _ = unlock(env_raw, bitmap);
            true
        }
    }

    /// Center-crops & scales `src_rgba` (`src_w x src_h`) directly into `bitmap` via
    /// `AndroidBitmap_lockPixels` (zero `jbyteArray` allocation on the JVM heap).
    pub unsafe fn copy_center_crop_rgba_into_android_bitmap(
        env_raw: *mut RawJNIEnv,
        bitmap: jobject,
        src_rgba: &[u8],
        src_w: u32,
        src_h: u32,
    ) -> bool {
        if bitmap.is_null() || src_w == 0 || src_h == 0 {
            return false;
        }
        let api = ndk_api();
        let (Some(get_info), Some(lock), Some(unlock)) =
            (api.bmp_get_info, api.bmp_lock, api.bmp_unlock)
        else {
            return false;
        };
        unsafe {
            let mut info: AndroidBitmapInfo = std::mem::zeroed();
            if get_info(env_raw, bitmap, &mut info) != 0
                || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888
                || info.width == 0
                || info.height == 0
            {
                return false;
            }
            let src_stride = (src_w as usize) * 4;
            if src_rgba.len() < src_stride * (src_h as usize) {
                return false;
            }
            let mut dst_ptr: *mut c_void = ptr::null_mut();
            if lock(env_raw, bitmap, &mut dst_ptr) != 0 || dst_ptr.is_null() {
                return false;
            }
            let dst_w = info.width as usize;
            let dst_h = info.height as usize;
            let dst_stride = info.stride as usize;
            let dst_base = dst_ptr as *mut u8;

            if src_w as usize == dst_w && src_h as usize == dst_h {
                if dst_stride == src_stride {
                    ptr::copy_nonoverlapping(src_rgba.as_ptr(), dst_base, src_stride * dst_h);
                } else {
                    for y in 0..dst_h {
                        ptr::copy_nonoverlapping(
                            src_rgba.as_ptr().add(y * src_stride),
                            dst_base.add(y * dst_stride),
                            src_stride,
                        );
                    }
                }
            } else {
                // Center-crop square region from source and map into dst_w x dst_h
                let side = src_w.min(src_h) as usize;
                let ox = (src_w as usize - side) / 2;
                let oy = (src_h as usize - side) / 2;
                for y in 0..dst_h {
                    let sy = oy + (y * side) / dst_h;
                    let src_row = src_rgba.as_ptr().add(sy * src_stride);
                    let dst_row = dst_base.add(y * dst_stride);
                    for x in 0..dst_w {
                        let sx = ox + (x * side) / dst_w;
                        ptr::copy_nonoverlapping(src_row.add(sx * 4), dst_row.add(x * 4), 4);
                    }
                }
            }
            let _ = unlock(env_raw, bitmap);
            true
        }
    }

    /// Extracts RGBA8888 pixel bytes from an Android `Bitmap` via `AndroidBitmap_lockPixels`.
    pub unsafe fn read_rgba_from_android_bitmap(
        env_raw: *mut RawJNIEnv,
        bitmap: jobject,
    ) -> Option<(u32, u32, Vec<u8>)> {
        if bitmap.is_null() {
            return None;
        }
        let api = ndk_api();
        let (Some(get_info), Some(lock), Some(unlock)) =
            (api.bmp_get_info, api.bmp_lock, api.bmp_unlock)
        else {
            return None;
        };
        unsafe {
            let mut info: AndroidBitmapInfo = std::mem::zeroed();
            if get_info(env_raw, bitmap, &mut info) != 0
                || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888
                || info.width == 0
                || info.height == 0
                || info.width > 2048
                || info.height > 2048
            {
                return None;
            }
            let mut src_ptr: *mut c_void = ptr::null_mut();
            if lock(env_raw, bitmap, &mut src_ptr) != 0 || src_ptr.is_null() {
                return None;
            }
            let w = info.width as usize;
            let h = info.height as usize;
            let src_stride = info.stride as usize;
            let row_bytes = w * 4;
            let mut out = vec![0u8; row_bytes * h];
            let src_base = src_ptr as *const u8;
            if src_stride == row_bytes {
                ptr::copy_nonoverlapping(src_base, out.as_mut_ptr(), row_bytes * h);
            } else {
                for y in 0..h {
                    ptr::copy_nonoverlapping(
                        src_base.add(y * src_stride),
                        out.as_mut_ptr().add(y * row_bytes),
                        row_bytes,
                    );
                }
            }
            let _ = unlock(env_raw, bitmap);
            Some((info.width, info.height, out))
        }
    }

    pub unsafe fn decode_to_hardware_buffer(
        env_raw: *mut RawJNIEnv,
        path: &str,
        max_dim: u32,
    ) -> Option<(jobject, u32, u32, u32, u32)> {
        let file = File::open(path).ok()?;
        unsafe { decode_fd_to_hardware_buffer(env_raw, file.as_raw_fd(), max_dim) }
    }

    /// Decodes directly from a raw `fd` (`content://` or POSIX file) straight into a GPU `AHardwareBuffer`.
    pub unsafe fn decode_fd_to_hardware_buffer(
        env_raw: *mut RawJNIEnv,
        raw_fd: i32,
        max_dim: u32,
    ) -> Option<(jobject, u32, u32, u32, u32)> {
        if raw_fd < 0 {
            return None;
        }
        let api = ndk_api();
        let ahb_alloc = api.ahb_alloc?;
        let ahb_desc = api.ahb_desc?;
        let ahb_lock = api.ahb_lock?;
        let ahb_unlock = api.ahb_unlock?;
        let ahb_release = api.ahb_release?;
        let ahb_to_java = api.ahb_to_java?;

        unsafe {
            let dup_fd = libc::dup(raw_fd);
            let decoded_via_aid = if dup_fd >= 0 {
                let _ = libc::lseek(dup_fd, 0, libc::SEEK_SET);
                let owned = File::from_raw_fd(dup_fd);
                decode_direct_aid_fd_into_ahb(
                    api,
                    owned.as_raw_fd(),
                    max_dim,
                    ahb_alloc,
                    ahb_desc,
                    ahb_lock,
                    ahb_unlock,
                    ahb_release,
                )
            } else {
                None
            };

            let (ahb_ptr, w, h, orig_w, orig_h) = if let Some(res) = decoded_via_aid {
                res
            } else {
                let img = super::decode_image_fd_rgba(raw_fd, max_dim).ok()?;
                let ahb = upload_rgba_to_ahb(
                    &img.rgba,
                    img.width,
                    img.height,
                    ahb_alloc,
                    ahb_desc,
                    ahb_lock,
                    ahb_unlock,
                    ahb_release,
                )?;
                (ahb, img.width, img.height, img.orig_width, img.orig_height)
            };

            let java_hb = ahb_to_java(env_raw, ahb_ptr);
            ahb_release(ahb_ptr);
            if java_hb.is_null() {
                return None;
            }
            Some((java_hb, w, h, orig_w, orig_h))
        }
    }

    unsafe fn decode_direct_aid_fd_into_ahb(
        api: &NdkImageApi,
        fd: c_int,
        max_dim: u32,
        ahb_alloc: FnAhbAllocate,
        ahb_desc: FnAhbDescribe,
        ahb_lock: FnAhbLock,
        ahb_unlock: FnAhbUnlock,
        ahb_release: FnAhbRelease,
    ) -> Option<(*mut AHardwareBuffer, u32, u32, u32, u32)> {
        let create_fd = api.aid_create_fd?;
        let get_header = api.aid_get_header?;
        let get_w = api.aid_get_w?;
        let get_h = api.aid_get_h?;
        let set_size = api.aid_set_size?;
        let set_fmt = api.aid_set_fmt?;
        let decode = api.aid_decode?;
        let delete = api.aid_delete?;
        unsafe {

            let mut decoder: *mut AImageDecoder = ptr::null_mut();
            if create_fd(fd, &mut decoder) != 0 || decoder.is_null() {
                return None;
            }

            let header = get_header(decoder);
            if header.is_null() {
                delete(decoder);
                return None;
            }
            let orig_w = get_w(header).max(1) as u32;
            let orig_h = get_h(header).max(1) as u32;

            let (dst_w, dst_h) = if max_dim > 0 && (orig_w > max_dim || orig_h > max_dim) {
                if orig_w >= orig_h {
                    (
                        max_dim,
                        ((orig_h as u64 * max_dim as u64) / orig_w as u64).max(1) as u32,
                    )
                } else {
                    (
                        ((orig_w as u64 * max_dim as u64) / orig_h as u64).max(1) as u32,
                        max_dim,
                    )
                }
            } else {
                (orig_w, orig_h)
            };

            if super::check_image_dimensions(dst_w, dst_h).is_err()
                || set_fmt(decoder, ANDROID_BITMAP_FORMAT_RGBA_8888) != 0
                || set_size(decoder, dst_w as i32, dst_h as i32) != 0
            {
                delete(decoder);
                return None;
            }

            let desc = AHardwareBuffer_Desc {
                width: dst_w,
                height: dst_h,
                layers: 1,
                format: AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
                usage: AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN
                    | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE,
                stride: 0,
                rfu0: 0,
                rfu1: 0,
            };
            let mut ahb: *mut AHardwareBuffer = ptr::null_mut();
            if ahb_alloc(&desc, &mut ahb) != 0 || ahb.is_null() {
                delete(decoder);
                return None;
            }

            let mut actual_desc: AHardwareBuffer_Desc = std::mem::zeroed();
            ahb_desc(ahb, &mut actual_desc);
            let stride_bytes = (actual_desc.stride.max(dst_w) as usize) * 4;
            let total_size = stride_bytes * (dst_h as usize);

            let mut pixels_ptr: *mut c_void = ptr::null_mut();
            if ahb_lock(
                ahb,
                AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN,
                -1,
                ptr::null(),
                &mut pixels_ptr,
            ) != 0
                || pixels_ptr.is_null()
            {
                ahb_release(ahb);
                delete(decoder);
                return None;
            }

            let dec_rc = decode(decoder, pixels_ptr, stride_bytes, total_size);
            let _ = ahb_unlock(ahb, ptr::null_mut());
            delete(decoder);

            if dec_rc != 0 {
                ahb_release(ahb);
                return None;
            }

            Some((ahb, dst_w, dst_h, orig_w, orig_h))
        }
    }

    unsafe fn upload_rgba_to_ahb(
        rgba: &[u8],
        w: u32,
        h: u32,
        ahb_alloc: FnAhbAllocate,
        ahb_desc: FnAhbDescribe,
        ahb_lock: FnAhbLock,
        ahb_unlock: FnAhbUnlock,
        ahb_release: FnAhbRelease,
    ) -> Option<*mut AHardwareBuffer> {
        unsafe {
            let desc = AHardwareBuffer_Desc {
                width: w,
                height: h,
                layers: 1,
                format: AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
                usage: AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN
                    | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE,
                stride: 0,
                rfu0: 0,
                rfu1: 0,
            };
            let mut ahb: *mut AHardwareBuffer = ptr::null_mut();
            if ahb_alloc(&desc, &mut ahb) != 0 || ahb.is_null() {
                return None;
            }
            let mut actual_desc: AHardwareBuffer_Desc = std::mem::zeroed();
            ahb_desc(ahb, &mut actual_desc);
            let dst_stride = (actual_desc.stride.max(w) as usize) * 4;
            let src_stride = (w as usize) * 4;

            let mut pixels_ptr: *mut c_void = ptr::null_mut();
            if ahb_lock(
                ahb,
                AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN,
                -1,
                ptr::null(),
                &mut pixels_ptr,
            ) != 0
                || pixels_ptr.is_null()
            {
                ahb_release(ahb);
                return None;
            }

            let dst_base = pixels_ptr as *mut u8;
            for y in 0..h as usize {
                ptr::copy_nonoverlapping(
                    rgba.as_ptr().add(y * src_stride),
                    dst_base.add(y * dst_stride),
                    src_stride,
                );
            }
            let _ = ahb_unlock(ahb, ptr::null_mut());
            Some(ahb)
        }
    }

    pub fn decode_via_aimagedecoder_rgba(path: &str, max_dim: u32) -> io::Result<DecodedImage> {
        let file = File::open(path)?;
        decode_fd_via_aimagedecoder_rgba(file.as_raw_fd(), max_dim)
    }

    pub fn decode_fd_via_aimagedecoder_rgba(raw_fd: i32, max_dim: u32) -> io::Result<DecodedImage> {
        let api = ndk_api();
        let create_fd = api
            .aid_create_fd
            .ok_or_else(|| io::Error::new(io::ErrorKind::Unsupported, "API < 30"))?;
        let get_header = api
            .aid_get_header
            .ok_or_else(|| io::Error::new(io::ErrorKind::Unsupported, "API < 30"))?;
        let get_w = api
            .aid_get_w
            .ok_or_else(|| io::Error::new(io::ErrorKind::Unsupported, "API < 30"))?;
        let get_h = api
            .aid_get_h
            .ok_or_else(|| io::Error::new(io::ErrorKind::Unsupported, "API < 30"))?;
        let set_size = api
            .aid_set_size
            .ok_or_else(|| io::Error::new(io::ErrorKind::Unsupported, "API < 30"))?;
        let set_fmt = api
            .aid_set_fmt
            .ok_or_else(|| io::Error::new(io::ErrorKind::Unsupported, "API < 30"))?;
        let decode = api
            .aid_decode
            .ok_or_else(|| io::Error::new(io::ErrorKind::Unsupported, "API < 30"))?;
        let delete = api
            .aid_delete
            .ok_or_else(|| io::Error::new(io::ErrorKind::Unsupported, "API < 30"))?;
        unsafe {

            let dup_fd = libc::dup(raw_fd);
            if dup_fd < 0 {
                return Err(io::Error::last_os_error());
            }
            let _ = libc::lseek(dup_fd, 0, libc::SEEK_SET);
            let owned = File::from_raw_fd(dup_fd);

            let mut decoder: *mut AImageDecoder = ptr::null_mut();
            if create_fd(owned.as_raw_fd(), &mut decoder) != 0 || decoder.is_null() {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "AImageDecoder failed"));
            }
            let header = get_header(decoder);
            if header.is_null() {
                delete(decoder);
                return Err(io::Error::new(io::ErrorKind::InvalidData, "Null AImageDecoder header"));
            }
            let orig_w = get_w(header).max(1) as u32;
            let orig_h = get_h(header).max(1) as u32;
            let (dst_w, dst_h) = if max_dim > 0 && (orig_w > max_dim || orig_h > max_dim) {
                if orig_w >= orig_h {
                    (max_dim, ((orig_h as u64 * max_dim as u64) / orig_w as u64).max(1) as u32)
                } else {
                    (((orig_w as u64 * max_dim as u64) / orig_h as u64).max(1) as u32, max_dim)
                }
            } else {
                (orig_w, orig_h)
            };

            if super::check_image_dimensions(dst_w, dst_h).is_err()
                || set_fmt(decoder, ANDROID_BITMAP_FORMAT_RGBA_8888) != 0
                || set_size(decoder, dst_w as i32, dst_h as i32) != 0
            {
                delete(decoder);
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "AImageDecoder rejected format or target size",
                ));
            }
            let stride = (dst_w as usize) * 4;
            let mut rgba = vec![0u8; stride * (dst_h as usize)];
            let rc = decode(decoder, rgba.as_mut_ptr() as *mut c_void, stride, rgba.len());
            delete(decoder);
            if rc != 0 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "AImageDecoder decode error"));
            }

            Ok(DecodedImage {
                width: dst_w,
                height: dst_h,
                orig_width: orig_w,
                orig_height: orig_h,
                rgba,
                decoder_name: "NDK AImageDecoder",
                decode_micros: 0,
                from_cache: false,
            })
        }
    }
}
