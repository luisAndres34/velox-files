//! Pure-Rust local Wi-Fi HTTP/1.1 File Server & ISO-18004 QR Code Matrix Generator.
//!
//! Features:
//! - Zero external HTTP server dependencies (built directly on `std::net::TcpListener`)
//! - Strict canonical path containment (blocks `..`, null bytes, and symlink escapes)
//! - Streaming 64 KB downloads with `Range` (`206 Partial Content`) support
//! - Streaming uploads (`POST /upload?dir=...&name=...`) & folder creation (`POST /mkdir`)
//! - Optional PIN protection (cookie / header / query) and Read-Only toggle
//! - Sleek dark responsive Velox Web UI served directly from Rust

use std::fs::{self, File};
use std::io::{self, BufRead, BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

const MAX_UPLOAD_BYTES: u64 = 16 * 1024 * 1024 * 1024; // 16 GiB
const MAX_CONCURRENT_CONNS: usize = 24;

pub struct WifiServerHandle {
    pub port: u16,
    pub root: PathBuf,
    stop: Arc<AtomicBool>,
    requests_served: Arc<AtomicU64>,
    bytes_sent: Arc<AtomicU64>,
    bytes_received: Arc<AtomicU64>,
}

impl WifiServerHandle {
    pub fn stop(&self) {
        self.stop.store(true, Ordering::Release);
        // Poke listener on localhost so accept loop exits promptly
        let _ = TcpStream::connect_timeout(
            &SocketAddr::from(([127, 0, 0, 1], self.port)),
            Duration::from_millis(120),
        );
    }

    pub fn stats(&self) -> (u64, u64, u64, bool) {
        (
            self.requests_served.load(Ordering::Relaxed),
            self.bytes_sent.load(Ordering::Relaxed),
            self.bytes_received.load(Ordering::Relaxed),
            !self.stop.load(Ordering::Acquire),
        )
    }
}

impl Drop for WifiServerHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

struct ServerConfig {
    canon_root: PathBuf,
    read_only: bool,
    pin: String,
    stop: Arc<AtomicBool>,
    requests_served: Arc<AtomicU64>,
    bytes_sent: Arc<AtomicU64>,
    bytes_received: Arc<AtomicU64>,
    active_conns: Arc<AtomicUsize>,
}

struct ConnGuard(Arc<AtomicUsize>);
impl Drop for ConnGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

/// Generates an ISO/IEC 18004 QR Code matrix for `content`.
/// Returns `(width, modules)` where each module byte is `1` (dark) or `0` (light).
pub fn generate_qr_matrix(content: &str) -> Option<(u32, Vec<u8>)> {
    use qrcode::{Color, QrCode};
    let code = QrCode::new(content.as_bytes()).ok()?;
    let w = code.width();
    let colors = code.to_colors();
    let bytes: Vec<u8> = colors
        .into_iter()
        .map(|c| if c == Color::Dark { 1u8 } else { 0u8 })
        .collect();
    Some((w as u32, bytes))
}

/// Starts a lightweight local HTTP/1.1 file server sharing `root_path` on Wi-Fi LAN.
pub fn start_wifi_server(
    root_path: &str,
    preferred_port: u16,
    read_only: bool,
    pin: &str,
) -> io::Result<WifiServerHandle> {
    let canon_root = fs::canonicalize(root_path)?;
    if !canon_root.is_dir() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Root path is not a directory",
        ));
    }

    let base_port = if preferred_port == 0 { 8080 } else { preferred_port };
    let mut listener_opt: Option<(TcpListener, u16)> = None;
    for offset in 0..25u16 {
        let candidate = base_port.saturating_add(offset);
        if let Ok(l) = TcpListener::bind(("0.0.0.0", candidate)) {
            listener_opt = Some((l, candidate));
            break;
        }
    }
    let (listener, actual_port) = match listener_opt {
        Some(v) => v,
        None => {
            let l = TcpListener::bind(("0.0.0.0", 0))?;
            let p = l.local_addr()?.port();
            (l, p)
        }
    };
    listener.set_nonblocking(true)?;

    let stop = Arc::new(AtomicBool::new(false));
    let requests_served = Arc::new(AtomicU64::new(0));
    let bytes_sent = Arc::new(AtomicU64::new(0));
    let bytes_received = Arc::new(AtomicU64::new(0));

    let cfg = Arc::new(ServerConfig {
        canon_root: canon_root.clone(),
        read_only,
        pin: pin.trim().to_string(),
        stop: Arc::clone(&stop),
        requests_served: Arc::clone(&requests_served),
        bytes_sent: Arc::clone(&bytes_sent),
        bytes_received: Arc::clone(&bytes_received),
        active_conns: Arc::new(AtomicUsize::new(0)),
    });

    thread::Builder::new()
        .name("velox-wifi-http".to_string())
        .spawn(move || {
            while !cfg.stop.load(Ordering::Acquire) {
                match listener.accept() {
                    Ok((mut stream, _addr)) => {
                        if cfg.stop.load(Ordering::Acquire) {
                            break;
                        }
                        if cfg.active_conns.load(Ordering::Acquire) >= MAX_CONCURRENT_CONNS {
                            let _ = send_simple_response(
                                &mut stream,
                                "503 Service Unavailable",
                                "text/plain",
                                "",
                                b"Too many concurrent connections",
                            );
                            continue;
                        }
                        cfg.active_conns.fetch_add(1, Ordering::AcqRel);
                        let c = Arc::clone(&cfg);
                        if thread::Builder::new()
                            .name("velox-wifi-conn".to_string())
                            .spawn(move || {
                                let _guard = ConnGuard(Arc::clone(&c.active_conns));
                                let _ = handle_connection(stream, &c);
                            })
                            .is_err()
                        {
                            cfg.active_conns.fetch_sub(1, Ordering::AcqRel);
                        }
                    }
                    Err(ref e) if e.kind() == io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(45));
                    }
                    Err(_) => {
                        thread::sleep(Duration::from_millis(100));
                    }
                }
            }
        })?;

    Ok(WifiServerHandle {
        port: actual_port,
        root: canon_root,
        stop,
        requests_served,
        bytes_sent,
        bytes_received,
    })
}

