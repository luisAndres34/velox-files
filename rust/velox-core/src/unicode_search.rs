//! Unicode case-folding, diacritic normalization, whole-word boundary checks, and regex helpers
//! shared by both the massive `mmap` Text Viewer and the PDF Text Search Engine.

/// Strips common Latin/European diacritics from a Unicode scalar value and folds to lowercase
/// when `fold_case` is true. Maps 1 char -> 1 base char for clean index alignment (handling ß/ligatures
/// cleanly in string-level normalization).
#[inline]
pub fn strip_diacritic_char(c: char) -> char {
    match c {
        'À' | 'Á' | 'Â' | 'Ã' | 'Ä' | 'Å' | 'Ā' | 'Ă' | 'Ą' => 'A',
        'à' | 'á' | 'â' | 'ã' | 'ä' | 'å' | 'ā' | 'ă' | 'ą' => 'a',
        'Ç' | 'Ć' | 'Ĉ' | 'Ċ' | 'Č' => 'C',
        'ç' | 'ć' | 'ĉ' | 'ċ' | 'č' => 'c',
        'Ð' | 'Ď' | 'Đ' => 'D',
        'ð' | 'ď' | 'đ' => 'd',
        'È' | 'É' | 'Ê' | 'Ë' | 'Ē' | 'Ĕ' | 'Ė' | 'Ę' | 'Ě' => 'E',
        'è' | 'é' | 'ê' | 'ë' | 'ē' | 'ĕ' | 'ė' | 'ę' | 'ě' => 'e',
        'Ĝ' | 'Ğ' | 'Ġ' | 'Ģ' => 'G',
        'ĝ' | 'ğ' | 'ġ' | 'ģ' => 'g',
        'Ĥ' | 'Ħ' => 'H',
        'ĥ' | 'ħ' => 'h',
        'Ì' | 'Í' | 'Î' | 'Ï' | 'Ĩ' | 'Ī' | 'Ĭ' | 'Į' | 'İ' => 'I',
        'ì' | 'í' | 'î' | 'ï' | 'ĩ' | 'ī' | 'ĭ' | 'į' | 'ı' => 'i',
        'Ĵ' => 'J',
        'ĵ' => 'j',
        'Ķ' => 'K',
        'ķ' => 'k',
        'Ĺ' | 'Ļ' | 'Ľ' | 'Ŀ' | 'Ł' => 'L',
        'ĺ' | 'ļ' | 'ľ' | 'ŀ' | 'ł' => 'l',
        'Ñ' | 'Ń' | 'Ņ' | 'Ň' => 'N',
        'ñ' | 'ń' | 'ņ' | 'ň' => 'n',
        'Ò' | 'Ó' | 'Ô' | 'Õ' | 'Ö' | 'Ø' | 'Ō' | 'Ŏ' | 'Ő' => 'O',
        'ò' | 'ó' | 'ô' | 'õ' | 'ö' | 'ø' | 'ō' | 'ŏ' | 'ő' => 'o',
        'Ŕ' | 'Ŗ' | 'Ř' => 'R',
        'ŕ' | 'ŗ' | 'ř' => 'r',
        'Ś' | 'Ŝ' | 'Ş' | 'Š' => 'S',
        'ś' | 'ŝ' | 'ş' | 'š' => 's',
        'Ţ' | 'Ť' | 'Ŧ' => 'T',
        'ţ' | 'ť' | 'ŧ' => 't',
        'Ù' | 'Ú' | 'Û' | 'Ü' | 'Ũ' | 'Ū' | 'Ŭ' | 'Ů' | 'Ű' | 'Ų' => 'U',
        'ù' | 'ú' | 'û' | 'ü' | 'ũ' | 'ū' | 'ŭ' | 'ů' | 'ű' | 'ų' => 'u',
        'Ŵ' => 'W',
        'ŵ' => 'w',
        'Ý' | 'Ÿ' | 'Ŷ' => 'Y',
        'ý' | 'ÿ' | 'ŷ' => 'y',
        'Ź' | 'Ż' | 'Ž' => 'Z',
        'ź' | 'ż' | 'ž' => 'z',
        other => other,
    }
}

