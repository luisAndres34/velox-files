//! Excel `numFmt` evaluator supporting 1900 (with Lotus 1-2-3 leap bug) & 1904 date epochs,
//! percentages, currency, thousands separators, and scientific notation.

/// Formats a numeric Excel serial date/time into `YYYY-MM-DD` / `HH:MM:SS` respecting `is_1904`.
pub fn format_excel_serial_date(serial: f64, is_1904: bool, has_date: bool, has_time: bool) -> String {
    if !serial.is_finite() {
        return String::new();
    }
    let mut whole_days = serial.floor() as i64;
    let frac = (serial - serial.floor()).clamp(0.0, 0.999999);
    let mut total_secs = (frac * 86_400.0).round() as i64;
    if total_secs >= 86_400 {
        total_secs -= 86_400;
        whole_days += 1;
    }
    let hh = total_secs / 3600;
    let mm = (total_secs % 3600) / 60;
    let ss = total_secs % 60;

    let date_part = if has_date {
        // Convert Excel serial day to Unix epoch days (1970-01-01 = 0)
        // 1900 epoch: serial 1 = 1900-01-01, serial 60 = fictitious 1900-02-29, serial 25569 = 1970-01-01
        // 1904 epoch: serial 0 = 1904-01-01, serial 24107 = 1970-01-01
        let unix_days = if is_1904 {
            whole_days - 24_107
        } else if whole_days <= 60 {
            whole_days - 25_568
        } else {
            whole_days - 25_569
        };
        let (y, m, d) = civil_from_days(unix_days);
        format!("{y:04}-{m:02}-{d:02}")
    } else {
        String::new()
    };

    let time_part = if has_time {
        if ss > 0 {
            format!("{hh:02}:{mm:02}:{ss:02}")
        } else {
            format!("{hh:02}:{mm:02}")
        }
    } else {
        String::new()
    };

    match (has_date, has_time) {
        (true, true) => format!("{date_part} {time_part}"),
        (true, false) => date_part,
        (false, true) => time_part,
        (false, false) => format_general_float(serial),
    }
}

/// Howard Hinnant's O(1) civil calendar conversion from days since 1970-01-01.
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = y + if m <= 2 { 1 } else { 0 };
    (y, m as u32, d as u32)
}

/// Formats a floating-point cell value cleanly using an optional Excel `numFmt` code string.
pub fn format_number_with_fmt(val: f64, fmt_code: Option<&str>, is_1904: bool) -> String {
    let Some(raw_fmt) = fmt_code else {
        return format_general_float(val);
    };
    let trimmed = raw_fmt.trim();
    if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("general") || trimmed == "@" {
        return format_general_float(val);
    }

    // Select positive / negative / zero section separated by `;`
    let sections: Vec<&str> = trimmed.split(';').collect();
    let section = if val < 0.0 && sections.len() >= 2 {
        sections[1]
    } else if val == 0.0 && sections.len() >= 3 {
        sections[2]
    } else {
        sections[0]
    };
    let use_abs = val < 0.0 && sections.len() >= 2;
    let clean = strip_bracket_tokens(section);
    let lower = clean.to_ascii_lowercase();

    // Date / Time detection
    let has_date = lower.contains("yy") || lower.contains("dd")
        || (lower.contains('m') && !lower.contains('h') && !lower.contains('s') && (lower.contains('/') || lower.contains('-')));
    let has_time = lower.contains('h') || lower.contains(":mm") || lower.contains("ss") || lower.contains("am/pm");
    if has_date || has_time {
        return format_excel_serial_date(val, is_1904, has_date, has_time);
    }

    // Scientific notation
    if lower.contains("e+") || lower.contains("e-") {
        let dec = count_decimals(&clean).min(8);
        return format!("{val:.dec$E}");
    }

    // Percentage
    if clean.contains('%') {
        let dec = count_decimals(&clean).min(6);
        let pct = (if use_abs { val.abs() } else { val }) * 100.0;
        return format!("{pct:.dec$}%");
    }

    // Currency symbol extraction
    let currency = extract_currency_symbol(section);
    let use_thousands = clean.contains(',');
    let dec = count_decimals(&clean).min(8);
    let num = if use_abs { val.abs() } else { val };

    let formatted_num = if use_thousands {
        format_with_thousands(num, dec)
    } else if dec > 0 || clean.contains('0') {
        format!("{num:.dec$}")
    } else {
        format_general_float(num)
    };

    let neg_parens = val < 0.0 && section.contains('(') && section.contains(')');
    let mut out = if let Some(sym) = currency {
        if formatted_num.starts_with('-') {
            format!("-{sym}{}", &formatted_num[1..])
        } else {
            format!("{sym}{formatted_num}")
        }
    } else {
        formatted_num
    };
    if neg_parens {
        out = format!("({out})");
    }
    out
}

pub fn format_general_float(v: f64) -> String {
    if !v.is_finite() {
        return String::new();
    }
    if v.fract() == 0.0 && v.abs() < 1e15 {
        format!("{}", v as i64)
    } else {
        let s = format!("{v:.10}");
        let trimmed = s.trim_end_matches('0').trim_end_matches('.');
        if trimmed == "-0" {
            "0".to_string()
        } else {
            trimmed.to_string()
        }
    }
}

fn strip_bracket_tokens(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut in_bracket = false;
    let mut in_quote = false;
    for ch in s.chars() {
        if ch == '"' {
            in_quote = !in_quote;
            continue;
        }
        if in_quote {
            continue;
        }
        if ch == '[' {
            in_bracket = true;
            continue;
        }
        if ch == ']' {
            in_bracket = false;
            continue;
        }
        if !in_bracket {
            out.push(ch);
        }
    }
    out
}

fn extract_currency_symbol(section: &str) -> Option<&'static str> {
    if section.contains('$') {
        Some("$")
    } else if section.contains('€') {
        Some("€")
    } else if section.contains('£') {
        Some("£")
    } else if section.contains('¥') {
        Some("¥")
    } else {
        None
    }
}

fn count_decimals(clean: &str) -> usize {
    let Some(dot) = clean.find('.') else {
        return 0;
    };
    clean[dot + 1..]
        .chars()
        .take_while(|&c| c == '0' || c == '#' || c == '?')
        .count()
}

fn format_with_thousands(val: f64, decimals: usize) -> String {
    let neg = val < 0.0;
    let raw = format!("{:.decimals$}", val.abs());
    let (int_part, frac_part) = match raw.find('.') {
        Some(dot) => (&raw[..dot], Some(&raw[dot..])),
        None => (raw.as_str(), None),
    };
    let mut grouped = String::with_capacity(int_part.len() + int_part.len() / 3 + 2);
    if neg {
        grouped.push('-');
    }
    let bytes = int_part.as_bytes();
    for (i, &b) in bytes.iter().enumerate() {
        if i > 0 && (bytes.len() - i) % 3 == 0 {
            grouped.push(',');
        }
        grouped.push(b as char);
    }
    if let Some(frac) = frac_part {
        grouped.push_str(frac);
    }
    grouped
}
