//! Fixed-size UFS-tuned I/O worker pool (`std::thread` + `crossbeam-channel`).
//!
//! Android blocks `io_uring` via SELinux for third-party apps; a fixed pool of 6 threads
//! matches typical UFS 3.1/4.0 command queue depth while avoiding thread oversubscription.
//! Concurrent file reads use `FileExt::read_at` (`pread64`) so threads share one FD lock-free.

use crossbeam_channel::{bounded, Sender};
use once_cell::sync::Lazy;
use std::fs::File;
use std::io;
use std::sync::atomic::{AtomicU64, Ordering};
use std::thread;

type BoxedJob = Box<dyn FnOnce() + Send + 'static>;

/// Global fixed UFS I/O pool (6 threads tuned to mobile UFS flash command queues).
pub static UFS_IO_POOL: Lazy<UfsIoPool> = Lazy::new(|| UfsIoPool::new(6));

/// Monotonic generation counter used to cancel stale off-screen thumbnail/stat jobs.
pub static SCROLL_GENERATION: AtomicU64 = AtomicU64::new(1);

pub struct UfsIoPool {
    tx: Sender<BoxedJob>,
    workers: usize,
}

impl UfsIoPool {
    pub fn new(workers: usize) -> Self {
        let (tx, rx) = bounded::<BoxedJob>(4096);
        for i in 0..workers {
            let rx = rx.clone();
            let _ = thread::Builder::new()
                .name(format!("velox-ufs-io-{i}"))
                .spawn(move || {
                    while let Ok(job) = rx.recv() {
                        job();
                    }
                });
        }
        Self { tx, workers }
    }

    pub fn worker_count(&self) -> usize {
        self.workers
    }

    /// Submits a fire-and-forget job; drops gracefully if queue is saturated during extreme fling.
    pub fn try_spawn<F: FnOnce() + Send + 'static>(&self, f: F) -> bool {
        self.tx.try_send(Box::new(f)).is_ok()
    }

    /// Runs a batch of independent I/O closures concurrently across the fixed UFS pool and waits.
    pub fn scope_batch<T: Send, F: Fn(usize) -> T + Sync>(&self, count: usize, f: F) -> Vec<T> {
        if count <= 1 {
            return (0..count).map(f).collect();
        }
        let threads = self.workers.min(count);
        let chunk_size = count.div_ceil(threads);
        let f_ref = &f;

        let mut results: Vec<Option<T>> = (0..count).map(|_| None).collect();
        thread::scope(|s| {
            let mut handles = Vec::with_capacity(threads);
            for t in 0..threads {
                let start = t * chunk_size;
                if start >= count {
                    break;
                }
                let end = (start + chunk_size).min(count);
                handles.push(s.spawn(move || {
                    let mut local = Vec::with_capacity(end - start);
                    for idx in start..end {
                        local.push((idx, f_ref(idx)));
                    }
                    local
                }));
            }
            for h in handles {
                if let Ok(part) = h.join() {
                    for (idx, val) in part {
                        results[idx] = Some(val);
                    }
                }
            }
        });

        results.into_iter().map(|v| v.unwrap()).collect()
    }
}

/// Lock-free positional read (`pread64` on Android/Linux, `seek_read` on Windows).
pub fn pread_exact_or_eof(file: &File, offset: u64, buf: &mut [u8]) -> io::Result<usize> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::FileExt;
        let mut total = 0;
        while total < buf.len() {
            let n = file.read_at(&mut buf[total..], offset + total as u64)?;
            if n == 0 {
                break;
            }
            total += n;
        }
        Ok(total)
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::FileExt;
        let mut total = 0;
        while total < buf.len() {
            let n = file.seek_read(&mut buf[total..], offset + total as u64)?;
            if n == 0 {
                break;
            }
            total += n;
        }
        Ok(total)
    }
}

/// Advances scroll generation so outdated thumbnail decodes skip work immediately.
pub fn bump_scroll_generation() -> u64 {
    SCROLL_GENERATION.fetch_add(1, Ordering::AcqRel) + 1
}

pub fn current_scroll_generation() -> u64 {
    SCROLL_GENERATION.load(Ordering::Acquire)
}
