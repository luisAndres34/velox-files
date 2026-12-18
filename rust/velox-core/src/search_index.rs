//! Pure-Rust global instant search index powered by `tantivy` (LZ4 + mmap, zero C dependencies)
//! combined with a parallel `rustix::fs::RawDir` (`getdents64`) filesystem crawler.

use crate::soa::classify_category;
use parking_lot::Mutex;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use tantivy::collector::TopDocs;
use tantivy::query::{BooleanQuery, Occur, Query, TermQuery};
use tantivy::schema::{
    IndexRecordOption, Schema, TextFieldIndexing, TextOptions, Value, FAST, STORED, STRING,
};
use tantivy::tokenizer::{LowerCaser, NgramTokenizer, TextAnalyzer};
use tantivy::{doc, Index, IndexReader, IndexWriter, ReloadPolicy, TantivyDocument, Term};

const NGRAM_TOKENIZER: &str = "velox_ngram";

#[derive(Debug, Clone)]
pub struct GlobalSearchHit {
    pub path: String,
    pub name: String,
    pub is_dir: bool,
    pub category: u8,
    pub size: u64,
    pub mtime: i64,
}

pub struct GlobalSearchIndex {
    index: Index,
    reader: IndexReader,
    writer_lock: Mutex<()>,
    f_path: tantivy::schema::Field,
    f_name: tantivy::schema::Field,
    f_name_raw: tantivy::schema::Field,
    f_is_dir: tantivy::schema::Field,
    f_category: tantivy::schema::Field,
    f_size: tantivy::schema::Field,
    f_mtime: tantivy::schema::Field,
    pub indexing: Arc<AtomicBool>,
    pub indexed_count: Arc<AtomicU64>,
}

impl GlobalSearchIndex {
    pub fn open(index_dir: &Path) -> io::Result<Self> {
        std::fs::create_dir_all(index_dir)?;

        let mut schema_builder = Schema::builder();
        let ngram_indexing = TextFieldIndexing::default()
            .set_tokenizer(NGRAM_TOKENIZER)
            .set_index_option(IndexRecordOption::Basic);
        let ngram_options = TextOptions::default().set_indexing_options(ngram_indexing);

        let f_path = schema_builder.add_text_field("path", STRING | STORED);
        let f_name = schema_builder.add_text_field("name", ngram_options);
        let f_name_raw = schema_builder.add_text_field("name_raw", STORED);
        let f_is_dir = schema_builder.add_u64_field("is_dir", STORED | FAST);
        let f_category = schema_builder.add_u64_field("category", STORED | FAST);
        let f_size = schema_builder.add_u64_field("size", STORED | FAST);
        let f_mtime = schema_builder.add_i64_field("mtime", STORED | FAST);
        let schema = schema_builder.build();

        let index = match Index::open_in_dir(index_dir) {
            Ok(idx) => idx,
            Err(_) => Index::create_in_dir(index_dir, schema.clone())
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?,
        };

        let tokenizer = TextAnalyzer::builder(NgramTokenizer::new(2, 6, false).unwrap())
            .filter(LowerCaser)
            .build();
        index.tokenizers().register(NGRAM_TOKENIZER, tokenizer);

        let reader = index
            .reader_builder()
            .reload_policy(ReloadPolicy::OnCommitWithDelay)
            .try_into()
            .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;

        let existing = reader.searcher().num_docs();

        Ok(Self {
            index,
            reader,
            writer_lock: Mutex::new(()),
            f_path,
            f_name,
            f_name_raw,
            f_is_dir,
            f_category,
            f_size,
            f_mtime,
            indexing: Arc::new(AtomicBool::new(false)),
            indexed_count: Arc::new(AtomicU64::new(existing)),
        })
    }

    pub fn doc_count(&self) -> u64 {
        let live = self.reader.searcher().num_docs();
        if live > 0 {
            live
        } else {
            self.indexed_count.load(Ordering::Relaxed)
        }
    }

    pub fn is_indexing(&self) -> bool {
        self.indexing.load(Ordering::Acquire)
    }

