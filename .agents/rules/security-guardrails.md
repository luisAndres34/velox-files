---
trigger: model_decision
description: "Always apply when reading, writing, or auditing ZIP/OOXML or PDF parsers, cryptography, Intents, or FileProvider configuration."
---

# Security Guardrails

- **ZIP / OOXML / PDF:** Strictly enforce anti-Zip Bomb limits (compression ratio and max decompressed size) and block path traversal (`..`, absolute paths).
- **OOXML cryptography:** Enforce a reasonable upper bound on `spinCount` to prevent DoS and decrypt using O(1) memory streaming.
- **Android IPC & files:**
  - Never pass passwords, keys, or secrets in `Intent` extras.
  - Never declare `<root-path>` in `FileProvider` `file_paths.xml`.