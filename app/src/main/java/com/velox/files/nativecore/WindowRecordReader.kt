package com.velox.files.nativecore

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Zero-allocation reader over Rust's packed `DirectByteBuffer` viewport window.
 *
 * Wire layout (little-endian):
 * - Header (16 bytes): `[magic: u32 = 0x564C5831][rowCount: u32][totalVisible: u32][stride: u32 = 40]`
 * - Record (40 bytes):
 *   - 0..4   entryId: Int
 *   - 4..12  inode: Long
 *   - 12..20 size: Long
 *   - 20..28 mtime: Long
 *   - 28..32 nameByteOffset: Int
 *   - 32..34 nameByteLen: Short (unsigned)
 *   - 34     fileType: Byte
 *   - 35     category: Byte
 *   - 36     statState: Byte
 *   - 37     flags: Byte
 *   - 38..40 reserved: Short
 * - Packed UTF-8 string pool immediately following the records.
 */
class WindowRecordReader {
    companion object {
        const val MAGIC = 0x564C5831
        const val HEADER_SIZE = 16
        const val RECORD_STRIDE = 40
    }

    private var buf: ByteBuffer? = null
    private var nameScratch = ByteArray(512)

    var windowStartIndex: Int = 0
        private set
    var rowCount: Int = 0
        private set
    var totalVisible: Int = 0
        private set

    fun attach(directBuffer: ByteBuffer?, startIndex: Int) {
        if (directBuffer == null || directBuffer.capacity() < HEADER_SIZE) {
            buf = null
            rowCount = 0
            totalVisible = 0
            return
        }
        directBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val magic = directBuffer.getInt(0)
        if (magic != MAGIC) {
            buf = null
            rowCount = 0
            totalVisible = 0
            return
        }
        val rows = directBuffer.getInt(4)
        val maxRows = ((directBuffer.capacity().toLong() - HEADER_SIZE) / RECORD_STRIDE).toInt().coerceAtLeast(0)
        if (rows < 0 || rows > maxRows) {
            buf = null
            rowCount = 0
            totalVisible = 0
            return
        }
        buf = directBuffer
        windowStartIndex = startIndex
        rowCount = rows
        totalVisible = directBuffer.getInt(8).coerceAtLeast(0)
    }

    fun containsPosition(adapterPosition: Int): Boolean {
        val local = adapterPosition - windowStartIndex
        return buf != null && local >= 0 && local < rowCount
    }

    private fun recordOffset(localIndex: Int): Int = HEADER_SIZE + localIndex * RECORD_STRIDE

    fun entryId(localIndex: Int): Int = buf!!.getInt(recordOffset(localIndex))
    fun inode(localIndex: Int): Long = buf!!.getLong(recordOffset(localIndex) + 4)
    fun size(localIndex: Int): Long = buf!!.getLong(recordOffset(localIndex) + 12)
    fun mtime(localIndex: Int): Long = buf!!.getLong(recordOffset(localIndex) + 20)
    fun fileType(localIndex: Int): Int = buf!!.get(recordOffset(localIndex) + 34).toInt() and 0xFF
    fun category(localIndex: Int): Int = buf!!.get(recordOffset(localIndex) + 35).toInt() and 0xFF
    fun statState(localIndex: Int): Int = buf!!.get(recordOffset(localIndex) + 36).toInt() and 0xFF
    fun flags(localIndex: Int): Int = buf!!.get(recordOffset(localIndex) + 37).toInt() and 0xFF

    fun isDirLike(localIndex: Int): Boolean {
        val ft = fileType(localIndex)
        return ft == VeloxNative.FTYPE_DIR || (flags(localIndex) and VeloxNative.FLAG_SYMLINK_DIR) != 0
    }

    @Synchronized
    fun readName(localIndex: Int): String {
        val b = buf ?: return ""
        val off = recordOffset(localIndex)
        if (off < 0 || off + RECORD_STRIDE > b.capacity()) return ""
        val strOff = b.getInt(off + 28)
        val strLen = b.getShort(off + 32).toInt() and 0xFFFF
        if (strLen == 0 || strOff < HEADER_SIZE || strOff + strLen > b.capacity()) return ""
        if (nameScratch.size < strLen) {
            nameScratch = ByteArray(strLen.coerceAtLeast(nameScratch.size * 2))
        }
        val dup = b.duplicate()
        dup.position(strOff)
        dup.get(nameScratch, 0, strLen)
        return String(nameScratch, 0, strLen, StandardCharsets.UTF_8)
    }
}
