//! Zero-Copy JNI bridge exposing the Velox Rust Core to Kotlin (`jni` 0.22 + Rust Edition 2024).

use crate::fs_ops;
use crate::image_decoder;
use crate::pdf_viewer::PdfDocumentHandle;
use crate::pool::{UFS_IO_POOL, bump_scroll_generation, current_scroll_generation};
use crate::search_index::GlobalSearchIndex;
use crate::soa::{DirectorySnapshot, SortMode};
use crate::text_viewer::MappedDocument;
use crate::thumb_cache::ThumbnailCache;
use crate::watcher::DirectoryWatcher;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JByteBuffer, JClass, JIntArray, JObject, JObjectArray, JString, JValue};
use jni::refs::Reference as _;
use jni::sys::{
    JNI_FALSE, JNI_TRUE, jboolean, jbyteArray, jfloat, jfloatArray, jint, jintArray, jlong,
    jlongArray, jobject, jobjectArray, jstring,
};
use jni::{Env, EnvUnowned, jni_sig, jni_str};
use once_cell::sync::Lazy;
use parking_lot::{Mutex, RwLock};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use velox_doclayout::{DisplayDocument, DocOpenError};
use velox_sheet::WorkbookHandle;

static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

struct DirectorySession {
    snap: Mutex<DirectorySnapshot>,
    cancelled: AtomicBool,
    scan_complete: AtomicBool,
    stat_running: AtomicBool,
    revision: AtomicU64,
}

struct TransferTaskState {
    cancel: AtomicBool,
    bytes_done: AtomicU64,
    files_done: AtomicU64,
}

struct EngineRegistry {
    dirs: RwLock<HashMap<i64, Arc<DirectorySession>>>,
    docs: RwLock<HashMap<i64, Arc<MappedDocument>>>,
    pdfs: RwLock<HashMap<i64, Arc<PdfDocumentHandle>>>,
    sheets: RwLock<HashMap<i64, Arc<WorkbookHandle>>>,
    office_docs: RwLock<HashMap<i64, Arc<DisplayDocument>>>,
    staged_files: RwLock<HashMap<i64, (Arc<velox_doclayout::SafeMappedFile>, String)>>,
    watches: RwLock<HashMap<i64, Arc<DirectoryWatcher>>>,
    tasks: RwLock<HashMap<i64, Arc<TransferTaskState>>>,
    wifi_servers: RwLock<HashMap<i64, Arc<crate::wifi_server::WifiServerHandle>>>,
    thumb_cache: RwLock<Option<Arc<ThumbnailCache>>>,
    search_index: RwLock<Option<Arc<GlobalSearchIndex>>>,
    cache_dir: RwLock<Option<PathBuf>>,
    index_dir: RwLock<Option<PathBuf>>,
}

static REGISTRY: Lazy<EngineRegistry> = Lazy::new(|| EngineRegistry {
    dirs: RwLock::new(HashMap::new()),
    docs: RwLock::new(HashMap::new()),
    pdfs: RwLock::new(HashMap::new()),
    sheets: RwLock::new(HashMap::new()),
    office_docs: RwLock::new(HashMap::new()),
    staged_files: RwLock::new(HashMap::new()),
    watches: RwLock::new(HashMap::new()),
    tasks: RwLock::new(HashMap::new()),
    wifi_servers: RwLock::new(HashMap::new()),
    thumb_cache: RwLock::new(None),
    search_index: RwLock::new(None),
    cache_dir: RwLock::new(None),
    index_dir: RwLock::new(None),
});

/// Lazily opens `redb` thumbnail cache on first thumbnail request (never on `Application.onCreate`).
fn get_or_init_thumb_cache() -> Option<Arc<ThumbnailCache>> {
    if let Some(tc) = REGISTRY.thumb_cache.read().clone() {
        return Some(tc);
    }
    let cdir = REGISTRY.cache_dir.read().clone()?;
    let mut guard = REGISTRY.thumb_cache.write();
    if let Some(tc) = guard.clone() {
        return Some(tc);
    }
    if let Ok(tc) = ThumbnailCache::open(&cdir) {
        let arc = Arc::new(tc);
        *guard = Some(Arc::clone(&arc));
        return Some(arc);
    }
    None
}

/// Lazily opens `tantivy` global search index ONLY if it was already created on disk.
fn get_existing_search_index() -> Option<Arc<GlobalSearchIndex>> {
    if let Some(idx) = REGISTRY.search_index.read().clone() {
        return Some(idx);
    }
    let idir = REGISTRY.index_dir.read().clone()?;
    if !idir.join("meta.json").is_file() {
        return None;
    }
    get_or_init_search_index()
}

/// Lazily opens `tantivy` global search index on first search/rebuild (never on `Application.onCreate`).
fn get_or_init_search_index() -> Option<Arc<GlobalSearchIndex>> {
    if let Some(idx) = REGISTRY.search_index.read().clone() {
        return Some(idx);
    }
    let idir = REGISTRY.index_dir.read().clone()?;
    let mut guard = REGISTRY.search_index.write();
    if let Some(idx) = guard.clone() {
        return Some(idx);
    }
    if let Ok(idx) = GlobalSearchIndex::open(&idir) {
        let arc = Arc::new(idx);
        *guard = Some(Arc::clone(&arc));
        return Some(arc);
    }
    None
}

#[inline]
fn next_handle() -> i64 {
    NEXT_HANDLE.fetch_add(1, Ordering::Relaxed)
}

#[inline]
fn get_string(env: &Env<'_>, s: &JString<'_>) -> Option<String> {
    s.try_to_string(env).ok()
}

