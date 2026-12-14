package com.mapconductor.geopackage

import com.mapconductor.geopackage.sqlite.SqliteDatabase
import com.mapconductor.geopackage.sqlite.SqliteFormatException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reader must return exactly what SQLite itself returns.
 *
 * Each case builds a database with SQLite (sqlite-jdbc) and compares every
 * row and every lookup against a SELECT on the same file. Small pages force
 * deep trees and long overflow chains, which a default 4 KiB page and a
 * handful of rows would never reach.
 *
 * js-sdk-core の `SqliteDatabase.test.mjs` と 1 対 1 で対応する。
 */
class SqliteDatabaseTest {
    @Test
    fun tileTable_everyRow_andEveryTileByItsUniqueKey() {
        val next = random(42)
        Fixture
            .build(512) { db ->
                db.exec(
                    """CREATE TABLE tiles (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                zoom_level INTEGER NOT NULL,
                tile_column INTEGER NOT NULL,
                tile_row INTEGER NOT NULL,
                tile_data BLOB NOT NULL,
                UNIQUE (zoom_level, tile_column, tile_row))""",
                )
                db.autoCommit = false
                db
                    .prepareStatement(
                        "INSERT INTO tiles (zoom_level, tile_column, tile_row, tile_data) " +
                            "VALUES (?, ?, ?, ?)",
                    ).use { insert ->
                        for (z in 0..5) {
                            for (x in 0 until (1 shl z)) {
                                for (y in 0 until (1 shl z)) {
                                    if (next() < 0.3) continue
                                    // From empty to many overflow pages.
                                    val size = (Math.pow(next(), 3.0) * 5000).toInt()
                                    val data = ByteArray(size) { (next() * 256).toInt().toByte() }
                                    insert.setInt(1, z)
                                    insert.setInt(2, x)
                                    insert.setInt(3, y)
                                    insert.setBytes(4, data)
                                    insert.executeUpdate()
                                }
                            }
                        }
                    }
                db.commit()
            }.use { fixture ->
                val source = MemorySource(fixture.bytes)
                val db = SqliteDatabase.open(source, readAheadBytes = 512, cacheBytes = 0)
                assertEquals(
                    listOf(listOf("zoom_level", "tile_column", "tile_row")),
                    db.table("TILES")!!.indexes.map { index -> index.columns.map { it.name } },
                )
                assertEquals("id", db.table("tiles")!!.rowidColumn)

                assertEquals(
                    fixture.query("SELECT * FROM tiles ORDER BY rowid"),
                    db.rows("tiles").map { normalizeRow(it.values) }.toList(),
                )

                for (z in 0..5) {
                    for (x in 0 until (1 shl z)) {
                        for (y in 0 until (1 shl z)) {
                            source.reads = 0
                            val got = db.lookup("tiles", mapOf("tile_row" to y, "zoom_level" to z, "tile_column" to x))
                            val want =
                                fixture
                                    .query(
                                        "SELECT * FROM tiles " +
                                            "WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?",
                                        z, x, y,
                                    )
                            assertEquals("$z/$x/$y", want, got.map { normalizeRow(it.values) })
                            // An index walk plus a table walk plus the blob, not a scan.
                            assertTrue("$z/$x/$y took ${source.reads} reads", source.reads < 40)
                        }
                    }
                }
                // A prefix of the key: a whole zoom level.
                for (z in 0..5) {
                    assertEquals(
                        fixture
                            .query("SELECT id FROM tiles WHERE zoom_level = ? ORDER BY tile_column, tile_row", z)
                            .map {
                                it["id"]
                            },
                        db.lookup("tiles", mapOf("zoom_level" to z)).map { it.rowid },
                    )
                }
            }
    }

    @Test
    fun everySerialType_negativeAnd64BitRowids_defaultsOfAddedColumns() {
        Fixture
            .build(1024) { db ->
                db.exec("CREATE TABLE \"odd \"\"name\"\"\" (k INTEGER PRIMARY KEY, v, w TEXT, [x y] REAL)")
                val values: List<Any?> =
                    listOf(
                        null, 0L, 1L, -1L, 127L, -128L, 128L, 32767L, -32768L, 32768L, 8388607L, -8388608L, 8388608L,
                        2147483647L, -2147483648L, 2147483648L, 140737488355327L, -140737488355328L, 140737488355328L,
                        Long.MAX_VALUE, Long.MIN_VALUE, 0.5, -1e300, "text", "テキスト", "",
                        "x".repeat(3000), byteArrayOf(0, 1, 2), ByteArray(0),
                    )
                db.prepareStatement("INSERT INTO \"odd \"\"name\"\"\" VALUES (?, ?, ?, ?)").use { insert ->
                    var k = -5L
                    for (v in values) {
                        insert.setLong(1, if (k == 0L) Long.MIN_VALUE + 1 else k * 1000)
                        k++
                        insert.setObject(2, v)
                        insert.setString(3, v?.toString())
                        insert.setDouble(4, 1.25)
                        insert.executeUpdate()
                    }
                    insert.setLong(1, Long.MAX_VALUE)
                    insert.setString(2, "max rowid")
                    insert.setObject(3, null)
                    insert.setObject(4, null)
                    insert.executeUpdate()
                }
                db.exec("ALTER TABLE \"odd \"\"name\"\"\" ADD COLUMN added INTEGER DEFAULT -7")
                db.exec("ALTER TABLE \"odd \"\"name\"\"\" ADD COLUMN said TEXT DEFAULT 'it''s'")
                db.exec("INSERT INTO \"odd \"\"name\"\"\" VALUES (1, 'after', NULL, NULL, 3, 'z')")
            }.use { fixture ->
                val db = SqliteDatabase.open(MemorySource(fixture.bytes))
                assertEquals(
                    fixture.query("SELECT * FROM \"odd \"\"name\"\"\" ORDER BY rowid"),
                    db.rows("odd \"name\"").map { normalizeRow(it.values) }.toList(),
                )
                for (row in fixture.query("SELECT k FROM \"odd \"\"name\"\"\"")) {
                    val k = row["k"] as Long
                    assertEquals(k, db.row("odd \"name\"", k)!!.rowid)
                }
                assertNull(db.row("odd \"name\"", 424242))
            }
    }

