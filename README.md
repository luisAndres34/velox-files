<p align="center">
  <img src="docs/assets/velox-icon.png" alt="Velox Files Icon" width="128" />
</p>

<h1 align="center">Velox Files</h1>

<p align="center">
  <strong>Explorador de archivos, gestor de red/bóveda y suite de visores ultrarrápidos para Android impulsados por un núcleo 100% Rust NDK.</strong><br/>
  Diseñado para exprimir almacenamiento UFS 4.0 y pantallas 120/144 Hz sin bloqueos de SAF ni presión del GC.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Compile_SDK-37-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Compile SDK 37" />
  <img src="https://img.shields.io/badge/Target_SDK-36-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Target SDK 36" />
  <img src="https://img.shields.io/badge/Min_SDK-26-1F2630?style=flat-square" alt="Min SDK 26" />
  <img src="https://img.shields.io/badge/Rust-Edition_2024-DEA584?style=flat-square&logo=rust&logoColor=black" alt="Rust Edition 2024" />
  <img src="https://img.shields.io/badge/AGP-9.5.3-38BDF8?style=flat-square" alt="AGP 9.5.3" />
  <img src="https://img.shields.io/badge/Gradle-9.9.3-02303A?style=flat-square&logo=gradle&logoColor=white" alt="Gradle 9.9.3" />
  <img src="https://img.shields.io/badge/16_KB-Page_Size-3FB950?style=flat-square" alt="16 KB Page Size" />
  <img src="https://img.shields.io/badge/ABI-arm64--v8a-1F2630?style=flat-square" alt="arm64-v8a" />
</p>

---

## Por qué Velox Files

- **Floating UI y Edge-to-Edge (`FloatingMenuKit.kt`):** Interfaz translúcida oscura construida programáticamente en Kotlin sin inflación XML, con íconos vectoriales anti-aliased dibujados en `Canvas`, docks flotantes con auto-ocultamiento al hacer scroll, píldoras contextuales de selección/portapapeles/deshacer, modo inmersivo por toque y cumplimiento nativo de `WindowInsetsCompat` (`systemBars()` + `displayCutout()` + `ime()`) para `targetSdk = 36`.
- **Acceso POSIX directo sin SAF + Root/Shizuku:** Opera sobre rutas POSIX (`/storage/emulated/0/...`) aprovechando **FUSE Passthrough** en Android 12+ (`MANAGE_EXTERNAL_STORAGE`), autodetección de `/data/media/0` en dispositivos permisivos, volúmenes SD / USB OTG bajo `/storage/` e integración con **Shizuku Binder IPC** o **Root** (`PrivilegedAccessHelper`) para explorar `/Android/data` y `/Android/obb`.
- **Motor 100% Rust puro (`libvelox_core.so`):** Listado de directorios con `getdents64` (`rustix::fs::RawDir`), almacenamiento en **Struct of Arrays (SoA)** con arena UTF-8 contigua, `statx` diferido en segundo plano, ordenamiento paralelo con `rayon` + `radsort`, observador `inotify` en tiempo real y perfiles Baseline/Startup (`baselineProfiles`).
- **JNI Zero-Copy:** Empaqueta únicamente la ventana visible en buffers nativos binarios (`DirectByteBuffer` de 40 bytes por registro con lectura segura en `WindowRecordReader`) y entrega bitmaps directamente en GPU vía `AHardwareBuffer` con cero asignaciones por fila durante el scroll.

---

## Capacidades del explorador y herramientas