#[inline]
fn new_jstring(env: &mut Env<'_>, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[inline]
fn with_env_safe<'local, T: Default, F>(mut unowned_env: EnvUnowned<'local>, f: F) -> T
where
    F: FnOnce(&mut Env<'local>) -> T,
{
    unowned_env
        .with_env(|env| -> jni::errors::Result<T> { Ok(f(env)) })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[inline]
fn read_string_array<'local>(
    env: &mut Env<'local>,
    arr: &JObjectArray<'local, JString<'local>>,
) -> Vec<String> {
    if arr.is_null() {
        return Vec::new();
    }
    let Ok(len) = arr.len(env) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(len);
    for i in 0..len {
        if let Ok(elem) = arr.get_element(env, i) {
            if let Some(s) = get_string(env, &elem) {
                out.push(s);
            }
            env.delete_local_ref(elem);
        }
    }
    out
}

#[inline]
fn make_string_array(env: &mut Env<'_>, items: &[String]) -> jobjectArray {
    let Ok(empty) = env.new_string("") else {
        return std::ptr::null_mut();
    };
    let Ok(arr) = JObjectArray::<JString>::new(env, items.len(), &empty) else {
        env.delete_local_ref(empty);
        return std::ptr::null_mut();
    };
    env.delete_local_ref(empty);
    for (i, s) in items.iter().enumerate() {
        if let Ok(js) = env.new_string(s) {
            let _ = arr.set_element(env, i, &js);
            env.delete_local_ref(js);
        }
    }
    arr.into_raw()
}

#[inline]
fn make_long_array(env: &mut Env<'_>, vals: &[jlong]) -> jlongArray {
    let Ok(arr) = env.new_long_array(vals.len()) else {
        return std::ptr::null_mut();
    };
    let _ = arr.set_region(env, 0, vals);
    arr.into_raw()
}

#[inline]
fn make_int_array(env: &mut Env<'_>, vals: &[jint]) -> jintArray {
    let Ok(arr) = env.new_int_array(vals.len()) else {
        return std::ptr::null_mut();
    };
    let _ = arr.set_region(env, 0, vals);
    arr.into_raw()
}

#[inline]
fn make_float_array(env: &mut Env<'_>, vals: &[jfloat]) -> jfloatArray {
    let Ok(arr) = env.new_float_array(vals.len()) else {
        return std::ptr::null_mut();
    };
    let _ = arr.set_region(env, 0, vals);
    arr.into_raw()
}

/// Allocates a JVM-owned `DirectByteBuffer` via `ByteBuffer.allocateDirect(len)` and copies
/// `data` into it. Because ART's GC owns the backing native memory, concurrent `closeDirectory` /
/// `closeWorkbook` or rapid overlapping viewport calls can NEVER cause a Use-After-Free.
fn alloc_jvm_direct_buffer(env: &mut Env<'_>, data: &[u8]) -> jobject {
    if data.is_empty() || data.len() > i32::MAX as usize {
        return std::ptr::null_mut();
    }
    let Ok(cls) = env.find_class(jni_str!("java/nio/ByteBuffer")) else {
        return std::ptr::null_mut();
    };
    let Ok(val) = env.call_static_method(
        &cls,
        jni_str!("allocateDirect"),
        jni_sig!("(I)Ljava/nio/ByteBuffer;"),
        &[JValue::Int(data.len() as jint)],
    ) else {
        return std::ptr::null_mut();
    };
    let Ok(obj) = val.l() else {
        return std::ptr::null_mut();
    };
    if obj.is_null() {
        return std::ptr::null_mut();
    }
    let Ok(jbuf) = env.cast_local::<JByteBuffer>(obj) else {
        return std::ptr::null_mut();
    };
    let Ok(ptr) = env.get_direct_buffer_address(&jbuf) else {
        return std::ptr::null_mut();
    };
    if ptr.is_null() {
        return std::ptr::null_mut();
    }
    // SAFETY: `ByteBuffer.allocateDirect(data.len())` allocated a valid non-null native buffer
    // of `data.len()` bytes, non-overlapping with `data`.
    unsafe {
        std::ptr::copy_nonoverlapping(data.as_ptr(), ptr, data.len());
    }
    jbuf.into_raw()
}

// ============================================================================
// Engine Lifecycle & Diagnostics
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_initEngine<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    cache_dir: JString<'local>,
    index_dir: JString<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        #[cfg(target_os = "android")]
        {
            android_logger::init_once(
                android_logger::Config::default()
                    .with_max_level(log::LevelFilter::Info)
                    .with_tag("VeloxCore"),
            );
        }

        if let Some(cdir) = get_string(env, &cache_dir) {
            *REGISTRY.cache_dir.write() = Some(PathBuf::from(cdir));
        }

        if let Some(idir) = get_string(env, &index_dir) {
            *REGISTRY.index_dir.write() = Some(PathBuf::from(idir));
        }

        JNI_TRUE
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getEngineStats<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jstring {
    with_env_safe(unowned_env, |env| {
        let (cache_entries, cache_bytes) = REGISTRY
            .thumb_cache
            .read()
            .as_ref()
            .map(|c| {
                let s = c.stats();
                (s.entries, s.db_bytes)
            })
            .unwrap_or((0, 0));

        let (index_docs, is_indexing) = REGISTRY
            .search_index
            .read()
            .as_ref()
            .map(|idx| (idx.doc_count(), idx.is_indexing()))
            .unwrap_or((0, false));

        let ufs_threads = UFS_IO_POOL.worker_count();
        let root_fast_path = fs_ops::is_data_media_accessible();

        #[cfg(unix)]
        let page_size = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
        #[cfg(not(unix))]
        let page_size = 4096i64;

        let arch = std::env::consts::ARCH;
        let payload = format!(
            "{cache_entries}|{cache_bytes}|{index_docs}|{}|{ufs_threads}|{}|{arch}|{page_size}",
            if is_indexing { 1 } else { 0 },
            if root_fast_path { 1 } else { 0 }
        );
        new_jstring(env, &payload)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_clearThumbnailCache<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jboolean {
    let ok = get_or_init_thumb_cache()
        .map(|c| c.clear().is_ok())
        .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_bumpScrollGeneration<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jlong {
    bump_scroll_generation() as jlong
}

// ============================================================================
// SoA Directory Engine & Zero-Copy DirectByteBuffer Window
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openDirectory<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    sort_mode: jint,
    descending: jboolean,
    folders_first: jboolean,
    show_hidden: jboolean,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(path_str) = get_string(env, &path) else {
            return 0;
        };
        let mode = SortMode::from_i32(sort_mode);
        let Ok((mut snap, remaining_reader)) = DirectorySnapshot::scan_initial(&path_str, show_hidden, 256) else {
            return 0;
        };
        snap.apply_sort_and_filter_nonblocking(mode, descending, folders_first, "");

        let needs_bg_stat = matches!(mode, SortMode::Size | SortMode::Mtime);
        let needs_bg = remaining_reader.is_some() || needs_bg_stat;

        let session = Arc::new(DirectorySession {
            snap: Mutex::new(snap),
            cancelled: AtomicBool::new(false),
            scan_complete: AtomicBool::new(!needs_bg),
            stat_running: AtomicBool::new(needs_bg_stat),
            revision: AtomicU64::new(1),
        });

        let id = next_handle();
        REGISTRY.dirs.write().insert(id, Arc::clone(&session));

        if needs_bg {
            let bg_session = Arc::clone(&session);
            if std::thread::Builder::new()
                .name("velox-dir-stream".to_string())
                .spawn(move || {
                    struct StreamStatGuard {
                        session: Arc<DirectorySession>,
                        clear_stat: bool,
                    }
                    impl Drop for StreamStatGuard {
                        fn drop(&mut self) {
                            if self.clear_stat {
                                self.session.stat_running.store(false, Ordering::Release);
                            }
                        }
                    }
                    let _stat_guard = StreamStatGuard {
                        session: Arc::clone(&bg_session),
                        clear_stat: needs_bg_stat,
                    };
                    let t0 = std::time::Instant::now();
                    let mut last_sort_publish = std::time::Instant::now();
                    let mut dirty = false;

                    if let Some(mut reader) = remaining_reader {
                        loop {
                            if bg_session.cancelled.load(Ordering::Relaxed) {
                                return;
                            }
                            match reader.read_batch(2048) {
                                Ok((batch, is_eof)) => {
                                    if !batch.is_empty() {
                                        let mut snap = bg_session.snap.lock();
                                        snap.append_raw_batch(batch);
                                        dirty = true;
                                        if is_eof
                                            || last_sort_publish.elapsed()
                                                >= std::time::Duration::from_millis(180)
                                        {
                                            snap.reapply_current_sort_and_filter_nonblocking();
                                            snap.scan_micros = t0.elapsed().as_micros() as u64;
                                            bg_session.revision.fetch_add(1, Ordering::Release);
                                            last_sort_publish = std::time::Instant::now();
                                            dirty = false;
                                        }
                                    }
                                    if is_eof {
                                        if dirty {
                                            let mut snap = bg_session.snap.lock();
                                            snap.reapply_current_sort_and_filter_nonblocking();
                                            snap.scan_micros = t0.elapsed().as_micros() as u64;
                                            bg_session.revision.fetch_add(1, Ordering::Release);
                                            dirty = false;
                                        }
                                        break;
                                    }
                                }
                                Err(_) => break,
                            }
                        }
                    }

                    // If sorting by Size/Mtime, populate metadata lock-free in batches of 512,
                    // throttling re-sorts to every ~200 ms + final sort to avoid O(N^2 log N).
                    if needs_bg_stat {
                        last_sort_publish = std::time::Instant::now();
                        loop {
                            if bg_session.cancelled.load(Ordering::Relaxed) {
                                return;
                            }
                            let (dfd, dir_path, items) = {
                                let snap = bg_session.snap.lock();
                                snap.collect_pending_batch(512)
                            };
                            if items.is_empty() {
                                break;
                            }
                            let results =
                                DirectorySnapshot::run_stat_batch_lockfree(dfd, &dir_path, &items);
                            if bg_session.cancelled.load(Ordering::Relaxed) {
                                return;
                            }
                            let mut snap = bg_session.snap.lock();
                            snap.commit_stat_results(results);
                            dirty = true;
                            if last_sort_publish.elapsed() >= std::time::Duration::from_millis(200)
                            {
                                snap.reapply_current_sort_and_filter_nonblocking();
                                bg_session.revision.fetch_add(1, Ordering::Release);
                                last_sort_publish = std::time::Instant::now();
                                dirty = false;
                            }
                        }
                        if dirty {
                            let mut snap = bg_session.snap.lock();
                            snap.reapply_current_sort_and_filter_nonblocking();
                        }
                    }

                    bg_session.scan_complete.store(true, Ordering::Release);
                    bg_session.revision.fetch_add(1, Ordering::Release);
                })
                .is_err()
            {
                if needs_bg_stat {
                    session.stat_running.store(false, Ordering::Release);
                }
                session.scan_complete.store(true, Ordering::Release);
            }
        }

        id
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_closeDirectory<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session_id: jlong,
) {
    if let Some(session) = REGISTRY.dirs.write().remove(&session_id) {
        session.cancelled.store(true, Ordering::Relaxed);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getDirectoryStats<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session_id: jlong,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(session) = REGISTRY.dirs.read().get(&session_id).cloned() else {
            return std::ptr::null_mut();
        };
        let snap = session.snap.lock();
        let rev = session.revision.load(Ordering::Acquire) as jlong;
        let complete = if session.scan_complete.load(Ordering::Acquire) {
            1
        } else {
            0
        };
        let vals: [jlong; 6] = [
            snap.total_count() as jlong,
            snap.visible_count() as jlong,
            snap.scan_micros as jlong,
            snap.sort_micros as jlong,
            rev,
            complete,
        ];
        make_long_array(env, &vals)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_sortAndFilterDirectory<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    sort_mode: jint,
    descending: jboolean,
    folders_first: jboolean,
    filter: JString<'local>,
) -> jint {
    with_env_safe(unowned_env, |env| {
        let filter_str = get_string(env, &filter).unwrap_or_default();
        let Some(session) = REGISTRY.dirs.read().get(&session_id).cloned() else {
            return 0;
        };
        let mode = SortMode::from_i32(sort_mode);
        let vis = {
            let mut snap = session.snap.lock();
            snap.apply_sort_and_filter_nonblocking(mode, descending, folders_first, &filter_str);
            snap.visible_count() as jint
        };
        session.revision.fetch_add(1, Ordering::Release);

        // If user switched to Size/Mtime sort and pending entries exist, stat lock-free in background.
        // Guard with `stat_running` so rapid typing/sorting never spawns duplicate stat workers.
        if matches!(mode, SortMode::Size | SortMode::Mtime) {
            let has_pending = {
                let snap = session.snap.lock();
                !snap.collect_pending_batch(1).2.is_empty()
            };
            if has_pending
                && session
                    .stat_running
                    .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
                    .is_ok()
            {
                session.scan_complete.store(false, Ordering::Release);
                let bg_session = Arc::clone(&session);
                if std::thread::Builder::new()
                    .name("velox-dir-stat".to_string())
                    .spawn(move || {
                        struct StatGuard(Arc<DirectorySession>);
                        impl Drop for StatGuard {
                            fn drop(&mut self) {
                                self.0.stat_running.store(false, Ordering::Release);
                            }
                        }
                        let _guard = StatGuard(Arc::clone(&bg_session));
                        let mut last_sort_publish = std::time::Instant::now();
                        let mut dirty = false;
                        loop {
                            if bg_session.cancelled.load(Ordering::Relaxed) {
                                return;
                            }
                            let (dfd, dir_path, items) = {
                                let snap = bg_session.snap.lock();
                                snap.collect_pending_batch(512)
                            };
                            if items.is_empty() {
                                break;
                            }
                            let results =
                                DirectorySnapshot::run_stat_batch_lockfree(dfd, &dir_path, &items);
                            if bg_session.cancelled.load(Ordering::Relaxed) {
                                return;
                            }
                            let mut snap = bg_session.snap.lock();
                            snap.commit_stat_results(results);
                            dirty = true;
                            if last_sort_publish.elapsed() >= std::time::Duration::from_millis(200)
                            {
                                snap.reapply_current_sort_and_filter_nonblocking();
                                bg_session.revision.fetch_add(1, Ordering::Release);
                                last_sort_publish = std::time::Instant::now();
                                dirty = false;
                            }
                        }
                        if dirty {
                            let mut snap = bg_session.snap.lock();
                            snap.reapply_current_sort_and_filter_nonblocking();
                        }
                        bg_session.scan_complete.store(true, Ordering::Release);
                        bg_session.revision.fetch_add(1, Ordering::Release);
                    })
                    .is_err()
                {
                    session.stat_running.store(false, Ordering::Release);
                }
            }
        }
        vis
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_statVisibleWindow<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    start: jint,
    count: jint,
    margin: jint,
) -> jint {
    let Some(session) = REGISTRY.dirs.read().get(&session_id).cloned() else {
        return 0;
    };
    let (dfd, dir_path, items) = {
        let snap = session.snap.lock();
        snap.collect_pending_window(
            start.max(0) as usize,
            count.max(0) as usize,
            margin.max(0) as usize,
        )
    };
    if items.is_empty() {
        return 0;
    }
    let results = DirectorySnapshot::run_stat_batch_lockfree(dfd, &dir_path, &items);
    if session.cancelled.load(Ordering::Relaxed) {
        return 0;
    }
    let mut snap = session.snap.lock();
    snap.commit_stat_results(results) as jint
}

/// Zero-alloc viewport fill into a Kotlin-owned reusable `DirectByteBuffer`.
/// Returns positive byte length written on success, or `-required_len` if `out_buf` needs growing.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_fillVisibleWindowBuffer<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    start: jint,
    count: jint,
    out_buf: JByteBuffer<'local>,
) -> jint {
    with_env_safe(unowned_env, |env| {
        let Some(session) = REGISTRY.dirs.read().get(&session_id).cloned() else {
            return 0;
        };
        let Ok(ptr) = env.get_direct_buffer_address(&out_buf) else {
            return 0;
        };
        let Ok(cap) = env.get_direct_buffer_capacity(&out_buf) else {
            return 0;
        };
        if ptr.is_null() {
            return 0;
        }
        let mut snap = session.snap.lock();
        let slice = snap.pack_visible_window_slice(start.max(0) as usize, count.max(0) as usize);
        if slice.len() > cap {
            return -(slice.len() as jint);
        }
        unsafe {
            std::ptr::copy_nonoverlapping(slice.as_ptr(), ptr, slice.len());
        }
        slice.len() as jint
    })
}

/// Returns all visible `entryId`s in a single JNI call (avoids packing window buffers for Select All).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getAllVisibleEntryIds<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session_id: jlong,
) -> jintArray {
    with_env_safe(unowned_env, |env| {
        let Some(session) = REGISTRY.dirs.read().get(&session_id).cloned() else {
            return std::ptr::null_mut();
        };
        let snap = session.snap.lock();
        let ids: Vec<jint> = snap.visible_order.iter().map(|&id| id as jint).collect();
        make_int_array(env, &ids)
    })
}

/// Decodes a thumbnail directly into a Kotlin `Bitmap` via `AndroidBitmap_lockPixels`
/// Returns `1` on success, `0` on cancel/decode error, `-1` if `lockPixels` failed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_decodeThumbIntoBitmap<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    max_dim: jint,
    use_cache: jboolean,
    expected_scroll_gen: jlong,
    out_bitmap: jni::objects::JObject<'local>,
) -> jint {
    #[cfg(target_os = "android")]
    {
        return with_env_safe(unowned_env, |env| {
            if expected_scroll_gen > 0
                && (expected_scroll_gen as u64) < current_scroll_generation()
            {
                return 0;
            }
            let Some(p) = get_string(env, &path) else {
                return 0;
            };
            let cache = if use_cache { get_or_init_thumb_cache() } else { None };
            let Ok(img) = image_decoder::decode_image_or_thumb(
                &p,
                max_dim.max(0) as u32,
                use_cache,
                cache.as_deref(),
            ) else {
                return 0;
            };
            let ok = unsafe {
                image_decoder::android_ndk_decode::copy_center_crop_rgba_into_android_bitmap(
                    env.get_raw(),
                    out_bitmap.as_raw(),
                    &img.rgba,
                    img.width,
                    img.height,
                )
            };
            if ok { 1 } else { -1 }
        });
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (unowned_env, path, max_dim, use_cache, expected_scroll_gen, out_bitmap);
        0
    }
}

/// Renders only page 0 of a PDF via zero-copy mmap (0 worker threads spawned, persistent `redb` cache)
/// directly into `out_bitmap` via `AndroidBitmap_lockPixels`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_decodePdfThumbIntoBitmap<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    max_dim: jint,
    use_cache: jboolean,
    expected_scroll_gen: jlong,
    out_bitmap: JObject<'local>,
) -> jboolean {
    #[cfg(target_os = "android")]
    {
        return with_env_safe(unowned_env, |env| {
            if out_bitmap.is_null() {
                return JNI_FALSE;
            }
            if expected_scroll_gen > 0
                && (expected_scroll_gen as u64) < current_scroll_generation()
            {
                return JNI_FALSE;
            }
            let Some(p) = get_string(env, &path) else {
                return JNI_FALSE;
            };
            let tag_dim = max_dim.clamp(64, 512) as u32;
            let cache = if use_cache { get_or_init_thumb_cache() } else { None };
            let key_meta = image_decoder::file_cache_key_meta(&p).ok();

            if let (Some(c), Some((inode, mtime, size))) = (cache.as_deref(), key_meta) {
                if let Some(hit) = c.get(inode, mtime, size, tag_dim) {
                    let ok = unsafe {
                        image_decoder::android_ndk_decode::copy_center_crop_rgba_into_android_bitmap(
                            env.get_raw(),
                            out_bitmap.as_raw(),
                            &hit.rgba,
                            hit.width,
                            hit.height,
                        )
                    };
                    if ok {
                        return JNI_TRUE;
                    }
                }
            }

            let Ok(bmp) = crate::pdf_viewer::render_first_page_thumbnail_mmap(&p, tag_dim) else {
                return JNI_FALSE;
            };
            let rgba = bmp.pixmap.data_as_u8_slice();
            if let (Some(c), Some((inode, mtime, size))) = (cache.as_deref(), key_meta) {
                let _ = c.put(inode, mtime, size, tag_dim, bmp.width, bmp.height, rgba);
            }
            let ok = unsafe {
                image_decoder::android_ndk_decode::copy_center_crop_rgba_into_android_bitmap(
                    env.get_raw(),
                    out_bitmap.as_raw(),
                    rgba,
                    bmp.width,
                    bmp.height,
                )
            };
            if ok { JNI_TRUE } else { JNI_FALSE }
        });
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (unowned_env, path, max_dim, use_cache, expected_scroll_gen, out_bitmap);
        JNI_FALSE
    }
}

/// Checks persistent `redb` cache for `(path, max_dim)` and populates `out_bitmap` on hit.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getCachedThumbIntoBitmap<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    max_dim: jint,
    expected_scroll_gen: jlong,
    out_bitmap: JObject<'local>,
) -> jboolean {
    #[cfg(target_os = "android")]
    {
        return with_env_safe(unowned_env, |env| {
            if out_bitmap.is_null() {
                return JNI_FALSE;
            }
            if expected_scroll_gen > 0
                && (expected_scroll_gen as u64) < current_scroll_generation()
            {
                return JNI_FALSE;
            }
            let Some(p) = get_string(env, &path) else {
                return JNI_FALSE;
            };
            let Some(cache) = get_or_init_thumb_cache() else {
                return JNI_FALSE;
            };
            let Ok((inode, mtime, size)) = image_decoder::file_cache_key_meta(&p) else {
                return JNI_FALSE;
            };
            let Some(hit) = cache.get(inode, mtime, size, max_dim.clamp(1, 512) as u32) else {
                return JNI_FALSE;
            };
            let ok = unsafe {
                image_decoder::android_ndk_decode::copy_center_crop_rgba_into_android_bitmap(
                    env.get_raw(),
                    out_bitmap.as_raw(),
                    &hit.rgba,
                    hit.width,
                    hit.height,
                )
            };
            if ok { JNI_TRUE } else { JNI_FALSE }
        });
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (unowned_env, path, max_dim, expected_scroll_gen, out_bitmap);
        JNI_FALSE
    }
}

/// Persists a Kotlin-decoded `ARGB_8888` thumbnail (Video/APK) into the asynchronous `redb` cache.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_putCachedThumbFromBitmap<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    max_dim: jint,
    bitmap: JObject<'local>,
) {
    #[cfg(target_os = "android")]
    {
        with_env_safe(unowned_env, |env| {
            if bitmap.is_null() {
                return;
            }
            let Some(p) = get_string(env, &path) else {
                return;
            };
            let Some(cache) = get_or_init_thumb_cache() else {
                return;
            };
            let Ok((inode, mtime, size)) = image_decoder::file_cache_key_meta(&p) else {
                return;
            };
            let Some((w, h, rgba)) = (unsafe {
                image_decoder::android_ndk_decode::read_rgba_from_android_bitmap(
                    env.get_raw(),
                    bitmap.as_raw(),
                )
            }) else {
                return;
            };
            let _ = cache.put(inode, mtime, size, max_dim.clamp(1, 512) as u32, w, h, &rgba);
        });
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (unowned_env, path, max_dim, bitmap);
    }
}

/// Memory-safe JVM-owned `DirectByteBuffer` window: copies the packed viewport (~5–40 KB) into
/// a JVM-managed direct buffer while holding the lock, eliminating any Use-After-Free risk.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getVisibleWindowBuffer<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    start: jint,
    count: jint,
) -> jobject {
    with_env_safe(unowned_env, |env| {
        let Some(session) = REGISTRY.dirs.read().get(&session_id).cloned() else {
            return std::ptr::null_mut();
        };
        let buf = {
            let mut snap = session.snap.lock();
            snap.pack_visible_window_slice(start.max(0) as usize, count.max(0) as usize)
                .to_vec()
        };
        alloc_jvm_direct_buffer(env, &buf)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getEntryFullPath<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    entry_id: jint,
) -> jstring {
    with_env_safe(unowned_env, |env| {
        let Some(session) = REGISTRY.dirs.read().get(&session_id).cloned() else {
            return std::ptr::null_mut();
        };
        let snap = session.snap.lock();
        match snap.full_path_for_entry(entry_id.max(0) as usize) {
            Some(p) => new_jstring(env, &p),
            None => std::ptr::null_mut(),
        }
    })
}

// ============================================================================
// Real-time `rustix::fs::inotify` Watcher
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_watchDirectory<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return 0;
        };
        let watcher = Arc::new(DirectoryWatcher::start(&p));
        let id = next_handle();
        REGISTRY.watches.write().insert(id, watcher);
        id
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getWatchEpoch<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    watch_id: jlong,
) -> jlong {
    REGISTRY
        .watches
        .read()
        .get(&watch_id)
        .map(|w| w.change_epoch() as jlong)
        .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_stopWatch<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    watch_id: jlong,
) {
    if let Some(w) = REGISTRY.watches.write().remove(&watch_id) {
        w.stop();
    }
}

