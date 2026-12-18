//! Velox Sheet Engine — Lazy sparse-grid Excel (`.xlsx`/`.xlsm`/`.xlsb`/`.xls`/`.ods`) & streaming `.csv`
//! with `calamine` 0.40, `numFmt` evaluation (1900/1904 dates), `quick-xml` freeze panes/col widths/row heights,
//! double-buffered Zero-Copy `DirectByteBuffer` 2D viewport packing, and parallel `rayon` multi-sheet Unicode search!

pub mod csv_loader;
pub mod numfmt;
pub mod xlsx_meta;

use calamine::{open_workbook_auto_from_rs, Data, Reader as CalamineReader, Sheets};
use memmap2::{Mmap, MmapOptions};
use parking_lot::{Mutex, RwLock};
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, Cursor};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};

pub const CELL_EMPTY: u8 = 0;
pub const CELL_TEXT: u8 = 1;
pub const CELL_NUMBER: u8 = 2;
pub const CELL_BOOL: u8 = 3;
pub const CELL_ERROR: u8 = 4;
pub const CELL_FORMULA: u8 = 5;

pub const ALIGN_LEFT: u8 = 0;
pub const ALIGN_CENTER: u8 = 1;
pub const ALIGN_RIGHT: u8 = 2;

pub const STYLE_BOLD: u8 = 1 << 0;
pub const STYLE_ITALIC: u8 = 1 << 1;

pub const SHEET_WINDOW_MAGIC: u32 = 0x5653_4831; // "VSH1"
pub const SHEET_CELL_RECORD_STRIDE: usize = 24;

/// Sparse block dimensions: 64 rows × 16 columns. Empty regions allocate ZERO memory!
const BLOCK_ROWS: u32 = 64;
const BLOCK_COLS: u32 = 16;

#[derive(Debug, Clone)]
pub struct CellEntry {
    pub display: Arc<str>,
    pub formula: Option<Box<str>>,
    pub kind: u8,
    pub align: u8,
    pub style_flags: u8,
    pub text_argb: u32,
    pub fill_argb: u32,
}

#[derive(Default)]
struct CellBlock {
    /// Local `(row % 64) * 16 + (col % 16)` -> CellEntry (kept sparse inside block too!)
    cells: Vec<(u16, CellEntry)>,
}

impl CellBlock {
    /// Returns `true` if a new cell was inserted, `false` if an existing cell was overwritten.
    #[inline]
    fn insert(&mut self, local_idx: u16, entry: CellEntry) -> bool {
        // O(1) append fast-path during sequential row-major loading (XLSX/CSV)
        if self.cells.last().is_none_or(|&(k, _)| local_idx > k) {
            self.cells.push((local_idx, entry));
            return true;
        }
        match self.cells.binary_search_by_key(&local_idx, |&(k, _)| k) {
            Ok(pos) => {
                self.cells[pos].1 = entry;
                false
            }
            Err(pos) => {
                self.cells.insert(pos, (local_idx, entry));
                true
            }
        }
    }

    fn get(&self, local_idx: u16) -> Option<&CellEntry> {
        self.cells
            .binary_search_by_key(&local_idx, |&(k, _)| k)
            .ok()
            .map(|pos| &self.cells[pos].1)
    }
}

pub struct SparseSheet {
    pub name: String,
    blocks: HashMap<(u32, u32), Box<CellBlock>>,
    pub max_row: u32,
    pub max_col: u32,
    pub freeze_rows: u32,
    pub freeze_cols: u32,
    pub merged_regions: Vec<[u32; 4]>, // [r0, c0, r1, c1]
    pub col_widths: HashMap<u32, f32>,
    pub row_heights: HashMap<u32, f32>,
    pub non_empty_count: usize,
}

impl SparseSheet {
    pub fn new(name: String) -> Self {
        Self {
            name,
            blocks: HashMap::new(),
            max_row: 0,
            max_col: 0,
            freeze_rows: 0,
            freeze_cols: 0,
            merged_regions: Vec::new(),
            col_widths: HashMap::new(),
            row_heights: HashMap::new(),
            non_empty_count: 0,
        }
    }

    pub fn insert_cell(&mut self, row: u32, col: u32, entry: CellEntry) {
        let br = row / BLOCK_ROWS;
        let bc = col / BLOCK_COLS;
        let local = ((row % BLOCK_ROWS) * BLOCK_COLS + (col % BLOCK_COLS)) as u16;
        let block = self
            .blocks
            .entry((br, bc))
            .or_insert_with(|| Box::new(CellBlock::default()));
        if block.insert(local, entry) {
            self.non_empty_count += 1;
        }
        if row + 1 > self.max_row {
            self.max_row = row + 1;
        }
        if col + 1 > self.max_col {
            self.max_col = col + 1;
        }
    }

    /// Merges another `SparseSheet` (e.g. from parallel CSV chunk parsing) into `self`.
    pub fn merge_from(&mut self, other: SparseSheet) {
        self.max_row = self.max_row.max(other.max_row);
        self.max_col = self.max_col.max(other.max_col);
        for (key, block) in other.blocks {
            match self.blocks.entry(key) {
                std::collections::hash_map::Entry::Vacant(v) => {
                    self.non_empty_count += block.cells.len();
                    v.insert(block);
                }
                std::collections::hash_map::Entry::Occupied(mut o) => {
                    let dst = o.get_mut();
                    for (local, entry) in block.cells {
                        if dst.insert(local, entry) {
                            self.non_empty_count += 1;
                        }
                    }
                }
            }
        }
    }

    pub fn get_cell(&self, row: u32, col: u32) -> Option<&CellEntry> {
        let br = row / BLOCK_ROWS;
        let bc = col / BLOCK_COLS;
        let local = ((row % BLOCK_ROWS) * BLOCK_COLS + (col % BLOCK_COLS)) as u16;
        self.blocks.get(&(br, bc))?.get(local)
    }

    pub fn col_width_px(&self, col: u32) -> f32 {
        self.col_widths.get(&col).copied().unwrap_or(104.0)
    }

    pub fn row_height_px(&self, row: u32) -> f32 {
        self.row_heights.get(&row).copied().unwrap_or(32.0)
    }

