//! Packed ACID thumbnail cache using 100% pure-Rust `redb` + `lz4_flex`.
//!
//! Uses a dedicated background batch-writer thread coalescing up to 32 thumbnails (or 250 ms)
//! per `WriteTransaction` with `Durability::None` so thumbnail decode workers never stall on
//! sequential `fsync()` calls while scrolling through hundreds of photos.

use crossbeam_channel::{bounded, Receiver, RecvTimeoutError, Sender};
use parking_lot::RwLock;
use redb::{
    Database, Durability, ReadableDatabase, ReadableTable, ReadableTableMetadata, TableDefinition,
};
use std::collections::HashMap;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

const THUMB_TABLE: TableDefinition<&[u8; 24], &[u8]> = TableDefinition::new("thumbs_v1");

/// Header prepended to every cached entry: `[width: u16][height: u16][format: u8][reserved: 3B]`.
const PAYLOAD_HEADER_LEN: usize = 8;
pub const PIXEL_FMT_RGBA8888: u8 = 1;

const BATCH_MAX_ITEMS: usize = 32;
const BATCH_FLUSH_MS: u64 = 250;

#[derive(Debug, Clone)]
pub struct CachedThumbnail {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<u8>,
}

#[derive(Debug, Clone, Copy)]
pub struct CacheStats {
    pub entries: u64,
    pub db_bytes: u64,
}

enum WriterCmd {
    Put { key: [u8; 24], payload: Vec<u8> },
    Flush(Sender<()>),
    Clear(Sender<()>),
}

pub struct ThumbnailCache {
    db: Arc<Database>,
    db_path: PathBuf,
    tx: Sender<WriterCmd>,
    /// Hot in-flight write-back buffer so recently queued thumbnails are immediately readable before batch commit.
    pending: Arc<RwLock<HashMap<[u8; 24], Vec<u8>>>>,
}

impl ThumbnailCache {
    pub fn open(cache_dir: &Path) -> io::Result<Self> {
        std::fs::create_dir_all(cache_dir)?;
        let db_path = cache_dir.join("velox_thumbs.redb");
        let db = Arc::new(
            Database::create(&db_path)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?,
        );

        // Ensure table exists immediately
        let mut write_txn = db
            .begin_write()
            .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
        let _ = write_txn.set_durability(Durability::None);
        {
            let _ = write_txn
                .open_table(THUMB_TABLE)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
        }
        write_txn
            .commit()
            .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;

        let (tx, rx) = bounded::<WriterCmd>(512);
        let pending = Arc::new(RwLock::new(HashMap::new()));
        let db_bg = db.clone();
        let pending_bg = pending.clone();

        let _ = thread::Builder::new()
            .name("velox-redb-batcher".to_string())
            .spawn(move || batch_writer_loop(db_bg, rx, pending_bg));

        Ok(Self {
            db,
            db_path,
            tx,
            pending,
        })
    }

    #[inline]
    fn make_key(inode: u64, mtime: i64, size: u64, target_px: u32) -> [u8; 24] {
        let mut key = [0u8; 24];
        key[0..8].copy_from_slice(&inode.to_le_bytes());
        key[8..16].copy_from_slice(&mtime.to_le_bytes());
        let size_tagged = size ^ ((target_px as u64) << 48);
        key[16..24].copy_from_slice(&size_tagged.to_le_bytes());
        key
    }

    fn decode_payload(bytes: &[u8]) -> Option<CachedThumbnail> {
        if bytes.len() <= PAYLOAD_HEADER_LEN {
            return None;
        }
        let width = u16::from_le_bytes([bytes[0], bytes[1]]) as u32;
        let height = u16::from_le_bytes([bytes[2], bytes[3]]) as u32;
        let fmt = bytes[4];
        if fmt != PIXEL_FMT_RGBA8888 || width == 0 || height == 0 {
            return None;
        }
        let rgba = lz4_flex::decompress_size_prepended(&bytes[PAYLOAD_HEADER_LEN..]).ok()?;
        if rgba.len() != (width as usize) * (height as usize) * 4 {
            return None;
        }
        Some(CachedThumbnail {
            width,
            height,
            rgba,
        })
    }

    /// Reads and LZ4-decompresses a cached RGBA8888 thumbnail (checking in-flight batch first, then `redb`).
    pub fn get(
        &self,
        inode: u64,
        mtime: i64,
        size: u64,
        target_px: u32,
    ) -> Option<CachedThumbnail> {
        let key = Self::make_key(inode, mtime, size, target_px);
        if let Some(pending_bytes) = self.pending.read().get(&key) {
            return Self::decode_payload(pending_bytes);
        }
        let read_txn = self.db.begin_read().ok()?;
        let table = read_txn.open_table(THUMB_TABLE).ok()?;
        let val = table.get(&key).ok()??;
        Self::decode_payload(val.value())
    }