// ============================================================================
// POSIX Filesystem Operations
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getStorageSpace<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return std::ptr::null_mut();
        };
        let Ok(sp) = fs_ops::storage_space(&p) else {
            return std::ptr::null_mut();
        };
        let vals: [jlong; 3] = [
            sp.total_bytes as jlong,
            sp.available_bytes as jlong,
            sp.free_bytes as jlong,
        ];
        make_long_array(env, &vals)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_createDirectory<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return JNI_FALSE;
        };
        if fs_ops::create_dir(&p).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renameEntry<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    from: JString<'local>,
    to: JString<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        let (Some(f), Some(t)) = (get_string(env, &from), get_string(env, &to)) else {
            return JNI_FALSE;
        };
        if fs_ops::rename_entry(&f, &t).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_deleteEntry<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return JNI_FALSE;
        };
        if fs_ops::delete_entry(&p).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_copyEntry<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    src: JString<'local>,
    dst: JString<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        let (Some(s), Some(d)) = (get_string(env, &src), get_string(env, &dst)) else {
            return JNI_FALSE;
        };
        if fs_ops::copy_entry(&s, &d).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_moveEntry<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    src: JString<'local>,
    dst: JString<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        let (Some(s), Some(d)) = (get_string(env, &src), get_string(env, &dst)) else {
            return JNI_FALSE;
        };
        if fs_ops::move_entry(&s, &d).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_inspectFile<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jstring {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return std::ptr::null_mut();
        };
        let Ok(d) = fs_ops::inspect_file(&p) else {
            return std::ptr::null_mut();
        };
        let payload = format!(
            "{}|{}|{}|{}|{}|{:o}|{}|{}",
            d.size,
            d.mtime,
            d.inode,
            if d.is_dir { 1 } else { 0 },
            if d.is_symlink { 1 } else { 0 },
            d.mode & 0o7777,
            if d.is_binary { 1 } else { 0 },
            d.quick_hash_hex
        );
        new_jstring(env, &payload)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_isDataMediaAccessible<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jboolean {
    if fs_ops::is_data_media_accessible() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

// ============================================================================
// Massive `mmap` + NEON Text & Hex Viewer
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openTextDocument<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return 0;
        };
        let Ok(doc) = MappedDocument::open(&p) else {
            return 0;
        };
        let id = next_handle();
        REGISTRY.docs.write().insert(id, Arc::new(doc));
        id
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openTextDocumentFd<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
) -> jlong {
    let cache_dir = REGISTRY.cache_dir.read().clone();
    let Ok(doc) = MappedDocument::open_fd(fd, cache_dir.as_deref()) else {
        return 0;
    };
    let id = next_handle();
    REGISTRY.docs.write().insert(id, Arc::new(doc));
    id
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_closeTextDocument<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) {
    REGISTRY.docs.write().remove(&doc_id);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getTextDocumentInfo<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let vals: [jlong; 7] = [
            doc.file_size as jlong,
            doc.line_count() as jlong,
            if doc.is_binary { 1 } else { 0 },
            if doc.is_index_complete() { 1 } else { 0 },
            doc.open_micros as jlong,
            doc.index_micros() as jlong,
            doc.indexed_bytes() as jlong,
        ];
        make_long_array(env, &vals)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_readTextLines<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    start_line: jlong,
    count: jint,
    max_line_bytes: jint,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let lines = doc.read_lines(
            start_line.max(0) as u64,
            count.max(0) as usize,
            max_line_bytes.max(64) as usize,
        );
        make_string_array(env, &lines)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_readHexSlice<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    offset: jlong,
    length: jint,
) -> jbyteArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let bytes = doc.read_raw_slice(offset.max(0) as u64, length.max(0) as usize);
        env.byte_array_from_slice(&bytes)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_startTextSearch<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    query: JString<'local>,
    case_sensitive: jboolean,
    whole_word: jboolean,
    is_regex: jboolean,
    ignore_accents: jboolean,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(q) = get_string(env, &query) else {
            return 0;
        };
        let Some(doc) = REGISTRY.docs.read().get(&doc_id).cloned() else {
            return 0;
        };
        doc.start_search_async(
            q,
            case_sensitive,
            whole_word,
            is_regex,
            ignore_accents,
        ) as jlong
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_cancelTextSearch<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) {
    if let Some(doc) = REGISTRY.docs.read().get(&doc_id).cloned() {
        doc.cancel_search();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getTextSearchStatus<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    search_gen: jlong,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let (count, complete) = doc.get_search_status(search_gen.max(0) as u64);
        let vals: [jlong; 2] = [count as jlong, if complete { 1 } else { 0 }];
        make_long_array(env, &vals)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getTextSearchHit<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    search_gen: jlong,
    hit_index: jint,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Some(hit) = doc.get_search_hit(search_gen.max(0) as u64, hit_index.max(0) as usize)
        else {
            return std::ptr::null_mut();
        };
        let vals: [jlong; 5] = [
            hit.byte_offset as jlong,
            hit.match_byte_len as jlong,
            hit.line_number as jlong,
            hit.col_char_start as jlong,
            hit.col_char_end as jlong,
        ];
        make_long_array(env, &vals)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getTextLineHighlights<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    search_gen: jlong,
    start_line: jlong,
    line_count: jint,
    active_hit_index: jint,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let flat = doc.get_line_highlights(
            search_gen.max(0) as u64,
            start_line.max(0) as u64,
            line_count.max(0) as u64,
            active_hit_index as i64,
        );
        make_long_array(env, &flat)
    })
}

// ============================================================================
// Image Decoder (`zune-jpeg`, `png`, `AImageDecoder` + `AHardwareBuffer`, `redb`+`lz4_flex`)
// ============================================================================

/// Returns `[w: u32, h: u32, origW: u32, origH: u32, decodeMicros: u32, flags: u32]` (24 bytes LE)
/// followed directly by RGBA8888 pixels. `flags & 1` = cache hit.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_decodeImageRgba<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    max_dim: jint,
    use_cache: jboolean,
    expected_scroll_gen: jlong,
) -> jbyteArray {
    with_env_safe(unowned_env, |env| {
        if expected_scroll_gen > 0 && (expected_scroll_gen as u64) < current_scroll_generation() {
            return std::ptr::null_mut();
        }
        let Some(p) = get_string(env, &path) else {
            return std::ptr::null_mut();
        };
        let cache = if use_cache { get_or_init_thumb_cache() } else { None };
        let Ok(img) = image_decoder::decode_image_or_thumb(
            &p,
            max_dim.max(0) as u32,
            use_cache,
            cache.as_deref(),
        ) else {
            return std::ptr::null_mut();
        };

        let mut out = Vec::with_capacity(24 + img.rgba.len());
        out.extend_from_slice(&img.width.to_le_bytes());
        out.extend_from_slice(&img.height.to_le_bytes());
        out.extend_from_slice(&img.orig_width.to_le_bytes());
        out.extend_from_slice(&img.orig_height.to_le_bytes());
        out.extend_from_slice(&(img.decode_micros.min(u32::MAX as u64) as u32).to_le_bytes());
        let flags: u32 = if img.from_cache { 1 } else { 0 };
        out.extend_from_slice(&flags.to_le_bytes());
        out.extend_from_slice(&img.rgba);

        env.byte_array_from_slice(&out)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_decodeImageFdRgba<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    max_dim: jint,
) -> jbyteArray {
    with_env_safe(unowned_env, |env| {
        let Ok(img) = image_decoder::decode_image_fd_rgba(fd, max_dim.max(0) as u32) else {
            return std::ptr::null_mut();
        };
        let mut out = Vec::with_capacity(24 + img.rgba.len());
        out.extend_from_slice(&img.width.to_le_bytes());
        out.extend_from_slice(&img.height.to_le_bytes());
        out.extend_from_slice(&img.orig_width.to_le_bytes());
        out.extend_from_slice(&img.orig_height.to_le_bytes());
        out.extend_from_slice(&(img.decode_micros.min(u32::MAX as u64) as u32).to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(&img.rgba);

        env.byte_array_from_slice(&out)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut())
    })
}

/// Zero-copy GPU HardwareBuffer decode path (`AImageDecoder` + `AHardwareBuffer_toHardwareBuffer`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_decodeImageHardwareBuffer<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    max_dim: jint,
    out_meta: JIntArray<'local>,
) -> jobject {
    #[cfg(target_os = "android")]
    {
        return with_env_safe(unowned_env, |env| {
            if out_meta.is_null() || out_meta.len(env).unwrap_or(0) < 4 {
                return std::ptr::null_mut();
            }
            let Some(p) = get_string(env, &path) else {
                return std::ptr::null_mut();
            };
            let raw_env = env.get_raw();
            let res = unsafe {
                image_decoder::android_ndk_decode::decode_to_hardware_buffer(
                    raw_env,
                    &p,
                    max_dim.max(0) as u32,
                )
            };
            if let Some((java_hb, w, h, ow, oh)) = res {
                let meta = [w as jint, h as jint, ow as jint, oh as jint];
                let _ = out_meta.set_region(env, 0, &meta);
                return java_hb;
            }
            std::ptr::null_mut()
        });
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (unowned_env, path, max_dim, out_meta);
        std::ptr::null_mut()
    }
}

/// Zero-copy GPU HardwareBuffer decode directly from a `content://` raw File Descriptor!
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_decodeImageFdHardwareBuffer<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    max_dim: jint,
    out_meta: JIntArray<'local>,
) -> jobject {
    #[cfg(target_os = "android")]
    {
        return with_env_safe(unowned_env, |env| {
            if out_meta.is_null() || out_meta.len(env).unwrap_or(0) < 4 {
                return std::ptr::null_mut();
            }
            let raw_env = env.get_raw();
            let res = unsafe {
                image_decoder::android_ndk_decode::decode_fd_to_hardware_buffer(
                    raw_env,
                    fd,
                    max_dim.max(0) as u32,
                )
            };
            if let Some((java_hb, w, h, ow, oh)) = res {
                let meta = [w as jint, h as jint, ow as jint, oh as jint];
                let _ = out_meta.set_region(env, 0, &meta);
                return java_hb;
            }
            std::ptr::null_mut()
        });
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (unowned_env, fd, max_dim, out_meta);
        std::ptr::null_mut()
    }
}