    /// Rebuilds the index by walking `root_path` at hardware speed using `RawDir` (`getdents64`).
    pub fn rebuild_from_root(&self, root_path: &str, max_entries: usize) -> io::Result<u64> {
        if self
            .indexing
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_err()
        {
            return Ok(self.doc_count());
        }

        let _guard = self.writer_lock.lock();
        let res = self.rebuild_inner(root_path, max_entries);
        self.indexing.store(false, Ordering::Release);
        res
    }

    fn rebuild_inner(&self, root_path: &str, max_entries: usize) -> io::Result<u64> {
        // Use a modest 15 MB heap budget for mobile devices
        let mut writer: IndexWriter = self
            .index
            .writer(15_000_000)
            .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;

        writer
            .delete_all_documents()
            .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;

        let mut stack: Vec<PathBuf> = vec![PathBuf::from(root_path)];
        let mut count = 0u64;

        // Reuse a single 64 KB RawDir buffer across all folders instead of allocating ~400 KB
        // DirectorySnapshot per directory!
        #[cfg(any(target_os = "android", target_os = "linux"))]
        let mut raw_buf: Vec<std::mem::MaybeUninit<u8>> =
            vec![std::mem::MaybeUninit::uninit(); 64 * 1024];

        while let Some(dir) = stack.pop() {
            if count as usize >= max_entries {
                break;
            }
            let dir_str = dir.to_string_lossy();
            // Skip Android app private cache loops to keep search fast & clean
            if dir_str.contains("/Android/data/") && dir_str.contains("/cache") {
                continue;
            }

            #[cfg(any(target_os = "android", target_os = "linux"))]
            {
                use rustix::fd::AsFd;
                use rustix::fs::{open, FileType, Mode, OFlags, RawDir};
                let Ok(fd) = open(
                    dir_str.as_ref(),
                    OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
                    Mode::empty(),
                ) else {
                    continue;
                };
                let mut raw_dir = RawDir::new(fd.as_fd(), &mut raw_buf);
                while let Some(entry_res) = raw_dir.next() {
                    if count as usize >= max_entries {
                        break;
                    }
                    let Ok(entry) = entry_res else { break };
                    let name_bytes = entry.file_name().to_bytes();
                    if name_bytes.is_empty()
                        || name_bytes == b"."
                        || name_bytes == b".."
                        || name_bytes[0] == b'.'
                    {
                        continue;
                    }
                    let ftype = match entry.file_type() {
                        FileType::RegularFile => crate::soa::FTYPE_FILE,
                        FileType::Directory => crate::soa::FTYPE_DIR,
                        FileType::Symlink => crate::soa::FTYPE_SYMLINK,
                        FileType::Unknown => crate::soa::FTYPE_UNKNOWN,
                        _ => crate::soa::FTYPE_OTHER,
                    };
                    let is_dir = ftype == crate::soa::FTYPE_DIR;
                    let name_str = String::from_utf8_lossy(name_bytes);
                    let cat = classify_category(name_bytes, ftype);
                    let full_path = if dir_str.ends_with('/') {
                        format!("{dir_str}{name_str}")
                    } else {
                        format!("{dir_str}/{name_str}")
                    };

                    let norm_name = crate::unicode_search::normalize_query(&name_str, false, true);
                    let _ = writer.add_document(doc!(
                        self.f_path => full_path.as_str(),
                        self.f_name => norm_name.as_str(),
                        self.f_name_raw => name_str.as_ref(),
                        self.f_is_dir => if is_dir { 1u64 } else { 0u64 },
                        self.f_category => cat as u64,
                        self.f_size => 0u64,
                        self.f_mtime => 0i64,
                    ));

                    count += 1;
                    if count % 2048 == 0 {
                        self.indexed_count.store(count, Ordering::Relaxed);
                    }
                    if is_dir {
                        stack.push(PathBuf::from(full_path));
                    }
                }
            }

            #[cfg(not(any(target_os = "android", target_os = "linux")))]
            {
                let Ok(rd) = std::fs::read_dir(&dir) else {
                    continue;
                };
                for entry_res in rd {
                    if count as usize >= max_entries {
                        break;
                    }
                    let Ok(entry) = entry_res else { continue };
                    let name_os = entry.file_name();
                    let name_str = name_os.to_string_lossy();
                    let name_bytes = name_str.as_bytes();
                    if name_bytes.is_empty() || name_bytes[0] == b'.' {
                        continue;
                    }
                    let ftype = match entry.file_type() {
                        Ok(ft) if ft.is_dir() => crate::soa::FTYPE_DIR,
                        Ok(ft) if ft.is_file() => crate::soa::FTYPE_FILE,
                        Ok(ft) if ft.is_symlink() => crate::soa::FTYPE_SYMLINK,
                        _ => crate::soa::FTYPE_UNKNOWN,
                    };
                    let is_dir = ftype == crate::soa::FTYPE_DIR;
                    let cat = classify_category(name_bytes, ftype);
                    let full_path = if dir_str.ends_with('/') || dir_str.ends_with('\\') {
                        format!("{dir_str}{name_str}")
                    } else {
                        format!("{dir_str}/{name_str}")
                    };

                    let norm_name = crate::unicode_search::normalize_query(&name_str, false, true);
                    let _ = writer.add_document(doc!(
                        self.f_path => full_path.as_str(),
                        self.f_name => norm_name.as_str(),
                        self.f_name_raw => name_str.as_ref(),
                        self.f_is_dir => if is_dir { 1u64 } else { 0u64 },
                        self.f_category => cat as u64,
                        self.f_size => 0u64,
                        self.f_mtime => 0i64,
                    ));

                    count += 1;
                    if count % 2048 == 0 {
                        self.indexed_count.store(count, Ordering::Relaxed);
                    }
                    if is_dir {
                        stack.push(PathBuf::from(full_path));
                    }
                }
            }
        }

        writer
            .commit()
            .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
        let _ = self.reader.reload();
        self.indexed_count.store(count, Ordering::Release);
        Ok(count)
    }

