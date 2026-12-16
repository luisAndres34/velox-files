//! Metric-equivalent SIL OFL font store + zero-RAM lazy `mmap` Android `/system/fonts` loader.
//!
//! - Uses `betteroffice-base-latin` (`&'static [u8]`, zero heap copy!) for deterministic
//!   Calibri/Arial/Times/Courier metrics.
//! - Maps Android `/system/fonts` via `memmap2::Mmap` (zero physical RAM touched until needed).
//! - Heavy CJK/symbol fallback fonts (`NotoSansCJK-Regular.ttc`, ~20–25 MB) are NOT even opened
//!   or mapped unless a document actually hits a glyph missing from the primary face!

use memmap2::MmapOptions;
use parking_lot::RwLock;
use skrifa::FontRef;
use std::collections::HashMap;
use std::fs::File;
use std::path::Path;
use std::sync::Arc;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum FontFamilyKind {
    Sans,
    Serif,
    Mono,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct FontStyleKey {
    pub kind: FontFamilyKind,
    pub bold: bool,
    pub italic: bool,
}

/// Zero-copy font backing: static bundled bytes OR read-only `mmap` of `/system/fonts`.
#[derive(Debug)]
pub enum FontBytes {
    Static(&'static [u8]),
    Mmap(memmap2::Mmap),
}

impl AsRef<[u8]> for FontBytes {
    #[inline]
    fn as_ref(&self) -> &[u8] {
        match self {
            Self::Static(b) => b,
            Self::Mmap(m) => m.as_ref(),
        }
    }
}

impl std::ops::Deref for FontBytes {
    type Target = [u8];

    #[inline]
    fn deref(&self) -> &[u8] {
        self.as_ref()
    }
}

pub struct FontStore {
    faces: RwLock<HashMap<FontStyleKey, Arc<FontBytes>>>,
    fallback_faces: RwLock<Vec<Arc<FontBytes>>>,
    primary_scanned: RwLock<bool>,
    fallbacks_scanned: RwLock<bool>,
}

fn mmap_font_file(path: &str) -> Option<Arc<FontBytes>> {
    let p = Path::new(path);
    let meta = std::fs::metadata(p).ok()?;
    if !meta.is_file() || meta.len() < 64 {
        return None;
    }
    let file = File::open(p).ok()?;
    let mmap = unsafe { MmapOptions::new().map(&file).ok()? };
    if FontRef::from_index(&mmap, 0).is_ok() {
        Some(Arc::new(FontBytes::Mmap(mmap)))
    } else {
        None
    }
}

impl FontStore {
    pub fn global() -> &'static Self {
        static STORE: std::sync::OnceLock<FontStore> = std::sync::OnceLock::new();
        STORE.get_or_init(Self::new)
    }

    fn new() -> Self {
        let mut map = HashMap::new();
        for (bold, italic, bytes) in base_latin::faces() {
            map.insert(
                FontStyleKey {
                    kind: FontFamilyKind::Sans,
                    bold,
                    italic,
                },
                Arc::new(FontBytes::Static(bytes)),
            );
        }
        Self {
            faces: RwLock::new(map),
            fallback_faces: RwLock::new(Vec::new()),
            primary_scanned: RwLock::new(false),
            fallbacks_scanned: RwLock::new(false),
        }
    }

    /// Classifies an OOXML/CSS font family name into its metric-equivalent family bucket.
    pub fn classify_family(name: &str) -> FontFamilyKind {
        let l = name.to_ascii_lowercase();
        if l.contains("mono")
            || l.contains("courier")
            || l.contains("consola")
            || l.contains("menlo")
            || l.contains("fira code")
            || l.contains("jetbrains")
        {
            FontFamilyKind::Mono
        } else if l.contains("serif")
            || l.contains("times")
            || l.contains("cambria")
            || l.contains("caladea")
            || l.contains("georgia")
            || l.contains("garamond")
            || l.contains("palatino")
            || l.contains("book")
        {
            FontFamilyKind::Serif
        } else {
            FontFamilyKind::Sans
        }
    }

    /// Lazily mmaps lightweight Android system Serif/Mono fonts (NEVER touches heavy CJK files!).
    pub fn ensure_system_fonts_loaded(&self) {
        if *self.primary_scanned.read() {
            return;
        }
        let mut scanned = self.primary_scanned.write();
        if *scanned {
            return;
        }
        *scanned = true;

        let candidates: &[(FontStyleKey, &[&str])] = &[
            (
                FontStyleKey {
                    kind: FontFamilyKind::Serif,
                    bold: false,
                    italic: false,
                },
                &["/system/fonts/NotoSerif-Regular.ttf", "/system/fonts/DroidSerif-Regular.ttf"],
            ),
            (
                FontStyleKey {
                    kind: FontFamilyKind::Serif,
                    bold: true,
                    italic: false,
                },
                &["/system/fonts/NotoSerif-Bold.ttf", "/system/fonts/DroidSerif-Bold.ttf"],
            ),
            (
                FontStyleKey {
                    kind: FontFamilyKind::Serif,
                    bold: false,
                    italic: true,
                },
                &["/system/fonts/NotoSerif-Italic.ttf", "/system/fonts/DroidSerif-Italic.ttf"],
            ),
            (
                FontStyleKey {
                    kind: FontFamilyKind::Serif,
                    bold: true,
                    italic: true,
                },
                &["/system/fonts/NotoSerif-BoldItalic.ttf", "/system/fonts/DroidSerif-BoldItalic.ttf"],
            ),
            (
                FontStyleKey {
                    kind: FontFamilyKind::Mono,
                    bold: false,
                    italic: false,
                },
                &["/system/fonts/DroidSansMono.ttf", "/system/fonts/CutiveMono.ttf"],
            ),
        ];

        let mut faces = self.faces.write();
        for (key, paths) in candidates {
            for p in *paths {
                if let Some(mapped) = mmap_font_file(p) {
                    faces.entry(*key).or_insert(mapped);
                    break;
                }
            }
        }
    }

    /// Lazily mmaps CJK / symbol fallback faces ONLY when a glyph is actually missing from the
    /// primary face! Zero physical RAM allocated on Latin/Spanish documents.
    fn ensure_fallback_fonts_loaded(&self) {
        if *self.fallbacks_scanned.read() {
            return;
        }
        let mut scanned = self.fallbacks_scanned.write();
        if *scanned {
            return;
        }
        *scanned = true;

        const FALLBACK_PATHS: &[&str] = &[
            "/system/fonts/NotoSansSymbols-Regular-Subsetted.ttf",
            "/system/fonts/NotoSansSymbols-Regular-Subsetted2.ttf",
            "/system/fonts/NotoSansCJK-Regular.ttc",
        ];

        let mut fallbacks = self.fallback_faces.write();
        for p in FALLBACK_PATHS {
            if let Some(mapped) = mmap_font_file(p) {
                fallbacks.push(mapped);
            }
        }
    }

    /// Resolves font bytes for the requested family & style, falling back deterministically to
    /// our bundled SIL OFL Liberation-equivalent face.
    pub fn resolve_face(&self, family: &str, bold: bool, italic: bool) -> Arc<FontBytes> {
        let kind = Self::classify_family(family);
        if kind != FontFamilyKind::Sans {
            self.ensure_system_fonts_loaded();
        }
        let faces = self.faces.read();
        if let Some(f) = faces.get(&FontStyleKey { kind, bold, italic }) {
            return f.clone();
        }
        if let Some(f) = faces.get(&FontStyleKey {
            kind,
            bold: false,
            italic: false,
        }) {
            return f.clone();
        }
        faces
            .get(&FontStyleKey {
                kind: FontFamilyKind::Sans,
                bold,
                italic,
            })
            .cloned()
            .unwrap_or_else(|| Arc::new(FontBytes::Static(base_latin::face(bold, italic))))
    }

    pub fn fallback_faces(&self) -> Vec<Arc<FontBytes>> {
        self.ensure_fallback_fonts_loaded();
        self.fallback_faces.read().clone()
    }
}