// ============================================================================
// Pure-Rust `hayro` PDF Vector Viewport Renderer + Text Search (Zero-Copy mmap + FD)
// ============================================================================

const PDF_ERR_PASSWORD_REQUIRED: jlong = -2;

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openPdfDocument<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    password: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return 0;
        };
        let pw = get_string(env, &password).unwrap_or_default();
        match PdfDocumentHandle::open_with_password(&p, &pw) {
            Ok(pdf) => {
                let id = next_handle();
                REGISTRY.pdfs.write().insert(id, Arc::new(pdf));
                id
            }
            Err(crate::pdf_viewer::PdfOpenError::PasswordRequired) => PDF_ERR_PASSWORD_REQUIRED,
            Err(_) => 0,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openPdfDocumentFd<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    password: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let pw = get_string(env, &password).unwrap_or_default();
        let cache_dir = REGISTRY.cache_dir.read().clone();
        match PdfDocumentHandle::open_fd_with_password(fd, &pw, cache_dir.as_deref()) {
            Ok(pdf) => {
                let id = next_handle();
                REGISTRY.pdfs.write().insert(id, Arc::new(pdf));
                id
            }
            Err(crate::pdf_viewer::PdfOpenError::PasswordRequired) => PDF_ERR_PASSWORD_REQUIRED,
            Err(_) => 0,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_closePdfDocument<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
) {
    REGISTRY.pdfs.write().remove(&pdf_id);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfPageCount<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
) -> jint {
    REGISTRY
        .pdfs
        .read()
        .get(&pdf_id)
        .map(|p| p.page_count() as jint)
        .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfGeometry<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let flat = pdf.flat_geometry();
        make_float_array(env, &flat)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfPageSize<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Some((w, h)) = pdf.page_size_points(page_index.max(0) as usize) else {
            return std::ptr::null_mut();
        };
        make_float_array(env, &[w, h])
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renderPdfFullPage<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
    target_width: jint,
) -> jbyteArray {
    with_env_safe(unowned_env, |env| {
        let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Ok(bmp) = pdf.render_full_page(page_index.max(0) as usize, target_width.max(64) as u32)
        else {
            return std::ptr::null_mut();
        };
        pack_pdf_bitmap(env, &bmp)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renderPdfRegion<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
    scale: jfloat,
    viewport_x: jfloat,
    viewport_y: jfloat,
    viewport_w: jint,
    viewport_h: jint,
) -> jbyteArray {
    with_env_safe(unowned_env, |env| {
        let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Ok(bmp) = pdf.render_region(
            page_index.max(0) as usize,
            scale,
            viewport_x,
            viewport_y,
            viewport_w.max(16) as u32,
            viewport_h.max(16) as u32,
        ) else {
            return std::ptr::null_mut();
        };
        pack_pdf_bitmap(env, &bmp)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_bumpPdfRenderGen<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
) -> jlong {
    REGISTRY
        .pdfs
        .read()
        .get(&pdf_id)
        .map(|pdf| pdf.bump_render_gen() as jlong)
        .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renderPdfFullPageIntoBitmap<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
    target_width: jint,
    high_priority: jboolean,
    expected_gen: jlong,
    out_bitmap: JObject<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        #[cfg(target_os = "android")]
        {
            if out_bitmap.is_null() {
                return false;
            }
            let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
                return false;
            };
            let Ok(bmp) = pdf.render_full_page_with_priority(
                page_index.max(0) as usize,
                target_width.max(64) as u32,
                high_priority,
                expected_gen.max(0) as u64,
            ) else {
                return false;
            };
            unsafe {
                crate::image_decoder::android_ndk_decode::copy_rgba_into_android_bitmap(
                    env.get_raw(),
                    out_bitmap.as_raw(),
                    bmp.pixmap.data_as_u8_slice(),
                    bmp.width,
                    bmp.height,
                )
            }
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = (env, pdf_id, page_index, target_width, high_priority, expected_gen, out_bitmap);
            false
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renderPdfRegionIntoBitmap<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
    scale: jfloat,
    viewport_x: jfloat,
    viewport_y: jfloat,
    viewport_w: jint,
    viewport_h: jint,
    high_priority: jboolean,
    expected_gen: jlong,
    out_bitmap: JObject<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        #[cfg(target_os = "android")]
        {
            if out_bitmap.is_null() {
                return false;
            }
            let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
                return false;
            };
            let Ok(bmp) = pdf.render_region_with_priority(
                page_index.max(0) as usize,
                scale,
                viewport_x,
                viewport_y,
                viewport_w.max(16) as u32,
                viewport_h.max(16) as u32,
                high_priority,
                expected_gen.max(0) as u64,
            ) else {
                return false;
            };
            unsafe {
                crate::image_decoder::android_ndk_decode::copy_rgba_into_android_bitmap(
                    env.get_raw(),
                    out_bitmap.as_raw(),
                    bmp.pixmap.data_as_u8_slice(),
                    bmp.width,
                    bmp.height,
                )
            }
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = (
                env,
                pdf_id,
                page_index,
                scale,
                viewport_x,
                viewport_y,
                viewport_w,
                viewport_h,
                high_priority,
                expected_gen,
                out_bitmap,
            );
            false
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_startPdfSearch<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    query: JString<'local>,
    priority_page: jint,
    case_sensitive: jboolean,
    whole_word: jboolean,
    ignore_accents: jboolean,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(q) = get_string(env, &query) else {
            return 0;
        };
        let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return 0;
        };
        pdf.start_search_async(
            q,
            priority_page.max(0) as usize,
            case_sensitive,
            whole_word,
            ignore_accents,
        ) as jlong
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_cancelPdfSearch<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
) {
    if let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() {
        pdf.cancel_search();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfSearchStatus<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    search_gen: jlong,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let (hits, idx_pages, total_pages, complete) =
            pdf.get_search_status(search_gen.max(0) as u64);
        let vals: [jlong; 4] = [
            hits as jlong,
            idx_pages as jlong,
            total_pages as jlong,
            if complete { 1 } else { 0 },
        ];
        make_long_array(env, &vals)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfPageHighlights<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    search_gen: jlong,
    page_index: jint,
    active_hit_index: jint,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let flat = pdf.get_page_highlights(
            search_gen.max(0) as u64,
            page_index.max(0) as u32,
            active_hit_index,
        );
        make_float_array(env, &flat)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfSearchHitFocus<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    search_gen: jlong,
    hit_index: jint,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Some(focus) =
            pdf.get_search_hit_focus(search_gen.max(0) as u64, hit_index.max(0) as usize)
        else {
            return std::ptr::null_mut();
        };
        make_float_array(env, &focus)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfSearchHitSnippets<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    search_gen: jlong,
    start_index: jint,
    count: jint,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(pdf) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let items = pdf.get_search_hit_snippets(
            search_gen.max(0) as u64,
            start_index.max(0) as usize,
            count.clamp(0, 500) as usize,
        );
        make_string_array(env, &items)
    })
}

fn pack_pdf_bitmap(env: &mut Env<'_>, bmp: &crate::pdf_viewer::RenderedPdfBitmap) -> jbyteArray {
    let slice = bmp.pixmap.data_as_u8_slice();
    let mut out = Vec::with_capacity(16 + slice.len());
    out.extend_from_slice(&bmp.width.to_le_bytes());
    out.extend_from_slice(&bmp.height.to_le_bytes());
    out.extend_from_slice(&(bmp.render_micros.min(u32::MAX as u64) as u32).to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes());
    out.extend_from_slice(slice);

    env.byte_array_from_slice(&out)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

// ============================================================================
// Pure-Rust `tantivy` Global Search Index
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_rebuildGlobalIndex<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
    max_entries: jint,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(root) = get_string(env, &root_path) else {
            return 0;
        };
        let Some(idx) = get_or_init_search_index() else {
            return 0;
        };
        idx.rebuild_from_root(&root, max_entries.clamp(1000, 500_000) as usize)
            .unwrap_or(0) as jlong
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_searchGlobalIndex<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    query: JString<'local>,
    limit: jint,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(q) = get_string(env, &query) else {
            return std::ptr::null_mut();
        };
        let Some(idx) = get_or_init_search_index() else {
            return std::ptr::null_mut();
        };
        let hits = idx.search(&q, limit.clamp(1, 500) as usize);
        let encoded: Vec<String> = hits
            .iter()
            .map(|h| {
                format!(
                    "{}|{}|{}|{}|{}|{}",
                    if h.is_dir { 1 } else { 0 },
                    h.category,
                    h.size,
                    h.mtime,
                    h.name.replace('|', "_"),
                    h.path
                )
            })
            .collect();
        make_string_array(env, &encoded)
    })
}

// ============================================================================
// Fase 1: Binary Sniffer & OOXML Encrypted Type Probe (`DocumentRouterActivity`)
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_sniffFilePath<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jint {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return 0;
        };
        velox_doclayout::sniff_path(&p) as jint
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_sniffFileFd<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    name_hint: JString<'local>,
) -> jint {
    with_env_safe(unowned_env, |env| {
        let hint = get_string(env, &name_hint).unwrap_or_default();
        let cdir = REGISTRY.cache_dir.read().clone();
        velox_doclayout::sniff_fd(fd, &hint, cdir.as_deref()) as jint
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_sniffEncryptedOoxmlPath<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    password: JString<'local>,
) -> jint {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return -1;
        };
        let pw = get_string(env, &password).unwrap_or_default();
        let cdir = REGISTRY.cache_dir.read().clone();
        let Ok(mapped) = velox_doclayout::SafeMappedFile::from_path(&p) else {
            return -1;
        };
        match velox_doclayout::decrypt_ooxml_to_mapped(mapped.as_bytes(), &pw, cdir.as_deref()) {
            Ok(dec) => velox_doclayout::sniff_bytes(dec.as_bytes(), &p) as jint,
            Err(velox_doclayout::DecryptError::WrongPassword) => -2,
            Err(_) => -1,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_sniffEncryptedOoxmlFd<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    password: JString<'local>,
) -> jint {
    with_env_safe(unowned_env, |env| {
        let pw = get_string(env, &password).unwrap_or_default();
        let cdir = REGISTRY.cache_dir.read().clone();
        let Ok(mapped) = velox_doclayout::SafeMappedFile::from_fd(fd, cdir.as_deref()) else {
            return -1;
        };
        match velox_doclayout::decrypt_ooxml_to_mapped(mapped.as_bytes(), &pw, cdir.as_deref()) {
            Ok(dec) => velox_doclayout::sniff_bytes(dec.as_bytes(), "") as jint,
            Err(velox_doclayout::DecryptError::WrongPassword) => -2,
            Err(_) => -1,
        }
    })
}

// ============================================================================
// Secure In-Memory Staged Handoff Registry (Zero Plaintext Password in Intent,
// Zero Double-Decryption, Safe for One-Shot Non-Reopenable `content://` Pipes)
// ============================================================================

/// Maps a POSIX file path once, sniffs its binary kind, and registers an opaque handoff token.
/// Returns `[sniffedKind, token]`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_stageFilePath<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return std::ptr::null_mut();
        };
        let Ok(mapped) = velox_doclayout::SafeMappedFile::from_path(&p) else {
            return std::ptr::null_mut();
        };
        let kind = velox_doclayout::sniff_bytes(mapped.as_bytes(), &p) as jlong;
        let token = next_handle();
        REGISTRY.staged_files.write().insert(token, (Arc::new(mapped), p));
        make_long_array(env, &[kind, token])
    })
}

