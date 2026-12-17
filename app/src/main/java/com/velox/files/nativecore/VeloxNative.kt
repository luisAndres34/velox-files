package com.velox.files.nativecore

import android.hardware.HardwareBuffer
import java.nio.ByteBuffer

/**
 * Direct JNI bridge to `libvelox_core.so` (100% Rust core).
 *
 * Uses Zero-Copy `DirectByteBuffer` (`NewDirectByteBuffer`) for directory windows so scrolling
 * 100,000+ files generates zero per-row Kotlin object allocations and zero GC pauses.
 */
object VeloxNative {

    init {
        System.loadLibrary("velox_core")
    }

    // File type constants (matching Rust `soa.rs`)
    const val FTYPE_UNKNOWN = 0
    const val FTYPE_FILE = 1
    const val FTYPE_DIR = 2
    const val FTYPE_SYMLINK = 3
    const val FTYPE_OTHER = 4

    // Category constants (matching Rust `soa.rs`)
    const val CAT_DIR = 0
    const val CAT_IMAGE = 1
    const val CAT_TEXT = 2
    const val CAT_PDF = 3
    const val CAT_VIDEO = 4
    const val CAT_AUDIO = 5
    const val CAT_ARCHIVE = 6
    const val CAT_APK = 7
    const val CAT_BINARY = 8
    const val CAT_SHEET = 9
    const val CAT_WORD = 10
    const val CAT_SLIDE = 11

    // Sniffed document kinds (matching `velox-doclayout::SniffedKind`)
    const val SNIFF_UNKNOWN = 0
    const val SNIFF_PDF = 1
    const val SNIFF_IMAGE = 2
    const val SNIFF_TEXT = 3
    const val SNIFF_SHEET_XLSX = 4
    const val SNIFF_SHEET_XLSB = 5
    const val SNIFF_SHEET_XLS = 6
    const val SNIFF_SHEET_ODS = 7
    const val SNIFF_SHEET_CSV = 8
    const val SNIFF_WORD_DOCX = 9
    const val SNIFF_SLIDE_PPTX = 10
    const val SNIFF_ENCRYPTED_OOXML = 11

    const val OFFICE_ERR_PASSWORD_REQUIRED = -2L

    // Stat state constants
    const val STAT_PENDING = 0
    const val STAT_READY = 1
    const val STAT_ERROR = 2

    // Flags bitmask
    const val FLAG_HIDDEN = 1 shl 0
    const val FLAG_SYMLINK_DIR = 1 shl 1

    // Sort modes
    const val SORT_NAME = 0
    const val SORT_SIZE = 1
    const val SORT_MTIME = 2
    const val SORT_TYPE = 3

    // Engine lifecycle & diagnostics
    external fun initEngine(cacheDir: String, indexDir: String): Boolean
    external fun getEngineStats(): String?
    external fun clearThumbnailCache(): Boolean
    external fun bumpScrollGeneration(): Long

    // SoA directory engine & Zero-Copy DirectByteBuffer window
    external fun openDirectory(
        path: String,
        sortMode: Int,
        descending: Boolean,
        foldersFirst: Boolean,
        showHidden: Boolean
    ): Long

    external fun closeDirectory(sessionId: Long)
    external fun getDirectoryStats(sessionId: Long): LongArray?
    external fun sortAndFilterDirectory(
        sessionId: Long,
        sortMode: Int,
        descending: Boolean,
        foldersFirst: Boolean,
        filter: String
    ): Int

    external fun statVisibleWindow(sessionId: Long, start: Int, count: Int, margin: Int): Int
    external fun getVisibleWindowBuffer(sessionId: Long, start: Int, count: Int): ByteBuffer?
    external fun fillVisibleWindowBuffer(sessionId: Long, start: Int, count: Int, outBuf: ByteBuffer): Int
    external fun getAllVisibleEntryIds(sessionId: Long): IntArray?
    external fun getEntryFullPath(sessionId: Long, entryId: Int): String?

    // Real-time rustix::fs::inotify watcher
    external fun watchDirectory(path: String): Long
    external fun getWatchEpoch(watchId: Long): Long
    external fun stopWatch(watchId: Long)

    // Direct POSIX filesystem operations
    external fun getStorageSpace(path: String): LongArray?
    external fun createDirectory(path: String): Boolean
    external fun renameEntry(from: String, to: String): Boolean
    external fun deleteEntry(path: String): Boolean
    external fun copyEntry(src: String, dst: String): Boolean
    external fun moveEntry(src: String, dst: String): Boolean
    external fun inspectFile(path: String): String?
    external fun isDataMediaAccessible(): Boolean

