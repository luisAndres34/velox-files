package com.velox.files.ui

import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.velox.files.nativecore.GlobalSearchItem
import com.velox.files.nativecore.VeloxNative
import com.velox.files.nativecore.WindowRecordReader
import com.velox.files.util.Formatters
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Zero-Copy RecyclerView Adapter reading directly out of Rust's double-buffered `DirectByteBuffer`
 * viewport window with ZERO per-row JNI crossings during scroll.
 */
class FileListAdapter(
    private val callbacks: Callbacks
) : RecyclerView.Adapter<FileListAdapter.RowHolder>() {

    interface Callbacks {
        fun onEntryClick(entryId: Int, isDir: Boolean, category: Int, name: String, fullPath: String)
        fun onEntryLongClick(entryId: Int, fullPath: String)
        fun onSelectionChanged(selectedCount: Int)
    }

    companion object {
        private const val WINDOW_SIZE = 96
    }

    private var sessionId: Long = 0L
    private var currentDirPath: String = ""
    private var itemCountCached: Int = 0
    private val reader = WindowRecordReader()
    // Single reusable ART-owned DirectByteBuffer (zero allocateDirect/Cleaner churn on scroll)
    private var reusableWindowBuf: ByteBuffer =
        ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)

    // Global Tantivy search results mode
    private var globalMode: Boolean = false
    private var globalItems: List<GlobalSearchItem> = emptyList()

    private val selectedIds = LinkedHashSet<Int>()
    var selectionMode: Boolean = false
        private set

    class RowHolder(val rowView: FastFileRowView) : RecyclerView.ViewHolder(rowView) {
        var boundEntryId: Int = -1
        var boundIsDir: Boolean = false
        var boundCategory: Int = VeloxNative.CAT_BINARY
        var boundName: String = ""
        var boundFullPath: String = ""
        var boundIsGlobal: Boolean = false
    }

    fun attachDirectorySession(newSessionId: Long, dirPath: String, visibleCount: Int) {
        globalMode = false
        globalItems = emptyList()
        sessionId = newSessionId
        currentDirPath = dirPath
        itemCountCached = visibleCount
        selectedIds.clear()
        selectionMode = false
        loadWindowFor(0)
        notifyDataSetChanged()
    }

    fun updateVisibleCount(visibleCount: Int, anchorPosition: Int = 0) {
        globalMode = false
        itemCountCached = visibleCount
        loadWindowFor(anchorPosition.coerceIn(0, (visibleCount - 1).coerceAtLeast(0)))
        notifyDataSetChanged()
    }

    fun showGlobalSearchResults(items: List<GlobalSearchItem>) {
        globalMode = true
        globalItems = items
        selectedIds.clear()
        selectionMode = false
        notifyDataSetChanged()
    }

    fun refreshCurrentWindow(firstVisible: Int, visibleCount: Int) {
        if (globalMode || sessionId == 0L || itemCountCached == 0) return
        loadWindowFor(firstVisible)
        val end = (firstVisible + visibleCount).coerceAtMost(itemCountCached)
        if (end > firstVisible) {
            notifyItemRangeChanged(firstVisible, end - firstVisible)
        }
    }

    fun toggleSelection(entryId: Int) {
        if (selectedIds.contains(entryId)) {
            selectedIds.remove(entryId)
            if (selectedIds.isEmpty()) selectionMode = false
        } else {
            selectionMode = true
            selectedIds.add(entryId)
        }
        notifyDataSetChanged()
        callbacks.onSelectionChanged(selectedIds.size)
    }

    fun clearSelection() {
        selectedIds.clear()
        selectionMode = false
        notifyDataSetChanged()
        callbacks.onSelectionChanged(0)
    }

    fun selectAllVisible() {
        if (globalMode || sessionId == 0L || itemCountCached <= 0) return
        val ids = VeloxNative.getAllVisibleEntryIds(sessionId) ?: return
        for (id in ids) {
            selectedIds.add(id)
        }
        selectionMode = selectedIds.isNotEmpty()
        notifyDataSetChanged()
        callbacks.onSelectionChanged(selectedIds.size)
    }

    fun getSelectedEntryIds(): List<Int> = selectedIds.toList()
    fun selectedCount(): Int = selectedIds.size
    fun isGlobalMode(): Boolean = globalMode

    private fun joinPath(name: String): String {
        return if (currentDirPath.endsWith('/')) {
            "$currentDirPath$name"
        } else {
            "$currentDirPath/$name"
        }
    }

    private fun loadWindowFor(position: Int) {
        if (sessionId == 0L || itemCountCached == 0) {
            reader.attach(null, 0)
            return
        }
        val start = (position - 16).coerceAtLeast(0)
        var written = VeloxNative.fillVisibleWindowBuffer(sessionId, start, WINDOW_SIZE, reusableWindowBuf)
        if (written < 0) {
            val needed = (-written).coerceAtLeast(64 * 1024)
            reusableWindowBuf = ByteBuffer.allocateDirect((needed * 3) / 2).order(ByteOrder.LITTLE_ENDIAN)
            written = VeloxNative.fillVisibleWindowBuffer(sessionId, start, WINDOW_SIZE, reusableWindowBuf)
        }
        if (written > 0) {
            reader.attach(reusableWindowBuf, start)
        } else {
            reader.attach(null, 0)
        }
    }

    override fun getItemCount(): Int = if (globalMode) globalItems.size else itemCountCached

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
        val view = FastFileRowView(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val holder = RowHolder(view)
        view.setOnClickListener {
            if (holder.boundFullPath.isEmpty()) return@setOnClickListener
            if (!holder.boundIsGlobal && selectionMode) {
                toggleSelection(holder.boundEntryId)
            } else {
                callbacks.onEntryClick(
                    holder.boundEntryId,
                    holder.boundIsDir,
                    holder.boundCategory,
                    holder.boundName,
                    holder.boundFullPath
                )
            }
        }
        view.setOnLongClickListener {
            if (holder.boundIsGlobal || holder.boundFullPath.isEmpty()) return@setOnLongClickListener false
            callbacks.onEntryLongClick(holder.boundEntryId, holder.boundFullPath)
            true
        }
        return holder
    }

    override fun onBindViewHolder(holder: RowHolder, position: Int) {
        if (globalMode) {
            val item = globalItems.getOrNull(position) ?: return
            val ft = if (item.isDir) VeloxNative.FTYPE_DIR else VeloxNative.FTYPE_FILE
            val parentDir = item.path.substringBeforeLast('/', "")
            val sub = if (item.isDir) parentDir else "${Formatters.formatBytes(item.size)} • $parentDir"
            val cachedThumb = if (!item.isDir && item.category == VeloxNative.CAT_IMAGE) {
                ThumbnailLoader.getCached(item.path)
            } else null

            holder.boundEntryId = position
            holder.boundIsDir = item.isDir
            holder.boundCategory = item.category
            holder.boundName = item.name
            holder.boundFullPath = item.path
            holder.boundIsGlobal = true

            holder.rowView.bind(
                entryId = position,
                fullPath = item.path,
                name = item.name,
                size = item.size,
                mtime = item.mtime,
                fileType = ft,
                category = item.category,
                statState = VeloxNative.STAT_READY,
                flags = 0,
                thumb = cachedThumb,
                selected = false,
                inSelectionMode = false,
                customSubtitle = sub
            )
            if (!item.isDir && item.category == VeloxNative.CAT_IMAGE && cachedThumb == null) {
                ThumbnailLoader.requestThumbnail(item.path) { loadedPath, bmp ->
                    holder.rowView.setThumbnailIfMatching(loadedPath, bmp)
                }
            }
            return
        }

        if (!reader.containsPosition(position)) {
            loadWindowFor(position)
        }
        if (!reader.containsPosition(position)) return

        val local = position - reader.windowStartIndex
        val entryId = reader.entryId(local)
        val name = reader.readName(local)
        val fullPath = joinPath(name)
        val size = reader.size(local)
        val mtime = reader.mtime(local)
        val fileType = reader.fileType(local)
        val category = reader.category(local)
        val statState = reader.statState(local)
        val flags = reader.flags(local)
        val isDir = reader.isDirLike(local)

        holder.boundEntryId = entryId
        holder.boundIsDir = isDir
        holder.boundCategory = category
        holder.boundName = name
        holder.boundFullPath = fullPath
        holder.boundIsGlobal = false

        val cachedThumb = if (!isDir && category == VeloxNative.CAT_IMAGE) {
            ThumbnailLoader.getCached(fullPath)
        } else null

        holder.rowView.bind(
            entryId = entryId,
            fullPath = fullPath,
            name = name,
            size = size,
            mtime = mtime,
            fileType = fileType,
            category = category,
            statState = statState,
            flags = flags,
            thumb = cachedThumb,
            selected = selectedIds.contains(entryId),
            inSelectionMode = selectionMode
        )

        if (!isDir && category == VeloxNative.CAT_IMAGE && cachedThumb == null) {
            ThumbnailLoader.requestThumbnail(fullPath) { loadedPath, bmp ->
                holder.rowView.setThumbnailIfMatching(loadedPath, bmp)
            }
        }
    }
}