fn percent_decode_impl(s: &str, plus_as_space: bool) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let h1 = (bytes[i + 1] as char).to_digit(16);
            let h2 = (bytes[i + 2] as char).to_digit(16);
            if let (Some(a), Some(b)) = (h1, h2) {
                out.push(((a << 4) | b) as u8);
                i += 3;
                continue;
            }
        } else if plus_as_space && bytes[i] == b'+' {
            out.push(b' ');
            i += 1;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Decodes percent-encoded URL path segments WITHOUT turning `+` into space (`C++.pdf` stays intact).
fn percent_decode_path(s: &str) -> String {
    percent_decode_impl(s, false)
}

/// Decodes query string parameters (where `+` represents space).
fn percent_decode_query(s: &str) -> String {
    percent_decode_impl(s, true)
}

fn percent_encode_path(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 16);
    for &b in s.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' | b'/' => {
                out.push(b as char);
            }
            _ => {
                use std::fmt::Write;
                let _ = write!(&mut out, "%{b:02X}");
            }
        }
    }
    out
}

fn html_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(c),
        }
    }
    out
}

fn sanitize_single_name(raw: &str) -> Option<String> {
    let clean = raw.replace(['/', '\\', '\0'], "").trim().to_string();
    if clean.is_empty() || clean == "." || clean == ".." {
        None
    } else {
        Some(clean)
    }
}

fn resolve_safe_decoded_path(canon_root: &Path, decoded: &str) -> Result<PathBuf, &'static str> {
    if decoded.contains('\0') {
        return Err("Null byte rejected");
    }
    let trimmed = decoded.trim_start_matches('/');
    let mut rel = PathBuf::new();
    for comp in Path::new(trimmed).components() {
        match comp {
            Component::Normal(p) => rel.push(p),
            Component::CurDir => {}
            _ => return Err("Path traversal rejected"),
        }
    }
    let joined = canon_root.join(&rel);
    let canon = fs::canonicalize(&joined).map_err(|_| "Not found")?;
    if !canon.starts_with(canon_root) {
        return Err("Escape outside shared root rejected");
    }
    Ok(canon)
}

fn resolve_safe_path(canon_root: &Path, rel_raw: &str) -> Result<PathBuf, &'static str> {
    let decoded = percent_decode_path(rel_raw);
    resolve_safe_decoded_path(canon_root, &decoded)
}

fn parse_query_param(query: &str, key: &str) -> Option<String> {
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == key {
                return Some(percent_decode_query(v));
            }
        }
    }
    None
}