    // Massive mmap + NEON Text & Hex viewer (POSIX path + Zero-Copy FD + unlimited cancelable search)
    external fun openTextDocument(path: String): Long
    external fun openTextDocumentFd(fd: Int): Long
    external fun closeTextDocument(docId: Long)
    external fun getTextDocumentInfo(docId: Long): LongArray?
    external fun readTextLines(docId: Long, startLine: Long, count: Int, maxLineBytes: Int): Array<String>?
    external fun readHexSlice(docId: Long, offset: Long, length: Int): ByteArray?
    external fun startTextSearch(
        docId: Long,
        query: String,
        caseSensitive: Boolean,
        wholeWord: Boolean,
        isRegex: Boolean,
        ignoreAccents: Boolean
    ): Long
    external fun cancelTextSearch(docId: Long)
    external fun getTextSearchStatus(docId: Long, searchGen: Long): LongArray?
    external fun getTextSearchHit(docId: Long, searchGen: Long, hitIndex: Int): LongArray?
    external fun getTextLineHighlights(
        docId: Long,
        searchGen: Long,
        startLine: Long,
        lineCount: Int,
        activeHitIndex: Int
    ): LongArray?

    // SIMD Image decoder (`zune-jpeg`, `image-png`, `AImageDecoder` + `AHardwareBuffer`, `redb`+`lz4_flex`)
    external fun decodeThumbIntoBitmap(
        path: String,
        maxDim: Int,
        useCache: Boolean,
        expectedScrollGen: Long,
        outBitmap: android.graphics.Bitmap
    ): Int

    external fun decodePdfThumbIntoBitmap(
        path: String,
        maxDim: Int,
        useCache: Boolean,
        expectedScrollGen: Long,
        outBitmap: android.graphics.Bitmap
    ): Boolean

    external fun getCachedThumbIntoBitmap(
        path: String,
        maxDim: Int,
        expectedScrollGen: Long,
        outBitmap: android.graphics.Bitmap
    ): Boolean

    external fun putCachedThumbFromBitmap(
        path: String,
        maxDim: Int,
        bitmap: android.graphics.Bitmap
    )

    external fun decodeImageRgba(
        path: String,
        maxDim: Int,
        useCache: Boolean,
        expectedScrollGen: Long
    ): ByteArray?

    external fun decodeImageFdRgba(fd: Int, maxDim: Int): ByteArray?

    external fun decodeImageHardwareBuffer(
        path: String,
        maxDim: Int,
        outMeta: IntArray
    ): HardwareBuffer?

    external fun decodeImageFdHardwareBuffer(
        fd: Int,
        maxDim: Int,
        outMeta: IntArray
    ): HardwareBuffer?

    // Pure-Rust `hayro` PDF vector viewport renderer + persistent RenderCache + exact text search
    const val PDF_ERR_PASSWORD_REQUIRED = -2L

    external fun openPdfDocument(path: String, password: String): Long
    external fun openPdfDocumentFd(fd: Int, password: String): Long
    external fun closePdfDocument(pdfId: Long)
    external fun getPdfPageCount(pdfId: Long): Int
    external fun getPdfGeometry(pdfId: Long): FloatArray?
    external fun getPdfPageSize(pdfId: Long, pageIndex: Int): FloatArray?
    external fun bumpPdfRenderGen(pdfId: Long): Long
    external fun renderPdfFullPage(pdfId: Long, pageIndex: Int, targetWidth: Int): ByteArray?
    external fun renderPdfFullPageIntoBitmap(
        pdfId: Long,
        pageIndex: Int,
        targetWidth: Int,
        highPriority: Boolean,
        expectedGen: Long,
        outBitmap: android.graphics.Bitmap
    ): Boolean
    external fun renderPdfRegion(
        pdfId: Long,
        pageIndex: Int,
        scale: Float,
        viewportX: Float,
        viewportY: Float,
        viewportW: Int,
        viewportH: Int
    ): ByteArray?
    external fun renderPdfRegionIntoBitmap(
        pdfId: Long,
        pageIndex: Int,
        scale: Float,
        viewportX: Float,
        viewportY: Float,
        viewportW: Int,
        viewportH: Int,
        highPriority: Boolean,
        expectedGen: Long,
        outBitmap: android.graphics.Bitmap
    ): Boolean
    external fun startPdfSearch(
        pdfId: Long,
        query: String,
        priorityPage: Int,
        caseSensitive: Boolean,
        wholeWord: Boolean,
        ignoreAccents: Boolean
    ): Long
    external fun cancelPdfSearch(pdfId: Long)
    external fun getPdfSearchStatus(pdfId: Long, searchGen: Long): LongArray?
    external fun getPdfPageHighlights(
        pdfId: Long,
        searchGen: Long,
        pageIndex: Int,
        activeHitIndex: Int
    ): FloatArray?
    external fun getPdfSearchHitFocus(pdfId: Long, searchGen: Long, hitIndex: Int): FloatArray?
    external fun getPdfSearchHitSnippets(
        pdfId: Long,
        searchGen: Long,
        startIndex: Int,
        count: Int
    ): Array<String>?