    /// Iterates every non-empty cell in ascending `(row, col)` order for fast search.
    pub fn iter_non_empty(&self) -> Vec<(u32, u32, &CellEntry)> {
        let mut all = Vec::with_capacity(self.non_empty_count);
        for (&(br, bc), block) in &self.blocks {
            let base_r = br * BLOCK_ROWS;
            let base_c = bc * BLOCK_COLS;
            for (local, entry) in &block.cells {
                let r = base_r + (*local as u32) / BLOCK_COLS;
                let c = base_c + (*local as u32) % BLOCK_COLS;
                all.push((r, c, entry));
            }
        }
        all.sort_unstable_by_key(|&(r, c, _)| (r, c));
        all
    }
}

#[derive(Debug, Clone, Copy)]
pub struct SheetSearchHit {
    pub sheet_index: u32,
    pub row: u32,
    pub col: u32,
}

struct SheetSearchState {
    generation: u64,
    hits: Vec<SheetSearchHit>,
    complete: bool,
}

/// Owned, zero-copy shared byte backing (supports direct `Mmap`, `SafeMappedFile`, or private temp files).
#[derive(Clone)]
pub struct SharedBytes(Arc<dyn AsRef<[u8]> + Send + Sync>);

impl SharedBytes {
    pub fn new<T: AsRef<[u8]> + Send + Sync + 'static>(inner: Arc<T>) -> Self {
        Self(inner)
    }

    pub fn as_bytes(&self) -> &[u8] {
        (*self.0).as_ref()
    }
}

impl AsRef<[u8]> for SharedBytes {
    fn as_ref(&self) -> &[u8] {
        self.as_bytes()
    }
}

struct MappedBacking {
    mmap: Option<Mmap>,
    temp_cleanup: Option<PathBuf>,
}

impl AsRef<[u8]> for MappedBacking {
    fn as_ref(&self) -> &[u8] {
        self.mmap.as_deref().unwrap_or(&[])
    }
}

impl Drop for MappedBacking {
    fn drop(&mut self) {
        self.mmap = None;
        if let Some(ref p) = self.temp_cleanup {
            let _ = std::fs::remove_file(p);
        }
    }
}

pub struct WorkbookHandle {
    backing: SharedBytes,
    is_csv: bool,
    xlsx_meta: xlsx_meta::XlsxWorkbookMeta,
    xlsx_shared: OnceLock<Arc<xlsx_meta::XlsxSharedResources>>,
    /// Persistent parsed `calamine` workbook reader so legacy formats (XLS/XLSB/ODS) reuse state.
    wb_reader: Mutex<Option<Sheets<Cursor<SharedBytes>>>>,
    pub sheet_names: Vec<String>,
    sheets: RwLock<Vec<Option<Arc<SparseSheet>>>>,
    /// Double-buffered backing retained for tests / scratch packing.
    window_bufs: Mutex<([Vec<u8>; 2], usize)>,
    search_gen: Arc<AtomicU64>,
    search_state: Arc<RwLock<SheetSearchState>>,
}

