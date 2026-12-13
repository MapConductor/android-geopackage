package com.mapconductor.geopackage

import com.mapconductor.pmtiles.PMTilesByteSource
import java.io.File
import java.io.IOException
import java.sql.Connection
import java.sql.DriverManager

/**
 * Databases written with SQLite itself (sqlite-jdbc), so the reader is held
 * to the file layout rather than to what the test's author expected.
 */
internal class Fixture(
    val file: File,
) : AutoCloseable {
    val bytes: ByteArray get() = file.readBytes()

    /** A read-only connection, for asking SQLite what the reader should have found. */
    val check: Connection by lazy { DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}?open_mode=1") }

    fun query(
        sql: String,
        vararg params: Any?,
    ): List<Map<String, Any?>> =
        check.prepareStatement(sql).use { statement ->
            params.forEachIndexed { i, p -> statement.setObject(i + 1, p) }
            statement.executeQuery().use { rs ->
                val meta = rs.metaData
                val rows = ArrayList<Map<String, Any?>>()
                while (rs.next()) {
                    rows.add((1..meta.columnCount).associate { meta.getColumnLabel(it) to normalize(rs.getObject(it)) })
                }
                rows
            }
        }

    override fun close() {
        runCatching { check.close() }
        file.parentFile?.deleteRecursively()
    }

    companion object {
        fun build(
            pageSize: Int,
            fill: (Connection) -> Unit,
        ): Fixture {
            val dir =
                kotlin.io.path
                    .createTempDirectory("mc-sqlite-")
                    .toFile()
            val file = File(dir, "test.db")
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { db ->
                db.createStatement().use { it.execute("PRAGMA page_size = $pageSize") }
                fill(db)
            }
            return Fixture(file)
        }
    }
}

/** sqlite-jdbc gives Integers for small values; the reader gives Longs. Blobs compare by content. */
internal fun normalize(value: Any?): Any? =
    when (value) {
        is Int -> value.toLong()
        is Short -> value.toLong()
        is ByteArray -> value.toList()
        is Float -> value.toDouble()
        else -> value
    }

internal fun normalizeRow(row: Map<String, Any?>): Map<String, Any?> = row.mapValues { normalize(it.value) }

internal fun Connection.exec(sql: String) {
    createStatement().use { it.executeUpdate(sql) }
}

/** Reads an archive held in memory, counting the reads. */
internal open class MemorySource(
    private val bytes: ByteArray,
) : PMTilesByteSource {
    override val key: String = "memory"
    var reads = 0

    @Volatile
    var failing = false

    override fun read(
        offset: Long,
        length: Int,
    ): ByteArray {
        if (failing) throw IOException("network down")
        reads++
        val start = minOf(offset, bytes.size.toLong()).toInt()
        return bytes.copyOfRange(start, minOf(bytes.size.toLong(), offset + length).toInt())
    }
}

internal fun random(seed: Long): () -> Double {
    var s = seed
    return {
        s = (s * 1103515245 + 12345) % 2147483648
        s / 2147483648.0
    }
}