| Módulo / Función | Implementación | Capacidades clave |
| :--- | :--- | :--- |
| **Explorador principal (`MainActivity`)** | Rust `SoA` + `RecyclerView` + `Canvas` (`FastFileRowView` / `FastFileGridCardView`) | **Pestañas múltiples**, **Panel Dual (Split-Pane)**, carpetas **ancladas (Pins)**, vista lista/cuadrícula, **renombrado por lotes**, **Deshacer (Undo)** para renombrados/movimientos/papelera, búsqueda local, **búsqueda global Tantivy** y **Grep de contenido**. |
| **Transferencias y Papelera (`TransferManager`, `TrashManager`)** | `VeloxTransferService` (`ForegroundService`) + `copy_file_range` | Copias, movimientos, compresión y extracción en segundo plano con progreso por archivo/bytes, resolución de conflictos (*Sobrescribir / Renombrar / Omitir*), protección contra copia recursiva sobre sí mismo y **papelera real `.velox_trash`** con restauración (`TrashActivity`). |
| **Archivos comprimidos (`archive_ops.rs`)** | `zip 9` · `sevenz-rust2` · `rars 0.13` · `tar` + `flate2` / `lzma-rust2` / `bzip2-rs` / `ruzstd` | Navegación directa dentro de archivos sin extracción completa, soporte para **ZIP (AES-256), 7z (AES-256), RAR (con cifrado), TAR.GZ / TAR.XZ / TAR.BZ2 / TAR.ZST**, previsualización de entrada individual y **edición in-place de ZIP** (añadir, renombrar, eliminar). |
| **Bóveda cifrada (`VaultActivity`, `vault_ops.rs`)** | `aes 0.9` + `cbc` + `hmac` + `pbkdf2` + `androidx.biometric` | Cifrado local por streaming O(1) en AES-256-CBC + HMAC-SHA256, desbloqueo biométrico, autobloqueo al ir a segundo plano, limpieza automática de temporales descifrados y `FLAG_SECURE`. |
| **Panel y Analizador (`DashboardActivity`, `StorageAnalyzerActivity`, `CategoryFilesActivity`)** | Rust `fs_ops` + `sha2` + WorkManager (`VeloxIndexWorker`) | Categorías rápidas, estado de almacenamiento, **archivos más grandes**, **carpetas más pesadas**, **duplicados exactos por SHA-256**, **carpetas vacías**, **APKs huérfanos** e indexado periódico en segundo plano cada 6 h. |
| **Red y Compartir Wi-Fi (`NetworkBrowserActivity`, `WifiShareActivity`)** | `smbj 0.15` (SMB2/3) · `jsch 2.28` (SFTP) · FTP/FTPS · WebDAV · `wifi_server.rs` + `qrcode` | Exploración, subida y descarga en NAS/Windows/SSH/FTP/WebDAV (HTTP/HTTPS en LAN con `network_security_config.xml` y protección de credenciales en redirecciones) + servidor HTTP local con **código QR** y autenticación por PIN. |
| **Gestor de Apps y Comparador (`AppManagerActivity`, `DiffActivity`)** | `ApkInspector` + `QUERY_ALL_PACKAGES` + `fs_ops::diff` | Listado de apps instaladas, inspección de manifiesto/firmas/permisos, respaldo e instalación de APKs (`REQUEST_INSTALL_PACKAGES`), y **comparación Diff** de archivos de texto o directorios (incluyendo hash SHA-256). |

---

## Arquitectura

```mermaid
flowchart LR
    UI["Kotlin Canvas UI (MainActivity + Viewers + Network/Vault/Analyzer + FloatingMenuKit)"]
    JNI["Zero-Copy JNI Bridge (DirectByteBuffer / AHardwareBuffer)"]
    CORE["velox-core (getdents64 SoA, rayon/radsort, tantivy, redb+lz4, hayro, archive_ops, vault_ops, wifi_server)"]
    DOC["velox-doclayout (betteroffice + vello_cpu + skrifa + streaming OOXML decrypt)"]
    SHEET["velox-sheet (calamine + SIMD CSV/TSV + numfmt + sparse grid)"]

    UI <--> JNI
    JNI <--> CORE
    CORE --> DOC
    CORE --> SHEET
```

---

## Visores integrados

Todos los visores abren tanto rutas locales como URIs externos (`content://` vía file descriptor directo `open*Fd` o staging cifrado en memoria/archivo temporal seguro) desde un único router universal.

