package com.mapconductor.geopackage.sqlite

import com.mapconductor.pmtiles.PMTilesByteSource
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/** What the 100-byte header at the start of the file says. */
data class SqliteFileHeader(
    val pageSize: Int,
    /** The page size less the bytes each page reserves at its end for extensions. */
    val usableSize: Int,
    /** Pages in the file, or null when the header's count is stale and cannot be trusted. */
    val pageCount: Long?,
    val textEncoding: SqliteTextEncoding,
    /** The file was last written in WAL mode; changes not yet checkpointed are not in it. */
    val wal: Boolean,
    /**
     * Goes up whenever the file is written outside WAL mode: a cheap way to
     * tell one version of a file from the next, for cache keys.
     */
    val changeCounter: Long = 0,
)

private val MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

internal fun parseSqliteHeader(bytes: ByteArray): SqliteFileHeader {
    if (bytes.size < 100) throw SqliteFormatException("not a SQLite database: the file is shorter than its header")
    for (i in MAGIC.indices) {
        if (bytes[i] != MAGIC[i]) throw SqliteFormatException("not a SQLite database")
    }
    val buffer = ByteBuffer.wrap(bytes, 0, 100)
    val rawPageSize = buffer.getShort(16).toInt() and 0xffff
    val pageSize = if (rawPageSize == 1) 65536 else rawPageSize
    if (pageSize < 512 || pageSize and (pageSize - 1) != 0) {
        throw SqliteFormatException("not a SQLite database: page size $pageSize")
    }
    val readVersion = bytes[19].toInt() and 0xff
    if (readVersion >
        2
    ) {
        throw SqliteFormatException("SQLite file format read version $readVersion is newer than this reader")
    }
    val reserved = bytes[20].toInt() and 0xff
    val textEncoding =
        when (buffer.getInt(56)) {
            2 -> SqliteTextEncoding.UTF_16LE
            3 -> SqliteTextEncoding.UTF_16BE
            else -> SqliteTextEncoding.UTF_8
        }
    // The page count is valid only when written by a SQLite that also
    // updated the "version valid for" number to match the change counter.
    val pages = buffer.getInt(28).toLong() and 0xffffffffL
    val pageCount = if (buffer.getInt(24) == buffer.getInt(92) && pages > 0) pages else null
    return SqliteFileHeader(
        pageSize,
        pageSize - reserved,
        pageCount,
        textEncoding,
        readVersion == 2,
        buffer.getInt(24).toLong() and 0xffffffffL,
    )
}

/**
 * Pages of the file, read in blocks of several pages at a time and kept.
 *
 * A remote database costs a round trip per read, and the pages a lookup walks
 * -- an index, then the table, then the blob's overflow chain -- are often
 * near each other, so one 64 KiB read usually serves several of them.
 *
 * Safe to use from several threads: a block two callers want is read once.
 */
internal class SqlitePager(
    private val source: PMTilesByteSource,
    val header: SqliteFileHeader,
    readAheadBytes: Int,
    cacheBytes: Long,
    firstBlock: ByteArray?,
) {
    private val blockSize: Int =
        maxOf(header.pageSize, ((readAheadBytes + header.pageSize - 1) / header.pageSize) * header.pageSize)
    private val maxBlocks: Int = maxOf(4L, cacheBytes / blockSize).toInt()
    private val blocks = LinkedHashMap<Long, CompletableFuture<ByteArray>>(16, 0.75f, true)

    init {
        if (firstBlock != null && firstBlock.size >= minOf(blockSize, header.pageSize)) {
            blocks[0L] = CompletableFuture.completedFuture(firstBlock.copyOf(minOf(firstBlock.size, blockSize)))
        }
    }

    /** Page [number], counting from 1, whole: page 1 includes the file header. */
    fun page(number: Long): ByteArray {
        val count = header.pageCount
        if (number < 1 ||
            (count != null && number > count)
        ) {
            throw SqliteFormatException("page $number is not in the database")
        }
        val offset = (number - 1) * header.pageSize
        val index = offset / blockSize
        val block = block(index)
        val start = (offset - index * blockSize).toInt()
        if (block.size <
            start + header.pageSize
        ) {
            throw SqliteFormatException("page $number is past the end of the file")
        }
        return block.copyOfRange(start, start + header.pageSize)
    }

    /** Drops every page read so far. */
    fun clear() {
        synchronized(blocks) { blocks.clear() }
    }

    private fun block(index: Long): ByteArray {
        var mine = false
        val future =
            synchronized(blocks) {
                blocks[index] ?: CompletableFuture<ByteArray>().also {
                    blocks[index] = it
                    mine = true
                    while (blocks.size > maxBlocks) {
                        val oldest = blocks.keys.iterator()
                        oldest.next()
                        oldest.remove()
                    }
                }
            }
        if (mine) {
            try {
                future.complete(source.read(index * blockSize, blockSize))
            } catch (e: Throwable) {
                // A read that failed is forgotten, so the next request tries again.
                synchronized(blocks) { if (blocks[index] === future) blocks.remove(index) }
                future.completeExceptionally(e)
            }
        }
        try {
            return future.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }
}