/// Maps or streams a raw `content://` FD once (safe for one-shot pipes!), sniffs its binary kind,
/// and registers an opaque handoff token. Returns `[sniffedKind, token]`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_stageFileFd<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    name_hint: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let hint = get_string(env, &name_hint).unwrap_or_default();
        let cdir = REGISTRY.cache_dir.read().clone();
        let Ok(mapped) = velox_doclayout::SafeMappedFile::from_fd(fd, cdir.as_deref()) else {
            return std::ptr::null_mut();
        };
        let kind = velox_doclayout::sniff_bytes(mapped.as_bytes(), &hint) as jlong;
        let token = next_handle();
        REGISTRY
            .staged_files
            .write()
            .insert(token, (Arc::new(mapped), hint));
        make_long_array(env, &[kind, token])
    })
}

/// Decrypts an encrypted OOXML staged token ONCE in Rust, replacing the staged backing with the
/// decrypted `SafeMappedFile` on success. Never exposes the password via Android `Intent` extras!
/// Returns `[decryptedKind, token]` on success, `[-2, token]` on wrong password (keeping token alive
/// for retry), or `[-1, token]` on fatal error.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_stageDecryptToken<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    token: jlong,
    password: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let pw = get_string(env, &password).unwrap_or_default();
        let Some((mapped, hint)) = REGISTRY.staged_files.read().get(&token).cloned() else {
            return make_long_array(env, &[-1, token]);
        };
        let cdir = REGISTRY.cache_dir.read().clone();
        match velox_doclayout::decrypt_ooxml_to_mapped(mapped.as_bytes(), &pw, cdir.as_deref()) {
            Ok(dec) => {
                let kind = velox_doclayout::sniff_bytes(dec.as_bytes(), &hint) as jlong;
                let mut guard = REGISTRY.staged_files.write();
                if let Some(slot) = guard.get_mut(&token) {
                    *slot = (Arc::new(dec), hint);
                    make_long_array(env, &[kind, token])
                } else {
                    // Token was released concurrently; drop `dec` cleanly instead of leaking it.
                    make_long_array(env, &[-1, token])
                }
            }
            Err(velox_doclayout::DecryptError::WrongPassword) => make_long_array(env, &[-2, token]),
            Err(_) => make_long_array(env, &[-1, token]),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_releaseStagedToken<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    token: jlong,
) {
    if token > 0 {
        REGISTRY.staged_files.write().remove(&token);
    }
}