    /// Compresses RGBA8888 pixels with `lz4_flex` and enqueues into the non-blocking batch writer.
    pub fn put(
        &self,
        inode: u64,
        mtime: i64,
        size: u64,
        target_px: u32,
        width: u32,
        height: u32,
        rgba: &[u8],
    ) -> io::Result<()> {
        if width == 0 || height == 0 || width > u16::MAX as u32 || height > u16::MAX as u32 {
            return Ok(());
        }
        let compressed = lz4_flex::compress_prepend_size(rgba);
        let mut payload = Vec::with_capacity(PAYLOAD_HEADER_LEN + compressed.len());
        payload.extend_from_slice(&(width as u16).to_le_bytes());
        payload.extend_from_slice(&(height as u16).to_le_bytes());
        payload.push(PIXEL_FMT_RGBA8888);
        payload.extend_from_slice(&[0u8; 3]);
        payload.extend_from_slice(&compressed);

        let key = Self::make_key(inode, mtime, size, target_px);
        let pending_copy = payload.clone();
        self.pending.write().insert(key, pending_copy);
        if self.tx.try_send(WriterCmd::Put { key, payload }).is_err() {
            self.pending.write().remove(&key);
        }
        Ok(())
    }

    /// Blocks until any queued batch writes are committed to `redb`.
    pub fn flush(&self) {
        let (ack_tx, ack_rx) = bounded(1);
        if self.tx.send(WriterCmd::Flush(ack_tx)).is_ok() {
            let _ = ack_rx.recv();
        }
    }

    pub fn stats(&self) -> CacheStats {
        let db_entries = self
            .db
            .begin_read()
            .ok()
            .and_then(|tx| tx.open_table(THUMB_TABLE).ok())
            .and_then(|t| t.len().ok())
            .unwrap_or(0);
        let pending_entries = self.pending.read().len() as u64;
        let db_bytes = std::fs::metadata(&self.db_path).map(|m| m.len()).unwrap_or(0);
        CacheStats {
            entries: db_entries.max(pending_entries),
            db_bytes,
        }
    }

    pub fn clear(&self) -> io::Result<()> {
        self.pending.write().clear();
        let (ack_tx, ack_rx) = bounded(1);
        if self.tx.send(WriterCmd::Clear(ack_tx)).is_ok() {
            let _ = ack_rx.recv();
        }
        Ok(())
    }
}

fn batch_writer_loop(
    db: Arc<Database>,
    rx: Receiver<WriterCmd>,
    pending: Arc<RwLock<HashMap<[u8; 24], Vec<u8>>>>,
) {
    let mut batch: Vec<([u8; 24], Vec<u8>)> = Vec::with_capacity(BATCH_MAX_ITEMS);
    let mut batch_start: Option<Instant> = None;

    let commit_batch = |batch: &mut Vec<([u8; 24], Vec<u8>)>| {
        if batch.is_empty() {
            return;
        }
        if let Ok(mut write_txn) = db.begin_write() {
            let _ = write_txn.set_durability(Durability::None);
            let mut committed = false;
            if let Ok(mut table) = write_txn.open_table(THUMB_TABLE) {
                for (k, v) in batch.iter() {
                    let _ = table.insert(k, v.as_slice());
                }
                committed = true;
            }
            if committed {
                let _ = write_txn.commit();
            }
        }
        let mut guard = pending.write();
        for (k, _) in batch.drain(..) {
            guard.remove(&k);
        }
    };

    loop {
        let wait = if let Some(t0) = batch_start {
            Duration::from_millis(BATCH_FLUSH_MS).saturating_sub(t0.elapsed())
        } else {
            Duration::from_secs(3600)
        };

        match rx.recv_timeout(wait) {
            Ok(WriterCmd::Put { key, payload }) => {
                if batch.is_empty() {
                    batch_start = Some(Instant::now());
                }
                batch.push((key, payload));
                if batch.len() >= BATCH_MAX_ITEMS {
                    commit_batch(&mut batch);
                    batch_start = None;
                }
            }
            Ok(WriterCmd::Flush(ack)) => {
                commit_batch(&mut batch);
                batch_start = None;
                let _ = ack.send(());
            }
            Ok(WriterCmd::Clear(ack)) => {
                batch.clear();
                batch_start = None;
                pending.write().clear();
                if let Ok(mut write_txn) = db.begin_write() {
                    let _ = write_txn.set_durability(Durability::None);
                    let _ = write_txn.delete_table(THUMB_TABLE);
                    let _ = write_txn.open_table(THUMB_TABLE);
                    let _ = write_txn.commit();
                }
                let _ = ack.send(());
            }
            Err(RecvTimeoutError::Timeout) => {
                commit_batch(&mut batch);
                batch_start = None;
            }
            Err(RecvTimeoutError::Disconnected) => {
                commit_batch(&mut batch);
                break;
            }
        }
    }
}
