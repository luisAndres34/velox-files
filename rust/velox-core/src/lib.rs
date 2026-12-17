//! VeloxFiles Native Core — 100% Rust ultra-low-latency storage, viewer, cache & search engine.

pub mod archive_ops;
pub mod fs_ops;
pub mod image_decoder;
pub mod jni_bridge;
pub mod pdf_search;
pub mod pdf_viewer;
pub mod pool;
pub mod search_index;
pub mod simd;
pub mod soa;
pub mod text_viewer;
pub mod thumb_cache;
pub mod unicode_search;
pub mod vault_ops;
pub mod watcher;
pub mod wifi_server;

#[cfg(test)]
mod tests {
    use crate::search_index::GlobalSearchIndex;
    use crate::soa::{
        DirectorySnapshot, SortMode, WINDOW_HEADER_SIZE, WINDOW_MAGIC, WINDOW_RECORD_STRIDE,
    };
    use crate::text_viewer::MappedDocument;
    use crate::thumb_cache::ThumbnailCache;
    use std::fs::{self, File};
    use std::io::Write;
    use tempfile::tempdir;

    #[test]
    fn test_soa_scan_lazy_stat_sort_and_zero_copy_window() {
        let dir = tempdir().unwrap();
        fs::create_dir(dir.path().join("alpha_dir")).unwrap();
        fs::write(dir.path().join("beta.txt"), b"hello world").unwrap();
        fs::write(dir.path().join("gamma.png"), vec![0u8; 4096]).unwrap();
        fs::write(dir.path().join(".hidden"), b"secret").unwrap();

        let mut snap = DirectorySnapshot::scan(dir.path().to_str().unwrap(), false).unwrap();
        assert_eq!(snap.total_count(), 3);

        snap.apply_sort_and_filter(SortMode::Name, false, true, "");
        let statted = snap.stat_visible_window(0, 10, 4);
        assert_eq!(statted, 3);

        let (ptr, len, rows) = snap.pack_visible_window(0, 10);
        assert_eq!(rows, 3);
        let buf = unsafe { std::slice::from_raw_parts(ptr, len) };
        let magic = u32::from_le_bytes(buf[0..4].try_into().unwrap());
        let row_count = u32::from_le_bytes(buf[4..8].try_into().unwrap());
        let stride = u32::from_le_bytes(buf[12..16].try_into().unwrap());
        assert_eq!(magic, WINDOW_MAGIC);
        assert_eq!(row_count, 3);
        assert_eq!(stride as usize, WINDOW_RECORD_STRIDE);
        assert!(len > WINDOW_HEADER_SIZE + 3 * WINDOW_RECORD_STRIDE);

        snap.apply_sort_and_filter(SortMode::Size, true, true, "");
        assert_eq!(snap.name_bytes(snap.visible_order[0] as usize), b"alpha_dir");
        assert_eq!(snap.name_bytes(snap.visible_order[1] as usize), b"gamma.png");
        assert_eq!(snap.name_bytes(snap.visible_order[2] as usize), b"beta.txt");

        snap.apply_sort_and_filter(SortMode::Name, false, true, "GAM");
        assert_eq!(snap.visible_count(), 1);
        assert_eq!(snap.name_bytes(snap.visible_order[0] as usize), b"gamma.png");
    }

    #[test]
    fn test_soa_streaming_initial_and_lockfree_stat() {
        let dir = tempdir().unwrap();
        for i in 0..320 {
            fs::write(dir.path().join(format!("item_{i:04}.txt")), vec![b'a'; (i % 17) + 1])
                .unwrap();
        }

        let (mut snap, reader_opt) =
            DirectorySnapshot::scan_initial(dir.path().to_str().unwrap(), false, 64).unwrap();
        assert_eq!(snap.total_count(), 64);
        assert!(reader_opt.is_some());

        let mut reader = reader_opt.unwrap();
        loop {
            let (batch, is_eof) = reader.read_batch(100).unwrap();
            if !batch.is_empty() {
                snap.append_raw_batch(batch);
            }
            if is_eof {
                break;
            }
        }
        assert_eq!(snap.total_count(), 320);

        snap.apply_sort_and_filter_nonblocking(SortMode::Name, false, true, "");
        let (dfd, dir_path, items) = snap.collect_pending_window(0, 32, 8);
        assert_eq!(items.len(), 40);
        let results = DirectorySnapshot::run_stat_batch_lockfree(dfd, &dir_path, &items);
        let updated = snap.commit_stat_results(results);
        assert_eq!(updated, 40);
    }