/// Returns a seekable POSIX path backing `token` (for `BitmapRegionDecoder` HD zoom or Android
/// `PdfRenderer` fallback when opened via `DocumentRouterActivity` from a `content://` pipe).
/// Materializes into a private temp file on demand ONLY if the staged entry has no path yet,
/// replacing the staged backing so the temp file is deleted deterministically on `releaseStagedToken`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getStagedBackingPath<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    token: jlong,
) -> jstring {
    with_env_safe(unowned_env, |env| {
        let Some((mapped, hint)) = REGISTRY.staged_files.read().get(&token).cloned() else {
            return std::ptr::null_mut();
        };
        if let Some(p) = mapped.backing_path() {
            return new_jstring(env, &p.to_string_lossy());
        }
        let cdir = REGISTRY.cache_dir.read().clone();
        let Ok(materialized) =
            velox_doclayout::SafeMappedFile::from_bytes_via_temp(mapped.as_bytes(), cdir.as_deref())
        else {
            return std::ptr::null_mut();
        };
        let path_str = materialized
            .backing_path()
            .map(|p| p.to_string_lossy().into_owned());
        {
            let mut guard = REGISTRY.staged_files.write();
            if let Some(slot) = guard.get_mut(&token) {
                *slot = (Arc::new(materialized), hint);
            } else {
                return std::ptr::null_mut();
            }
        }
        match path_str {
            Some(s) => new_jstring(env, &s),
            None => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openWorkbookStaged<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    token: jlong,
    force_csv: jboolean,
) -> jlong {
    let Some((mapped, hint)) = REGISTRY.staged_files.read().get(&token).cloned() else {
        return -1;
    };
    match WorkbookHandle::open_shared_bytes(mapped, &hint, force_csv) {
        Ok(wb) => {
            let id = next_handle();
            REGISTRY.sheets.write().insert(id, Arc::new(wb));
            id
        }
        Err(_) => -1,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openDocxStaged<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    token: jlong,
    mobile_width_pt: jfloat,
) -> jlong {
    let Some((mapped, _hint)) = REGISTRY.staged_files.read().get(&token).cloned() else {
        return -1;
    };
    let cdir = REGISTRY.cache_dir.read().clone();
    register_office_doc(velox_doclayout::open_docx_bytes(
        mapped.as_bytes(),
        None,
        mobile_width_pt,
        cdir.as_deref(),
    ))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openPptxStaged<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    token: jlong,
) -> jlong {
    let Some((mapped, _hint)) = REGISTRY.staged_files.read().get(&token).cloned() else {
        return -1;
    };
    let cdir = REGISTRY.cache_dir.read().clone();
    register_office_doc(velox_doclayout::open_pptx_bytes(
        mapped.as_bytes(),
        None,
        cdir.as_deref(),
    ))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openPdfStaged<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    token: jlong,
    password: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some((mapped, hint)) = REGISTRY.staged_files.read().get(&token).cloned() else {
            return 0;
        };
        let pw = get_string(env, &password).unwrap_or_default();
        let shared: Arc<dyn AsRef<[u8]> + Send + Sync> = mapped;
        match PdfDocumentHandle::open_shared_bytes(shared, hint, &pw) {
            Ok(pdf) => {
                let id = next_handle();
                REGISTRY.pdfs.write().insert(id, Arc::new(pdf));
                id
            }
            Err(crate::pdf_viewer::PdfOpenError::PasswordRequired) => PDF_ERR_PASSWORD_REQUIRED,
            Err(_) => 0,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openTextStaged<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    token: jlong,
) -> jlong {
    let Some((mapped, hint)) = REGISTRY.staged_files.read().get(&token).cloned() else {
        return 0;
    };
    let shared: Arc<dyn AsRef<[u8]> + Send + Sync> = mapped;
    let Ok(doc) = MappedDocument::open_shared_bytes(shared, hint) else {
        return 0;
    };
    let id = next_handle();
    REGISTRY.docs.write().insert(id, Arc::new(doc));
    id
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_decodeImageStagedRgba<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    token: jlong,
    max_dim: jint,
) -> jbyteArray {
    with_env_safe(unowned_env, |env| {
        let Some((mapped, _hint)) = REGISTRY.staged_files.read().get(&token).cloned() else {
            return std::ptr::null_mut();
        };
        let Ok(img) =
            image_decoder::decode_image_bytes_rgba(mapped.as_bytes(), max_dim.max(0) as u32)
        else {
            return std::ptr::null_mut();
        };
        let mut out = Vec::with_capacity(24 + img.rgba.len());
        out.extend_from_slice(&img.width.to_le_bytes());
        out.extend_from_slice(&img.height.to_le_bytes());
        out.extend_from_slice(&img.orig_width.to_le_bytes());
        out.extend_from_slice(&img.orig_height.to_le_bytes());
        out.extend_from_slice(&(img.decode_micros.min(u32::MAX as u64) as u32).to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(&img.rgba);

        env.byte_array_from_slice(&out)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut())
    })
}

// ============================================================================
// Fase 2: Excel / ODS / CSV Pure-Rust Sheet Engine (`velox-sheet`)
// ============================================================================

const OFFICE_ERR_PASSWORD_REQUIRED: jlong = -2;

fn open_workbook_from_mapped(
    mapped: velox_doclayout::SafeMappedFile,
    name_hint: &str,
    password: &str,
    force_csv: bool,
    cache_dir: Option<&Path>,
) -> jlong {
    let raw = mapped.as_bytes();
    let res = if !force_csv && velox_doclayout::is_encrypted_ooxml(raw) {
        if password.is_empty() {
            return OFFICE_ERR_PASSWORD_REQUIRED;
        }
        match velox_doclayout::decrypt_ooxml_to_mapped(raw, password, cache_dir) {
            Ok(dec) => WorkbookHandle::open_shared_bytes(Arc::new(dec), name_hint, false),
            Err(velox_doclayout::DecryptError::WrongPassword) => {
                return OFFICE_ERR_PASSWORD_REQUIRED;
            }
            Err(_) => return -1,
        }
    } else {
        WorkbookHandle::open_shared_bytes(Arc::new(mapped), name_hint, force_csv)
    };

    match res {
        Ok(wb) => {
            let id = next_handle();
            REGISTRY.sheets.write().insert(id, Arc::new(wb));
            id
        }
        Err(_) => -1,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openWorkbook<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    password: JString<'local>,
    force_csv: jboolean,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return -1;
        };
        let pw = get_string(env, &password).unwrap_or_default();
        let cdir = REGISTRY.cache_dir.read().clone();
        let Ok(mapped) = velox_doclayout::SafeMappedFile::from_path(&p) else {
            return -1;
        };
        open_workbook_from_mapped(mapped, &p, &pw, force_csv, cdir.as_deref())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openWorkbookFd<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    name_hint: JString<'local>,
    password: JString<'local>,
    force_csv: jboolean,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let hint = get_string(env, &name_hint).unwrap_or_default();
        let pw = get_string(env, &password).unwrap_or_default();
        let cdir = REGISTRY.cache_dir.read().clone();
        let Ok(mapped) = velox_doclayout::SafeMappedFile::from_fd(fd, cdir.as_deref()) else {
            return -1;
        };
        open_workbook_from_mapped(mapped, &hint, &pw, force_csv, cdir.as_deref())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_closeWorkbook<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
) {
    if let Some(wb) = REGISTRY.sheets.write().remove(&wb_id) {
        wb.cancel_search();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getWorkbookSheetNames<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return std::ptr::null_mut();
        };
        make_string_array(env, &wb.sheet_names)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getSheetDimensions<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
    sheet_index: jint,
) -> jintArray {
    with_env_safe(unowned_env, |env| {
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return std::ptr::null_mut();
        };
        let (mr, mc, fr, fc) = wb.get_sheet_dimensions(sheet_index.max(0) as usize);
        let data = [mr as jint, mc as jint, fr as jint, fc as jint];
        make_int_array(env, &data)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getSheetColWidths<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
    sheet_index: jint,
    start_col: jint,
    count: jint,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return std::ptr::null_mut();
        };
        let start = start_col.max(0) as usize;
        let cnt = count.clamp(0, 1024) as usize;
        let all = wb.get_col_widths(sheet_index.max(0) as usize, start + cnt);
        let widths = if start < all.len() { &all[start..] } else { &[] };
        make_float_array(env, widths)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getSheetRowHeights<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
    sheet_index: jint,
    start_row: jint,
    count: jint,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return std::ptr::null_mut();
        };
        let heights = wb.get_row_heights(
            sheet_index.max(0) as usize,
            start_row.max(0) as u32,
            count.clamp(0, 2048) as usize,
        );
        make_float_array(env, &heights)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getSheetViewportBuffer<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
    sheet_index: jint,
    first_row: jint,
    row_count: jint,
    first_col: jint,
    col_count: jint,
) -> jobject {
    with_env_safe(unowned_env, |env| {
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Some(bytes) = wb.pack_viewport_window_bytes(
            sheet_index.max(0) as usize,
            first_row.max(0) as u32,
            row_count.clamp(1, 512) as u32,
            first_col.max(0) as u32,
            col_count.clamp(1, 128) as u32,
        ) else {
            return std::ptr::null_mut();
        };
        alloc_jvm_direct_buffer(env, &bytes)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_fillSheetViewportBuffer<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
    sheet_index: jint,
    first_row: jint,
    row_count: jint,
    first_col: jint,
    col_count: jint,
    out_buf: JByteBuffer<'local>,
) -> jint {
    with_env_safe(unowned_env, |env| {
        if out_buf.is_null() {
            return 0;
        }
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return 0;
        };
        let Ok(ptr) = env.get_direct_buffer_address(&out_buf) else {
            return 0;
        };
        let Ok(cap) = env.get_direct_buffer_capacity(&out_buf) else {
            return 0;
        };
        if ptr.is_null() || cap == 0 {
            return 0;
        }
        let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
        match wb.pack_viewport_window_into(
            sheet_index.max(0) as usize,
            first_row.max(0) as u32,
            row_count.clamp(1, 512) as u32,
            first_col.max(0) as u32,
            col_count.clamp(1, 128) as u32,
            slice,
        ) {
            Some(Ok(written)) => written as jint,
            Some(Err(needed)) => -(needed.min(i32::MAX as usize) as jint),
            None => 0,
        }
    })
}

fn col_to_letters(mut col: u32) -> String {
    let mut chars = Vec::new();
    loop {
        chars.push((b'A' + (col % 26) as u8) as char);
        if col < 26 {
            break;
        }
        col = col / 26 - 1;
    }
    chars.into_iter().rev().collect()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getSheetCellDetail<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
    sheet_index: jint,
    row: jint,
    col: jint,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return std::ptr::null_mut();
        };
        let r_u32 = row.max(0) as u32;
        let c_u32 = col.max(0) as u32;
        let (display, formula) = wb.get_cell_detail(sheet_index.max(0) as usize, r_u32, c_u32);
        let a1 = format!("{}{}", col_to_letters(c_u32), r_u32 + 1);
        make_string_array(env, &[display, formula, a1])
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_startSheetSearch<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
    query: JString<'local>,
    sheet_index: jint,
    case_sensitive: jboolean,
    search_formulas: jboolean,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return 0;
        };
        let q = get_string(env, &query).unwrap_or_default();
        wb.start_search(q, sheet_index, search_formulas, case_sensitive) as jlong
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_cancelSheetSearch<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
) {
    if let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() {
        wb.cancel_search();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getSheetSearchStatus<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
    search_gen: jlong,
) -> jintArray {
    with_env_safe(unowned_env, |env| {
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return std::ptr::null_mut();
        };
        let (count, done) = wb.get_search_status(search_gen.max(0) as u64);
        make_int_array(env, &[count as jint, if done { 1 } else { 0 }])
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getSheetSearchHit<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    wb_id: jlong,
    search_gen: jlong,
    index: jint,
) -> jintArray {
    with_env_safe(unowned_env, |env| {
        let Some(wb) = REGISTRY.sheets.read().get(&wb_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Some(hit) = wb.get_search_hit(search_gen.max(0) as u64, index.max(0) as usize) else {
            return std::ptr::null_mut();
        };
        make_int_array(
            env,
            &[hit.sheet_index as jint, hit.row as jint, hit.col as jint],
        )
    })
}

// ============================================================================
// Fases 3-5: Unified `vello_cpu` + `usvg` Office Engine (DOCX & PPTX)
// ============================================================================

fn register_office_doc(res: Result<Arc<DisplayDocument>, DocOpenError>) -> jlong {
    match res {
        Ok(doc) => {
            let id = next_handle();
            REGISTRY.office_docs.write().insert(id, doc);
            id
        }
        Err(DocOpenError::PasswordRequired) => OFFICE_ERR_PASSWORD_REQUIRED,
        Err(_) => -1,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openDocx<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    password: JString<'local>,
    mobile_width_pt: jfloat,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return -1;
        };
        let pw = get_string(env, &password).unwrap_or_default();
        let pw_opt = if pw.is_empty() { None } else { Some(pw.as_str()) };
        let cdir = REGISTRY.cache_dir.read().clone();
        register_office_doc(velox_doclayout::open_docx_path(
            &p,
            pw_opt,
            mobile_width_pt,
            cdir.as_deref(),
        ))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openDocxFd<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    password: JString<'local>,
    mobile_width_pt: jfloat,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let pw = get_string(env, &password).unwrap_or_default();
        let pw_opt = if pw.is_empty() { None } else { Some(pw.as_str()) };
        let cdir = REGISTRY.cache_dir.read().clone();
        register_office_doc(velox_doclayout::open_docx_fd(
            fd,
            pw_opt,
            mobile_width_pt,
            cdir.as_deref(),
        ))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openPptx<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    password: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return -1;
        };
        let pw = get_string(env, &password).unwrap_or_default();
        let pw_opt = if pw.is_empty() { None } else { Some(pw.as_str()) };
        let cdir = REGISTRY.cache_dir.read().clone();
        register_office_doc(velox_doclayout::open_pptx_path(&p, pw_opt, cdir.as_deref()))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_openPptxFd<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    password: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let pw = get_string(env, &password).unwrap_or_default();
        let pw_opt = if pw.is_empty() { None } else { Some(pw.as_str()) };
        let cdir = REGISTRY.cache_dir.read().clone();
        register_office_doc(velox_doclayout::open_pptx_fd(fd, pw_opt, cdir.as_deref()))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_relayoutOfficeDoc<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    mobile_width_pt: jfloat,
) -> jlong {
    let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
        return -1;
    };
    let Some(relayouted) = doc.relayout(mobile_width_pt) else {
        return -1;
    };
    let new_id = next_handle();
    REGISTRY.office_docs.write().insert(new_id, relayouted);
    new_id
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_closeOfficeDoc<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) {
    if let Some(doc) = REGISTRY.office_docs.write().remove(&doc_id) {
        doc.cancel_search();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getOfficePageCount<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) -> jint {
    REGISTRY
        .office_docs
        .read()
        .get(&doc_id)
        .map(|d| d.page_count() as jint)
        .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getOfficeGeometry<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let geom = doc.geometry_flat();
        make_float_array(env, &geom)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getOfficeSlideNotes<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    page_index: jint,
) -> jstring {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
            return new_jstring(env, "");
        };
        new_jstring(env, doc.slide_notes(page_index.max(0) as usize))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renderOfficeFullPage<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    page_index: jint,
    target_width: jint,
) -> jbyteArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let idx = page_index.max(0) as usize;
        let Some(page) = doc.pages.get(idx) else {
            return std::ptr::null_mut();
        };
        let t0 = std::time::Instant::now();
        let w = target_width.clamp(64, 2560) as u32;
        let h = ((w as f32) * (page.height_pt / page.width_pt.max(1.0)))
            .round()
            .clamp(64.0, 3840.0) as u32;
        let Some(pixmap) = doc.render_full_page(idx, w, h) else {
            return std::ptr::null_mut();
        };
        let rgba = pixmap.data_as_u8_slice();
        let micros = t0.elapsed().as_micros().min(u32::MAX as u128) as u32;
        // Same 16-byte header format as `renderPdfFullPage`: [w, h, renderMicros, 0] + premul RGBA8888
        let mut out = Vec::with_capacity(16 + rgba.len());
        out.extend_from_slice(&w.to_le_bytes());
        out.extend_from_slice(&h.to_le_bytes());
        out.extend_from_slice(&micros.to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(rgba);
        env.byte_array_from_slice(&out)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renderOfficeRegion<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    page_index: jint,
    scale: jfloat,
    vx: jfloat,
    vy: jfloat,
    vw: jint,
    vh: jint,
) -> jbyteArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let t0 = std::time::Instant::now();
        let w = vw.clamp(16, 4096) as u32;
        let h = vh.clamp(16, 4096) as u32;
        let Some(pixmap) = doc.render_region(
            page_index.max(0) as usize,
            scale,
            vx.round() as i32,
            vy.round() as i32,
            w,
            h,
        ) else {
            return std::ptr::null_mut();
        };
        let rgba = pixmap.data_as_u8_slice();
        let micros = t0.elapsed().as_micros().min(u32::MAX as u128) as u32;
        let mut out = Vec::with_capacity(16 + rgba.len());
        out.extend_from_slice(&w.to_le_bytes());
        out.extend_from_slice(&h.to_le_bytes());
        out.extend_from_slice(&micros.to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(rgba);
        env.byte_array_from_slice(&out)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renderOfficeFullPageIntoBitmap<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    page_index: jint,
    target_width: jint,
    target_height: jint,
    out_bitmap: JObject<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        #[cfg(target_os = "android")]
        {
            if out_bitmap.is_null() {
                return false;
            }
            let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
                return false;
            };
            let idx = page_index.max(0) as usize;
            let w = target_width.clamp(64, 2560) as u32;
            let h = target_height.clamp(64, 3840) as u32;
            let Some(pixmap) = doc.render_full_page(idx, w, h) else {
                return false;
            };
            unsafe {
                crate::image_decoder::android_ndk_decode::copy_rgba_into_android_bitmap(
                    env.get_raw(),
                    out_bitmap.as_raw(),
                    pixmap.data_as_u8_slice(),
                    w,
                    h,
                )
            }
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = (env, doc_id, page_index, target_width, target_height, out_bitmap);
            false
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renderOfficeRegionIntoBitmap<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    page_index: jint,
    scale: jfloat,
    vx: jfloat,
    vy: jfloat,
    vw: jint,
    vh: jint,
    out_bitmap: JObject<'local>,
) -> jboolean {
    with_env_safe(unowned_env, |env| {
        #[cfg(target_os = "android")]
        {
            if out_bitmap.is_null() {
                return false;
            }
            let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
                return false;
            };
            let w = vw.clamp(16, 4096) as u32;
            let h = vh.clamp(16, 4096) as u32;
            let Some(pixmap) = doc.render_region(
                page_index.max(0) as usize,
                scale,
                vx.round() as i32,
                vy.round() as i32,
                w,
                h,
            ) else {
                return false;
            };
            unsafe {
                crate::image_decoder::android_ndk_decode::copy_rgba_into_android_bitmap(
                    env.get_raw(),
                    out_bitmap.as_raw(),
                    pixmap.data_as_u8_slice(),
                    w,
                    h,
                )
            }
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = (env, doc_id, page_index, scale, vx, vy, vw, vh, out_bitmap);
            false
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_startOfficeSearch<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    query: JString<'local>,
    case_sensitive: jboolean,
    whole_word: jboolean,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
            return 0;
        };
        let q = get_string(env, &query).unwrap_or_default();
        doc.start_search_async(&q, case_sensitive, whole_word) as jlong
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_cancelOfficeSearch<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) {
    if let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() {
        doc.cancel_search();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getOfficeSearchStatus<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    search_gen: jlong,
) -> jintArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let st = doc.search_status(search_gen.max(0) as u64);
        make_int_array(env, &st)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getOfficePageHighlights<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    search_gen: jlong,
    page_index: jint,
    active_hit_index: jint,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let rects = doc.page_highlights(
            search_gen.max(0) as u64,
            page_index.max(0) as usize,
            active_hit_index,
        );
        make_float_array(env, &rects)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getOfficeSearchHitFocus<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    search_gen: jlong,
    hit_index: jint,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Some(focus) = doc.search_hit_focus(search_gen.max(0) as u64, hit_index.max(0) as usize)
        else {
            return std::ptr::null_mut();
        };
        make_float_array(env, &focus)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getOfficeSearchHitSnippets<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    search_gen: jlong,
    start_index: jint,
    count: jint,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.office_docs.read().get(&doc_id).cloned() else {
            return std::ptr::null_mut();
        };
        let snips = doc.search_hit_snippets(
            search_gen.max(0) as u64,
            start_index.max(0) as usize,
            count.clamp(0, 500) as usize,
        );
        make_string_array(env, &snips)
    })
}

// ============================================================================
// Archive Browser / Extractor / Compressor, Hasher, Safe Copy & Storage Analyzer
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_listZipEntries<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    zip_path: JString<'local>,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &zip_path) else {
            return std::ptr::null_mut();
        };
        let Ok(entries) = crate::archive_ops::list_zip_entries(&p) else {
            return std::ptr::null_mut();
        };
        let encoded: Vec<String> = entries
            .iter()
            .map(|e| {
                format!(
                    "{}|{}|{}|{}",
                    if e.is_dir { 1 } else { 0 },
                    e.size,
                    e.compressed_size,
                    e.name
                )
            })
            .collect();
        make_string_array(env, &encoded)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_extractZipToDir<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    zip_path: JString<'local>,
    dest_dir: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let (Some(zp), Some(dd)) = (get_string(env, &zip_path), get_string(env, &dest_dir)) else {
            return std::ptr::null_mut();
        };
        let cancel = AtomicBool::new(false);
        match crate::archive_ops::extract_zip_to_dir(&zp, &dd, &cancel) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_compressPathsToZip<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    src_paths: JObjectArray<'local, JString<'local>>,
    dest_zip: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(dz) = get_string(env, &dest_zip) else {
            return std::ptr::null_mut();
        };
        let paths = read_string_array(env, &src_paths);
        let cancel = AtomicBool::new(false);
        match crate::archive_ops::compress_paths_to_zip(&paths, &dz, &cancel) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_extractArchiveEntries<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    inner_prefixes: JObjectArray<'local, JString<'local>>,
    strip_prefix: JString<'local>,
    dest_dir: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let (Some(ap), Some(dd)) = (get_string(env, &archive_path), get_string(env, &dest_dir)) else {
            return std::ptr::null_mut();
        };
        let strip = get_string(env, &strip_prefix).unwrap_or_default();
        let prefixes = read_string_array(env, &inner_prefixes);
        let cancel = AtomicBool::new(false);
        let strip_opt = if strip.is_empty() { None } else { Some(strip.as_str()) };
        match crate::archive_ops::extract_archive_entries(&ap, &prefixes, strip_opt, &dd, &cancel) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_deleteZipEntries<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    zip_path: JString<'local>,
    inner_prefixes: JObjectArray<'local, JString<'local>>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let Some(zp) = get_string(env, &zip_path) else {
            return -1;
        };
        let prefixes = read_string_array(env, &inner_prefixes);
        let cancel = AtomicBool::new(false);
        match crate::archive_ops::delete_zip_entries(&zp, &prefixes, &cancel) {
            Ok(removed) => removed as jlong,
            Err(_) => -1,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_compressPathsAdvanced<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    src_paths: JObjectArray<'local, JString<'local>>,
    dest_path: JString<'local>,
    format: jint,
    level: jint,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(dp) = get_string(env, &dest_path) else {
            return std::ptr::null_mut();
        };
        let paths = read_string_array(env, &src_paths);
        let cancel = AtomicBool::new(false);
        match crate::archive_ops::compress_paths(
            &paths,
            &dp,
            format.clamp(0, 2) as u8,
            level.clamp(0, 3) as u8,
            &cancel,
        ) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_computeFileHashes<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return std::ptr::null_mut();
        };
        let Ok((sha1, sha256)) = fs_ops::compute_file_hashes(&p) else {
            return std::ptr::null_mut();
        };
        make_string_array(env, &[sha1, sha256])
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_copyEntrySafe<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    src: JString<'local>,
    dst: JString<'local>,
    conflict_mode: jint,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let (Some(s), Some(d)) = (get_string(env, &src), get_string(env, &dst)) else {
            return -1;
        };
        let cancel = AtomicBool::new(false);
        let progress = AtomicU64::new(0);
        match fs_ops::copy_entry_with_progress(&s, &d, conflict_mode.clamp(0, 2) as u8, &cancel, &progress) {
            Ok(bytes) => bytes as jlong,
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => -3,
            Err(_) => -1,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_analyzeStorage<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
    top_limit: jint,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(root) = get_string(env, &root_path) else {
            return std::ptr::null_mut();
        };
        let Ok(rep) = fs_ops::analyze_storage(&root, top_limit.clamp(5, 50) as usize) else {
            return std::ptr::null_mut();
        };
        let mut rows = Vec::new();
        rows.push(format!(
            "SUMMARY|{}|{}|{}",
            rep.total_files, rep.total_dirs, rep.total_bytes
        ));
        for (sz, p) in rep.top_folders {
            rows.push(format!("DIR|{sz}|{p}"));
        }
        for (sz, p) in rep.largest_files {
            rows.push(format!("FILE|{sz}|{p}"));
        }
        for (sz, group) in rep.duplicate_groups {
            rows.push(format!("DUP|{sz}|{}", group.join("|")));
        }
        for empty_dir in rep.empty_dirs {
            rows.push(format!("EMPTY|{empty_dir}"));
        }
        for (sz, apk_path) in rep.orphan_apks {
            rows.push(format!("APK|{sz}|{apk_path}"));
        }
        make_string_array(env, &rows)
    })
}

