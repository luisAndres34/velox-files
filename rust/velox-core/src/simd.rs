//! SIMD primitives using `memchr` (ARM NEON accelerated) and direct `std::arch::aarch64` intrinsics.

use memchr::{memchr, memchr_iter, memmem};

/// Counts `\n` bytes in `data` using explicit ARM NEON intrinsics on `aarch64`
/// and `memchr` SIMD elsewhere.
#[inline]
pub fn count_newlines_simd(data: &[u8]) -> usize {
    #[cfg(target_arch = "aarch64")]
    {
        // NEON is mandatory on all aarch64-linux-android devices (ARMv8-A).
        // SAFETY: NEON instructions are unconditionally available on aarch64.
        unsafe { count_newlines_neon(data) }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        memchr_iter(b'\n', data).count()
    }
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn count_newlines_neon(data: &[u8]) -> usize {
    use std::arch::aarch64::*;

    let mut total: usize = 0;
    let mut ptr = data.as_ptr();
    let mut rem = data.len();
    let nl = vdupq_n_u8(b'\n');

    // Process up to 255 * 16 = 4080 bytes per inner block so u8 lane accumulators never overflow.
    while rem >= 64 {
        let mut acc0 = vdupq_n_u8(0);
        let mut acc1 = vdupq_n_u8(0);
        let mut acc2 = vdupq_n_u8(0);
        let mut acc3 = vdupq_n_u8(0);

        let iters = (rem / 64).min(255);
        for _ in 0..iters {
            unsafe {
                let v0 = vld1q_u8(ptr);
                let v1 = vld1q_u8(ptr.add(16));
                let v2 = vld1q_u8(ptr.add(32));
                let v3 = vld1q_u8(ptr.add(48));

                // vceqq_u8 yields 0xFF (-1 in two's complement) on match; subtracting accumulates +1.
                acc0 = vsubq_u8(acc0, vceqq_u8(v0, nl));
                acc1 = vsubq_u8(acc1, vceqq_u8(v1, nl));
                acc2 = vsubq_u8(acc2, vceqq_u8(v2, nl));
                acc3 = vsubq_u8(acc3, vceqq_u8(v3, nl));

                ptr = ptr.add(64);
            }
            rem -= 64;
        }

        // Horizontally widen u8 counts -> u16 -> u32 -> scalar sum
        let sum01 = vaddq_u16(vpaddlq_u8(acc0), vpaddlq_u8(acc1));
        let sum23 = vaddq_u16(vpaddlq_u8(acc2), vpaddlq_u8(acc3));
        let sum_u32 = vpaddlq_u16(vaddq_u16(sum01, sum23));
        total += vaddvq_u32(sum_u32) as usize;
    }

    // Handle tail with memchr
    if rem > 0 {
        let tail = unsafe { std::slice::from_raw_parts(ptr, rem) };
        total += memchr_iter(b'\n', tail).count();
    }
    total
}

/// Fast heuristic to detect whether a file sample is binary (contains NUL bytes or excessive control bytes).
pub fn is_likely_binary(sample: &[u8]) -> bool {
    let check_len = sample.len().min(8192);
    if check_len == 0 {
        return false;
    }
    let slice = &sample[..check_len];
    // Any NUL byte in the first 8 KB strongly indicates binary content.
    if memchr(0, slice).is_some() {
        return true;
    }

    let mut non_text = 0usize;
    for &b in slice {
        if b < 0x09 || (b > 0x0D && b < 0x20 && b != 0x1B) {
            non_text += 1;
        }
    }
    non_text * 10 > check_len
}

/// Case-insensitive ASCII substring search with zero allocations using SIMD `memchr2`.
/// Expects `needle_lower` to already be ASCII-lowercased.
#[inline]
pub fn ascii_contains_ignore_case(haystack: &[u8], needle_lower: &[u8]) -> bool {
    let nlen = needle_lower.len();
    if nlen == 0 {
        return true;
    }
    if nlen > haystack.len() {
        return false;
    }
    let first_lo = needle_lower[0];
    let first_hi = first_lo.to_ascii_uppercase();
    let max_start = haystack.len() - nlen;

    let mut pos = 0usize;
    while pos <= max_start {
        let Some(rel) = memchr::memchr2(first_lo, first_hi, &haystack[pos..=max_start]) else {
            return false;
        };
        let i = pos + rel;
        if nlen == 1 {
            return true;
        }
        let mut matched = true;
        for j in 1..nlen {
            if haystack[i + j].to_ascii_lowercase() != needle_lower[j] {
                matched = false;
                break;
            }
        }
        if matched {
            return true;
        }
        pos = i + 1;
    }
    false
}

/// Finds exact byte offsets of all matches of `needle` within `haystack` using SIMD `memmem`.
pub fn find_all_literal(haystack: &[u8], needle: &[u8], max_results: usize) -> Vec<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return Vec::new();
    }
    let finder = memmem::Finder::new(needle);
    finder.find_iter(haystack).take(max_results).collect()
}

/// Finds all case-insensitive ASCII matches of `needle_lower` in `haystack`.
pub fn find_all_case_insensitive(
    haystack: &[u8],
    needle_lower: &[u8],
    max_results: usize,
) -> Vec<usize> {
    if needle_lower.is_empty() || haystack.len() < needle_lower.len() {
        return Vec::new();
    }
    let first_lo = needle_lower[0];
    let first_hi = first_lo.to_ascii_uppercase();
    let mut results = Vec::new();
    let limit = haystack.len() - needle_lower.len();
    let mut pos = 0;

    while pos <= limit && results.len() < max_results {
        // Use memchr2 SIMD to jump directly to next candidate starting byte.
        let next = if first_lo == first_hi {
            memchr(first_lo, &haystack[pos..=limit])
        } else {
            memchr::memchr2(first_lo, first_hi, &haystack[pos..=limit])
        };
        let Some(rel) = next else { break };
        let idx = pos + rel;
        let mut ok = true;
        for j in 1..needle_lower.len() {
            if haystack[idx + j].to_ascii_lowercase() != needle_lower[j] {
                ok = false;
                break;
            }
        }
        if ok {
            results.push(idx);
            pos = idx + needle_lower.len().max(1);
        } else {
            pos = idx + 1;
        }
    }
    results
}