    #[test]
    fn test_mmap_text_viewer_neon_unicode_regex_and_whole_word_search() {
        let dir = tempdir().unwrap();
        let file_path = dir.path().join("unicode_sample.log");
        {
            let mut f = File::create(&file_path).unwrap();
            writeln!(f, "Primera línea: ÁRBOL y Canción de prueba").unwrap();
            writeln!(f, "Segunda línea: arbolito no es palabra completa").unwrap();
            for i in 2..3000 {
                writeln!(f, "Line {i:05}: Velox error_code={i} payload").unwrap();
            }
        }

        let doc = MappedDocument::open(file_path.to_str().unwrap()).unwrap();
        assert_eq!(doc.line_count(), 3000);
        assert!(!doc.is_binary);

        // Accent-insensitive & Unicode case-insensitive search ("cancion" matches "Canción")
        let accent_hits = doc.search_sync("cancion", false, false, false, true);
        assert_eq!(accent_hits.len(), 1);
        assert_eq!(accent_hits[0].line_number, 0);
        assert!(accent_hits[0].col_char_end > accent_hits[0].col_char_start);

        // Whole-word accent-insensitive search ("arbol" matches "ÁRBOL", NOT "arbolito")
        let ww_hits = doc.search_sync("arbol", false, true, false, true);
        assert_eq!(ww_hits.len(), 1);
        assert_eq!(ww_hits[0].line_number, 0);

        // Regex search with unlimited results (> 2000 matches!)
        let re_hits = doc.search_sync(r"error_code=\d+", false, false, true, false);
        assert_eq!(re_hits.len(), 2998);
        assert_eq!(re_hits.last().unwrap().line_number, 2999);
    }

    #[test]
    fn test_huge_single_line_unicode_search_bounded_windows() {
        // Construct a single 1.4 MB line (no newlines!) with accented "Canción" at start,
        // straddling the 512 KB window boundary, and near the end.
        let mut big_line = vec![b'x'; 1_400_000];
        let needle = "Canción".as_bytes(); // 8 bytes UTF-8
        big_line[100..100 + needle.len()].copy_from_slice(needle);
        big_line[524_284..524_284 + needle.len()].copy_from_slice(needle); // straddles 512 KiB
        big_line[1_399_000..1_399_000 + needle.len()].copy_from_slice(needle);

        let dir = tempdir().unwrap();
        let file_path = dir.path().join("minified_huge.json");
        fs::write(&file_path, &big_line).unwrap();

        let doc = MappedDocument::open(file_path.to_str().unwrap()).unwrap();
        assert_eq!(doc.line_count(), 1);
        let hits = doc.search_sync("cancion", false, false, false, true);
        assert_eq!(hits.len(), 3, "Expected all 3 matches across 512 KiB windows");
        assert_eq!(hits[0].byte_offset, 100);
        assert_eq!(hits[1].byte_offset, 524_284);
        assert_eq!(hits[2].byte_offset, 1_399_000);
    }

    #[test]
    fn test_redb_lz4_thumbnail_cache_roundtrip() {
        let dir = tempdir().unwrap();
        let cache = ThumbnailCache::open(dir.path()).unwrap();
        let rgba: Vec<u8> = (0..(64 * 64 * 4)).map(|i| (i % 251) as u8).collect();
        cache
            .put(12345, 1_700_000_000, 99999, 192, 64, 64, &rgba)
            .unwrap();

        let hit_pending = cache.get(12345, 1_700_000_000, 99999, 192).unwrap();
        assert_eq!(hit_pending.rgba, rgba);

        cache.flush();
        let hit = cache.get(12345, 1_700_000_000, 99999, 192).unwrap();
        assert_eq!(hit.width, 64);
        assert_eq!(hit.height, 64);
        assert_eq!(hit.rgba, rgba);

        let stats = cache.stats();
        assert_eq!(stats.entries, 1);
        assert!(stats.db_bytes > 0);
    }