fn parse_query_path_param(query: &str, key: &str) -> Option<String> {
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == key {
                return Some(percent_decode_path(v));
            }
        }
    }
    None
}

fn guess_mime(path: &Path) -> &'static str {
    let ext = path
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    match ext.as_str() {
        "html" | "htm" => "text/html; charset=utf-8",
        "css" => "text/css; charset=utf-8",
        "js" => "application/javascript; charset=utf-8",
        "json" => "application/json; charset=utf-8",
        "txt" | "md" | "log" | "rs" | "kt" | "java" | "py" | "xml" | "yaml" | "yml" | "toml" => {
            "text/plain; charset=utf-8"
        }
        "pdf" => "application/pdf",
        "jpg" | "jpeg" => "image/jpeg",
        "png" => "image/png",
        "webp" => "image/webp",
        "gif" => "image/gif",
        "svg" => "image/svg+xml",
        "mp4" | "m4v" => "video/mp4",
        "webm" => "video/webm",
        "mkv" => "video/x-matroska",
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "ogg" => "audio/ogg",
        "flac" => "audio/flac",
        "zip" => "application/zip",
        "7z" => "application/x-7z-compressed",
        "apk" => "application/vnd.android.package-archive",
        _ => "application/octet-stream",
    }
}

fn format_bytes(b: u64) -> String {
    if b < 1024 {
        format!("{b} B")
    } else if b < 1024 * 1024 {
        format!("{:.1} KB", b as f64 / 1024.0)
    } else if b < 1024 * 1024 * 1024 {
        format!("{:.2} MB", b as f64 / (1024.0 * 1024.0))
    } else {
        format!("{:.2} GB", b as f64 / (1024.0 * 1024.0 * 1024.0))
    }
}

fn send_simple_response(
    stream: &mut TcpStream,
    status: &str,
    content_type: &str,
    extra_headers: &str,
    body: &[u8],
) -> io::Result<()> {
    let header = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n{extra_headers}\r\n",
        body.len()
    );
    stream.write_all(header.as_bytes())?;
    stream.write_all(body)?;
    stream.flush()
}

fn check_pin_auth(pin: &str, query: &str, cookie_hdr: &str, pin_hdr: &str) -> bool {
    if pin.is_empty() {
        return true;
    }
    if pin_hdr.trim() == pin {
        return true;
    }
    if parse_query_param(query, "pin").as_deref() == Some(pin) {
        return true;
    }
    for part in cookie_hdr.split(';') {
        let trimmed = part.trim();
        if let Some(val) = trimmed.strip_prefix("velox_pin=") {
            if val == pin {
                return true;
            }
        }
    }
    false
}

fn render_pin_page(wrong: bool) -> String {
    let err_html = if wrong {
        "<p style='color:#f85149;margin:0 0 12px'>PIN incorrecto</p>"
    } else {
        ""
    };
    format!(
        "<!doctype html><html lang='es'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>VeloxFiles Wi-Fi</title>\
        <style>body{{margin:0;background:#0d1117;color:#f0f6fc;font-family:system-ui,-apple-system,sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center}}\
        .card{{background:#161b22;border:1px solid #30363d;border-radius:18px;padding:28px;width:min(340px,88vw);text-align:center}}\
        input{{width:100%;box-sizing:border-box;padding:12px;border-radius:12px;border:1px solid #364150;background:#0d1117;color:#fff;font-size:18px;text-align:center;letter-spacing:4px;margin:12px 0}}\
        button{{width:100%;padding:12px;border:0;border-radius:12px;background:#38bdf8;color:#04131d;font-weight:700;font-size:15px;cursor:pointer}}</style></head>\
        <body><div class='card'><h2 style='margin:0 0 8px'>VeloxFiles Wi-Fi</h2><p style='color:#8b949e;margin:0 0 14px'>Introduce el PIN mostrado en el teléfono</p>{err_html}\
        <form method='GET' action='/auth'><input name='pin' type='password' autofocus placeholder='PIN'><button type='submit'>Conectar</button></form></div></body></html>"
    )
}