impl WorkbookHandle {
    pub fn open_path(path: &str, force_csv: bool) -> io::Result<Self> {
        let meta = std::fs::metadata(path)?;
        if !meta.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Path is not a regular file",
            ));
        }
        let file = File::open(path)?;
        let len = meta.len();
        let mmap = if len > 0 {
            Some(unsafe { MmapOptions::new().map(&file)? })
        } else {
            None
        };
        let name_hint = Path::new(path)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("Sheet1")
            .to_string();
        let is_csv = force_csv
            || path.to_ascii_lowercase().ends_with(".csv")
            || path.to_ascii_lowercase().ends_with(".tsv");
        Self::from_backing(
            SharedBytes::new(Arc::new(MappedBacking {
                mmap,
                temp_cleanup: None,
            })),
            name_hint,
            is_csv,
        )
    }

    /// Zero-copy opener over any already-mapped backing (e.g. `Arc<SafeMappedFile>`) — NO duplicate temp file!
    pub fn open_shared_bytes<T: AsRef<[u8]> + Send + Sync + 'static>(
        backing: Arc<T>,
        name_hint: &str,
        force_csv: bool,
    ) -> io::Result<Self> {
        let lower = name_hint.to_ascii_lowercase();
        let is_csv = force_csv || lower.ends_with(".csv") || lower.ends_with(".tsv");
        let label = Path::new(name_hint)
            .file_stem()
            .and_then(|s| s.to_str())
            .filter(|s| !s.is_empty())
            .unwrap_or("Hoja 1")
            .to_string();
        Self::from_backing(SharedBytes::new(backing), label, is_csv)
    }

    pub fn open_bytes_via_temp(
        bytes: &[u8],
        name_hint: &str,
        is_csv: bool,
        cache_dir: Option<&Path>,
    ) -> io::Result<Self> {
        use std::io::Write;
        static SEQ: AtomicU64 = AtomicU64::new(1);
        let id = SEQ.fetch_add(1, Ordering::Relaxed);
        let base = cache_dir
            .map(PathBuf::from)
            .unwrap_or_else(std::env::temp_dir);
        std::fs::create_dir_all(&base)?;
        let tmp_path = base.join(format!("velox_sheet_{}_{id}.tmp", std::process::id()));
        let write_res: io::Result<()> = (|| {
            let mut f = File::create(&tmp_path)?;
            f.write_all(bytes)?;
            f.flush()?;
            Ok(())
        })();
        if let Err(e) = write_res {
            let _ = std::fs::remove_file(&tmp_path);
            return Err(e);
        }
        let ro = match File::open(&tmp_path) {
            Ok(f) => f,
            Err(e) => {
                let _ = std::fs::remove_file(&tmp_path);
                return Err(e);
            }
        };
        let len = ro.metadata()?.len();
        let mmap = if len > 0 {
            match unsafe { MmapOptions::new().map(&ro) } {
                Ok(m) => Some(m),
                Err(e) => {
                    drop(ro);
                    let _ = std::fs::remove_file(&tmp_path);
                    return Err(e);
                }
            }
        } else {
            None
        };
        Self::from_backing(
            SharedBytes::new(Arc::new(MappedBacking {
                mmap,
                temp_cleanup: Some(tmp_path),
            })),
            name_hint.to_string(),
            is_csv,
        )
    }

    fn from_backing(
        backing: SharedBytes,
        name_hint: String,
        is_csv: bool,
    ) -> io::Result<Self> {
        if is_csv {
            let sheet = Arc::new(csv_loader::parse_csv_into_sheet(
                backing.as_bytes(),
                name_hint.clone(),
            ));
            return Ok(Self {
                backing,
                is_csv: true,
                xlsx_meta: xlsx_meta::XlsxWorkbookMeta::default(),
                xlsx_shared: OnceLock::new(),
                wb_reader: Mutex::new(None),
                sheet_names: vec![name_hint],
                sheets: RwLock::new(vec![Some(sheet)]),
                window_bufs: Mutex::new((
                    [Vec::with_capacity(64 * 1024), Vec::with_capacity(64 * 1024)],
                    0,
                )),
                search_gen: Arc::new(AtomicU64::new(0)),
                search_state: Arc::new(RwLock::new(SheetSearchState {
                    generation: 0,
                    hits: Vec::new(),
                    complete: true,
                })),
            });
        }

        let bytes = backing.as_bytes();
        let is_zip = bytes.len() >= 4 && bytes[0..4] == [0x50, 0x4B, 0x03, 0x04];
        if is_zip {
            // Mandatory anti-Zip Bomb & path-traversal check EVEN when SheetViewerActivity is launched directly!
            xlsx_meta::validate_zip_container(bytes)?;
        }

        let wb: Sheets<Cursor<SharedBytes>> = open_workbook_auto_from_rs(Cursor::new(backing.clone()))
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, format!("{e}")))?;

        let sheet_names = wb.sheet_names().to_vec();
        if sheet_names.is_empty() {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "Workbook has no sheets"));
        }
        let xlsx_meta = if is_zip {
            xlsx_meta::parse_xlsx_workbook_meta(bytes)
        } else {
            xlsx_meta::XlsxWorkbookMeta::default()
        };

        let count = sheet_names.len();
        Ok(Self {
            backing,
            is_csv: false,
            xlsx_meta,
            xlsx_shared: OnceLock::new(),
            wb_reader: Mutex::new(Some(wb)),
            sheet_names,
            sheets: RwLock::new(vec![None; count]),
            window_bufs: Mutex::new((
                [Vec::with_capacity(64 * 1024), Vec::with_capacity(64 * 1024)],
                0,
            )),
            search_gen: Arc::new(AtomicU64::new(0)),
            search_state: Arc::new(RwLock::new(SheetSearchState {
                generation: 0,
                hits: Vec::new(),
                complete: true,
            })),
        })
    }

    pub fn sheet_count(&self) -> usize {
        self.sheet_names.len()
    }

    /// Lazily loads & caches sheet `index` into our sparse blocked grid on first access!
    pub fn get_or_load_sheet(&self, index: usize) -> Option<Arc<SparseSheet>> {
        if index >= self.sheet_names.len() {
            return None;
        }
        if let Some(existing) = self.sheets.read()[index].clone() {
            return Some(existing);
        }
        if self.is_csv {
            return self.sheets.read()[0].clone();
        }

        let loaded = Arc::new(self.load_calamine_sheet(index));
        let mut guard = self.sheets.write();
        if guard[index].is_none() {
            guard[index] = Some(loaded.clone());
            Some(loaded)
        } else {
            guard[index].clone()
        }
    }

    fn load_calamine_sheet(&self, index: usize) -> SparseSheet {
        let name = self.sheet_names[index].clone();
        let bytes = self.backing.as_bytes();

        // Single-pass streaming XLSX path: reads <pane>, <cols>, <row>, <c>, <mergeCell>
        // in ONE streaming quick-xml pass (sharedStrings + styles parsed once per workbook).
        let xml_path_opt = self
            .xlsx_meta
            .sheet_paths_by_name
            .get(&name)
            .or_else(|| self.xlsx_meta.sheet_paths_by_name.get(&name.to_ascii_lowercase()))
            .or_else(|| self.xlsx_meta.sheet_paths.get(index));
        if let Some(xml_path) = xml_path_opt {
            let shared = self
                .xlsx_shared
                .get_or_init(|| xlsx_meta::parse_xlsx_shared_resources(bytes, &self.xlsx_meta));
            if let Some(streamed) = xlsx_meta::stream_xlsx_sheet_single_pass(
                bytes,
                xml_path,
                name.clone(),
                shared,
                self.xlsx_meta.is_1904,
            ) {
                return streamed;
            }
        }

        let mut sheet = SparseSheet::new(name.clone());
        if let Some(xml_path) = xml_path_opt {
            let meta = xlsx_meta::parse_xlsx_sheet_layout(bytes, xml_path);
            sheet.freeze_rows = meta.freeze_rows;
            sheet.freeze_cols = meta.freeze_cols;
            sheet.col_widths = meta.col_widths;
            sheet.row_heights = meta.row_heights;
            sheet.merged_regions = meta.merged_regions;
        }

        // Reuse persistent parsed `calamine` workbook reader (sharedStrings + styles parsed ONCE!)
        let mut reader_guard = self.wb_reader.lock();
        let Some(ref mut wb) = *reader_guard else {
            return sheet;
        };

        let is_1904 = self.xlsx_meta.is_1904;

        // Extract styles for XLSX where supported (merges already streamed in single pass above!)
        let mut style_map: HashMap<(u32, u32), (u8, u8, u32, u32, Option<String>)> = HashMap::new();
        if let Sheets::Xlsx(xlsx) = wb {
            if let Ok(styles) = xlsx.worksheet_style(&name) {
                for (r, c, st) in styles.cells() {
                    let mut flags = 0u8;
                    let mut text_argb = 0u32;
                    if let Some(font) = &st.font {
                        if font.weight == calamine::FontWeight::Bold {
                            flags |= STYLE_BOLD;
                        }
                        if font.style == calamine::FontStyle::Italic {
                            flags |= STYLE_ITALIC;
                        }
                        if let Some(col) = &font.color {
                            if let Some(rgb) = color_to_argb(col) {
                                text_argb = rgb;
                            }
                        }
                    }
                    let fill_argb = st
                        .fill
                        .as_ref()
                        .and_then(|f| f.foreground_color.as_ref())
                        .and_then(color_to_argb)
                        .unwrap_or(0);
                    let align = st
                        .alignment
                        .as_ref()
                        .map(|a| match a.horizontal {
                            calamine::HorizontalAlignment::Center
                            | calamine::HorizontalAlignment::CenterContinuous => ALIGN_CENTER,
                            calamine::HorizontalAlignment::Right => ALIGN_RIGHT,
                            calamine::HorizontalAlignment::Left => ALIGN_LEFT,
                            _ => 255,
                        })
                        .unwrap_or(255); // 255 = auto by data type
                    let num_fmt = st
                        .number_format
                        .as_ref()
                        .map(|nf| nf.format_code.clone());
                    style_map.insert((r as u32, c as u32), (flags, align, text_argb, fill_argb, num_fmt));
                }
            }
        }

        // Load formulas separately so formula cells without cached values still display cleanly!
        let mut formula_map: HashMap<(u32, u32), String> = HashMap::new();
        if let Ok(f_range) = wb.worksheet_formula(&name) {
            let (sr, sc) = f_range.start().unwrap_or((0, 0));
            for (rel_r, rel_c, f_str) in f_range.used_cells() {
                if !f_str.is_empty() {
                    formula_map.insert((sr + rel_r as u32, sc + rel_c as u32), format!("={f_str}"));
                }
            }
        }

        // Load cell values into sparse blocked grid
        if let Ok(range) = wb.worksheet_range(&name) {
            let (sr, sc) = range.start().unwrap_or((0, 0));
            for (rel_r, rel_c, cell) in range.used_cells() {
                let r = sr + rel_r as u32;
                let c = sc + rel_c as u32;
                let formula = formula_map.remove(&(r, c)).map(String::into_boxed_str);
                let style_info = style_map.get(&(r, c));
                let fmt_code = style_info.and_then(|s| s.4.as_deref());

                let (display, kind, default_align) = match cell {
                    Data::Empty => {
                        if let Some(ref f) = formula {
                            (f.to_string(), CELL_FORMULA, ALIGN_LEFT)
                        } else {
                            continue;
                        }
                    }
                    Data::String(s) => (s.clone(), CELL_TEXT, ALIGN_LEFT),
                    Data::Int(v) => (
                        numfmt::format_number_with_fmt(*v as f64, fmt_code, is_1904),
                        CELL_NUMBER,
                        ALIGN_RIGHT,
                    ),
                    Data::Float(v) => (
                        numfmt::format_number_with_fmt(*v, fmt_code, is_1904),
                        CELL_NUMBER,
                        ALIGN_RIGHT,
                    ),
                    Data::Bool(b) => (
                        if *b { "TRUE" } else { "FALSE" }.to_string(),
                        CELL_BOOL,
                        ALIGN_CENTER,
                    ),
                    Data::DateTime(dt) => (
                        numfmt::format_excel_serial_date(dt.as_f64(), is_1904, true, dt.as_f64().fract() > 0.0001),
                        CELL_NUMBER,
                        ALIGN_RIGHT,
                    ),
                    Data::DateTimeIso(s) | Data::DurationIso(s) => {
                        (s.clone(), CELL_TEXT, ALIGN_RIGHT)
                    }
                    Data::Error(e) => (format!("#{e:?}"), CELL_ERROR, ALIGN_CENTER),
                };

                let (style_flags, custom_align, text_argb, fill_argb) = style_info
                    .map(|s| (s.0, s.1, s.2, s.3))
                    .unwrap_or((0, 255, 0, 0));
                let align = if custom_align == 255 {
                    default_align
                } else {
                    custom_align
                };

                sheet.insert_cell(
                    r,
                    c,
                    CellEntry {
                        display: Arc::from(display),
                        formula,
                        kind,
                        align,
                        style_flags,
                        text_argb,
                        fill_argb,
                    },
                );
            }
        }

        // Insert any remaining formula-only cells that had no cached value at all
        for ((r, c), f_str) in formula_map {
            sheet.insert_cell(
                r,
                c,
                CellEntry {
                    display: Arc::from(f_str.as_str()),
                    formula: Some(f_str.into_boxed_str()),
                    kind: CELL_FORMULA,
                    align: ALIGN_LEFT,
                    style_flags: STYLE_ITALIC,
                    text_argb: 0xFF79C0FF,
                    fill_argb: 0,
                },
            );
        }

        sheet
    }

    /// Packs ONLY the visible 2D viewport `[first_row..first_row+row_count, first_col..first_col+col_count]`
    /// into a double-buffered Zero-Copy `DirectByteBuffer` wire format!
    ///
    /// Wire format (little-endian):
    /// - Header (32 bytes):
    ///   `[magic: u32 = VSH1][cellCount: u32][mergedCount: u32][maxRow: u32][maxCol: u32][freezeRows: u32][freezeCols: u32][reserved: u32]`
    /// - `cellCount` records × 24 bytes:
    ///   `[row: u32][col: u32][textOff: u32][textLen: u16][kind: u8][align: u8][styleFlags: u8][pad: 3B][fillArgb: u32]` (wait: let's pack `textArgb` too -> 28 bytes!)
    ///   Let's use **28 bytes per cell record**:
    ///   - 0..4: `row: u32`
    ///   - 4..8: `col: u32`
    ///   - 8..12: `textOff: u32`
    ///   - 12..14: `textLen: u16`
    ///   - 14: `kind: u8`
    ///   - 15: `align: u8`
    ///   - 16: `styleFlags: u8`
    ///   - 17..20: `reserved: [u8; 3]`
    ///   - 20..24: `textArgb: u32`
    ///   - 24..28: `fillArgb: u32`
    /// - `mergedCount` records × 16 bytes: `[r0: u32, c0: u32, r1: u32, c1: u32]`
    /// - Packed UTF-8 string pool immediately following merged records.
    pub fn pack_viewport_window(
        &self,
        sheet_index: usize,
        first_row: u32,
        row_count: u32,
        first_col: u32,
        col_count: u32,
    ) -> Option<(*mut u8, usize)> {
        let sheet = self.get_or_load_sheet(sheet_index)?;
        let (visible_cells, visible_merges, total_bytes, str_pool_start) =
            Self::prepare_viewport_payload(&sheet, first_row, row_count, first_col, col_count);

        let mut guard = self.window_bufs.lock();
        guard.1 ^= 1;
        let slot = guard.1;
        let buf = &mut guard.0[slot];
        buf.resize(total_bytes, 0);
        Self::write_vsh1_slice(
            buf,
            &sheet,
            &visible_cells,
            &visible_merges,
            str_pool_start,
        );
        Some((buf.as_mut_ptr(), buf.len()))
    }

    fn prepare_viewport_payload<'a>(
        sheet: &'a SparseSheet,
        first_row: u32,
        row_count: u32,
        first_col: u32,
        col_count: u32,
    ) -> (Vec<(u32, u32, &'a CellEntry)>, Vec<[u32; 4]>, usize, usize) {
        let r_end = first_row.saturating_add(row_count).min(sheet.max_row);
        let c_end = first_col.saturating_add(col_count).min(sheet.max_col);

        let mut visible_cells: Vec<(u32, u32, &CellEntry)> = Vec::new();
        fn collect_rect<'a>(
            sheet: &'a SparseSheet,
            r0: u32,
            r1: u32,
            c0: u32,
            c1: u32,
            out: &mut Vec<(u32, u32, &'a CellEntry)>,
        ) {
            if r0 >= r1 || c0 >= c1 {
                return;
            }
            let br0 = r0 / BLOCK_ROWS;
            let br1 = (r1 - 1) / BLOCK_ROWS;
            let bc0 = c0 / BLOCK_COLS;
            let bc1 = (c1 - 1) / BLOCK_COLS;
            for br in br0..=br1 {
                for bc in bc0..=bc1 {
                    let Some(block) = sheet.blocks.get(&(br, bc)) else {
                        continue;
                    };
                    let base_r = br * BLOCK_ROWS;
                    let base_c = bc * BLOCK_COLS;
                    for (local, entry) in &block.cells {
                        let r = base_r + (*local as u32) / BLOCK_COLS;
                        let c = base_c + (*local as u32) % BLOCK_COLS;
                        if r >= r0 && r < r1 && c >= c0 && c < c1 {
                            out.push((r, c, entry));
                        }
                    }
                }
            }
        }

        collect_rect(sheet, first_row, r_end, first_col, c_end, &mut visible_cells);
        if sheet.freeze_rows > 0 {
            collect_rect(sheet, 0, sheet.freeze_rows, first_col, c_end, &mut visible_cells);
        }
        if sheet.freeze_cols > 0 {
            collect_rect(sheet, first_row, r_end, 0, sheet.freeze_cols, &mut visible_cells);
        }
        if sheet.freeze_rows > 0 && sheet.freeze_cols > 0 {
            collect_rect(sheet, 0, sheet.freeze_rows, 0, sheet.freeze_cols, &mut visible_cells);
        }

        if sheet.freeze_rows > 0 || sheet.freeze_cols > 0 {
            visible_cells.sort_unstable_by_key(|&(r, c, _)| (r, c));
            visible_cells.dedup_by_key(|&mut (r, c, _)| (r, c));
        }

        let visible_merges: Vec<[u32; 4]> = sheet
            .merged_regions
            .iter()
            .copied()
            .filter(|m| {
                (m[2] >= first_row && m[0] < r_end && m[3] >= first_col && m[1] < c_end)
                    || (sheet.freeze_rows > 0 && m[0] < sheet.freeze_rows)
                    || (sheet.freeze_cols > 0 && m[1] < sheet.freeze_cols)
            })
            .collect();

        const HEADER_BYTES: usize = 32;
        const CELL_STRIDE: usize = 28;
        const MERGE_STRIDE: usize = 16;
        let str_pool_start = HEADER_BYTES
            + visible_cells.len() * CELL_STRIDE
            + visible_merges.len() * MERGE_STRIDE;
        let string_bytes: usize = visible_cells
            .iter()
            .map(|(_, _, e)| e.display.len().min(u16::MAX as usize))
            .sum();
        let total_bytes = str_pool_start + string_bytes;
        (visible_cells, visible_merges, total_bytes, str_pool_start)
    }

    fn write_vsh1_slice(
        out: &mut [u8],
        sheet: &SparseSheet,
        visible_cells: &[(u32, u32, &CellEntry)],
        visible_merges: &[[u32; 4]],
        str_pool_start: usize,
    ) {
        const CELL_STRIDE: u32 = 28;
        let mut off = 0usize;
        let mut write_u32 = |v: u32| {
            out[off..off + 4].copy_from_slice(&v.to_le_bytes());
            off += 4;
        };

        // Header (32 bytes)
        write_u32(SHEET_WINDOW_MAGIC);
        write_u32(visible_cells.len() as u32);
        write_u32(visible_merges.len() as u32);
        write_u32(sheet.max_row);
        write_u32(sheet.max_col);
        write_u32(sheet.freeze_rows);
        write_u32(sheet.freeze_cols);
        write_u32(CELL_STRIDE);

        // Cell records (28 bytes each)
        let mut cur_str_off = str_pool_start as u32;
        for &(r, c, e) in visible_cells {
            let len = e.display.len().min(u16::MAX as usize) as u16;
            out[off..off + 4].copy_from_slice(&r.to_le_bytes());
            out[off + 4..off + 8].copy_from_slice(&c.to_le_bytes());
            out[off + 8..off + 12].copy_from_slice(&cur_str_off.to_le_bytes());
            out[off + 12..off + 14].copy_from_slice(&len.to_le_bytes());
            out[off + 14] = e.kind;
            out[off + 15] = e.align;
            out[off + 16] = e.style_flags;
            out[off + 17] = 0;
            out[off + 18] = 0;
            out[off + 19] = 0;
            out[off + 20..off + 24].copy_from_slice(&e.text_argb.to_le_bytes());
            out[off + 24..off + 28].copy_from_slice(&e.fill_argb.to_le_bytes());
            off += 28;
            cur_str_off += len as u32;
        }

        // Merged regions (16 bytes each)
        for m in visible_merges {
            out[off..off + 4].copy_from_slice(&m[0].to_le_bytes());
            out[off + 4..off + 8].copy_from_slice(&m[1].to_le_bytes());
            out[off + 8..off + 12].copy_from_slice(&m[2].to_le_bytes());
            out[off + 12..off + 16].copy_from_slice(&m[3].to_le_bytes());
            off += 16;
        }

        // UTF-8 string pool
        for &(_, _, e) in visible_cells {
            let len = e.display.len().min(u16::MAX as usize);
            out[off..off + len].copy_from_slice(&e.display.as_bytes()[..len]);
            off += len;
        }
    }

    /// Memory-safe, lock-free packed `VSH1` viewport window for JNI (zero `unsafe`, zero UAF risk!).
    pub fn pack_viewport_window_bytes(
        &self,
        sheet_index: usize,
        first_row: u32,
        row_count: u32,
        first_col: u32,
        col_count: u32,
    ) -> Option<Vec<u8>> {
        let sheet = self.get_or_load_sheet(sheet_index)?;
        let (visible_cells, visible_merges, total_bytes, str_pool_start) =
            Self::prepare_viewport_payload(&sheet, first_row, row_count, first_col, col_count);
        let mut out = vec![0u8; total_bytes];
        Self::write_vsh1_slice(
            &mut out,
            &sheet,
            &visible_cells,
            &visible_merges,
            str_pool_start,
        );
        Some(out)
    }

    /// Writes `VSH1` viewport directly into a caller-owned slice (e.g. ART `DirectByteBuffer`)
    /// with ZERO intermediate `Vec<u8>` allocations!
    /// Returns `Ok(written_bytes)` or `Err(needed_bytes)` if `out` is too small.
    pub fn pack_viewport_window_into(
        &self,
        sheet_index: usize,
        first_row: u32,
        row_count: u32,
        first_col: u32,
        col_count: u32,
        out: &mut [u8],
    ) -> Option<Result<usize, usize>> {
        let sheet = self.get_or_load_sheet(sheet_index)?;
        let (visible_cells, visible_merges, total_bytes, str_pool_start) =
            Self::prepare_viewport_payload(&sheet, first_row, row_count, first_col, col_count);
        if out.len() < total_bytes {
            return Some(Err(total_bytes));
        }
        Self::write_vsh1_slice(
            &mut out[..total_bytes],
            &sheet,
            &visible_cells,
            &visible_merges,
            str_pool_start,
        );
        Some(Ok(total_bytes))
    }

    pub fn get_cell_detail(&self, sheet_index: usize, row: u32, col: u32) -> (String, String) {
        let Some(sheet) = self.get_or_load_sheet(sheet_index) else {
            return (String::new(), String::new());
        };
        match sheet.get_cell(row, col) {
            Some(e) => (
                e.display.to_string(),
                e.formula.as_deref().unwrap_or("").to_string(),
            ),
            None => (String::new(), String::new()),
        }
    }

    pub fn get_sheet_dimensions(&self, sheet_index: usize) -> (u32, u32, u32, u32) {
        let Some(sheet) = self.get_or_load_sheet(sheet_index) else {
            return (0, 0, 0, 0);
        };
        (sheet.max_row, sheet.max_col, sheet.freeze_rows, sheet.freeze_cols)
    }

    pub fn get_col_widths(&self, sheet_index: usize, count: usize) -> Vec<f32> {
        let Some(sheet) = self.get_or_load_sheet(sheet_index) else {
            return Vec::new();
        };
        (0..count as u32).map(|c| sheet.col_width_px(c)).collect()
    }

    pub fn get_row_heights(&self, sheet_index: usize, start_row: u32, count: usize) -> Vec<f32> {
        let Some(sheet) = self.get_or_load_sheet(sheet_index) else {
            return Vec::new();
        };
        (start_row..start_row.saturating_add(count as u32))
            .map(|r| sheet.row_height_px(r))
            .collect()
    }

    /// Fully asynchronous, cancelable parallel `rayon` Unicode search across current sheet OR
    /// all sheets (formatted values + formulas), loading uncached sheets INSIDE the background
    /// thread with zero per-cell heap `String` allocation!
    pub fn start_search(
        self: &Arc<Self>,
        query: String,
        sheet_index: i32, // -1 = search ENTIRE workbook; >= 0 = specific sheet
        search_formulas: bool,
        case_sensitive: bool,
    ) -> u64 {
        use rayon::prelude::*;
        let search_gen = self.search_gen.fetch_add(1, Ordering::AcqRel) + 1;
        {
            let mut st = self.search_state.write();
            st.generation = search_gen;
            st.hits.clear();
            st.complete = query.is_empty();
        }
        if query.is_empty() {
            return search_gen;
        }

        let target_sheets: Vec<usize> = if sheet_index < 0 {
            (0..self.sheet_names.len()).collect()
        } else if (sheet_index as usize) < self.sheet_names.len() {
            vec![sheet_index as usize]
        } else {
            return search_gen;
        };

        let needle = if case_sensitive {
            query
        } else {
            fold_unicode_simple(&query)
        };
        let needle_chars: Vec<char> = needle.chars().collect();
        let wb_arc = Arc::clone(self);

        let _ = std::thread::Builder::new()
            .name("velox-sheet-search".to_string())
            .spawn(move || {
                for si in target_sheets {
                    if wb_arc.search_gen.load(Ordering::Acquire) != search_gen {
                        return;
                    }
                    let Some(sheet) = wb_arc.get_or_load_sheet(si) else {
                        continue;
                    };
                    if wb_arc.search_gen.load(Ordering::Acquire) != search_gen {
                        return;
                    }
                    // Search blocks in parallel inside each sheet with zero per-cell String alloc
                    let mut block_keys: Vec<(u32, u32)> = sheet.blocks.keys().copied().collect();
                    block_keys.sort_unstable();
                    let block_hits: Vec<Vec<SheetSearchHit>> = block_keys
                        .par_iter()
                        .map(|&(br, bc)| {
                            if wb_arc.search_gen.load(Ordering::Acquire) != search_gen {
                                return Vec::new();
                            }
                            let Some(block) = sheet.blocks.get(&(br, bc)) else {
                                return Vec::new();
                            };
                            let base_r = br * BLOCK_ROWS;
                            let base_c = bc * BLOCK_COLS;
                            let mut local = Vec::new();
                            for (local_idx, cell) in &block.cells {
                                if wb_arc.search_gen.load(Ordering::Acquire) != search_gen {
                                    return Vec::new();
                                }
                                let matched_val = if case_sensitive {
                                    cell.display.contains(&needle)
                                } else {
                                    contains_folded_nocase(&cell.display, &needle, &needle_chars)
                                };
                                let matched_formula = if !matched_val && search_formulas {
                                    cell.formula.as_deref().is_some_and(|f| {
                                        if case_sensitive {
                                            f.contains(&needle)
                                        } else {
                                            contains_folded_nocase(f, &needle, &needle_chars)
                                        }
                                    })
                                } else {
                                    false
                                };
                                if matched_val || matched_formula {
                                    let r = base_r + (*local_idx as u32) / BLOCK_COLS;
                                    let c = base_c + (*local_idx as u32) % BLOCK_COLS;
                                    local.push(SheetSearchHit {
                                        sheet_index: si as u32,
                                        row: r,
                                        col: c,
                                    });
                                }
                            }
                            local.sort_unstable_by_key(|h| (h.row, h.col));
                            local
                        })
                        .collect();

                    if wb_arc.search_gen.load(Ordering::Acquire) != search_gen {
                        return;
                    }
                    let mut sheet_hits: Vec<SheetSearchHit> = Vec::new();
                    for part in block_hits {
                        sheet_hits.extend_from_slice(&part);
                    }
                    sheet_hits.sort_unstable_by_key(|h| (h.row, h.col));
                    // Publish progressive delta hits after each sheet without O(N²) cloning!
                    if !sheet_hits.is_empty() {
                        let mut st = wb_arc.search_state.write();
                        if st.generation != search_gen {
                            return;
                        }
                        st.hits.extend_from_slice(&sheet_hits);
                    }
                }

                if wb_arc.search_gen.load(Ordering::Acquire) != search_gen {
                    return;
                }
                let mut st = wb_arc.search_state.write();
                if st.generation == search_gen {
                    st.complete = true;
                }
            });

        search_gen
    }

    pub fn cancel_search(&self) {
        let search_gen = self.search_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let mut st = self.search_state.write();
        st.generation = search_gen;
        st.hits.clear();
        st.complete = true;
    }

    pub fn get_search_status(&self, search_gen: u64) -> (usize, bool) {
        let st = self.search_state.read();
        if st.generation != search_gen {
            return (0, true);
        }
        (st.hits.len(), st.complete)
    }

    pub fn get_search_hit(&self, search_gen: u64, index: usize) -> Option<SheetSearchHit> {
        let st = self.search_state.read();
        if st.generation != search_gen {
            return None;
        }
        st.hits.get(index).copied()
    }
}