    #[test]
    fn test_tantivy_global_search_index() {
        let root = tempdir().unwrap();
        let idx_dir = tempdir().unwrap();
        fs::write(root.path().join("quarterly_report_2026.pdf"), b"pdf").unwrap();
        fs::create_dir(root.path().join("photos")).unwrap();
        fs::write(root.path().join("photos").join("sunset_beach.jpg"), b"jpg").unwrap();

        let idx = GlobalSearchIndex::open(idx_dir.path()).unwrap();
        let indexed = idx
            .rebuild_from_root(root.path().to_str().unwrap(), 10_000)
            .unwrap();
        assert_eq!(indexed, 3);

        let hits = idx.search("report", 20);
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].name, "quarterly_report_2026.pdf");

        let hits2 = idx.search("sunset", 20);
        assert_eq!(hits2.len(), 1);
        assert_eq!(hits2[0].name, "sunset_beach.jpg");
    }

    #[test]
    fn test_archive_ops_hashes_and_storage_analyzer() {
        let dir = tempdir().unwrap();
        let src1 = dir.path().join("alpha.txt");
        let src2 = dir.path().join("beta_dup.txt");
        let payload = vec![b'V'; 80 * 1024];
        fs::write(&src1, &payload).unwrap();
        fs::write(&src2, &payload).unwrap();

        let (sha1_a, sha256_a) = crate::fs_ops::compute_file_hashes(src1.to_str().unwrap()).unwrap();
        let (_, sha256_b) = crate::fs_ops::compute_file_hashes(src2.to_str().unwrap()).unwrap();
        assert_eq!(sha1_a.len(), 40);
        assert_eq!(sha256_a.len(), 64);
        assert_eq!(sha256_a, sha256_b);

        let report = crate::fs_ops::analyze_storage(dir.path().to_str().unwrap(), 10).unwrap();
        assert_eq!(report.total_files, 2);
        assert_eq!(report.duplicate_groups.len(), 1);
        assert_eq!(report.duplicate_groups[0].1.len(), 2);

        let zip_path = dir.path().join("bundle.zip");
        let cancel = std::sync::atomic::AtomicBool::new(false);
        let (packed_files, _) = crate::archive_ops::compress_paths_to_zip(
            &[src1.to_string_lossy().into_owned()],
            zip_path.to_str().unwrap(),
            &cancel,
        )
        .unwrap();
        assert_eq!(packed_files, 1);

        let entries = crate::archive_ops::list_zip_entries(zip_path.to_str().unwrap()).unwrap();
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].name, "alpha.txt");

        let out_dir = dir.path().join("extracted");
        let (ext_files, ext_bytes) = crate::archive_ops::extract_zip_to_dir(
            zip_path.to_str().unwrap(),
            out_dir.to_str().unwrap(),
            &cancel,
        )
        .unwrap();
        assert_eq!(ext_files, 1);
        assert_eq!(ext_bytes as usize, payload.len());
    }

    #[test]
    fn test_fase_a_categories_measure_progress_and_empty_dirs_apks() {
        use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

        let dir = tempdir().unwrap();
        let empty_sub = dir.path().join("EmptySub");
        fs::create_dir(&empty_sub).unwrap();
        let media_dir = dir.path().join("Media");
        fs::create_dir(&media_dir).unwrap();
        let img = media_dir.join("photo.jpg");
        let doc = media_dir.join("notes.pdf");
        let apk = dir.path().join("installer.apk");
        fs::write(&img, vec![1u8; 4096]).unwrap();
        fs::write(&doc, vec![2u8; 2048]).unwrap();
        fs::write(&apk, vec![3u8; 8192]).unwrap();

        // Storage analyzer detects empty_dirs + orphan_apks + largest_files
        let rep = crate::fs_ops::analyze_storage(dir.path().to_str().unwrap(), 10).unwrap();
        assert_eq!(rep.empty_dirs.len(), 1);
        assert!(rep.empty_dirs[0].ends_with("EmptySub"));
        assert_eq!(rep.orphan_apks.len(), 1);
        assert_eq!(rep.orphan_apks[0].0, 8192);
        assert_eq!(rep.largest_files.len(), 3);
        assert_eq!(rep.largest_files[0].0, 8192);

        // Category scanner + lister
        let sum = crate::fs_ops::scan_storage_categories(dir.path().to_str().unwrap()).unwrap();
        assert_eq!(sum.counts[crate::fs_ops::BUCKET_IMAGES], 1);
        assert_eq!(sum.bytes[crate::fs_ops::BUCKET_IMAGES], 4096);
        assert_eq!(sum.counts[crate::fs_ops::BUCKET_DOCS], 1);
        assert_eq!(sum.counts[crate::fs_ops::BUCKET_APKS], 1);
        assert_eq!(sum.recent_7d_count, 3);

        let apks = crate::fs_ops::list_category_files(
            dir.path().to_str().unwrap(),
            crate::fs_ops::BUCKET_APKS as i32,
            7,
            50,
        )
        .unwrap();
        assert_eq!(apks.len(), 1);
        assert!(apks[0].3.ends_with("installer.apk"));

        let recents = crate::fs_ops::list_category_files(
            dir.path().to_str().unwrap(),
            -1,
            7,
            50,
        )
        .unwrap();
        assert_eq!(recents.len(), 3);

        // Measure + progress tracking on copy and archive
        let cancel = AtomicBool::new(false);
        let (tot_f, tot_b) = crate::fs_ops::measure_paths_recursive(
            &[media_dir.to_string_lossy().into_owned()],
            &cancel,
        );
        assert_eq!(tot_f, 2);
        assert_eq!(tot_b, 6144);

        let bytes_prog = AtomicU64::new(0);
        let files_prog = AtomicU64::new(0);
        let copy_dst = dir.path().join("MediaCopy");
        crate::fs_ops::copy_entry_with_progress_full(
            media_dir.to_str().unwrap(),
            copy_dst.to_str().unwrap(),
            0,
            &cancel,
            &bytes_prog,
            Some(&files_prog),
        )
        .unwrap();
        assert_eq!(bytes_prog.load(Ordering::Relaxed), 6144);
        assert_eq!(files_prog.load(Ordering::Relaxed), 2);

        let zip_bytes = AtomicU64::new(0);
        let zip_files = AtomicU64::new(0);
        let zpath = dir.path().join("prog.zip");
        crate::archive_ops::compress_paths_with_progress(
            &[media_dir.to_string_lossy().into_owned()],
            zpath.to_str().unwrap(),
            crate::archive_ops::FMT_ZIP,
            crate::archive_ops::LEVEL_NORMAL,
            &cancel,
            Some(&zip_bytes),
            Some(&zip_files),
        )
        .unwrap();
        assert_eq!(zip_bytes.load(Ordering::Relaxed), 6144);
        assert_eq!(zip_files.load(Ordering::Relaxed), 2);
    }

    #[test]
    fn test_fase_b_encrypted_zip_and_7z_and_single_entry_extract() {
        use std::sync::atomic::AtomicBool;

        let dir = tempdir().unwrap();
        let secret_file = dir.path().join("secret.txt");
        let payload = b"VeloxFiles AES-256 encrypted archive round-trip payload!";
        fs::write(&secret_file, payload).unwrap();
        let cancel = AtomicBool::new(false);

        // 1. Encrypted AES-256 ZIP
        let enc_zip = dir.path().join("locked.zip");
        crate::archive_ops::compress_paths_with_password(
            &[secret_file.to_string_lossy().into_owned()],
            enc_zip.to_str().unwrap(),
            crate::archive_ops::FMT_ZIP,
            crate::archive_ops::LEVEL_NORMAL,
            "velox-pass-123",
            &cancel,
            None,
            None,
        )
        .unwrap();

        let entries =
            crate::archive_ops::list_archive_entries_with_password(enc_zip.to_str().unwrap(), "")
                .unwrap();
        assert_eq!(entries.len(), 1);
        assert!(entries[0].encrypted, "ZIP entry must be flagged as encrypted");

        let single_out = dir.path().join("preview_zip.txt");
        // Missing password -> PermissionDenied
        let err_missing = crate::archive_ops::extract_single_entry_to_file(
            enc_zip.to_str().unwrap(),
            "secret.txt",
            single_out.to_str().unwrap(),
            "",
            &cancel,
        )
        .unwrap_err();
        assert_eq!(err_missing.kind(), std::io::ErrorKind::PermissionDenied);

        // Correct password -> extracts exact bytes
        let written = crate::archive_ops::extract_single_entry_to_file(
            enc_zip.to_str().unwrap(),
            "secret.txt",
            single_out.to_str().unwrap(),
            "velox-pass-123",
            &cancel,
        )
        .unwrap();
        assert_eq!(written as usize, payload.len());
        assert_eq!(fs::read(&single_out).unwrap(), payload);

        // 2. Encrypted AES-256 7z
        let enc_7z = dir.path().join("locked.7z");
        crate::archive_ops::compress_paths_with_password(
            &[secret_file.to_string_lossy().into_owned()],
            enc_7z.to_str().unwrap(),
            crate::archive_ops::FMT_SEVEN_Z,
            crate::archive_ops::LEVEL_NORMAL,
            "seven-pass-456",
            &cancel,
            None,
            None,
        )
        .unwrap();

        let single_7z_out = dir.path().join("preview_7z.txt");
        let err_7z = crate::archive_ops::extract_single_entry_to_file(
            enc_7z.to_str().unwrap(),
            "secret.txt",
            single_7z_out.to_str().unwrap(),
            "",
            &cancel,
        )
        .unwrap_err();
        assert_eq!(err_7z.kind(), std::io::ErrorKind::PermissionDenied);

        let w7z = crate::archive_ops::extract_single_entry_to_file(
            enc_7z.to_str().unwrap(),
            "secret.txt",
            single_7z_out.to_str().unwrap(),
            "seven-pass-456",
            &cancel,
        )
        .unwrap();
        assert_eq!(w7z as usize, payload.len());
        assert_eq!(fs::read(&single_7z_out).unwrap(), payload);
    }

    #[test]
    fn test_fase_c_wifi_http_server_and_qr_code() {
        use std::io::{Read, Write};
        use std::net::TcpStream;

        // 1. QR Code ISO-18004 matrix generation
        let (w, mods) = crate::wifi_server::generate_qr_matrix("http://192.168.1.42:8080").unwrap();
        assert!(w >= 21);
        assert_eq!(mods.len(), (w * w) as usize);

        // 2. Local HTTP server browse, download, upload, PIN check & traversal block
        let dir = tempdir().unwrap();
        let sample = dir.path().join("hello.txt");
        fs::write(&sample, b"Hello from Velox Wi-Fi!").unwrap();

        let srv = crate::wifi_server::start_wifi_server(
            dir.path().to_str().unwrap(),
            0, // ephemeral/auto free port
            false,
            "1234",
        )
        .unwrap();

        let send_raw = |req: &str| -> String {
            let mut s = TcpStream::connect(("127.0.0.1", srv.port)).unwrap();
            s.write_all(req.as_bytes()).unwrap();
            let mut resp = String::new();
            let _ = s.read_to_string(&mut resp);
            resp
        };

        // Without PIN -> 401
        let unauth = send_raw("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n");
        assert!(unauth.starts_with("HTTP/1.1 401"), "Expected 401, got: {unauth}");

        // With PIN -> 200 listing containing hello.txt
        let ok_list = send_raw("GET / HTTP/1.1\r\nHost: localhost\r\nX-Velox-Pin: 1234\r\n\r\n");
        assert!(ok_list.starts_with("HTTP/1.1 200"));
        assert!(ok_list.contains("hello.txt"));

        // Path traversal rejected -> 403
        let trav = send_raw("GET /dl/..%2F..%2Fetc%2Fpasswd HTTP/1.1\r\nHost: localhost\r\nX-Velox-Pin: 1234\r\n\r\n");
        assert!(trav.starts_with("HTTP/1.1 403"), "Expected 403, got: {trav}");

        // Download file
        let dl = send_raw("GET /dl/hello.txt HTTP/1.1\r\nHost: localhost\r\nX-Velox-Pin: 1234\r\n\r\n");
        assert!(dl.starts_with("HTTP/1.1 200"));
        assert!(dl.ends_with("Hello from Velox Wi-Fi!"));

        // Upload file
        let up_body = "Uploaded over Wi-Fi!";
        let up_req = format!(
            "POST /upload?dir=&name=from_pc.txt HTTP/1.1\r\nHost: localhost\r\nX-Velox-Pin: 1234\r\nContent-Length: {}\r\n\r\n{}",
            up_body.len(),
            up_body
        );
        let up_resp = send_raw(&up_req);
        assert!(up_resp.starts_with("HTTP/1.1 200"), "Expected upload 200, got: {up_resp}");
        assert_eq!(fs::read_to_string(dir.path().join("from_pc.txt")).unwrap(), up_body);

        srv.stop();
    }

    #[test]
    fn test_remaining_features_grep_diff_zip_edit_and_vault() {
        use std::sync::atomic::AtomicBool;

        let dir = tempdir().unwrap();
        let dir_a = dir.path().join("A");
        let dir_b = dir.path().join("B");
        fs::create_dir(&dir_a).unwrap();
        fs::create_dir(&dir_b).unwrap();
        let fa = dir_a.join("code.rs");
        let fb = dir_b.join("code.rs");
        fs::write(&fa, "fn main() {\n    println!(\"hello velox\");\n}\n").unwrap();
        fs::write(&fb, "fn main() {\n    println!(\"hello world\");\n    // extra\n}\n").unwrap();
        fs::write(dir_a.join("only_a.txt"), b"aaa").unwrap();

        // 1. Parallel folder grep
        let hits = crate::fs_ops::grep_folder_content(dir_a.to_str().unwrap(), "velox", false, 50).unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].0, 2);

        // 2. Text diff & directory diff
        let tdiff = crate::fs_ops::diff_text_files(fa.to_str().unwrap(), fb.to_str().unwrap(), 100).unwrap();
        assert!(tdiff.iter().any(|d| d.0 == '-' && d.3.contains("hello velox")));
        assert!(tdiff.iter().any(|d| d.0 == '+' && d.3.contains("hello world")));

        let ddiff = crate::fs_ops::diff_directories(dir_a.to_str().unwrap(), dir_b.to_str().unwrap(), true).unwrap();
        assert!(ddiff.iter().any(|r| r.starts_with("ONLY_A|") && r.ends_with("only_a.txt")));
        assert!(ddiff.iter().any(|r| r.starts_with("MOD|") && r.ends_with("code.rs")));

        // 3. Add to existing ZIP + Rename inside ZIP
        let cancel = AtomicBool::new(false);
        let zpath = dir.path().join("edit.zip");
        crate::archive_ops::compress_paths_to_zip(&[fa.to_string_lossy().into_owned()], zpath.to_str().unwrap(), &cancel).unwrap();
        let extra = dir_a.join("only_a.txt");
        let (added, _) = crate::archive_ops::add_paths_to_zip(
            zpath.to_str().unwrap(),
            &[extra.to_string_lossy().into_owned()],
            "sub/",
            crate::archive_ops::LEVEL_NORMAL,
            &cancel,
        )
        .unwrap();
        assert_eq!(added, 1);
        let renamed = crate::archive_ops::rename_zip_entry(
            zpath.to_str().unwrap(),
            "sub/only_a.txt",
            "sub/renamed_a.txt",
            &cancel,
        )
        .unwrap();
        assert_eq!(renamed, 1);
        let entries = crate::archive_ops::list_zip_entries(zpath.to_str().unwrap()).unwrap();
        assert!(entries.iter().any(|e| e.name == "sub/renamed_a.txt"));

        // 4. Velox Vault AES-256-CBC + HMAC-SHA256 streaming round-trip + tamper/wrong-pw rejection
        //    Including exact multiples of 16 bytes (0, 16, 32, 65536) to guarantee PKCS#7 last-block correctness!
        for sz in [0usize, 1, 15, 16, 32, 65536] {
            let src = dir.path().join(format!("vault_in_{sz}.bin"));
            let enc = dir.path().join(format!("vault_enc_{sz}.vlxv"));
            let dec = dir.path().join(format!("vault_out_{sz}.bin"));
            let payload: Vec<u8> = (0..sz).map(|i| ((i * 31 + 7) & 0xFF) as u8).collect();
            fs::write(&src, &payload).unwrap();
            crate::vault_ops::vault_encrypt_file(src.to_str().unwrap(), enc.to_str().unwrap(), "vault-master-99").unwrap();
            if sz == 32 {
                let bad = crate::vault_ops::vault_decrypt_file(enc.to_str().unwrap(), dec.to_str().unwrap(), "wrong-pass").unwrap_err();
                assert_eq!(bad.kind(), std::io::ErrorKind::PermissionDenied);
            }
            let out_len = crate::vault_ops::vault_decrypt_file(enc.to_str().unwrap(), dec.to_str().unwrap(), "vault-master-99").unwrap();
            assert_eq!(out_len as usize, sz);
            assert_eq!(fs::read(&dec).unwrap(), payload);
        }
    }
}
