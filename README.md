# Velox Files — 100% Rust-Core Ultra-Fast Android File Explorer & Viewer

Built to operate at hardware storage (UFS 4.0) and display (120/144 Hz) limits by bypassing Android's Java/Kotlin SAF & object-allocation bottlenecks with a 100% Rust NDK core (`libvelox_core.so`).

## Architecture Highlights

1. **Direct POSIX Storage Access (Zero SAF)**
   - Uses `MANAGE_EXTERNAL_STORAGE` + direct POSIX paths (`/storage/emulated/0/...`) leveraging Android 12+ **FUSE Passthrough**.
   - Auto-detects direct `/data/media/0` FUSE-bypass availability on rooted/permissive devices plus external SD/USB OTG volumes under `/storage/`.

2. **Rust I/O & Metadata Core (`rust/velox-core`)**
   - **`getdents64` via `rustix::fs::RawDir`** (`linux_raw` syscall backend) over a preallocated 256 KB buffer with zero per-file heap allocations.
   - **Struct of Arrays (SoA)** directory snapshot with a contiguous NUL-terminated UTF-8 name arena for L1/L2 cache locality and zero-alloc `CStr` lookups.
   - **Lazy `statx`** (with automatic `fstatat` fallback on older kernels) running across a fixed 6-thread UFS worker pool (`std::thread` + `crossbeam-channel` + `pread64`), only stating entries in the visible viewport + prefetch margin.
   - **Zero-Copy JNI Window (`jni` `NewDirectByteBuffer`)**: packs only the visible viewport into a contiguous 40-byte-stride binary buffer read directly by Kotlin with zero per-row GC allocations.
   - **Parallel Sorting & Filtering**: `rayon` (`par_sort_unstable` / Rust `ipnsort`) + **`radsort`** radix sort for numeric keys (Size / Date Modified).
   - **Real-time `rustix::fs::inotify`** watcher + Android `MediaStore` observer.

3. **Instant Built-In Viewers**
   - **Massive Text / Log / Code & Hex Viewer**: `memmap2` (< 2 ms open on multi-GB files) + parallel ARM NEON line indexing (`std::arch::aarch64` + `memchr` + `rayon`) + SIMD in-file search + virtualized 120/144 Hz Canvas (`FastTextCanvasView`).
   - **SIMD Image Decoder & Packed Thumbnail Cache**: pure-Rust `zune-jpeg` (SIMD IDCT), `png` (`image-png` NEON), `image` (WebP/GIF/BMP/ICO), plus Android NDK `AImageDecoder` + zero-copy GPU `AHardwareBuffer` (`Bitmap.wrapHardwareBuffer`). Thumbnails are LZ4-compressed (`lz4_flex`) into a single ACID `redb` database keyed by `(inode, mtime, size)`.
   - **PDF Viewer**: 100% pure-Rust `hayro` tiled/HD renderer (no ~20 MB external native binary) with optional Android `PdfRenderer` fallback toggle.
   - **Global Search**: pure-Rust `tantivy` n-gram full-device search index (LZ4 + mmap).

4. **120/144 FPS UI, 16 KB Page Alignment & Startup Profiles**
   - Flat custom `FastFileRowView` drawing directly onto `Canvas` with zero XML inflation and zero allocations in `onDraw`.
   - Android 15+ **16 KB ELF page alignment** enforced via `build.rs` (`-Wl,-z,max-page-size=16384`, `-Wl,-z,common-page-size=16384`) and `useLegacyPackaging = false`.
   - Includes **Baseline Profiles** and **Startup Profiles** (`app/src/main/baselineProfiles/`) + `androidx.profileinstaller`.

## Building & Profiling

```powershell
# 1. Run Rust core unit tests
cargo test --manifest-path rust/velox-core/Cargo.toml

# 2. Build arm64-v8a release Rust library (16 KB aligned, fat LTO)
cd rust/velox-core
cargo ndk -t arm64-v8a -P 26 -o ../../app/src/main/jniLibs build --release

# 3. Verify 16 KB ELF LOAD alignment (Align = 0x4000)
llvm-readelf -l app/src/main/jniLibs/arm64-v8a/libvelox_core.so

# 4. Build Debug / Release APK
gradle assembleDebug
gradle assembleRelease

# 5. Simpleperf / Perfetto profiling build (unstripped release symbols)
cargo ndk -t arm64-v8a -P 26 -o ../../app/src/main/jniLibs build --profile release-with-debug
```
