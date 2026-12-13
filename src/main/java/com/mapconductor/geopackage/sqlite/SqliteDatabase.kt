package com.mapconductor.geopackage.sqlite

import com.mapconductor.pmtiles.PMTilesByteSource
import com.mapconductor.pmtiles.PMTilesChangedException
import java.io.Closeable

/** A row, by column name as the table declares it. */
class SqliteRow(
    val rowid: Long,
    val values: Map<String, Any?>,
)

/** An index the reader can look rows up through. */
data class SqliteIndexInfo(
    val name: String,
    val columns: List<SqliteIndexColumn>,
)

/** A table as its schema declares it. */
open class SqliteTableInfo internal constructor(
    val name: String,
    val columns: List<SqliteColumn>,
    /** The INTEGER PRIMARY KEY column, the rowid under another name; null when there is none. */
    val rowidColumn: String?,
    val indexes: List<SqliteIndexInfo>,
)

private class Table(
    name: String,
    columns: List<SqliteColumn>,
    rowidColumn: String?,
    indexes: List<SqliteIndexInfo>,
    val rootPage: Long,
    val indexRoots: Map<String, Long>,
) : SqliteTableInfo(name, columns, rowidColumn, indexes)

private class State(
    val pager: SqlitePager,
    val tree: SqliteBTree,
    val tables: Map<String, Table>,
)

/**
 * A SQLite database, read-only, read a page at a time: not the platform's
 * SQLite, which can only open a file on the device. This one reads through a
 * [PMTilesByteSource], so a remote file is read with HTTP Range requests and
 * a lookup in a multi-gigabyte file costs a handful of small reads.
 *
 * It does what a GeoPackage needs and no more: list the tables, scan one,
 * fetch a row by rowid, and look rows up by equality through an index.
 *
 * What it does not read: a file whose latest changes are still in its `-wal`
 * (the main file is read as of the last checkpoint), WITHOUT ROWID tables,
 * and indexes on expressions. Text is compared by its UTF-8 bytes, which is
 * SQLite's BINARY collation for a UTF-8 database.
 *
 * Safe to use from several threads. js-sdk-core's `SqliteDatabase` is the
 * same class.
 */