    // Pure-Rust `tantivy` global search index
    external fun rebuildGlobalIndex(rootPath: String, maxEntries: Int): Long
    external fun searchGlobalIndex(query: String, limit: Int): Array<String>?

    // Fase 1: Binary format sniffer, encrypted OOXML probe, and secure in-memory staged handoff
    external fun sniffFilePath(path: String): Int
    external fun sniffFileFd(fd: Int, nameHint: String): Int
    external fun sniffEncryptedOoxmlPath(path: String, password: String): Int
    external fun sniffEncryptedOoxmlFd(fd: Int, password: String): Int
    external fun stageFilePath(path: String): LongArray?
    external fun stageFileFd(fd: Int, nameHint: String): LongArray?
    external fun stageDecryptToken(token: Long, password: String): LongArray?
    external fun releaseStagedToken(token: Long)
    external fun getStagedBackingPath(token: Long): String?
    external fun openWorkbookStaged(token: Long, forceCsv: Boolean): Long
    external fun openDocxStaged(token: Long, mobileWidthPt: Float): Long
    external fun openPptxStaged(token: Long): Long
    external fun openPdfStaged(token: Long, password: String): Long
    external fun openTextStaged(token: Long): Long
    external fun decodeImageStagedRgba(token: Long, maxDim: Int): ByteArray?

    // Fase 2: Excel / ODS / CSV Pure-Rust Sheet Engine (`velox-sheet`)
    external fun openWorkbook(path: String, password: String, forceCsv: Boolean): Long
    external fun openWorkbookFd(fd: Int, nameHint: String, password: String, forceCsv: Boolean): Long
    external fun closeWorkbook(wbId: Long)
    external fun getWorkbookSheetNames(wbId: Long): Array<String>?
    external fun getSheetDimensions(wbId: Long, sheetIndex: Int): IntArray?
    external fun getSheetColWidths(wbId: Long, sheetIndex: Int, startCol: Int, count: Int): FloatArray?
    external fun getSheetRowHeights(wbId: Long, sheetIndex: Int, startRow: Int, count: Int): FloatArray?
    external fun getSheetViewportBuffer(
        wbId: Long,
        sheetIndex: Int,
        firstRow: Int,
        rowCount: Int,
        firstCol: Int,
        colCount: Int
    ): ByteBuffer?
    external fun fillSheetViewportBuffer(
        wbId: Long,
        sheetIndex: Int,
        firstRow: Int,
        rowCount: Int,
        firstCol: Int,
        colCount: Int,
        outBuf: ByteBuffer
    ): Int
    external fun getSheetCellDetail(wbId: Long, sheetIndex: Int, row: Int, col: Int): Array<String>?
    external fun startSheetSearch(
        wbId: Long,
        query: String,
        sheetIndex: Int,
        caseSensitive: Boolean,
        searchFormulas: Boolean
    ): Long
    external fun cancelSheetSearch(wbId: Long)
    external fun getSheetSearchStatus(wbId: Long, gen: Long): IntArray?
    external fun getSheetSearchHit(wbId: Long, gen: Long, index: Int): IntArray?

