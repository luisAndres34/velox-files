//! Fixed-size persistent UFS-tuned I/O worker pool (`rayon::ThreadPool`).
//!
//! Android blocks `io_uring` via SELinux for third-party apps; a persistent 6-thread pool
//! matches typical UFS 3.1/4.0 command queue depth while eliminating per-call `pthread_create`
//! + stack `mmap`/`munmap` overhead during directory scroll and statx batches.
//! Concurrent file reads use `FileExt::read_at` (`pread64`) so threads share one FD lock-free.

use once_cell::sync::Lazy;
use rayon::prelude::*;
use std::fs::File;
use std::io;
use std::sync::atomic::{AtomicU64, Ordering};

/// Global fixed persistent UFS I/O pool (6 threads tuned to mobile UFS flash command queues).
pub static UFS_IO_POOL: Lazy<UfsIoPool> = Lazy::new(|| UfsIoPool::new(6));

/// Monotonic generation counter used to cancel stale off-screen thumbnail/stat jobs.
pub static SCROLL_GENERATION: AtomicU64 = AtomicU64::new(1);

pub struct UfsIoPool {
    pool: rayon::ThreadPool,
    workers: usize,
}

impl UfsIoPool {
    pub fn new(workers: usize) -> Self {
        let pool = rayon::ThreadPoolBuilder::new()
            .num_threads(workers.max(1))
            .thread_name(|i| format!("velox-ufs-io-{i}"))
            .build()
            .expect("Failed to create UFS_IO_POOL");
        Self {
            pool,
            workers: workers.max(1),
        }
    }

    pub fn worker_count(&self) -> usize {
        self.workers
    }

    /// Submits a fire-and-forget job onto the persistent UFS worker pool.
    pub fn try_spawn<F: FnOnce() + Send + 'static>(&self, f: F) -> bool {
        self.pool.spawn(f);
        true
    }

    /// Runs a batch of independent I/O closures concurrently across the persistent 6-thread pool
    /// with ZERO thread creation/destruction overhead per call.
    pub fn scope_batch<T: Send, F: Fn(usize) -> T + Sync>(&self, count: usize, f: F) -> Vec<T> {
        if count <= 1 {
            return (0..count).map(f).collect();
        }
        let f_ref = &f;
        self.pool
            .install(|| (0..count).into_par_iter().map(|i| f_ref(i)).collect())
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