fn render_directory_html(dir: &Path, rel_dir: &str, read_only: bool) -> io::Result<String> {
    let mut dirs: Vec<String> = Vec::new();
    let mut files: Vec<(String, u64)> = Vec::new();
    for item in fs::read_dir(dir)?.flatten() {
        let name = item.file_name().to_string_lossy().into_owned();
        if name.starts_with('.') {
            continue;
        }
        let Ok(meta) = item.metadata() else { continue };
        if meta.is_dir() {
            dirs.push(name);
        } else if meta.is_file() {
            files.push((name, meta.len()));
        }
    }
    dirs.sort_by(|a, b| a.to_lowercase().cmp(&b.to_lowercase()));
    files.sort_by(|a, b| a.0.to_lowercase().cmp(&b.0.to_lowercase()));

    let mut crumbs = String::from("<a href='/'>Inicio</a>");
    let mut acc = String::new();
    for seg in rel_dir.split('/').filter(|s| !s.is_empty()) {
        if !acc.is_empty() {
            acc.push('/');
        }
        acc.push_str(seg);
        crumbs.push_str(&format!(
            " / <a href='/browse/{}'>{}</a>",
            percent_encode_path(&acc),
            html_escape(seg)
        ));
    }

    let mut rows = String::new();
    if !rel_dir.is_empty() {
        let parent_rel = rel_dir.rsplit_once('/').map(|(p, _)| p).unwrap_or("");
        let back_href = if parent_rel.is_empty() {
            "/".to_string()
        } else {
            format!("/browse/{}", percent_encode_path(parent_rel))
        };
        rows.push_str(&format!(
            "<tr><td><a class='row' href='{back_href}'>⬅ .. (Subir)</a></td><td class='sz'></td><td></td></tr>"
        ));
    }
    for d in &dirs {
        let child_rel = if rel_dir.is_empty() {
            d.clone()
        } else {
            format!("{rel_dir}/{d}")
        };
        rows.push_str(&format!(
            "<tr><td><a class='row' href='/browse/{}'>📁 {}</a></td><td class='sz'>Carpeta</td><td></td></tr>",
            percent_encode_path(&child_rel),
            html_escape(d)
        ));
    }
    for (f, sz) in &files {
        let child_rel = if rel_dir.is_empty() {
            f.clone()
        } else {
            format!("{rel_dir}/{f}")
        };
        let enc = percent_encode_path(&child_rel);
        rows.push_str(&format!(
            "<tr><td><a class='row' href='/dl/{enc}'>📄 {}</a></td><td class='sz'>{}</td><td class='act'><a class='btn' href='/dl/{enc}?download=1'>Descargar</a></td></tr>",
            html_escape(f),
            format_bytes(*sz)
        ));
    }

    let upload_panel = if read_only {
        "<div class='badge'>Modo solo lectura</div>".to_string()
    } else {
        let enc_dir = percent_encode_path(rel_dir);
        format!(
            "<div class='tools'>\
            <label class='btn primary'>Subir archivos<input id='up' type='file' multiple style='display:none' onchange='uploadFiles(this.files)'></label>\
            <button class='btn' onclick='makeFolder()'>Nueva carpeta</button>\
            <span id='status' class='st'></span>\
            </div>\
            <script>\
            const curDir='{enc_dir}';\
            async function uploadFiles(files){{\
              const st=document.getElementById('status');\
              for(let i=0;i<files.length;i++){{\
                const f=files[i];\
                st.textContent='Subiendo '+(i+1)+'/'+files.length+': '+f.name+'...';\
                const res=await fetch('/upload?dir='+curDir+'&name='+encodeURIComponent(f.name),{{method:'POST',body:f}});\
                if(!res.ok){{st.textContent='Error subiendo '+f.name;return;}}\
              }}\
              st.textContent='Listo';location.reload();\
            }}\
            async function makeFolder(){{\
              const n=prompt('Nombre de la nueva carpeta:');\
              if(!n)return;\
              const res=await fetch('/mkdir?dir='+curDir+'&name='+encodeURIComponent(n),{{method:'POST'}});\
              if(res.ok)location.reload(); else alert('No se pudo crear la carpeta');\
            }}\
            </script>"
        )
    };

    Ok(format!(
        "<!doctype html><html lang='es'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>\
        <title>VeloxFiles Wi-Fi</title>\
        <style>\
        body{{margin:0;background:#0d1117;color:#f0f6fc;font-family:system-ui,-apple-system,sans-serif;padding:18px}}\
        .wrap{{max-width:960px;margin:0 auto}}\
        .top{{display:flex;flex-wrap:wrap;gap:12px;align-items:center;justify-content:space-between;background:#161b22;border:1px solid #30363d;border-radius:18px;padding:16px 20px;margin-bottom:14px}}\
        .crumbs{{color:#8b949e;font-size:14px}} .crumbs a{{color:#38bdf8;text-decoration:none;font-weight:600}}\
        .tools{{display:flex;flex-wrap:wrap;gap:10px;align-items:center;margin-bottom:14px}}\
        .btn{{display:inline-block;padding:8px 14px;border-radius:12px;background:#1f2630;border:1px solid #364150;color:#f0f6fc;text-decoration:none;font-size:13px;font-weight:600;cursor:pointer}}\
        .btn.primary{{background:#38bdf8;color:#04131d;border-color:transparent}}\
        .badge{{display:inline-block;padding:6px 12px;border-radius:10px;background:#1f2630;color:#8b949e;font-size:12px;margin-bottom:12px}}\
        .st{{color:#38bdf8;font-size:13px}}\
        table{{width:100%;border-collapse:collapse;background:#161b22;border:1px solid #30363d;border-radius:16px;overflow:hidden}}\
        td{{padding:12px 16px;border-bottom:1px solid #21262d}} tr:last-child td{{border-bottom:0}}\
        a.row{{color:#f0f6fc;text-decoration:none;font-weight:500;display:block}} a.row:hover{{color:#38bdf8}}\
        .sz{{color:#8b949e;font-size:13px;white-space:nowrap;text-align:right}} .act{{text-align:right;white-space:nowrap}}\
        </style></head><body><div class='wrap'>\
        <div class='top'><div><strong style='font-size:18px'>VeloxFiles Wi-Fi</strong><div class='crumbs'>{crumbs}</div></div>\
        <div style='color:#8b949e;font-size:13px'>{} carpetas • {} archivos</div></div>\
        {upload_panel}\
        <table>{rows}</table></div></body></html>",
        dirs.len(),
        files.len()
    ))
}