// ============================================================================
// Fase A: Cancelable Transfer Task Handles & Category/Recent Storage Scanner
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_createTaskHandle<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jlong {
    let id = next_handle();
    let state = Arc::new(TransferTaskState {
        cancel: AtomicBool::new(false),
        bytes_done: AtomicU64::new(0),
        files_done: AtomicU64::new(0),
    });
    REGISTRY.tasks.write().insert(id, state);
    id
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_cancelTask<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
) {
    if let Some(st) = REGISTRY.tasks.read().get(&task_id) {
        st.cancel.store(true, Ordering::Release);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getTaskProgress<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(st) = REGISTRY.tasks.read().get(&task_id).cloned() else {
            return std::ptr::null_mut();
        };
        let bytes = st.bytes_done.load(Ordering::Relaxed) as jlong;
        let files = st.files_done.load(Ordering::Relaxed) as jlong;
        let cancelled = if st.cancel.load(Ordering::Acquire) { 1 } else { 0 };
        make_long_array(env, &[bytes, files, cancelled])
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_releaseTaskHandle<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
) {
    if let Some(st) = REGISTRY.tasks.write().remove(&task_id) {
        st.cancel.store(true, Ordering::Release);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_measurePathsBytes<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    paths: JObjectArray<'local, JString<'local>>,
    task_id: jlong,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let list = read_string_array(env, &paths);
        let state = REGISTRY.tasks.read().get(&task_id).cloned();
        let fallback_cancel = AtomicBool::new(false);
        let cancel_ref = state.as_deref().map(|s| &s.cancel).unwrap_or(&fallback_cancel);
        let (total_files, total_bytes) = fs_ops::measure_paths_recursive(&list, cancel_ref);
        make_long_array(env, &[total_files as jlong, total_bytes as jlong])
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_copyEntryWithTask<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    src: JString<'local>,
    dst: JString<'local>,
    conflict_mode: jint,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let (Some(s), Some(d)) = (get_string(env, &src), get_string(env, &dst)) else {
            return -1;
        };
        let state = REGISTRY.tasks.read().get(&task_id).cloned();
        let fallback_cancel = AtomicBool::new(false);
        let fallback_bytes = AtomicU64::new(0);
        let (cancel_ref, bytes_ref, files_opt) = match state.as_deref() {
            Some(st) => (&st.cancel, &st.bytes_done, Some(&st.files_done)),
            None => (&fallback_cancel, &fallback_bytes, None),
        };
        match fs_ops::copy_entry_with_progress_full(
            &s,
            &d,
            conflict_mode.clamp(0, 2) as u8,
            cancel_ref,
            bytes_ref,
            files_opt,
        ) {
            Ok(bytes) => bytes as jlong,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => -2,
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => -3,
            Err(_) => -1,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_extractArchiveWithTask<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    archive_path: JString<'local>,
    inner_prefixes: JObjectArray<'local, JString<'local>>,
    strip_prefix: JString<'local>,
    dest_dir: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let (Some(ap), Some(dd)) = (get_string(env, &archive_path), get_string(env, &dest_dir)) else {
            return std::ptr::null_mut();
        };
        let strip = get_string(env, &strip_prefix).unwrap_or_default();
        let prefixes = read_string_array(env, &inner_prefixes);
        let state = REGISTRY.tasks.read().get(&task_id).cloned();
        let fallback_cancel = AtomicBool::new(false);
        let (cancel_ref, bytes_opt, files_opt) = match state.as_deref() {
            Some(st) => (&st.cancel, Some(&st.bytes_done), Some(&st.files_done)),
            None => (&fallback_cancel, None, None),
        };
        let strip_opt = if strip.is_empty() { None } else { Some(strip.as_str()) };
        match crate::archive_ops::extract_archive_entries_with_progress(
            &ap, &prefixes, strip_opt, &dd, cancel_ref, bytes_opt, files_opt,
        ) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_compressPathsWithTask<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    src_paths: JObjectArray<'local, JString<'local>>,
    dest_path: JString<'local>,
    format: jint,
    level: jint,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(dp) = get_string(env, &dest_path) else {
            return std::ptr::null_mut();
        };
        let paths = read_string_array(env, &src_paths);
        let state = REGISTRY.tasks.read().get(&task_id).cloned();
        let fallback_cancel = AtomicBool::new(false);
        let (cancel_ref, bytes_opt, files_opt) = match state.as_deref() {
            Some(st) => (&st.cancel, Some(&st.bytes_done), Some(&st.files_done)),
            None => (&fallback_cancel, None, None),
        };
        match crate::archive_ops::compress_paths_with_progress(
            &paths,
            &dp,
            format.clamp(0, 2) as u8,
            level.clamp(0, 3) as u8,
            cancel_ref,
            bytes_opt,
            files_opt,
        ) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_scanStorageCategories<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(root) = get_string(env, &root_path) else {
            return std::ptr::null_mut();
        };
        let Ok(sum) = fs_ops::scan_storage_categories(&root) else {
            return std::ptr::null_mut();
        };
        let mut out = [0 as jlong; 16];
        for i in 0..7 {
            out[i * 2] = sum.counts[i] as jlong;
            out[i * 2 + 1] = sum.bytes[i] as jlong;
        }
        out[14] = sum.recent_7d_count as jlong;
        out[15] = sum.recent_7d_bytes as jlong;
        make_long_array(env, &out)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_listCategoryFiles<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
    bucket: jint,
    recent_days: jint,
    limit: jint,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(root) = get_string(env, &root_path) else {
            return std::ptr::null_mut();
        };
        let Ok(items) = fs_ops::list_category_files(
            &root,
            bucket,
            recent_days.clamp(1, 365) as u32,
            limit.clamp(10, 5000) as usize,
        ) else {
            return std::ptr::null_mut();
        };
        let rows: Vec<String> = items
            .into_iter()
            .map(|(mtime, size, cat, path)| format!("{mtime}|{size}|{cat}|{path}"))
            .collect();
        make_string_array(env, &rows)
    })
}

// ============================================================================
// Fase B: Password ZIP/7z, Single-Entry Preview Extract, PDF Text Selection & Outlines
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_listArchiveEntriesWithPassword<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    password: JString<'local>,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &archive_path) else {
            return std::ptr::null_mut();
        };
        let pw = get_string(env, &password).unwrap_or_default();
        match crate::archive_ops::list_archive_entries_with_password(&p, &pw) {
            Ok(entries) => {
                let encoded: Vec<String> = entries
                    .iter()
                    .map(|e| {
                        format!(
                            "{}|{}|{}|{}|{}",
                            if e.is_dir { 1 } else { 0 },
                            e.size,
                            e.compressed_size,
                            if e.encrypted { 1 } else { 0 },
                            e.name
                        )
                    })
                    .collect();
                make_string_array(env, &encoded)
            }
            Err(e) if e.kind() == std::io::ErrorKind::PermissionDenied => {
                make_string_array(env, &["__PASSWORD_REQUIRED__".to_string()])
            }
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_extractArchiveWithTaskPassword<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    archive_path: JString<'local>,
    inner_prefixes: JObjectArray<'local, JString<'local>>,
    strip_prefix: JString<'local>,
    dest_dir: JString<'local>,
    password: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let (Some(ap), Some(dd)) = (get_string(env, &archive_path), get_string(env, &dest_dir)) else {
            return std::ptr::null_mut();
        };
        let strip = get_string(env, &strip_prefix).unwrap_or_default();
        let pw = get_string(env, &password).unwrap_or_default();
        let prefixes = read_string_array(env, &inner_prefixes);
        let state = REGISTRY.tasks.read().get(&task_id).cloned();
        let fallback_cancel = AtomicBool::new(false);
        let (cancel_ref, bytes_opt, files_opt) = match state.as_deref() {
            Some(st) => (&st.cancel, Some(&st.bytes_done), Some(&st.files_done)),
            None => (&fallback_cancel, None, None),
        };
        let strip_opt = if strip.is_empty() { None } else { Some(strip.as_str()) };
        match crate::archive_ops::extract_archive_entries_with_password(
            &ap, &prefixes, strip_opt, &dd, &pw, cancel_ref, bytes_opt, files_opt,
        ) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(e) if e.kind() == std::io::ErrorKind::PermissionDenied => {
                make_long_array(env, &[-2, 0])
            }
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_extractSingleArchiveEntry<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    inner_path: JString<'local>,
    dest_file: JString<'local>,
    password: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let (Some(ap), Some(ip), Some(df)) = (
            get_string(env, &archive_path),
            get_string(env, &inner_path),
            get_string(env, &dest_file),
        ) else {
            return -1;
        };
        let pw = get_string(env, &password).unwrap_or_default();
        let cancel = AtomicBool::new(false);
        match crate::archive_ops::extract_single_entry_to_file(&ap, &ip, &df, &pw, &cancel) {
            Ok(written) => written as jlong,
            Err(e) if e.kind() == std::io::ErrorKind::PermissionDenied => -2,
            Err(_) => -1,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_compressPathsWithTaskPassword<
    'local,
>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    src_paths: JObjectArray<'local, JString<'local>>,
    dest_path: JString<'local>,
    format: jint,
    level: jint,
    password: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(dp) = get_string(env, &dest_path) else {
            return std::ptr::null_mut();
        };
        let pw = get_string(env, &password).unwrap_or_default();
        let paths = read_string_array(env, &src_paths);
        let state = REGISTRY.tasks.read().get(&task_id).cloned();
        let fallback_cancel = AtomicBool::new(false);
        let (cancel_ref, bytes_opt, files_opt) = match state.as_deref() {
            Some(st) => (&st.cancel, Some(&st.bytes_done), Some(&st.files_done)),
            None => (&fallback_cancel, None, None),
        };
        match crate::archive_ops::compress_paths_with_password(
            &paths,
            &dp,
            format.clamp(0, 2) as u8,
            level.clamp(0, 3) as u8,
            &pw,
            cancel_ref,
            bytes_opt,
            files_opt,
        ) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfOutlines<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let rows: Vec<String> = doc
            .get_outlines()
            .into_iter()
            .map(|(lvl, page, title)| format!("{lvl}|{page}|{title}"))
            .collect();
        make_string_array(env, &rows)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfPageText<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
) -> jstring {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let text = doc.get_page_plain_text(page_index.max(0) as usize);
        new_jstring(env, &text)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_hitTestPdfWord<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
    pt_x: jfloat,
    pt_y: jfloat,
) -> jintArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Some((s, e)) = doc.hit_test_word(page_index.max(0) as usize, pt_x, pt_y) else {
            return std::ptr::null_mut();
        };
        make_int_array(env, &[s as jint, e as jint])
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_hitTestPdfChar<'local>(
    _unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
    pt_x: jfloat,
    pt_y: jfloat,
) -> jint {
    let Some(doc) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
        return -1;
    };
    doc.hit_test_char(page_index.max(0) as usize, pt_x, pt_y)
        .map(|i| i as jint)
        .unwrap_or(-1)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfSelectionRects<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
    start_char: jint,
    end_char: jint,
) -> jfloatArray {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Some((_, rects)) = doc.select_text_range(
            page_index.max(0) as usize,
            start_char.max(0) as usize,
            end_char.max(0) as usize,
        ) else {
            return std::ptr::null_mut();
        };
        let mut flat = Vec::with_capacity(rects.len() * 4);
        for r in rects {
            flat.push(r[0]);
            flat.push(r[1]);
            flat.push(r[2]);
            flat.push(r[3]);
        }
        make_float_array(env, &flat)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getPdfSelectionText<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    pdf_id: jlong,
    page_index: jint,
    start_char: jint,
    end_char: jint,
) -> jstring {
    with_env_safe(unowned_env, |env| {
        let Some(doc) = REGISTRY.pdfs.read().get(&pdf_id).cloned() else {
            return std::ptr::null_mut();
        };
        let Some((text, _)) = doc.select_text_range(
            page_index.max(0) as usize,
            start_char.max(0) as usize,
            end_char.max(0) as usize,
        ) else {
            return std::ptr::null_mut();
        };
        new_jstring(env, &text)
    })
}