| Visor / Módulo | Motor subyacente | Capacidades clave |
| :--- | :--- | :--- |
| **PDF (`PdfViewerActivity`, `ContinuousPdfView`)** | `hayro 0.9` (Rust puro) + fallback a `PdfRenderer` | Renderizado HD por regiones en workers persistentes, **selección de texto**, **índice/marcadores (`/Outlines`)**, buscador en vivo con resaltado exacto, scrubber con mini-vista previa, impresión, exportación PNG y soporte de contraseña. |
| **Word (`DocxViewerActivity`)** | `betteroffice-docx-parse 0.6` + `vello_cpu 0.4` + `skrifa` | Paginación fiel, **Reflow móvil ("Lectura")**, descifrado OOXML Agile/Standard protegido con contraseña (`FLAG_SECURE`), búsqueda en vivo y salto por página. |
| **Presentaciones (`PptxViewerActivity`)** | `betteroffice-pptx-parse 0.6` + `duke-office-charts 0.4` + `usvg 0.50` | Modo continuo o paginado diapositiva a diapositiva, panel flotante de **notas del orador** y búsqueda conjunta en texto, tablas, gráficos y notas. |
| **Hojas de cálculo (`SheetViewerActivity`, `FastSheetCanvasView`)** | `velox-sheet` (`calamine 0.40` + parser CSV/TSV paralelo + streaming `quick-xml`) | Soporte XLSX, XLSM, XLSB, XLS, ODS, CSV/TSV (autodetección de encoding), cuadrícula dispersa para >100k filas, paneles congelados, pestañas flotantes de hojas, barra de fórmulas e inspector (`Ir a celda A1`). |
| **Imágenes (`ImageViewerActivity`, `ZoomImageView`)** | `zune-jpeg 0.5` + `png 0.18` + `AImageDecoder` + `AHardwareBuffer` | Capa base en GPU <5 ms + **decodificación regional parcial** (`BitmapRegionDecoder` con orientación EXIF) al hacer zoom hasta 20x, **recorte interactivo / rotación / guardado**, **deslizamiento de galería**, GIF/WebP animados, impresión y caché ACID `redb` + `lz4_flex`. |
| **Texto / Código / Hex (`TextViewerActivity`, `FastTextCanvasView`, `MarkdownRenderer`)** | `memmap2` + ARM NEON (`count_newlines_neon`) + `regex 1.13` | Apertura <2 ms en archivos multi-GB, **edición directa atómica** con historial Undo y buscar/reemplazar, vista Markdown renderizada, ajuste de línea virtualizado, modo binario hexadecimal y búsqueda Unicode insensible a acentos / palabra completa / Regex. |
| **Multimedia (`MediaPlayerActivity`, `VeloxAudioService`)** | `MediaPlayer` + `ForegroundService` (`mediaPlayback`) | Reproducción de video con **Picture-in-Picture (PiP)**, control de velocidad, **subtítulos `.srt`**, reproducción de audio en segundo plano con controles de notificación y manejo de `AudioFocus`. |
| **Router universal (`DocumentRouterActivity`)** | Sniffer binario en Rust (`velox-doclayout`) | Clasifica MIME genéricos (`application/octet-stream`, `application/zip`) por bytes mágicos y estructura OPC real, solicitando contraseña antes de lanzar el visor correcto sin exponer secretos en `Intent`. |

---

## Seguridad y resiliencia

- **Protección Anti-Zip Bomb y Path Traversal:** Validación estricta de tamaño descomprimido, ratio de compresión, presupuesto de lectura en flujos `.tar.*` (`BudgetedRead`), límites en decodificación de imágenes/PDF y bloqueo de rutas relativas (`..`, rutas absolutas) en `archive_ops`, `velox-sheet` y `velox-doclayout`.
- **Guardia contra DoS por `spinCount` y optimización criptográfica:** Límite explícito `MAX_OOXML_SPIN_COUNT` en derivación de claves OOXML Agile y cálculo único en stack del hash iterado.
- **Descifrado por streaming O(1):** Descifrado OOXML Agile (AES-CBC + HMAC `dataIntegrity`) y Standard (AES-ECB) y archivos de Bóveda (`vault_ops.rs`) sin duplicar el archivo completo en RAM.
- **Aislamiento estricto:** Las contraseñas jamás viajan en extras de `Intent`, `file_paths.xml` restringe el `FileProvider` sin declarar `<root-path>`, las redirecciones WebDAV protegen las cabeceras `Authorization` ante cambios de origen o degradaciones HTTPS→HTTP, y el servidor Wi-Fi acota cabeceras HTTP contra OOM.

---

## Stack tecnológico