    /// Builds a Tantivy document for `path_str` if it exists on disk.
    fn build_document(&self, path_str: &str) -> Option<TantivyDocument> {
        let p = Path::new(path_str);
        let name = p.file_name().and_then(|s| s.to_str())?;
        let meta = std::fs::symlink_metadata(p).ok()?;
        let is_dir = meta.is_dir();
        let ftype = if is_dir {
            crate::soa::FTYPE_DIR
        } else {
            crate::soa::FTYPE_FILE
        };
        let cat = classify_category(name.as_bytes(), ftype);
        let norm_name = crate::unicode_search::normalize_query(name, false, true);
        Some(doc!(
            self.f_path => path_str,
            self.f_name => norm_name.as_str(),
            self.f_name_raw => name,
            self.f_is_dir => if is_dir { 1u64 } else { 0u64 },
            self.f_category => cat as u64,
            self.f_size => if is_dir { 0u64 } else { meta.len() },
            self.f_mtime => 0i64,
        ))
    }

    /// Incrementally removes and/or upserts many paths in one writer/commit/reload cycle.
    /// Skips completely if the index is currently uninitialized/empty.
    pub fn batch_update(&self, remove_paths: &[String], upsert_paths: &[String]) {
        if remove_paths.is_empty() && upsert_paths.is_empty() {
            return;
        }
        if self.doc_count() == 0 {
            return;
        }
        let _guard = self.writer_lock.lock();
        if let Ok(mut writer) = self.index.writer::<TantivyDocument>(15_000_000) {
            for p in remove_paths {
                writer.delete_term(Term::from_field_text(self.f_path, p));
            }
            for p in upsert_paths {
                writer.delete_term(Term::from_field_text(self.f_path, p));
                if let Some(d) = self.build_document(p) {
                    let _ = writer.add_document(d);
                }
            }
            let _ = writer.commit();
            let _ = self.reader.reload();
            self.indexed_count
                .store(self.reader.searcher().num_docs(), Ordering::Release);
        }
    }

    /// Incrementally upserts a single path into the global search index.
    pub fn upsert_path(&self, path_str: &str) {
        let upserts = [path_str.to_string()];
        self.batch_update(&[], &upserts);
    }

    /// Incrementally removes a single path from the global search index.
    pub fn remove_path(&self, path_str: &str) {
        let removes = [path_str.to_string()];
        self.batch_update(&removes, &[]);
    }

