package com.velox.files.ui

import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.velox.files.nativecore.GlobalSearchItem
import com.velox.files.nativecore.VeloxNative
import com.velox.files.nativecore.WindowRecordReader
import com.velox.files.util.Formatters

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

    // Global Tantivy search results mode
    private var globalMode: Boolean = false
    private var globalItems: List<GlobalSearchItem> = emptyList()

    private val selectedIds = LinkedHashSet<Int>()
    var selectionMode: Boolean = false
        private set

    class RowHolder(val rowView: FastFileRowView) : RecyclerView.ViewHolder(rowView)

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
        val tempReader = WindowRecordReader()
        var pos = 0
        while (pos < itemCountCached) {
            val buf = VeloxNative.getVisibleWindowBuffer(sessionId, pos, WINDOW_SIZE) ?: break
            tempReader.attach(buf, pos)
            val count = tempReader.rowCount
            if (count <= 0) break
            val end = (pos + count).coerceAtMost(itemCountCached)
            for (p in pos until end) {
                selectedIds.add(tempReader.entryId(p - pos))
            }
            pos = end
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
        val buf = VeloxNative.getVisibleWindowBuffer(sessionId, start, WINDOW_SIZE)
        reader.attach(buf, start)
    }

    override fun getItemCount(): Int = if (globalMode) globalItems.size else itemCountCached

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
        val view = FastFileRowView(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        return RowHolder(view)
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
            holder.rowView.setOnClickListener {
                callbacks.onEntryClick(position, item.isDir, item.category, item.name, item.path)
            }
            holder.rowView.setOnLongClickListener(null)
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

        holder.rowView.setOnClickListener {
            if (selectionMode) {
                toggleSelection(entryId)
            } else {
                callbacks.onEntryClick(entryId, isDir, category, name, fullPath)
            }
        }
        holder.rowView.setOnLongClickListener {
            callbacks.onEntryLongClick(entryId, fullPath)
            true
        }
    }
}