    @Test
    fun explicitDescendingAndMultiColumnIndexes_partialIndexIsNotUsed() {
        val next = random(7)
        Fixture
            .build(512) { db ->
                db
                    .exec(
                        "CREATE TABLE features (fid INTEGER PRIMARY KEY, name TEXT, kind TEXT, " +
                            "score REAL, code TEXT UNIQUE)",
                    )
                db.exec("CREATE INDEX by_kind ON features (kind DESC, score)")
                db.exec("CREATE INDEX \"by name\" ON features (\"name\" COLLATE BINARY)")
                db.exec("CREATE INDEX only_some ON features (score) WHERE score > 0.5")
                db.autoCommit = false
                val sql = "INSERT INTO features (name, kind, score, code) VALUES (?, ?, ?, ?)"
                db.prepareStatement(sql).use { insert ->
                    val kinds = listOf("road", "river", "rail", null, "ええ")
                    for (i in 0 until 3000) {
                        val kind = kinds[(next() * 5).toInt()]
                        insert.setString(1, "name ${(next() * 300).toInt()} ${"p".repeat((next() * 200).toInt())}")
                        insert.setString(2, kind)
                        insert.setDouble(3, next())
                        insert.setString(4, "c$i")
                        insert.executeUpdate()
                    }
                }
                db.commit()
            }.use { fixture ->
                val db = SqliteDatabase.open(MemorySource(fixture.bytes))
                assertEquals(
                    listOf("by name", "by_kind", "sqlite_autoindex_features_1"),
                    db
                        .table("features")!!
                        .indexes
                        .map { it.name }
                        .sorted(),
                )
                for (kind in listOf("road", "river", "rail", "ええ", "none")) {
                    assertEquals(
                        kind,
                        fixture
                            .query(
                                "SELECT fid FROM features INDEXED BY by_kind WHERE kind = ? ORDER BY kind DESC, score",
                                kind,
                            ).map { it["fid"] },
                        db.lookup("features", mapOf("kind" to kind)).map { it.rowid },
                    )
                }
                for (row in fixture.query("SELECT DISTINCT name FROM features LIMIT 50")) {
                    val name = row["name"] as String
                    assertEquals(
                        fixture.query("SELECT fid FROM features WHERE name = ? ORDER BY fid", name).map { it["fid"] },
                        db.lookup("features", mapOf("name" to name)).map { it.rowid }.sorted(),
                    )
                }
                assertEquals(listOf("c1234"), db.lookup("features", mapOf("code" to "c1234")).map { it.values["code"] })
                assertEquals(listOf(17L), db.lookup("features", mapOf("fid" to 17)).map { it.rowid })
                assertThrows(IllegalArgumentException::class.java) { db.lookup("features", mapOf("score" to 0.7)) }
            }
    }

    @Test
    fun walDatabase_isReadAsOfItsLastCheckpoint() {
        Fixture
            .build(4096) { db ->
                db.createStatement().use { it.execute("PRAGMA journal_mode = WAL") }
                db.exec("CREATE TABLE t (a)")
                db.exec("INSERT INTO t VALUES (1), (2)")
            }.use { fixture ->
                val db = SqliteDatabase.open(MemorySource(fixture.bytes))
                assertTrue(db.header.wal)
                assertEquals(listOf(1L, 2L), db.rows("t").map { it.values["a"] }.toList())
            }
    }

    @Test
    fun changeCounter_goesUpWithEveryWrite_soItCanKeyCaches() {
        val counters =
            listOf(1, 2, 5).map { writes ->
                Fixture
                    .build(4096) { db ->
                        db.exec("CREATE TABLE t (a)")
                        for (i in 1 until writes) db.exec("INSERT INTO t VALUES ($i)")
                    }.use { fixture -> SqliteDatabase.open(MemorySource(fixture.bytes)).header.changeCounter }
            }
        assertTrue("$counters", counters[0] > 0 && counters[0] < counters[1] && counters[1] < counters[2])
    }

    @Test
    fun fileThatIsNotSqlite_isRefused() {
        val bytes = "PMTiles".toByteArray().copyOf(200)
        assertThrows(SqliteFormatException::class.java) { SqliteDatabase.open(MemorySource(bytes)) }
    }

    @Test
    fun failedRead_isNotKept_andTheNextReadTriesAgain() {
        Fixture
            .build(512) { db ->
                db.exec("CREATE TABLE t (a)")
                db.autoCommit = false
                db.prepareStatement("INSERT INTO t VALUES (?)").use { insert ->
                    for (i in 0 until 2000) {
                        insert.setString(1, "row $i ${"x".repeat(100)}")
                        insert.executeUpdate()
                    }
                }
                db.commit()
            }.use { fixture ->
                val source = MemorySource(fixture.bytes)
                val db = SqliteDatabase.open(source, readAheadBytes = 512, cacheBytes = 0)
                source.failing = true
                assertThrows(java.io.IOException::class.java) { db.row("t", 1500) }
                source.failing = false
                assertEquals("row 1499 ${"x".repeat(100)}", db.row("t", 1500)!!.values["a"])
            }
    }
}
