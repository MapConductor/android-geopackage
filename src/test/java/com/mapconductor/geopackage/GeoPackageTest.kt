package com.mapconductor.geopackage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.sql.Connection
import java.util.zip.GZIPOutputStream

/**
 * GeoPackage tile pyramids seen through the XYZ grid.
 *
 * The fixtures are written with SQLite to the table definitions of the
 * GeoPackage standard (and the column spellings GDAL uses).
 *
 * js-sdk-core の `GeoPackage.test.mjs` と 1 対 1 で対応する。
 */
class GeoPackageTest {
    private val half = 20037508.342789244
    private val world = 2 * half

    private val schema =
        listOf(
            """CREATE TABLE gpkg_spatial_ref_sys (srs_name TEXT NOT NULL, srs_id INTEGER NOT NULL PRIMARY KEY,
              organization TEXT NOT NULL, organization_coordsys_id INTEGER NOT NULL, definition TEXT NOT NULL, description TEXT)""",
            """INSERT INTO gpkg_spatial_ref_sys VALUES
              ('WGS 84 / Pseudo-Mercator', 3857, 'EPSG', 3857, 'PROJCS["WGS 84 / Pseudo-Mercator"]', NULL),
              ('WGS 84 geodetic', 4326, 'EPSG', 4326, 'GEOGCS["WGS 84"]', NULL),
              ('a custom id for web mercator', 99, 'NONE', 99,
               'PROJCS["Popular Visualisation CRS / Mercator",GEOGCS["WGS 84"]]', NULL)""",
            """CREATE TABLE gpkg_contents (table_name TEXT NOT NULL PRIMARY KEY, data_type TEXT NOT NULL,
              identifier TEXT UNIQUE, description TEXT DEFAULT '', last_change DATETIME NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),
              min_x DOUBLE, min_y DOUBLE, max_x DOUBLE, max_y DOUBLE, srs_id INTEGER,
              CONSTRAINT fk_gc_r_srs_id FOREIGN KEY (srs_id) REFERENCES gpkg_spatial_ref_sys(srs_id))""",
            """CREATE TABLE gpkg_tile_matrix_set (table_name TEXT NOT NULL PRIMARY KEY, srs_id INTEGER NOT NULL,
              min_x DOUBLE NOT NULL, min_y DOUBLE NOT NULL, max_x DOUBLE NOT NULL, max_y DOUBLE NOT NULL)""",
            """CREATE TABLE gpkg_tile_matrix (table_name TEXT NOT NULL, zoom_level INTEGER NOT NULL,
              matrix_width INTEGER NOT NULL, matrix_height INTEGER NOT NULL, tile_width INTEGER NOT NULL,
              tile_height INTEGER NOT NULL, pixel_x_size DOUBLE NOT NULL, pixel_y_size DOUBLE NOT NULL,
              CONSTRAINT pk_ttm PRIMARY KEY (table_name, zoom_level))""",
        )

    private fun tileTable(
        db: Connection,
        name: String,
    ) = db.exec(
        """CREATE TABLE "$name" (id INTEGER PRIMARY KEY AUTOINCREMENT, zoom_level INTEGER NOT NULL,
          tile_column INTEGER NOT NULL, tile_row INTEGER NOT NULL, tile_data BLOB NOT NULL,
          UNIQUE (zoom_level, tile_column, tile_row))""",
    )

    private fun insertTile(
        db: Connection,
        table: String,
        z: Int,
        x: Int,
        y: Int,
        data: ByteArray,
    ) = db
        .prepareStatement("INSERT INTO \"$table\" (zoom_level, tile_column, tile_row, tile_data) VALUES (?, ?, ?, ?)")
        .use {
            it.setInt(1, z)
            it.setInt(2, x)
            it.setInt(3, y)
            it.setBytes(4, data)
            it.executeUpdate()
        }

    private fun matrix(
        db: Connection,
        table: String,
        z: Int,
        width: Long,
        tile: Int,
        pixel: Double,
    ) = db.prepareStatement("INSERT INTO gpkg_tile_matrix VALUES ('$table', ?, ?, ?, ?, ?, ?, ?)").use {
        it.setInt(1, z)
        it.setLong(2, width)
        it.setLong(3, width)
        it.setInt(4, tile)
        it.setInt(5, tile)
        it.setDouble(6, pixel)
        it.setDouble(7, pixel)
        it.executeUpdate()
    }