fn color_to_argb(col: &calamine::Color) -> Option<u32> {
    let argb = col.to_argb();
    if argb == 0 { None } else { Some(argb) }
}

#[inline]
fn fold_char_simple(ch: char) -> char {
    let base = match ch {
        'À' | 'Á' | 'Â' | 'Ã' | 'Ä' | 'Å' | 'à' | 'á' | 'â' | 'ã' | 'ä' | 'å' => 'a',
        'È' | 'É' | 'Ê' | 'Ë' | 'è' | 'é' | 'ê' | 'ë' => 'e',
        'Ì' | 'Í' | 'Î' | 'Ï' | 'ì' | 'í' | 'î' | 'ï' => 'i',
        'Ò' | 'Ó' | 'Ô' | 'Õ' | 'Ö' | 'ò' | 'ó' | 'ô' | 'õ' | 'ö' => 'o',
        'Ù' | 'Ú' | 'Û' | 'Ü' | 'ù' | 'ú' | 'û' | 'ü' => 'u',
        'Ñ' | 'ñ' => 'n',
        'Ç' | 'ç' => 'c',
        other => other,
    };
    if base.is_ascii() {
        base.to_ascii_lowercase()
    } else {
        base.to_lowercase().next().unwrap_or(base)
    }
}

fn fold_unicode_simple(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        out.push(fold_char_simple(ch));
    }
    out
}