/// Returns true if `c` is a Unicode combining diacritical mark (U+0300..=U+036F).
#[inline]
pub fn is_combining_mark(c: char) -> bool {
    ('\u{0300}'..='\u{036F}').contains(&c)
}

/// Decomposes common PDF typographic ligatures into their ASCII letter sequences.
#[inline]
pub fn decompose_ligature(c: char) -> Option<&'static str> {
    match c {
        '\u{FB00}' => Some("ff"),
        '\u{FB01}' => Some("fi"),
        '\u{FB02}' => Some("fl"),
        '\u{FB03}' => Some("ffi"),
        '\u{FB04}' => Some("ffl"),
        '\u{FB05}' => Some("st"),
        '\u{FB06}' => Some("st"),
        _ => None,
    }
}

/// Normalizes a string according to `case_sensitive` and `strip_accents`.
/// Returns `(normalized_string, norm_byte_to_orig_byte)` where `norm_byte_to_orig_byte` maps
/// every byte index (plus sentinel end) of `normalized_string` back to the corresponding UTF-8 byte
/// offset in `input`.
pub fn normalize_with_byte_map(
    input: &str,
    case_sensitive: bool,
    strip_accents: bool,
) -> (String, Vec<usize>) {
    let mut out = String::with_capacity(input.len());
    let mut map = Vec::with_capacity(input.len() + 1);

    for (orig_byte, ch) in input.char_indices() {
        if strip_accents && is_combining_mark(ch) {
            continue;
        }
        let base = if strip_accents {
            strip_diacritic_char(ch)
        } else {
            ch
        };
        if case_sensitive {
            let start_len = out.len();
            out.push(base);
            for _ in start_len..out.len() {
                map.push(orig_byte);
            }
        } else {
            for lc in base.to_lowercase() {
                let start_len = out.len();
                out.push(lc);
                for _ in start_len..out.len() {
                    map.push(orig_byte);
                }
            }
        }
    }
    map.push(input.len());
    (out, map)
}

/// Simple string normalization helper for queries.
pub fn normalize_query(query: &str, case_sensitive: bool, strip_accents: bool) -> String {
    normalize_with_byte_map(query, case_sensitive, strip_accents).0
}

#[inline]
pub fn is_word_char(c: char) -> bool {
    c.is_alphanumeric() || c == '_'
}

/// Checks whether a byte range `[start..end)` inside `text` sits on Unicode word boundaries.
pub fn is_whole_word_match(text: &str, start: usize, end: usize) -> bool {
    let left_ok = if start == 0 {
        true
    } else {
        text[..start]
            .chars()
            .next_back()
            .map(|c| !is_word_char(c))
            .unwrap_or(true)
    };
    if !left_ok {
        return false;
    }
    if end >= text.len() {
        true
    } else {
        text[end..]
            .chars()
            .next()
            .map(|c| !is_word_char(c))
            .unwrap_or(true)
    }
}

/// Checks whether a byte range `[start..end)` inside a raw UTF-8/ASCII slice sits on word boundaries.
pub fn is_whole_word_bytes(data: &[u8], start: usize, end: usize) -> bool {
    let left_ok = if start == 0 {
        true
    } else {
        // Walk back to the leading byte of the UTF-8 character immediately preceding `start`
        let mut lo = start - 1;
        while lo > 0 && (start - lo) < 4 && (data[lo] & 0xC0) == 0x80 {
            lo -= 1;
        }
        std::str::from_utf8(&data[lo..start])
            .ok()
            .and_then(|s| s.chars().next_back())
            .map(|c| !is_word_char(c))
            .unwrap_or_else(|| !data[start - 1].is_ascii_alphanumeric() && data[start - 1] != b'_')
    };
    if !left_ok {
        return false;
    }
    if end >= data.len() {
        true
    } else {
        // Determine exact byte length of the UTF-8 character starting at `end`
        let lead = data[end];
        let char_len = if lead < 0x80 {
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
        let hi = (end + char_len).min(data.len());
        std::str::from_utf8(&data[end..hi])
            .ok()
            .and_then(|s| s.chars().next())
            .map(|c| !is_word_char(c))
            .unwrap_or_else(|| !data[end].is_ascii_alphanumeric() && data[end] != b'_')
    }
}
