<p align="center">
  <img src="docs/assets/velox-icon.png" alt="Velox Files Icon" width="128" />
</p>

<h1 align="center">Velox Files</h1>

<p align="center">
  <strong>Explorador de archivos y suite de visores ultrarrápidos para Android impulsados por un núcleo 100% Rust NDK.</strong><br/>
  Diseñado para exprimir almacenamiento UFS 4.0 y pantallas 120/144 Hz sin bloqueos de SAF ni presión del GC.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android_SDK-37-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android SDK 37" />
  <img src="https://img.shields.io/badge/Min_SDK-26-1F2630?style=flat-square" alt="Min SDK 26" />
  <img src="https://img.shields.io/badge/Rust-Edition_2024-DEA584?style=flat-square&logo=rust&logoColor=black" alt="Rust Edition 2024" />
  <img src="https://img.shields.io/badge/AGP-9.5.3-38BDF8?style=flat-square" alt="AGP 9.5.3" />
  <img src="https://img.shields.io/badge/Gradle-9.9.3-02303A?style=flat-square&logo=gradle&logoColor=white" alt="Gradle 9.9.3" />
  <img src="https://img.shields.io/badge/16_KB-Page_Size-3FB950?style=flat-square" alt="16 KB Page Size" />
  <img src="https://img.shields.io/badge/ABI-arm64--v8a-1F2630?style=flat-square" alt="arm64-v8a" />
</p>

---

## Por qué Velox Files

- **Floating UI y Edge-to-Edge (`FloatingMenuKit.kt`):** Interfaz translúcida oscura construida programáticamente en Kotlin sin inflación XML, con íconos vectoriales anti-aliased dibujados en `Canvas`, docks flotantes con auto-ocultamiento al hacer scroll, píldoras contextuales de selección/portapapeles, modo inmersivo por toque y cumplimiento nativo de `WindowInsetsCompat` (`systemBars()` + `ime()`) para Android 17 (`targetSdk = 37`).
- **Acceso POSIX directo sin SAF:** Opera sobre rutas POSIX (`/storage/emulated/0/...`) aprovechando **FUSE Passthrough** en Android 12+ (`MANAGE_EXTERNAL_STORAGE`), autodetección de `/data/media/0` en dispositivos permisivos y volúmenes externos SD / USB OTG bajo `/storage/`.
- **Motor 100% Rust puro (`libvelox_core.so`):** Listado de directorios con `getdents64` (`rustix::fs::RawDir`), almacenamiento en **Struct of Arrays (SoA)** con arena UTF-8 contigua, `statx` diferido en pool fijo de 6 hilos, ordenamiento paralelo con `rayon` + `radsort` y observador `inotify` en tiempo real.
- **JNI Zero-Copy:** Empaqueta únicamente la ventana visible en buffers nativos binarios (`DirectByteBuffer` de 40 bytes por registro) y entrega bitmaps directamente en GPU vía `AHardwareBuffer` con cero asignaciones por fila durante el scroll.

---

## Arquitectura

