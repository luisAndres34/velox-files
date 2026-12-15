---
trigger: glob
globs: "**/Cargo.toml, **/build.gradle.kts, **/libs.versions.toml, **/AndroidManifest.xml"
description: "Requires querying live up-to-date versions before editing Android or Rust dependencies and configuration."
---

# Version Freshness & Android/Rust Requirements

- **NEVER** write or guess library/crate versions from memory.
- Before adding or updating dependencies in `Cargo.toml`, query the `cratesio` MCP (or run `cargo add` / `cargo outdated`).
- Before editing `build.gradle.kts`, `libs.versions.toml`, or `AndroidManifest.xml`, query `Google Developer Knowledge` and `Context7` to verify current AndroidX, AGP, and Kotlin versions.
- Mandatory Google Play & platform requirements:
  - Always use the current Google Play `targetSdk` (**36**).
  - Implement **Edge-to-Edge** properly respecting `WindowInsets`.
  - Maintain **16 KB** ELF page alignment for native `.so` libraries.