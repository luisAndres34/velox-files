//! VeloxFiles Native Core — 100% Rust ultra-low-latency storage, viewer, cache & search engine.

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
pub mod watcher;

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
}