fn handle_connection(stream: TcpStream, cfg: &ServerConfig) -> io::Result<()> {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(60)));

    let mut reader = BufReader::with_capacity(16 * 1024, stream.try_clone()?);
    const MAX_HTTP_LINE_BYTES: u64 = 8 * 1024;
    let mut req_line = String::new();
    let req_read = (&mut reader).take(MAX_HTTP_LINE_BYTES + 1).read_line(&mut req_line)?;
    if req_read == 0 {
        return Ok(());
    }
    if req_read as u64 > MAX_HTTP_LINE_BYTES {
        let mut out = stream;
        return send_simple_response(&mut out, "414 URI Too Long", "text/plain", "", b"Request line too long");
    }
    let mut parts = req_line.trim().split_whitespace();
    let method = parts.next().unwrap_or("");
    let raw_target = parts.next().unwrap_or("/");

    let mut content_length: Option<u64> = None;
    let mut range_hdr = String::new();
    let mut cookie_hdr = String::new();
    let mut pin_hdr = String::new();

    let mut line = String::new();
    for _ in 0..64 {
        line.clear();
        let n = (&mut reader).take(MAX_HTTP_LINE_BYTES + 1).read_line(&mut line)?;
        if n == 0 {
            break;
        }
        if n as u64 > MAX_HTTP_LINE_BYTES {
            let mut out = stream;
            return send_simple_response(&mut out, "431 Request Header Fields Too Large", "text/plain", "", b"Header too large");
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            let kl = k.trim().to_ascii_lowercase();
            let val = v.trim();
            match kl.as_str() {
                "content-length" => content_length = val.parse::<u64>().ok(),
                "range" => range_hdr = val.to_string(),
                "cookie" => cookie_hdr = val.to_string(),
                "x-velox-pin" => pin_hdr = val.to_string(),
                _ => {}
            }
        }
    }

    let mut out = stream;
    cfg.requests_served.fetch_add(1, Ordering::Relaxed);

    let (path_part, query_part) = raw_target.split_once('?').unwrap_or((raw_target, ""));

    // PIN authentication route
    if path_part == "/auth" {
        if let Some(p) = parse_query_param(query_part, "pin") {
            if p == cfg.pin {
                let extra = format!("Set-Cookie: velox_pin={}; Path=/; HttpOnly\r\nLocation: /\r\n", cfg.pin);
                return send_simple_response(&mut out, "302 Found", "text/plain", &extra, b"OK");
            }
        }
        let html = render_pin_page(true);
        return send_simple_response(&mut out, "401 Unauthorized", "text/html; charset=utf-8", "", html.as_bytes());
    }

    if !check_pin_auth(&cfg.pin, query_part, &cookie_hdr, &pin_hdr) {
        let html = render_pin_page(false);
        return send_simple_response(&mut out, "401 Unauthorized", "text/html; charset=utf-8", "", html.as_bytes());
    }

    match method {
        "GET" | "HEAD" => {
            if path_part == "/" || path_part == "/browse" || path_part == "/browse/" {
                let html = render_directory_html(&cfg.canon_root, "", cfg.read_only)?;
                let body = if method == "HEAD" { &[][..] } else { html.as_bytes() };
                cfg.bytes_sent.fetch_add(body.len() as u64, Ordering::Relaxed);
                return send_simple_response(&mut out, "200 OK", "text/html; charset=utf-8", "", body);
            }
            if let Some(rel) = path_part.strip_prefix("/browse/") {
                let decoded_rel = percent_decode_path(rel);
                match resolve_safe_decoded_path(&cfg.canon_root, &decoded_rel) {
                    Ok(dir) if dir.is_dir() => {
                        let clean_rel = decoded_rel.trim_matches('/');
                        let html = render_directory_html(&dir, clean_rel, cfg.read_only)?;
                        let body = if method == "HEAD" { &[][..] } else { html.as_bytes() };
                        cfg.bytes_sent.fetch_add(body.len() as u64, Ordering::Relaxed);
                        return send_simple_response(&mut out, "200 OK", "text/html; charset=utf-8", "", body);
                    }
                    Ok(_) => {
                        return send_simple_response(&mut out, "400 Bad Request", "text/plain", "", b"Not a directory");
                    }
                    Err(msg) => {
                        let status = if msg == "Not found" { "404 Not Found" } else { "403 Forbidden" };
                        return send_simple_response(&mut out, status, "text/plain", "", msg.as_bytes());
                    }
                }
            }
            if let Some(rel) = path_part.strip_prefix("/dl/") {
                let target = match resolve_safe_path(&cfg.canon_root, rel) {
                    Ok(p) if p.is_file() => p,
                    Ok(_) => return send_simple_response(&mut out, "400 Bad Request", "text/plain", "", b"Not a file"),
                    Err(msg) => {
                        let status = if msg == "Not found" { "404 Not Found" } else { "403 Forbidden" };
                        return send_simple_response(&mut out, status, "text/plain", "", msg.as_bytes());
                    }
                };
                let mut f = File::open(&target)?;
                let total_len = f.metadata()?.len();
                let mime = guess_mime(&target);
                let force_dl = parse_query_param(query_part, "download").as_deref() == Some("1");
                let fname = target.file_name().and_then(|s| s.to_str()).unwrap_or("file");
                let disp = if force_dl {
                    format!("Content-Disposition: attachment; filename=\"{}\"\r\n", fname.replace('"', "_"))
                } else {
                    String::new()
                };

                // Optional HTTP Range support (`Range: bytes=start-end`)
                let mut start = 0u64;
                let mut end = total_len.saturating_sub(1);
                let mut partial = false;
                if let Some(spec) = range_hdr.strip_prefix("bytes=") {
                    if let Some((s_str, e_str)) = spec.split_once('-') {
                        if let Ok(s) = s_str.trim().parse::<u64>() {
                            if s < total_len {
                                start = s;
                                if let Ok(e) = e_str.trim().parse::<u64>() {
                                    end = e.min(total_len.saturating_sub(1));
                                }
                                if end >= start {
                                    partial = true;
                                }
                            }
                        }
                    }
                }

                let send_len = if total_len == 0 { 0 } else { end - start + 1 };
                let header = if partial {
                    format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Type: {mime}\r\nContent-Length: {send_len}\r\nContent-Range: bytes {start}-{end}/{total_len}\r\nAccept-Ranges: bytes\r\n{disp}Connection: close\r\n\r\n"
                    )
                } else {
                    format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: {mime}\r\nContent-Length: {send_len}\r\nAccept-Ranges: bytes\r\n{disp}Connection: close\r\n\r\n"
                    )
                };
                out.write_all(header.as_bytes())?;
                if method == "HEAD" || send_len == 0 {
                    return out.flush();
                }
                if start > 0 {
                    f.seek(SeekFrom::Start(start))?;
                }
                let mut buf = vec![0u8; 64 * 1024];
                let mut rem = send_len;
                while rem > 0 {
                    if cfg.stop.load(Ordering::Acquire) {
                        break;
                    }
                    let want = (rem as usize).min(buf.len());
                    let n = f.read(&mut buf[..want])?;
                    if n == 0 {
                        break;
                    }
                    out.write_all(&buf[..n])?;
                    rem -= n as u64;
                    cfg.bytes_sent.fetch_add(n as u64, Ordering::Relaxed);
                }
                return out.flush();
            }
            send_simple_response(&mut out, "404 Not Found", "text/plain", "", b"Not Found")
        }
        "POST" => {
            if cfg.read_only {
                return send_simple_response(&mut out, "403 Forbidden", "text/plain", "", b"Read-only mode");
            }
            if path_part == "/mkdir" {
                let dir_rel = parse_query_path_param(query_part, "dir").unwrap_or_default();
                let Some(folder_name) = parse_query_path_param(query_part, "name").and_then(|n| sanitize_single_name(&n)) else {
                    return send_simple_response(&mut out, "400 Bad Request", "text/plain", "", b"Invalid folder name");
                };
                let parent = match resolve_safe_decoded_path(&cfg.canon_root, &dir_rel) {
                    Ok(p) if p.is_dir() => p,
                    _ => return send_simple_response(&mut out, "403 Forbidden", "text/plain", "", b"Invalid parent"),
                };
                let target = parent.join(&folder_name);
                if !target.starts_with(&cfg.canon_root) {
                    return send_simple_response(&mut out, "403 Forbidden", "text/plain", "", b"Forbidden");
                }
                fs::create_dir_all(&target)?;
                return send_simple_response(&mut out, "200 OK", "text/plain", "", b"Created");
            }
            if path_part == "/upload" {
                let Some(upload_len) = content_length else {
                    return send_simple_response(
                        &mut out,
                        "411 Length Required",
                        "text/plain",
                        "",
                        b"Content-Length header is required",
                    );
                };
                if upload_len > MAX_UPLOAD_BYTES {
                    return send_simple_response(&mut out, "413 Payload Too Large", "text/plain", "", b"Too large");
                }
                let dir_rel = parse_query_path_param(query_part, "dir").unwrap_or_default();
                let Some(file_name) = parse_query_path_param(query_part, "name").and_then(|n| sanitize_single_name(&n)) else {
                    return send_simple_response(&mut out, "400 Bad Request", "text/plain", "", b"Invalid file name");
                };
                let parent = match resolve_safe_decoded_path(&cfg.canon_root, &dir_rel) {
                    Ok(p) if p.is_dir() => p,
                    _ => return send_simple_response(&mut out, "403 Forbidden", "text/plain", "", b"Invalid parent"),
                };
                let target = crate::fs_ops::resolve_conflict_path(&parent.join(&file_name), 1)
                    .unwrap_or_else(|| parent.join(&file_name));
                if !target.starts_with(&cfg.canon_root) {
                    return send_simple_response(&mut out, "403 Forbidden", "text/plain", "", b"Forbidden");
                }
                let upload_ok: io::Result<bool> = (|| {
                    let mut f = BufWriter::with_capacity(64 * 1024, File::create(&target)?);
                    let mut buf = vec![0u8; 64 * 1024];
                    let mut rem = upload_len;
                    while rem > 0 {
                        if cfg.stop.load(Ordering::Acquire) {
                            return Ok(false);
                        }
                        let want = (rem as usize).min(buf.len());
                        let n = reader.read(&mut buf[..want])?;
                        if n == 0 {
                            return Ok(false);
                        }
                        f.write_all(&buf[..n])?;
                        rem -= n as u64;
                        cfg.bytes_received.fetch_add(n as u64, Ordering::Relaxed);
                    }
                    f.flush()?;
                    Ok(true)
                })();
                match upload_ok {
                    Ok(true) => return send_simple_response(&mut out, "200 OK", "text/plain", "", b"Uploaded"),
                    _ => {
                        let _ = fs::remove_file(&target);
                        return send_simple_response(&mut out, "400 Bad Request", "text/plain", "", b"Upload incomplete");
                    }
                }
            }
            send_simple_response(&mut out, "404 Not Found", "text/plain", "", b"Not Found")
        }
        _ => send_simple_response(&mut out, "405 Method Not Allowed", "text/plain", "", b"Method Not Allowed"),
    }
}