// ============================================================================
// Fase C: Local Wi-Fi HTTP File Server & ISO-18004 QR Code Matrix Generator
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_startWifiServer<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
    preferred_port: jint,
    read_only: jboolean,
    pin: JString<'local>,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(root) = get_string(env, &root_path) else {
            return std::ptr::null_mut();
        };
        let pin_str = get_string(env, &pin).unwrap_or_default();
        let port = preferred_port.clamp(0, 65535) as u16;
        match crate::wifi_server::start_wifi_server(&root, port, read_only, &pin_str) {
            Ok(handle) => {
                let actual_port = handle.port as jlong;
                let id = next_handle();
                REGISTRY.wifi_servers.write().insert(id, Arc::new(handle));
                make_long_array(env, &[id, actual_port])
            }
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_stopWifiServer<'local>(
    _unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    server_id: jlong,
) {
    if let Some(h) = REGISTRY.wifi_servers.write().remove(&server_id) {
        h.stop();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_getWifiServerStats<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    server_id: jlong,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(h) = REGISTRY.wifi_servers.read().get(&server_id).cloned() else {
            return std::ptr::null_mut();
        };
        let (reqs, sent, recvd, running) = h.stats();
        make_long_array(
            env,
            &[reqs as jlong, sent as jlong, recvd as jlong, if running { 1 } else { 0 }],
        )
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_generateQrMatrix<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    content: JString<'local>,
) -> jbyteArray {
    with_env_safe(unowned_env, |env| {
        let Some(s) = get_string(env, &content) else {
            return std::ptr::null_mut();
        };
        let Some((w, mods)) = crate::wifi_server::generate_qr_matrix(&s) else {
            return std::ptr::null_mut();
        };
        let mut out = Vec::with_capacity(4 + mods.len());
        out.extend_from_slice(&w.to_le_bytes());
        out.extend_from_slice(&mods);
        env.byte_array_from_slice(&out)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_indexUpsertPath<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) {
    with_env_safe(unowned_env, |env| {
        if let Some(p) = get_string(env, &path) {
            if let Some(idx) = get_existing_search_index() {
                idx.upsert_path(&p);
            }
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_indexRemovePath<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) {
    with_env_safe(unowned_env, |env| {
        if let Some(p) = get_string(env, &path) {
            if let Some(idx) = get_existing_search_index() {
                idx.remove_path(&p);
            }
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_listSiblingImages<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let Some(p) = get_string(env, &path) else {
            return std::ptr::null_mut();
        };
        let Some(parent) = std::path::Path::new(&p).parent() else {
            return std::ptr::null_mut();
        };
        fn is_img_ext(name: &str) -> bool {
            let Some((_, ext)) = name.rsplit_once('.') else {
                return false;
            };
            ext.eq_ignore_ascii_case("jpg")
                || ext.eq_ignore_ascii_case("jpeg")
                || ext.eq_ignore_ascii_case("png")
                || ext.eq_ignore_ascii_case("webp")
                || ext.eq_ignore_ascii_case("gif")
                || ext.eq_ignore_ascii_case("bmp")
                || ext.eq_ignore_ascii_case("heic")
                || ext.eq_ignore_ascii_case("heif")
                || ext.eq_ignore_ascii_case("avif")
        }

        let parent_str = parent.to_string_lossy();
        let base = parent_str.trim_end_matches('/');
        let mut names: Vec<(String, String)> = Vec::new();

        #[cfg(any(target_os = "android", target_os = "linux"))]
        {
            use rustix::fd::AsFd;
            use rustix::fs::{open, FileType, Mode, OFlags, RawDir};
            if let Ok(fd) = open(
                parent,
                OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
                Mode::empty(),
            ) {
                let mut raw_buf: Vec<std::mem::MaybeUninit<u8>> =
                    vec![std::mem::MaybeUninit::uninit(); 64 * 1024];
                let mut raw_dir = RawDir::new(fd.as_fd(), &mut raw_buf);
                while let Some(entry_res) = raw_dir.next() {
                    let Ok(entry) = entry_res else { break };
                    if !matches!(entry.file_type(), FileType::RegularFile | FileType::Unknown) {
                        continue;
                    }
                    let nb = entry.file_name().to_bytes();
                    if nb.is_empty() || nb == b"." || nb == b".." {
                        continue;
                    }
                    if let Ok(name) = std::str::from_utf8(nb) {
                        if is_img_ext(name) {
                            names.push((name.to_ascii_lowercase(), name.to_string()));
                        }
                    }
                }
            }
        }
        #[cfg(not(any(target_os = "android", target_os = "linux")))]
        {
            if let Ok(rd) = std::fs::read_dir(parent) {
                for item in rd.flatten() {
                    if let Ok(ft) = item.file_type() {
                        if !ft.is_file() {
                            continue;
                        }
                    }
                    let name = item.file_name().to_string_lossy().into_owned();
                    if is_img_ext(&name) {
                        names.push((name.to_ascii_lowercase(), name));
                    }
                }
            }
        }

        names.sort_unstable_by(|a, b| a.0.cmp(&b.0));
        let paths: Vec<String> = names
            .into_iter()
            .map(|(_, name)| {
                if base.is_empty() {
                    format!("/{name}")
                } else {
                    format!("{base}/{name}")
                }
            })
            .collect();
        make_string_array(env, &paths)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_indexBatchUpdate<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    remove_paths: JObjectArray<'local, JString<'local>>,
    upsert_paths: JObjectArray<'local, JString<'local>>,
) {
    with_env_safe(unowned_env, |env| {
        let Some(idx) = get_existing_search_index() else {
            return;
        };
        let removes = read_string_array(env, &remove_paths);
        let upserts = read_string_array(env, &upsert_paths);
        idx.batch_update(&removes, &upserts);
    });
}

// ============================================================================
// Remaining Features: Grep, Text/Dir Diff, Add/Rename inside ZIP & Velox Vault
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_grepFolderContent<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
    query: JString<'local>,
    case_sensitive: jboolean,
    max_results: jint,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let (Some(root), Some(q)) = (get_string(env, &root_path), get_string(env, &query)) else {
            return std::ptr::null_mut();
        };
        let Ok(hits) = fs_ops::grep_folder_content(&root, &q, case_sensitive, max_results.clamp(10, 1000) as usize) else {
            return std::ptr::null_mut();
        };
        let rows: Vec<String> = hits
            .into_iter()
            .map(|(line_no, snippet, path)| format!("{line_no}\u{001F}{path}\u{001F}{snippet}"))
            .collect();
        make_string_array(env, &rows)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_diffTextFiles<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path_a: JString<'local>,
    path_b: JString<'local>,
    max_lines: jint,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let (Some(pa), Some(pb)) = (get_string(env, &path_a), get_string(env, &path_b)) else {
            return std::ptr::null_mut();
        };
        let Ok(diff) = fs_ops::diff_text_files(&pa, &pb, max_lines.clamp(50, 3000) as usize) else {
            return std::ptr::null_mut();
        };
        let rows: Vec<String> = diff
            .into_iter()
            .map(|(op, la, lb, txt)| format!("{op}|{la}|{lb}|{txt}"))
            .collect();
        make_string_array(env, &rows)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_diffDirectories<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dir_a: JString<'local>,
    dir_b: JString<'local>,
    use_sha256: jboolean,
) -> jobjectArray {
    with_env_safe(unowned_env, |env| {
        let (Some(da), Some(db)) = (get_string(env, &dir_a), get_string(env, &dir_b)) else {
            return std::ptr::null_mut();
        };
        let Ok(rows) = fs_ops::diff_directories(&da, &db, use_sha256) else {
            return std::ptr::null_mut();
        };
        make_string_array(env, &rows)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_addPathsToZip<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    zip_path: JString<'local>,
    src_paths: JObjectArray<'local, JString<'local>>,
    inner_prefix: JString<'local>,
    level: jint,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(zp) = get_string(env, &zip_path) else {
            return std::ptr::null_mut();
        };
        let pref = get_string(env, &inner_prefix).unwrap_or_default();
        let srcs = read_string_array(env, &src_paths);
        let cancel = AtomicBool::new(false);
        match crate::archive_ops::add_paths_to_zip(&zp, &srcs, &pref, level.clamp(0, 3) as u8, &cancel) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_addPathsToZipWithTask<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    zip_path: JString<'local>,
    src_paths: JObjectArray<'local, JString<'local>>,
    inner_prefix: JString<'local>,
    level: jint,
) -> jlongArray {
    with_env_safe(unowned_env, |env| {
        let Some(zp) = get_string(env, &zip_path) else {
            return std::ptr::null_mut();
        };
        let pref = get_string(env, &inner_prefix).unwrap_or_default();
        let srcs = read_string_array(env, &src_paths);
        let state = REGISTRY.tasks.read().get(&task_id).cloned();
        let fallback_cancel = AtomicBool::new(false);
        let (cancel_ref, bytes_ref, files_ref) = match state.as_deref() {
            Some(st) => (&st.cancel, Some(&st.bytes_done), Some(&st.files_done)),
            None => (&fallback_cancel, None, None),
        };
        match crate::archive_ops::add_paths_to_zip_with_progress(
            &zp,
            &srcs,
            &pref,
            level.clamp(0, 3) as u8,
            cancel_ref,
            bytes_ref,
            files_ref,
        ) {
            Ok((files, bytes)) => make_long_array(env, &[files as jlong, bytes as jlong]),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_renameZipEntry<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    zip_path: JString<'local>,
    old_inner: JString<'local>,
    new_inner: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let (Some(zp), Some(old_i), Some(new_i)) = (
            get_string(env, &zip_path),
            get_string(env, &old_inner),
            get_string(env, &new_inner),
        ) else {
            return -1;
        };
        let cancel = AtomicBool::new(false);
        match crate::archive_ops::rename_zip_entry(&zp, &old_i, &new_i, &cancel) {
            Ok(cnt) => cnt as jlong,
            Err(_) => -1,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_vaultEncryptFile<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    src_path: JString<'local>,
    dst_path: JString<'local>,
    password: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let (Some(s), Some(d), Some(pw)) = (
            get_string(env, &src_path),
            get_string(env, &dst_path),
            get_string(env, &password),
        ) else {
            return -1;
        };
        match crate::vault_ops::vault_encrypt_file(&s, &d, &pw) {
            Ok(n) => n as jlong,
            Err(_) => -1,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velox_files_nativecore_VeloxNative_vaultDecryptFile<'local>(
    unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    src_path: JString<'local>,
    dst_path: JString<'local>,
    password: JString<'local>,
) -> jlong {
    with_env_safe(unowned_env, |env| {
        let (Some(s), Some(d), Some(pw)) = (
            get_string(env, &src_path),
            get_string(env, &dst_path),
            get_string(env, &password),
        ) else {
            return -1;
        };
        match crate::vault_ops::vault_decrypt_file(&s, &d, &pw) {
            Ok(n) => n as jlong,
            Err(e) if e.kind() == std::io::ErrorKind::PermissionDenied => -2,
            Err(_) => -1,
        }
    })
}