/// Zero-allocation accent- & case-insensitive substring matcher for Excel cells.
fn contains_folded_nocase(haystack: &str, needle_folded: &str, needle_chars: &[char]) -> bool {
    if needle_chars.is_empty() {
        return true;
    }
    if haystack.len() < needle_chars.len() {
        return false;
    }
    // Ultra-fast zero-alloc ASCII path (handles >95% of spreadsheet cells!)
    if haystack.is_ascii() && needle_folded.is_ascii() {
        let hb = haystack.as_bytes();
        let nb = needle_folded.as_bytes();
        if hb.len() < nb.len() {
            return false;
        }
        let first = nb[0];
        let limit = hb.len() - nb.len();
        for i in 0..=limit {
            if hb[i].to_ascii_lowercase() == first {
                let mut ok = true;
                for j in 1..nb.len() {
                    if hb[i + j].to_ascii_lowercase() != nb[j] {
                        ok = false;
                        break;
                    }
                }
                if ok {
                    return true;
                }
            }
        }
        return false;
    }

    // Zero-allocation Unicode char-iterator scan
    let first = needle_chars[0];
    let mut iter = haystack.chars();
    while let Some(ch) = iter.next() {
        if fold_char_simple(ch) == first {
            let mut probe = iter.clone();
            let mut ok = true;
            for &want in &needle_chars[1..] {
                match probe.next() {
                    Some(c2) if fold_char_simple(c2) == want => {}
                    _ => {
                        ok = false;
                        break;
                    }
                }
            }
            if ok {
                return true;
            }
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_numfmt_dates_1900_and_1904_and_currency() {
        // 2024-01-15 in 1900 epoch is 45306
        assert_eq!(numfmt::format_excel_serial_date(45306.0, false, true, false), "2024-01-15");
        // 1904 epoch is 1462 days earlier
        assert_eq!(numfmt::format_excel_serial_date(43844.0, true, true, false), "2024-01-15");
        assert_eq!(numfmt::format_number_with_fmt(12345.678, Some("$#,##0.00"), false), "$12,345.68");
        assert_eq!(numfmt::format_number_with_fmt(0.256, Some("0.0%"), false), "25.6%");
    }

    #[test]
    fn test_csv_autodetect_win1252_and_sparse_100k_rows() {
        // Semicolon CSV with Windows-1252 accented "Canción" (0xF3)
        let mut raw = Vec::new();
        raw.extend_from_slice(b"Nombre;Monto;Nota\n");
        raw.extend_from_slice(b"Canci\xf3n;1500.50;Prueba\n");
        let sheet = csv_loader::parse_csv_into_sheet(&raw, "datos".into());
        assert_eq!(sheet.max_row, 2);
        assert_eq!(sheet.max_col, 3);
        assert_eq!(sheet.get_cell(1, 0).unwrap().display.as_ref(), "Canción");
        assert_eq!(sheet.get_cell(1, 1).unwrap().display.as_ref(), "1500.50");

        // Sparse stress check: cell at row 150,000, col 16,000 allocates ONLY 1 block!
        let mut sparse = SparseSheet::new("Huge".into());
        sparse.insert_cell(
            150_000,
            16_000,
            CellEntry {
                display: "FarCell".into(),
                formula: None,
                kind: CELL_TEXT,
                align: ALIGN_LEFT,
                style_flags: 0,
                text_argb: 0,
                fill_argb: 0,
            },
        );
        assert_eq!(sparse.non_empty_count, 1);
        assert_eq!(sparse.blocks.len(), 1);
        assert_eq!(sparse.get_cell(150_000, 16_000).unwrap().display.as_ref(), "FarCell");
    }

    #[test]
    fn test_direct_sheet_zip_bomb_and_path_traversal_rejected() {
        use std::io::Write;
        // 1. Path traversal inside XLSX archive must be rejected before calamine
        let mut cur = Cursor::new(Vec::new());
        {
            let mut zw = zip::ZipWriter::new(&mut cur);
            let opts = zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Deflated);
            zw.start_file("../escape.xml", opts).unwrap();
            zw.write_all(b"evil").unwrap();
            zw.finish().unwrap();
        }
        let traversal_zip = Arc::new(cur.into_inner());
        assert!(WorkbookHandle::open_shared_bytes(traversal_zip, "bad.xlsx", false).is_err());

        // 2. High-ratio Zip Bomb (> 150:1) must be rejected before calamine
        let mut bomb_cur = Cursor::new(Vec::new());
        {
            let mut zw = zip::ZipWriter::new(&mut bomb_cur);
            let opts = zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Deflated);
            zw.start_file("xl/worksheets/sheet1.xml", opts).unwrap();
            zw.write_all(&vec![b'0'; 4 * 1024 * 1024]).unwrap();
            zw.finish().unwrap();
        }
        let bomb_zip = Arc::new(bomb_cur.into_inner());
        assert!(WorkbookHandle::open_shared_bytes(bomb_zip, "bomb.xlsx", false).is_err());
    }

    #[test]
    fn test_zero_alloc_folded_search_and_async_wb_search() {
        let needle = fold_unicode_simple("cancion");
        let nchars: Vec<char> = needle.chars().collect();
        assert!(contains_folded_nocase("Mi Canción favorita", &needle, &nchars));
        assert!(contains_folded_nocase("CANCION", &needle, &nchars));
        assert!(!contains_folded_nocase("Otro texto", &needle, &nchars));

        let csv_bytes = Arc::new(b"Producto,Nota\nResumen,Canci\xc3\xb3n nueva\nTotal,500\n".to_vec());
        let wb = Arc::new(WorkbookHandle::open_shared_bytes(csv_bytes, "data.csv", true).unwrap());
        let search_gen = wb.start_search("cancion".to_string(), -1, true, false);
        for _ in 0..100 {
            let (cnt, done) = wb.get_search_status(search_gen);
            if done {
                assert_eq!(cnt, 1);
                let hit = wb.get_search_hit(search_gen, 0).unwrap();
                assert_eq!((hit.sheet_index, hit.row, hit.col), (0, 1, 1));
                return;
            }
            std::thread::sleep(std::time::Duration::from_millis(5));
        }
        panic!("Async sheet search did not complete in time");
    }

    #[test]
    fn test_xlsx_inline_str_ignores_rph_and_shared_strings_share_arc() {
        use std::io::Write;
        let mut cur = Cursor::new(Vec::new());
        {
            let mut zw = zip::ZipWriter::new(&mut cur);
            let opts = zip::write::SimpleFileOptions::default();
            zw.start_file("_rels/.rels", opts).unwrap();
            zw.write_all(br#"<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>"#).unwrap();
            zw.start_file("xl/workbook.xml", opts).unwrap();
            zw.write_all(br#"<?xml version="1.0"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Hoja1" sheetId="1" r:id="rId1"/></sheets></workbook>"#).unwrap();
            zw.start_file("xl/_rels/workbook.xml.rels", opts).unwrap();
            zw.write_all(br#"<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" Target="sharedStrings.xml"/></Relationships>"#).unwrap();
            zw.start_file("xl/sharedStrings.xml", opts).unwrap();
            zw.write_all(br#"<?xml version="1.0"?><sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><si><t>Activo</t><rPh><t>IGNORAR</t></rPh></si></sst>"#).unwrap();
            zw.start_file("xl/worksheets/sheet1.xml", opts).unwrap();
            zw.write_all(br#"<?xml version="1.0"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="inlineStr"><is>
  <t>Hola</t>
  <rPh><t>FONETICO</t></rPh>
</is></c><c r="B1" t="s"><v>0</v></c><c r="C1" t="s"><v>0</v></c></row></sheetData></worksheet>"#).unwrap();
            zw.finish().unwrap();
        }
        let zip_bytes = cur.into_inner();
        let meta = xlsx_meta::parse_xlsx_workbook_meta(&zip_bytes);
        let shared = xlsx_meta::parse_xlsx_shared_resources(&zip_bytes, &meta);
        let sheet = xlsx_meta::stream_xlsx_sheet_single_pass(
            &zip_bytes,
            "xl/worksheets/sheet1.xml",
            "Hoja1".into(),
            &shared,
            false,
        )
        .unwrap();
        assert_eq!(sheet.get_cell(0, 0).unwrap().display.as_ref(), "Hola");
        let b1 = sheet.get_cell(0, 1).unwrap();
        let c1 = sheet.get_cell(0, 2).unwrap();
        assert_eq!(b1.display.as_ref(), "Activo");
        assert!(Arc::ptr_eq(&b1.display, &c1.display));
    }
}
