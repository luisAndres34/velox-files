//! Real-time directory watcher using `rustix::fs::inotify` + `rustix::event::poll` + `eventfd`.
//!
//! Sleeps at 0% CPU inside kernel `poll()` until an inotify filesystem event arrives or
//! `stop()` signals the shutdown `eventfd`, waking the thread instantaneously without polling loops.

use parking_lot::Mutex;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;

#[cfg(any(target_os = "android", target_os = "linux"))]
use rustix::fd::OwnedFd;
#[cfg(any(target_os = "android", target_os = "linux"))]
use std::thread;

pub struct DirectoryWatcher {
    stop_flag: Arc<AtomicBool>,
    epoch: Arc<AtomicU64>,
    watched_path: Mutex<String>,
    #[cfg(any(target_os = "android", target_os = "linux"))]
    stop_efd: Option<Arc<OwnedFd>>,
}

impl DirectoryWatcher {
    pub fn start(path: &str) -> Self {
        let stop_flag = Arc::new(AtomicBool::new(false));
        let epoch = Arc::new(AtomicU64::new(0));
        let path_owned = path.to_string();

        #[cfg(any(target_os = "android", target_os = "linux"))]
        let stop_efd = {
            use rustix::event::{eventfd, EventfdFlags};
            let efd = eventfd(0, EventfdFlags::CLOEXEC | EventfdFlags::NONBLOCK)
                .ok()
                .map(Arc::new);

            if let Some(ref efd_arc) = efd {
                let stop_c = stop_flag.clone();
                let epoch_c = epoch.clone();
                let p = path_owned.clone();
                let efd_bg = efd_arc.clone();
                let _ = thread::Builder::new()
                    .name("velox-inotify".to_string())
                    .spawn(move || {
                        watch_loop_linux(&p, &stop_c, &epoch_c, &efd_bg);
                    });
            }
            efd
        };

        Self {
            stop_flag,
            epoch,
            watched_path: Mutex::new(path_owned),
            #[cfg(any(target_os = "android", target_os = "linux"))]
            stop_efd,
        }
    }

    pub fn change_epoch(&self) -> u64 {
        self.epoch.load(Ordering::Acquire)
    }

    pub fn path(&self) -> String {
        self.watched_path.lock().clone()
    }

    pub fn stop(&self) {
        self.stop_flag.store(true, Ordering::Release);
        #[cfg(any(target_os = "android", target_os = "linux"))]
        if let Some(ref efd) = self.stop_efd {
            let val: [u8; 8] = 1u64.to_ne_bytes();
            let _ = rustix::io::write(efd, &val);
        }
    }
}

impl Drop for DirectoryWatcher {
    fn drop(&mut self) {
        self.stop();
    }
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn watch_loop_linux(path: &str, stop: &AtomicBool, epoch: &AtomicU64, stop_efd: &OwnedFd) {
    use rustix::event::{poll, PollFd, PollFlags};
    use rustix::fs::inotify::{add_watch, init, CreateFlags, Reader, WatchFlags};
    use std::mem::MaybeUninit;

    let Ok(ifd) = init(CreateFlags::CLOEXEC | CreateFlags::NONBLOCK) else {
        return;
    };

    let mask = WatchFlags::CREATE
        | WatchFlags::DELETE
        | WatchFlags::MOVED_FROM
        | WatchFlags::MOVED_TO
        | WatchFlags::CLOSE_WRITE
        | WatchFlags::DELETE_SELF;

    if add_watch(&ifd, path, mask).is_err() {
        return;
    }

    let mut buf = [MaybeUninit::<u8>::uninit(); 4096];
    let mut reader = Reader::new(&ifd, &mut buf);

    while !stop.load(Ordering::Acquire) {
        let mut fds = [
            PollFd::new(&ifd, PollFlags::IN),
            PollFd::new(stop_efd, PollFlags::IN),
        ];

        match poll(&mut fds, None) {
            Ok(_) => {
                if fds[1].revents().intersects(PollFlags::IN | PollFlags::HUP)
                    || stop.load(Ordering::Acquire)
                {
                    break;
                }
                if fds[0].revents().contains(PollFlags::IN) {
                    let mut saw_event = false;
                    loop {
                        match reader.next() {
                            Ok(_ev) => saw_event = true,
                            Err(rustix::io::Errno::AGAIN) => break,
                            Err(_) => return,
                        }
                    }
                    if saw_event {
                        epoch.fetch_add(1, Ordering::AcqRel);
                    }
                }
            }
            Err(rustix::io::Errno::INTR) => continue,
            Err(_) => break,
        }
    }
}