class SqliteDatabase private constructor(
    private var source: PMTilesByteSource,
    /** Makes a fresh source after the file changed on the server; null when the caller gave the source. */
    private val reopen: (() -> PMTilesByteSource)?,
    private val readAheadBytes: Int,
    private val cacheBytes: Long,
    @Volatile private var state: State,
) : Closeable {
    /** What the file header says. */
    val header: SqliteFileHeader get() = state.pager.header

    /** The names of the tables, as the schema spells them. */
    fun tableNames(): List<String> = state.tables.values.map { it.name }

    /** The table called [name] (case-insensitive, as in SQL), or null. */
    fun table(name: String): SqliteTableInfo? = state.tables[name.lowercase()]

    /** Every row of [table], in rowid order. */
    fun rows(table: String): Sequence<SqliteRow> {
        val current = state
        val info = requireTable(current, table)
        return current.tree.scanTable(info.rootPage).map { toRow(info, it, current.pager.header.textEncoding) }
    }

    /** The row of [table] with this rowid, or null. */
    fun row(
        table: String,
        rowid: Long,
    ): SqliteRow? =
        retryingOnChange { current ->
            val info = requireTable(current, table)
            current.tree.findRow(info.rootPage, rowid)?.let { toRow(info, it, current.pager.header.textEncoding) }
        }

    /**
     * The rows of [table] whose columns equal [where], in index order.
     *
     * The lookup goes through an index whose leading columns are exactly the
     * columns of [where], in any order; when [where] names only the rowid
     * column it is a rowid lookup.
     *
     * @throws IllegalArgumentException when no index serves [where]. A remote
     *   table is not scanned instead: that would quietly read the whole file.
     */
    fun lookup(
        table: String,
        where: Map<String, Any?>,
    ): List<SqliteRow> =
        retryingOnChange { current ->
            val info = requireTable(current, table)
            val encoding = current.pager.header.textEncoding
            val byName = where.entries.associate { it.key.lowercase() to it.value }
            val rowidColumn = info.rowidColumn
            if (byName.size == 1 && rowidColumn != null && byName.containsKey(rowidColumn.lowercase())) {
                val rowid = (byName.values.single() as? Number)?.toLong() ?: return@retryingOnChange emptyList()
                return@retryingOnChange listOfNotNull(
                    current.tree.findRow(info.rootPage, rowid)?.let {
                        toRow(info, it, encoding)
                    },
                )
            }
            val index =
                info.indexes.firstOrNull { candidate ->
                    candidate.columns.size >= byName.size &&
                        candidate.columns.take(byName.size).all { it.name.lowercase() in byName }
                }
                    ?: throw IllegalArgumentException(
                        "no index on ${info.name} starts with ${where.keys.joinToString(", ")}",
                    )
            val keyColumns = index.columns.take(byName.size)
            val key = keyColumns.map { normalizeKey(byName[it.name.lowercase()]) }
            val entries =
                current.tree
                    .findInIndex(info.indexRoots.getValue(index.name), key, keyColumns.map { it.descending }, encoding)
            entries.mapNotNull { entry ->
                val rowid = entry.lastOrNull() as? Long ?: return@mapNotNull null
                current.tree.findRow(info.rootPage, rowid)?.let { toRow(info, it, encoding) }
            }
        }

    override fun close() {
        source.close()
    }

    /**
     * Runs [read], and once more against a fresh schema when the file turned
     * out to have been replaced on the server meanwhile.
     */
    private fun <T> retryingOnChange(read: (State) -> T): T =
        try {
            read(state)
        } catch (e: PMTilesChangedException) {
            val reopen = reopen ?: throw e
            synchronized(this) {
                state.pager.clear()
                source.close()
                source = reopen()
                state = load(source, readAheadBytes, cacheBytes)
            }
            read(state)
        }

    companion object {
        private const val DEFAULT_READ_AHEAD = 64 * 1024
        private const val DEFAULT_CACHE = 16L * 1024 * 1024

        /**
         * Opens the database at [location] -- an `http(s)://` URL, a
         * `file://` URL or a path on the device -- and reads its schema.
         *
         * @param headers sent with every HTTP request, for auth tokens
         * @param readAheadBytes bytes read at a time; neighbouring pages come with the one asked for
         * @param cacheBytes bytes of pages kept between reads
         */
        @JvmStatic
        @JvmOverloads
        fun open(
            location: String,
            headers: Map<String, String> = emptyMap(),
            readAheadBytes: Int = DEFAULT_READ_AHEAD,
            cacheBytes: Long = DEFAULT_CACHE,
        ): SqliteDatabase {
            val reopen = { PMTilesByteSource.of(location, headers) }
            return open(reopen(), reopen, readAheadBytes, cacheBytes)
        }

        /** Opens the database read through [source]. */
        @JvmStatic
        @JvmOverloads
        fun open(
            source: PMTilesByteSource,
            readAheadBytes: Int = DEFAULT_READ_AHEAD,
            cacheBytes: Long = DEFAULT_CACHE,
        ): SqliteDatabase = open(source, null, readAheadBytes, cacheBytes)

        private fun open(
            source: PMTilesByteSource,
            reopen: (() -> PMTilesByteSource)?,
            readAheadBytes: Int,
            cacheBytes: Long,
        ): SqliteDatabase =
            try {
                SqliteDatabase(source, reopen, readAheadBytes, cacheBytes, load(source, readAheadBytes, cacheBytes))
            } catch (e: Throwable) {
                source.close()
                throw e
            }

        private fun load(
            source: PMTilesByteSource,
            readAheadBytes: Int,
            cacheBytes: Long,
        ): State {
            val first = source.read(0, maxOf(readAheadBytes, 100))
            val header = parseSqliteHeader(first)
            val pager = SqlitePager(source, header, readAheadBytes, cacheBytes, first)
            val tree = SqliteBTree(pager)

            class Entry(
                val type: String,
                val name: String,
                val tableName: String,
                val rootPage: Long,
                val sql: String?,
            )
            val entries =
                tree
                    .scanTable(1)
                    .map { stored ->
                        val values = decodeRecord(stored.payload, header.textEncoding)
                        Entry(
                            type = values.getOrNull(0).toString(),
                            name = values.getOrNull(1).toString(),
                            tableName = values.getOrNull(2).toString(),
                            rootPage = (values.getOrNull(3) as? Long) ?: 0L,
                            sql = values.getOrNull(4) as? String,
                        )
                    }.toList()

            val tables = LinkedHashMap<String, Table>()
            for (entry in entries) {
                // A virtual table (rootpage 0) keeps its rows in shadow tables,
                // which are listed as tables of their own.
                if (entry.type != "table" || entry.rootPage == 0L || entry.sql == null) continue
                val parsed = runCatching { parseCreateTable(entry.sql) }.getOrNull() ?: continue
                if (parsed.withoutRowid) continue

                val indexes = ArrayList<SqliteIndexInfo>()
                val indexRoots = HashMap<String, Long>()
                val autoPrefix = "sqlite_autoindex_${entry.name}_".lowercase()
                for (index in entries) {
                    if (index.type != "index" || !index.tableName.equals(entry.name, ignoreCase = true)) continue
                    val columns =
                        when {
                            index.sql != null ->
                                runCatching { parseCreateIndex(index.sql) }.getOrNull()?.takeIf { !it.partial }?.columns
                            index.name.lowercase().startsWith(autoPrefix) ->
                                index.name.substring(autoPrefix.length).toIntOrNull()?.let {
                                    parsed.autoIndexes.getOrNull(
                                        it - 1,
                                    )
                                }
                            else -> null
                        } ?: continue
                    indexes.add(SqliteIndexInfo(index.name, columns))
                    indexRoots[index.name] = index.rootPage
                }
                tables[entry.name.lowercase()] =
                    Table(entry.name, parsed.columns, parsed.rowidColumn, indexes, entry.rootPage, indexRoots)
            }
            return State(pager, tree, tables)
        }

        private fun requireTable(
            state: State,
            name: String,
        ): Table = state.tables[name.lowercase()] ?: throw IllegalArgumentException("no table named $name")

        private fun toRow(
            table: Table,
            stored: SqliteBTree.StoredRow,
            encoding: SqliteTextEncoding,
        ): SqliteRow {
            val record = decodeRecord(stored.payload, encoding)
            val values = LinkedHashMap<String, Any?>()
            table.columns.forEachIndexed { i, column ->
                values[column.name] =
                    when {
                        column.name == table.rowidColumn -> stored.rowid
                        i < record.size -> record[i]
                        else -> column.defaultValue
                    }
            }
            return SqliteRow(stored.rowid, values)
        }

        /** Kotlin callers pass Ints for INTEGER columns; the file holds them as Longs. */
        private fun normalizeKey(value: Any?): Any? =
            when (value) {
                is Int -> value.toLong()
                is Short -> value.toLong()
                is Byte -> value.toLong()
                is Float -> value.toDouble()
                else -> value
            }
    }
}