    // Fases 3-5: Unified `vello_cpu` + `usvg` Office Engine (DOCX & PPTX)
    external fun openDocx(path: String, password: String, mobileWidthPt: Float): Long
    external fun openDocxFd(fd: Int, password: String, mobileWidthPt: Float): Long
    external fun relayoutOfficeDoc(docId: Long, mobileWidthPt: Float): Long
    external fun openPptx(path: String, password: String): Long
    external fun openPptxFd(fd: Int, password: String): Long
    external fun closeOfficeDoc(docId: Long)
    external fun getOfficePageCount(docId: Long): Int
    external fun getOfficeGeometry(docId: Long): FloatArray?
    external fun getOfficeSlideNotes(docId: Long, pageIndex: Int): String?
    external fun renderOfficeFullPage(docId: Long, pageIndex: Int, targetWidth: Int): ByteArray?
    external fun renderOfficeFullPageIntoBitmap(
        docId: Long,
        pageIndex: Int,
        targetWidth: Int,
        targetHeight: Int,
        outBitmap: android.graphics.Bitmap
    ): Boolean
    external fun renderOfficeRegion(
        docId: Long,
        pageIndex: Int,
        scale: Float,
        vx: Float,
        vy: Float,
        vw: Int,
        vh: Int
    ): ByteArray?
    external fun renderOfficeRegionIntoBitmap(
        docId: Long,
        pageIndex: Int,
        scale: Float,
        vx: Float,
        vy: Float,
        vw: Int,
        vh: Int,
        outBitmap: android.graphics.Bitmap
    ): Boolean
    external fun startOfficeSearch(docId: Long, query: String, caseSensitive: Boolean, wholeWord: Boolean): Long
    external fun cancelOfficeSearch(docId: Long)
    external fun getOfficeSearchStatus(docId: Long, searchGen: Long): IntArray?
    external fun getOfficePageHighlights(docId: Long, searchGen: Long, pageIndex: Int, activeHitIndex: Int): FloatArray?
    external fun getOfficeSearchHitFocus(docId: Long, searchGen: Long, hitIndex: Int): FloatArray?
    external fun getOfficeSearchHitSnippets(docId: Long, searchGen: Long, startIndex: Int, count: Int): Array<String>?

    // Archive Explorer/Extractor/Compressor, Hasher, Safe Copy, Storage Analyzer & Incremental Search
    external fun listZipEntries(zipPath: String): Array<String>?
    external fun extractZipToDir(zipPath: String, destDir: String): LongArray?
    external fun extractArchiveEntries(
        archivePath: String,
        innerPrefixes: Array<String>,
        stripPrefix: String,
        destDir: String
    ): LongArray?
    external fun deleteZipEntries(zipPath: String, innerPrefixes: Array<String>): Long
    external fun compressPathsToZip(srcPaths: Array<String>, destZip: String): LongArray?
    external fun compressPathsAdvanced(
        srcPaths: Array<String>,
        destPath: String,
        format: Int,
        level: Int
    ): LongArray?
    external fun computeFileHashes(path: String): Array<String>?
    external fun copyEntrySafe(src: String, dst: String, conflictMode: Int): Long
    external fun analyzeStorage(rootPath: String, topLimit: Int): Array<String>?
    external fun listSiblingImages(path: String): Array<String>?
    external fun indexUpsertPath(path: String)
    external fun indexRemovePath(path: String)
    external fun indexBatchUpdate(removePaths: Array<String>, upsertPaths: Array<String>)

    // Fase A: Cancelable Transfer Task Handles & Storage Category/Recent Scanner
    const val BUCKET_RECENTS = -1
    const val BUCKET_IMAGES = 0
    const val BUCKET_VIDEOS = 1
    const val BUCKET_AUDIO = 2
    const val BUCKET_DOCS = 3
    const val BUCKET_ARCHIVES = 4
    const val BUCKET_APKS = 5
    const val BUCKET_OTHER = 6

    external fun createTaskHandle(): Long
    external fun cancelTask(taskId: Long)
    external fun getTaskProgress(taskId: Long): LongArray?
    external fun releaseTaskHandle(taskId: Long)
    external fun measurePathsBytes(paths: Array<String>, taskId: Long): LongArray?
    external fun copyEntryWithTask(taskId: Long, src: String, dst: String, conflictMode: Int): Long
    external fun extractArchiveWithTask(
        taskId: Long,
        archivePath: String,
        innerPrefixes: Array<String>,
        stripPrefix: String,
        destDir: String
    ): LongArray?
    external fun compressPathsWithTask(
        taskId: Long,
        srcPaths: Array<String>,
        destPath: String,
        format: Int,
        level: Int
    ): LongArray?
    external fun scanStorageCategories(rootPath: String): LongArray?
    external fun listCategoryFiles(rootPath: String, bucket: Int, recentDays: Int, limit: Int): Array<String>?

    // Fase B: Password ZIP/7z, Single-Entry Preview Extraction, PDF Text Selection & Outlines
    const val ARCHIVE_ERR_PASSWORD_REQUIRED = -2L
    const val ARCHIVE_SENTINEL_PASSWORD_REQUIRED = "__PASSWORD_REQUIRED__"

