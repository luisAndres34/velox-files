---
trigger: glob
globs: "**/*.rs, **/*.kt"
description: "Architecture and performance rules for Rust (NDK) and Kotlin/Android code."
---

# Android + Rust (NDK) Architecture

- **Storage:** Zero `SAF` for direct local storage.
- **ABI & native dependencies:** Build strictly for `arm64-v8a`. Never introduce C dependencies or OpenSSL (use pure-Rust alternatives).
- **JNI memory:** Every `DirectByteBuffer` must be allocated and owned by ART (`ByteBuffer.allocateDirect`); never transfer ownership of native memory without an explicit lifecycle.
- **Large streams:** Never use `memfd_create` for large streams.
- **UI & Canvas:** Always use `SP` (never `dp`) for typography drawn on Canvas, and apply `ellipsize = END` on single-line text.