    private fun build(fill: (Connection) -> Unit): GeoPackage {
        val fixture =
            Fixture.build(4096) { db ->
                db.createStatement().use { it.execute("PRAGMA application_id = 1196444487") }
                schema.forEach { db.exec(it) }
                fill(db)
            }
        return fixture.use { GeoPackage.open(MemorySource(it.bytes)) }
    }

    private fun png(label: String) =
        byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) + label.toByteArray()

    private fun text(bytes: ByteArray?) = bytes?.let { String(it, 8, it.size - 8) }

    @Test
    fun googleMapsCompatiblePyramid_zoomColumnAndRowAreXyz() {
        val gp =
            build { db ->
                db.exec(
                    """INSERT INTO gpkg_contents (table_name, data_type, identifier, min_x, min_y, max_x, max_y, srs_id)
                      VALUES ('world', 'tiles', 'world', 15540000, 4250000, 15600000, 4300000, 3857)""",
                )
                db.exec("INSERT INTO gpkg_tile_matrix_set VALUES ('world', 3857, ${-half}, ${-half}, $half, $half)")
                tileTable(db, "world")
                for (z in 0..3) {
                    matrix(db, "world", z, 1L shl z, 256, world / 256 / (1 shl z))
                    for (x in 0 until (1 shl z)) {
                        for (y in 0 until (1 shl z)) {
                            if ((x + y) % 2 == 0) insertTile(db, "world", z, x, y, png("$z/$x/$y"))
                        }
                    }
                }
            }
        assertEquals(listOf("world"), gp.tileTables().map { it.tableName })
        val pyramid = gp.tilePyramid("WORLD")
        assertEquals(listOf(0, 1, 2, 3), pyramid.zooms)
        assertEquals(GeoPackageTileFormat.PNG, pyramid.format)
        assertEquals(256, pyramid.tileSize)
        // The data's extent from gpkg_contents, not the whole-world matrix set.
        assertTrue(pyramid.bounds.toString(), pyramid.bounds.west > 139 && pyramid.bounds.east < 141)
        for (z in 0..3) {
            for (x in 0 until (1 shl z)) {
                for (y in 0 until (1 shl z)) {
                    val tile = pyramid.getTile(z, x, y)
                    if ((x + y) % 2 == 0) assertEquals("$z/$x/$y", text(tile)) else assertNull(tile)
                }
            }
        }
        assertNull(pyramid.getTile(4, 0, 0))
        assertNull(pyramid.getTile(2, 9, 0))
    }

    @Test
    fun pyramidFittedToItsData_onlyTheLevelsOnTheXyzGrid_atTheirOffset() {
        val gp =
            build { db ->
                // The set starts at XYZ column 5, row 3 of zoom 3 (span WORLD/8);
                // at zoom 1 that corner is not on a tile edge, so level 1 is left out.
                val span = world / 8
                val minX = -half + 5 * span
                val maxY = half - 3 * span
                db
                    .exec(
                        "INSERT INTO gpkg_contents (table_name, data_type, identifier, srs_id) " +
                            "VALUES ('fit', 'tiles', 'fit', 99)",
                    )
                db
                    .exec(
                        "INSERT INTO gpkg_tile_matrix_set VALUES " +
                            "('fit', 99, $minX, ${maxY - 2 * span}, ${minX + 2 * span}, $maxY)",
                    )
                tileTable(db, "fit")
                // GeoPackage zooms 0..2 are XYZ 2..4 here: the numbering is the file's own.
                matrix(db, "fit", 0, 1, 512, 2 * span / 512)
                matrix(db, "fit", 1, 2, 512, span / 512)
                matrix(db, "fit", 2, 4, 512, span / 2 / 512)
                insertTile(db, "fit", 0, 0, 0, png("g0"))
                insertTile(db, "fit", 1, 1, 0, png("g1 1 0"))
                insertTile(db, "fit", 2, 3, 2, png("g2 3 2"))
            }
        val pyramid = gp.tilePyramid()
        assertEquals(listOf(3, 4), pyramid.zooms)
        assertEquals(512, pyramid.tileSize)
        assertNull(pyramid.getTile(2, 2, 1))
        assertEquals("g1 1 0", text(pyramid.getTile(3, 6, 3)))
        assertEquals("g2 3 2", text(pyramid.getTile(4, 13, 8)))
        assertNull(pyramid.getTile(3, 4, 3))
    }

    @Test
    fun vectorTiles_comeBackAsPlainMvt_gzipOrNot() {
        val mvt = byteArrayOf(0x1a, 0x03, 0x78, 0x02, 0x01)
        val gzipped = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(mvt) } }.toByteArray()
        val gp =
            build { db ->
                db
                    .exec(
                        "INSERT INTO gpkg_contents (table_name, data_type, identifier, srs_id) " +
                            "VALUES ('vt', 'vector-tiles', 'vt', 3857)",
                    )
                db.exec("INSERT INTO gpkg_tile_matrix_set VALUES ('vt', 3857, ${-half}, ${-half}, $half, $half)")
                tileTable(db, "vt")
                matrix(db, "vt", 0, 1, 4096, world / 4096)
                matrix(db, "vt", 1, 2, 4096, world / 8192)
                insertTile(db, "vt", 0, 0, 0, gzipped)
                insertTile(db, "vt", 1, 1, 1, mvt)
            }
        val pyramid = gp.tilePyramid()
        assertEquals(GeoPackageTileFormat.MVT, pyramid.format)
        assertArrayEquals(mvt, pyramid.getTile(0, 0, 0))
        assertArrayEquals(mvt, pyramid.getTile(1, 1, 1))
        assertThrows(IllegalArgumentException::class.java) { GeoPackageTileProvider(pyramid) }
    }

    @Test
    fun tilesInAnotherProjection_areRefusedByName() {
        val gp =
            build { db ->
                db
                    .exec(
                        "INSERT INTO gpkg_contents (table_name, data_type, identifier, srs_id) " +
                            "VALUES ('geo', 'tiles', 'geo', 4326)",
                    )
                db.exec("INSERT INTO gpkg_tile_matrix_set VALUES ('geo', 4326, -180, -90, 180, 90)")
                tileTable(db, "geo")
            }
        val error = assertThrows(IllegalArgumentException::class.java) { gp.tilePyramid() }
        val message = error.message.orEmpty()
        assertTrue(message, message.contains("EPSG:4326") && message.contains("only Web Mercator"))
        assertThrows(IllegalArgumentException::class.java) { gp.tilePyramid("nope") }
    }

    @Test
    fun sqliteFileWithoutTheGeoPackageTables_isRefused() {
        Fixture.build(4096) { it.exec("CREATE TABLE t (a)") }.use { fixture ->
            val error = assertThrows(java.io.IOException::class.java) { GeoPackage.open(MemorySource(fixture.bytes)) }
            assertTrue(error.message!!.contains("not a GeoPackage"))
        }
    }

    /**
     * Real GeoPackages written by GDAL, when given:
     * `./gradlew test -Pgeopackage.fixture=<dir of .gpkg files>`. Every tile
     * the pyramid serves must be the blob SQLite has at that spot.
     */
    @Test
    fun realGeoPackages_matchSqliteAtEveryTile() {
        val dir = System.getProperty("geopackage.fixture").orEmpty()
        assumeTrue("set -Pgeopackage.fixture to run", dir.isNotEmpty())
        val files = File(dir).listFiles { f -> f.extension == "gpkg" }!!.sorted()
        assumeTrue(files.isNotEmpty())
        for (file in files) {
            GeoPackage.open(file.absolutePath).use { gp ->
                val pyramid =
                    runCatching { gp.tilePyramid() }.getOrElse { e ->
                        println("${file.name}: ${e.message}")
                        return@use
                    }
                Fixture(file).let { check ->
                    val table = pyramid.content.tableName
                    var served = 0
                    for (z in pyramid.zooms) {
                        val rows =
                            check
                                .query(
                                    "SELECT tile_column, tile_row, tile_data FROM \"$table\" " +
                                        "WHERE zoom_level = ?",
                                    z,
                                )
                        for (row in rows) {
                            val x = (row["tile_column"] as Long).toInt()
                            val y = (row["tile_row"] as Long).toInt()

                            @Suppress("UNCHECKED_CAST")
                            val want = (row["tile_data"] as List<Byte>).toByteArray()
                            assertArrayEquals("${file.name} $z/$x/$y", want, pyramid.getTile(z, x, y))
                            served++
                        }
                    }
                    println("${file.name}: ${pyramid.format}, zooms ${pyramid.zooms}, $served tiles match")
                    runCatching { check.check.close() }
                }
            }
        }
    }
}