    external fun listArchiveEntriesWithPassword(archivePath: String, password: String): Array<String>?
    external fun extractArchiveWithTaskPassword(
        taskId: Long,
        archivePath: String,
        innerPrefixes: Array<String>,
        stripPrefix: String,
        destDir: String,
        password: String
    ): LongArray?
    external fun extractSingleArchiveEntry(
        archivePath: String,
        innerPath: String,
        destFile: String,
        password: String
    ): Long
    external fun compressPathsWithTaskPassword(
        taskId: Long,
        srcPaths: Array<String>,
        destPath: String,
        format: Int,
        level: Int,
        password: String
    ): LongArray?

    external fun getPdfOutlines(pdfId: Long): Array<String>?
    external fun getPdfPageText(pdfId: Long, pageIndex: Int): String?
    external fun hitTestPdfWord(pdfId: Long, pageIndex: Int, ptX: Float, ptY: Float): IntArray?
    external fun hitTestPdfChar(pdfId: Long, pageIndex: Int, ptX: Float, ptY: Float): Int
    external fun getPdfSelectionRects(pdfId: Long, pageIndex: Int, startChar: Int, endChar: Int): FloatArray?
    external fun getPdfSelectionText(pdfId: Long, pageIndex: Int, startChar: Int, endChar: Int): String?

    // Fase C: Local Wi-Fi HTTP File Server & ISO-18004 QR Matrix Generator
    external fun startWifiServer(rootPath: String, preferredPort: Int, readOnly: Boolean, pin: String): LongArray?
    external fun stopWifiServer(serverId: Long)
    external fun getWifiServerStats(serverId: Long): LongArray?
    external fun generateQrMatrix(content: String): ByteArray?

    // Remaining Features: Parallel Grep, Text/Dir Diff, Edit/Rename inside ZIP & Velox Vault
    external fun grepFolderContent(rootPath: String, query: String, caseSensitive: Boolean, maxResults: Int): Array<String>?
    external fun diffTextFiles(pathA: String, pathB: String, maxLines: Int): Array<String>?
    external fun diffDirectories(dirA: String, dirB: String, useSha256: Boolean): Array<String>?
    external fun addPathsToZip(zipPath: String, srcPaths: Array<String>, innerPrefix: String, level: Int): LongArray?
    external fun addPathsToZipWithTask(taskId: Long, zipPath: String, srcPaths: Array<String>, innerPrefix: String, level: Int): LongArray?
    external fun renameZipEntry(zipPath: String, oldInner: String, newInner: String): Long
    external fun vaultEncryptFile(srcPath: String, dstPath: String, password: String): Long
    external fun vaultDecryptFile(srcPath: String, dstPath: String, password: String): Long
}

data class EngineStats(
    val cacheEntries: Long,
    val cacheBytes: Long,
    val indexDocs: Long,
    val isIndexing: Boolean,
    val ufsThreads: Int,
    val dataMediaAccessible: Boolean,
    val arch: String,
    val pageSizeBytes: Long
) {
    companion object {
        fun parse(raw: String?): EngineStats {
            if (raw.isNullOrEmpty()) {
                return EngineStats(0, 0, 0, false, 6, false, "arm64", 4096)
            }
            val p = raw.split('|')
            return EngineStats(
                cacheEntries = p.getOrNull(0)?.toLongOrNull() ?: 0L,
                cacheBytes = p.getOrNull(1)?.toLongOrNull() ?: 0L,
                indexDocs = p.getOrNull(2)?.toLongOrNull() ?: 0L,
                isIndexing = p.getOrNull(3) == "1",
                ufsThreads = p.getOrNull(4)?.toIntOrNull() ?: 6,
                dataMediaAccessible = p.getOrNull(5) == "1",
                arch = p.getOrNull(6) ?: "aarch64",
                pageSizeBytes = p.getOrNull(7)?.toLongOrNull() ?: 4096L
            )
        }
    }
}

data class GlobalSearchItem(
    val isDir: Boolean,
    val category: Int,
    val size: Long,
    val mtime: Long,
    val name: String,
    val path: String
) {
    companion object {
        fun parse(raw: String): GlobalSearchItem? {
            val parts = raw.split('|', limit = 6)
            if (parts.size < 6) return null
            return GlobalSearchItem(
                isDir = parts[0] == "1",
                category = parts[1].toIntOrNull() ?: VeloxNative.CAT_BINARY,
                size = parts[2].toLongOrNull() ?: 0L,
                mtime = parts[3].toLongOrNull() ?: 0L,
                name = parts[4],
                path = parts[5]
            )
        }
    }
}