```mermaid
flowchart LR
    UI["Kotlin Canvas UI (MainActivity + 6 Viewers + FloatingMenuKit)"]
    JNI["Zero-Copy JNI Bridge (DirectByteBuffer / AHardwareBuffer)"]
    CORE["velox-core (getdents64 SoA, rayon/radsort, tantivy, redb+lz4, hayro, mmap2+NEON)"]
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
| **PDF (`PdfViewerActivity`)** | `hayro 0.9` (Rust puro) + fallback opcional a `PdfRenderer` | Renderizado HD por regiones, buscador en vivo por página/frase con resaltado exacto, lista de coincidencias, scrubber con mini-vista previa y soporte de contraseña. |
| **Word (`DocxViewerActivity`)** | `betteroffice-docx-parse 0.6` + `vello_cpu 0.4` + `skrifa` | Paginación fiel, **Reflow móvil ("Lectura")**, descifrado OOXML Agile/Standard protegido con contraseña, búsqueda en vivo y salto por página. |
| **Presentaciones (`PptxViewerActivity`)** | `betteroffice-pptx-parse 0.6` + `duke-office-charts 0.4` + `usvg 0.50` | Modo continuo o paginado diapositiva a diapositiva, panel flotante de **notas del orador** y búsqueda conjunta en texto, tablas, gráficos y notas. |
| **Hojas de cálculo (`SheetViewerActivity`)** | `velox-sheet` (`calamine 0.40` + parser CSV/TSV paralelo) | Soporte XLSX, XLS, ODS, CSV/TSV (autodetección de encoding), cuadrícula dispersa para >100k filas, pestañas flotantes de hojas, barra de fórmulas e inspector (`Ir a celda A1`). |
| **Imágenes (`ImageViewerActivity`)** | `zune-jpeg 0.5` + `png 0.18` + `AImageDecoder` + `AHardwareBuffer` | Capa base en GPU <5 ms + **decodificación regional parcial** (`BitmapRegionDecoder`) al hacer zoom hasta 20x sin OOM, rotación, caché ACID `redb` + `lz4_flex`. |
| **Texto / Código / Hex (`TextViewerActivity`)** | `memmap2` + ARM NEON (`count_newlines_neon`) + `regex 1.13` | Apertura <2 ms en archivos multi-GB, ajuste de línea virtualizado, modo binario hexadecimal, búsqueda Unicode insensible a acentos / palabra completa / Regex. |
| **Router universal (`DocumentRouterActivity`)** | Sniffer binario en Rust (`velox-doclayout`) | Clasifica MIME genéricos (`application/octet-stream`, `application/zip`) por bytes mágicos y estructura OPC real, solicitando contraseña antes de lanzar el visor correcto. |

---

## Seguridad y resiliencia

- **Protección Anti-Zip Bomb y Path Traversal:** Validación estricta de tamaño descomprimido, ratio de compresión y rutas relativas antes de procesar archivos OPC / ZIP (`velox-sheet`, `velox-doclayout`).
- **Guardia contra DoS por `spinCount`:** Límite explícito `MAX_OOXML_SPIN_COUNT` en derivación de claves OOXML para impedir congelamientos por archivos manipulados.
- **Descifrado por streaming O(1):** Descifrado OOXML Agile (AES-CBC + HMAC `dataIntegrity`) y Standard (AES-ECB) sin duplicar el archivo completo en RAM.
- **Aislamiento estricto:** Las contraseñas jamás viajan en extras de `Intent` y `file_paths.xml` restringe el `FileProvider` sin exponer `<root-path>`.

---

## Stack tecnológico

| Componente | Versión | Rol en el proyecto |
| :--- | :--- | :--- |
| **Gradle / AGP** | `9.9.3` / `9.5.3` | Sistema de compilación y empaquetado Android con R8 |
| **Android SDK** | `compileSdk = 37` / `targetSdk = 37` | Soporte Android 17, edge-to-edge y `AHardwareBuffer` |
| **AndroidX / Material / Coroutines** | `core-ktx 1.19.1` · `material 1.14.0` · `1.11.0` | Ciclo de vida, `WindowInsetsCompat` y concurrencia estructurada |
| **Rust Toolchain** | Edition `2024` (Workspace `resolver = "3"`) | Núcleo nativo `arm64-v8a` compilado con `cargo-ndk` y LTO |
| **JNI & NDK** | `jni 0.22.4` · NDK `26.3.11579264` | Puente seguro Rust ↔ JVM + alineación ELF de **16 KB** (`0x4000`) |
| **Motores Rust** | `hayro 0.9` · `calamine 0.40` · `tantivy 0.27` · `redb 5.0` · `vello_cpu 0.4` · `betteroffice 0.6` | PDF, hojas de cálculo, búsqueda global n-gram, caché ACID y rasterizado vectorial 2D |

---

## Estructura del proyecto

```text
.
├── app/
│   ├── build.gradle.kts              # Configuración Android (SDK 37, packaging 16 KB, baseline profiles)
│   └── src/main/
│       ├── java/com/velox/files/
│       │   ├── MainActivity.kt       # Explorador principal con dock flotante y selección múltiple
│       │   ├── nativecore/           # Bindings JNI (VeloxNative.kt) y lector DirectByteBuffer
│       │   ├── ui/                   # FloatingMenuKit.kt, FastFileRowView, FileListAdapter, ThumbnailLoader
│       │   ├── util/                 # UriOpener (FileProvider/FD seguro), VeloxPrefs, Formatters
│       │   └── viewer/               # PDF, DOCX, PPTX, Sheet, Text/Hex, Image y DocumentRouterActivity
│       └── res/                      # Iconos adaptativos (mipmap-*), colores flotantes y temas
├── docs/assets/velox-icon.png        # Ícono oficial utilizado en este README
└── rust/
    ├── Cargo.toml                    # Workspace Rust (resolver 3 + perfiles LTO/release)
    ├── velox-core/                   # I/O POSIX (getdents64/statx), caché redb+lz4, tantivy, hayro, puente JNI
    ├── velox-doclayout/              # Sniffer binario, descifrado OOXML y render DOCX/PPTX vía vello_cpu
    └── velox-sheet/                  # Motor XLSX/XLS/ODS/CSV paralelo basado en calamine
```

---

## Compilación y pruebas

```powershell
# 1. Ejecutar todas las pruebas unitarias del workspace Rust
cargo test --manifest-path rust\Cargo.toml

# 2. Compilar la librería nativa arm64-v8a (alineación de 16 KB + LTO)
cd rust\velox-core
cargo ndk -t arm64-v8a -P 26 -o ..\..\app\src\main\jniLibs build -p velox-core --release

# 3. Verificar alineación ELF LOAD de 16 KB (Align = 0x4000)
llvm-readelf -l app\src\main\jniLibs\arm64-v8a\libvelox_core.so

# 4. Compilar APK Debug y Release (usando .so ya generado con -PskipRustBuild=true)
.\gradlew.bat assembleDebug -PskipRustBuild=true
.\gradlew.bat assembleRelease -PskipRustBuild=true

# 5. Perfilado con símbolos para Simpleperf / Perfetto
cargo ndk -t arm64-v8a -P 26 -o ..\..\app\src\main\jniLibs build --profile release-with-debug
```
