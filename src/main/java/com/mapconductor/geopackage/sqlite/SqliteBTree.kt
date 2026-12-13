package com.mapconductor.geopackage.sqlite

import java.nio.ByteBuffer

/**
 * Walks SQLite's B-trees: table trees keyed by rowid, index trees keyed by
 * record. https://www.sqlite.org/fileformat2.html#b_tree_pages
 *
 * js-sdk-core's `SqliteBTree.ts` is the same code.
 */
internal class SqliteBTree(
    private val pager: SqlitePager,
) {
    /** A table row as stored: its rowid and its record, overflow included. */
    class StoredRow(
        val rowid: Long,
        val payload: ByteArray,
    )

    private class Page(
        val number: Long,
        val type: Int,
        val bytes: ByteArray,
        val cellOffsets: IntArray,
        /** The right-most child of an interior page; 0 on a leaf. */
        val rightChild: Long,
    ) {
        val interior: Boolean get() = type == INTERIOR_INDEX || type == INTERIOR_TABLE

        fun childAt(cell: Int): Long = ByteBuffer.wrap(bytes).getInt(cellOffsets[cell]).toLong() and 0xffffffffL
    }

    private fun readPage(
        number: Long,
        table: Boolean,
    ): Page {
        val bytes = pager.page(number)
        val start = if (number == 1L) 100 else 0
        val type = bytes[start].toInt() and 0xff
        val ok =
            if (table) {
                type == INTERIOR_TABLE || type == LEAF_TABLE
            } else {
                type == INTERIOR_INDEX ||
                    type == LEAF_INDEX
            }
        if (!ok) {
            val kind = if (table) "table" else "index"
            throw SqliteFormatException("page $number is not a $kind b-tree page (type $type)")
        }
        val interior = type == INTERIOR_INDEX || type == INTERIOR_TABLE
        val buffer = ByteBuffer.wrap(bytes)
        val cellCount = buffer.getShort(start + 3).toInt() and 0xffff
        val pointers = start + if (interior) 12 else 8
        val offsets = IntArray(cellCount) { buffer.getShort(pointers + it * 2).toInt() and 0xffff }
        val right = if (interior) buffer.getInt(start + 8).toLong() and 0xffffffffL else 0L
        return Page(number, type, bytes, offsets, right)
    }

    /**
     * The payload of a cell that starts at [offset] (after its child pointer),
     * with its overflow pages followed.
     */
    private fun payload(
        page: Page,
        offset: Int,
        tableLeaf: Boolean,
    ): ByteArray {
        val (sizeLong, sizeLength) = readVarint(page.bytes, offset)
        val size = sizeLong.toInt()
        var at = offset + sizeLength
        if (tableLeaf) at += readVarint(page.bytes, at).second
        val usable = pager.header.usableSize
        val maxLocal = if (tableLeaf) usable - 35 else ((usable - 12) * 64 / 255) - 23
        if (size <= maxLocal) return page.bytes.copyOfRange(at, at + size)

        val minLocal = ((usable - 12) * 32 / 255) - 23
        val k = minLocal + ((size - minLocal) % (usable - 4))
        val local = if (k <= maxLocal) k else minLocal
        val out = ByteArray(size)
        System.arraycopy(page.bytes, at, out, 0, local)
        var filled = local
        var next = ByteBuffer.wrap(page.bytes).getInt(at + local).toLong() and 0xffffffffL
        var hops = 0
        while (filled < size) {
            if (next == 0L ||
                ++hops > 1_000_000
            ) {
                throw SqliteFormatException("overflow chain of page ${page.number} is broken")
            }
            val overflow = pager.page(next)
            val take = minOf(usable - 4, size - filled)
            System.arraycopy(overflow, 4, out, filled, take)
            filled += take
            next = ByteBuffer.wrap(overflow).getInt(0).toLong() and 0xffffffffL
        }
        return out
    }

    /** The row whose rowid is [rowid] in the table rooted at [root], or null. */
    fun findRow(
        root: Long,
        rowid: Long,
    ): StoredRow? {
        var number = root
        repeat(MAX_DEPTH) {
            checkInterrupted()
            val page = readPage(number, table = true)
            if (page.type == LEAF_TABLE) {
                var low = 0
                var high = page.cellOffsets.size - 1
                while (low <= high) {
                    val middle = (low + high) ushr 1
                    val offset = page.cellOffsets[middle]
                    val sizeLength = readVarint(page.bytes, offset).second
                    val key = readVarint(page.bytes, offset + sizeLength).first
                    when {
                        key == rowid -> return StoredRow(rowid, payload(page, offset, tableLeaf = true))
                        key < rowid -> low = middle + 1
                        else -> high = middle - 1
                    }
                }
                return null
            }
            // An interior cell's left child holds the rowids up to its key.
            var low = 0
            var high = page.cellOffsets.size
            while (low < high) {
                val middle = (low + high) ushr 1
                val key = readVarint(page.bytes, page.cellOffsets[middle] + 4).first
                if (key < rowid) low = middle + 1 else high = middle
            }
            number = if (low < page.cellOffsets.size) page.childAt(low) else page.rightChild
        }
        throw SqliteFormatException("table b-tree at page $root is deeper than $MAX_DEPTH")
    }

    /** Every row of the table rooted at [root], in rowid order. */
    fun scanTable(root: Long): Sequence<StoredRow> = sequence { yieldTable(root, 0) }

    private suspend fun SequenceScope<StoredRow>.yieldTable(
        number: Long,
        depth: Int,
    ) {
        if (depth > MAX_DEPTH) throw SqliteFormatException("table b-tree is deeper than $MAX_DEPTH")
        checkInterrupted()
        val page = readPage(number, table = true)
        if (page.type == LEAF_TABLE) {
            for (offset in page.cellOffsets) {
                val sizeLength = readVarint(page.bytes, offset).second
                val rowid = readVarint(page.bytes, offset + sizeLength).first
                yield(StoredRow(rowid, payload(page, offset, tableLeaf = true)))
            }
            return
        }
        for (cell in page.cellOffsets.indices) yieldTable(page.childAt(cell), depth + 1)
        yieldTable(page.rightChild, depth + 1)
    }

    /**
     * The index entries whose first `key.size` columns equal [key], in index
     * order. Each entry is the indexed columns followed by the rowid.
     *
     * @param descending per key column, whether the index sorts it DESC
     */
    fun findInIndex(
        root: Long,
        key: List<Any?>,
        descending: List<Boolean>,
        encoding: SqliteTextEncoding,
    ): List<List<Any?>> {
        val found = ArrayList<List<Any?>>()

        fun compare(entry: List<Any?>): Int {
            for (i in key.indices) {
                val c = compareValues(entry.getOrNull(i), key[i])
                if (c != 0) return if (descending[i]) -c else c
            }
            return 0
        }

        fun visit(
            number: Long,
            depth: Int,
        ) {
            if (depth > MAX_DEPTH) throw SqliteFormatException("index b-tree at page $root is deeper than $MAX_DEPTH")
            checkInterrupted()
            val page = readPage(number, table = false)
            val skip = if (page.interior) 4 else 0

            fun entryAt(cell: Int): List<Any?> =
                decodeRecord(payload(page, page.cellOffsets[cell] + skip, tableLeaf = false), encoding)

            // The first cell that is not below the key.
            var low = 0
            var high = page.cellOffsets.size
            while (low < high) {
                val middle = (low + high) ushr 1
                if (compare(entryAt(middle)) < 0) low = middle + 1 else high = middle
            }
            for (cell in low until page.cellOffsets.size) {
                val entry = entryAt(cell)
                val c = compare(entry)
                // Everything in a cell's left child sorts at or before the cell.
                if (page.interior) visit(page.childAt(cell), depth + 1)
                if (c > 0) return
                found.add(entry)
            }
            if (page.interior) visit(page.rightChild, depth + 1)
        }

        visit(root, 0)
        return found
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private companion object {
        const val INTERIOR_INDEX = 2
        const val INTERIOR_TABLE = 5
        const val LEAF_INDEX = 10
        const val LEAF_TABLE = 13

        /** Deeper than any real tree; a cycle in a damaged file stops here instead of looping. */
        const val MAX_DEPTH = 40
    }
}