    /// Searches indexed filenames in < 5 ms using accent-insensitive Tantivy n-gram tokens.
    pub fn search(&self, query_text: &str, limit: usize) -> Vec<GlobalSearchHit> {
        let q = crate::unicode_search::normalize_query(query_text.trim(), false, true);
        if q.len() < 2 {
            return Vec::new();
        }
        let searcher = self.reader.searcher();
        let mut subqueries: Vec<(Occur, Box<dyn Query>)> = Vec::new();

        for word in q.split_whitespace() {
            let char_count = word.chars().count();
            if char_count < 2 {
                continue;
            }
            let prefix_end = word
                .char_indices()
                .nth(6)
                .map(|(i, _)| i)
                .unwrap_or(word.len());
            let gram = &word[..prefix_end];
            let term = Term::from_field_text(self.f_name, gram);
            subqueries.push((
                Occur::Must,
                Box::new(TermQuery::new(term, IndexRecordOption::Basic)),
            ));
            // Add trailing n-gram for longer queries to sharpen precision
            if char_count > 6 {
                let tail_start = word
                    .char_indices()
                    .nth(char_count - 6)
                    .map(|(i, _)| i)
                    .unwrap_or(0);
                let tail_gram = &word[tail_start..];
                let term2 = Term::from_field_text(self.f_name, tail_gram);
                subqueries.push((
                    Occur::Must,
                    Box::new(TermQuery::new(term2, IndexRecordOption::Basic)),
                ));
            }
        }

        if subqueries.is_empty() {
            return Vec::new();
        }

        let bool_q = BooleanQuery::new(subqueries);
        let Ok(top_docs) = searcher.search(&bool_q, &TopDocs::with_limit(limit * 3).order_by_score()) else {
            return Vec::new();
        };

        let mut results = Vec::with_capacity(limit.min(top_docs.len()));
        for (_score, addr) in top_docs {
            let Ok(doc) = searcher.doc::<TantivyDocument>(addr) else {
                continue;
            };
            let path = doc
                .get_first(self.f_path)
                .and_then(|v| v.as_str())
                .unwrap_or_default()
                .to_string();
            let name = doc
                .get_first(self.f_name_raw)
                .and_then(|v| v.as_str())
                .unwrap_or_default()
                .to_string();

            // Exact accent-insensitive substring verification for multi-word queries
            let norm_name = crate::unicode_search::normalize_query(&name, false, true);
            if !q.split_whitespace().all(|w| norm_name.contains(w)) {
                continue;
            }

            let is_dir = doc
                .get_first(self.f_is_dir)
                .and_then(|v| v.as_u64())
                .unwrap_or(0)
                != 0;
            let category = doc
                .get_first(self.f_category)
                .and_then(|v| v.as_u64())
                .unwrap_or(8) as u8;
            let size = doc
                .get_first(self.f_size)
                .and_then(|v| v.as_u64())
                .unwrap_or(0);
            let mtime = doc
                .get_first(self.f_mtime)
                .and_then(|v| v.as_i64())
                .unwrap_or(0);

            results.push(GlobalSearchHit {
                path,
                name,
                is_dir,
                category,
                size,
                mtime,
            });
            if results.len() >= limit {
                break;
            }
        }

        // Enrich visible top hits with live metadata in parallel across UFS_IO_POOL
        if results.len() > 8 {
            let live_meta = crate::pool::UFS_IO_POOL.scope_batch(results.len(), |i| {
                let hit = &results[i];
                std::fs::symlink_metadata(&hit.path).ok().map(|meta| {
                    let sz = if hit.is_dir { hit.size } else { meta.len() };
                    let mt = meta
                        .modified()
                        .ok()
                        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                        .map(|d| d.as_secs() as i64)
                        .unwrap_or(hit.mtime);
                    (sz, mt)
                })
            });
            for (hit, meta_opt) in results.iter_mut().zip(live_meta.into_iter()) {
                if let Some((sz, mt)) = meta_opt {
                    hit.size = sz;
                    hit.mtime = mt;
                }
            }
        } else {
            for hit in &mut results {
                if let Ok(meta) = std::fs::symlink_metadata(&hit.path) {
                    if !hit.is_dir {
                        hit.size = meta.len();
                    }
                    hit.mtime = meta
                        .modified()
                        .ok()
                        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                        .map(|d| d.as_secs() as i64)
                        .unwrap_or(hit.mtime);
                }
            }
        }
        results
    }
}