| Componente | Versión | Rol en el proyecto |
| :--- | :--- | :--- |
| **Gradle / AGP** | `9.9.3` / `9.5.3` | Sistema de compilación y empaquetado Android con R8 y Baseline Profiles |
| **Android SDK** | `compileSdk = 37` / `targetSdk = 36` | Edge-to-edge (`WindowInsetsCompat`), `AHardwareBuffer`, `AImageDecoder` y PiP |
| **AndroidX / Material / Coroutines** | `core-ktx 1.19.1` · `material 1.14.0` · `work 2.11.2` · `1.11.0` | Ciclo de vida, WorkManager, Biometría (`1.1.0`) y concurrencia estructurada |
| **Red / Privilegios** | `smbj 0.15.0` · `jsch 2.28.9` · `shizuku 13.1.5` | Clientes SMB2/3 y SFTP puros JVM, y Binder IPC sin Root |
| **Rust Toolchain** | Edition `2024` (Workspace `resolver = "3"`) | Núcleo nativo `arm64-v8a` compilado con `cargo-ndk` y LTO (`fat`) |
| **JNI & NDK** | `jni 0.22` · NDK `26.3.11579264` | Puente seguro Rust ↔ JVM + alineación ELF de **16 KB** (`0x4000`) |
| **Motores Rust** | `hayro 0.9` · `calamine 0.40` · `tantivy 0.27` · `redb 5.0` · `vello_cpu 0.4` · `betteroffice 0.6` · `rars 0.13.4` | PDF, hojas de cálculo, búsqueda global, caché ACID, rasterizado 2D y archivos comprimidos |

---

## Estructura del proyecto

```text
.
├── app/
│   ├── build.gradle.kts              # Configuración Android (compileSdk 37, targetSdk 36, packaging 16 KB)
│   └── src/main/
│       ├── baselineProfiles/         # Perfiles ART de arranque y runtime (baseline-prof.txt / startup-prof.txt)
│       ├── java/com/velox/files/
│       │   ├── MainActivity.kt       # Explorador principal, pestañas, panel dual, búsqueda y archivos comprimidos
│       │   ├── DashboardActivity.kt  # Panel de categorías, recientes y espacio libre
│       │   ├── StorageAnalyzerActivity.kt # Analizador de almacenamiento (duplicados SHA-256, carpetas vacías, APKs)
│       │   ├── CategoryFilesActivity.kt / TrashActivity.kt / VaultActivity.kt / SettingsActivity.kt
│       │   ├── NetworkBrowserActivity.kt / WifiShareActivity.kt / AppManagerActivity.kt / DiffActivity.kt
│       │   ├── nativecore/           # Bindings JNI (VeloxNative.kt) y lector seguro WindowRecordReader
│       │   ├── network/              # NetworkClients (SMB/SFTP/FTP/WebDAV) y VeloxWifiShareService
│       │   ├── transfer/             # TransferManager y VeloxTransferService (ForegroundService)
│       │   ├── ui/                   # FloatingMenuKit.kt, FastFileRowView, FastFileGridCardView, ThumbnailLoader
│       │   ├── util/                 # UriOpener, VeloxFileOpener, VeloxVaultManager, TrashManager, PrivilegedAccessHelper, ApkInspector, VeloxIndexWorker
│       │   └── viewer/               # PDF, DOCX, PPTX, Sheet, Text/Hex, Image, MediaPlayer/AudioService y DocumentRouterActivity
│       └── res/                      # Iconos adaptativos, file_paths.xml, network_security_config.xml y temas
├── docs/assets/velox-icon.png        # Ícono oficial utilizado en este README
└── rust/
    ├── Cargo.toml                    # Workspace Rust (resolver 3 + perfiles LTO/release)
    ├── velox-core/                   # I/O POSIX (getdents64/statx), archive_ops, vault_ops, wifi_server, redb+lz4, tantivy, hayro, JNI
    ├── velox-doclayout/              # Sniffer binario, descifrado OOXML y render DOCX/PPTX vía vello_cpu
    └── velox-sheet/                  # Motor XLSX/XLS/ODS/CSV paralelo basado en calamine + quick-xml
```

---

## Compilación y pruebas

```powershell
# 1. Ejecutar todas las pruebas unitarias del workspace Rust
cd rust
cargo test --workspace --offline

# 2. Compilar la librería nativa arm64-v8a (alineación de 16 KB + LTO)
cargo ndk -t arm64-v8a -P 26 -o ..\app\src\main\jniLibs build -p velox-core --release

# 3. Verificar alineación ELF LOAD de 16 KB (Align = 0x4000)
llvm-readelf -lW ..\app\src\main\jniLibs\arm64-v8a\libvelox_core.so

# 4. Compilar APK Debug y Release (usando .so ya generado con -PskipRustBuild=true)
cd ..
.\gradlew.bat assembleDebug assembleRelease -PskipRustBuild=true

# 5. Verificar alineación de 16 KB dentro del APK Release
zipalign -c -P 16 -v 4 app\build\outputs\apk\release\app-release.apk
```
