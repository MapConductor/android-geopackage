package com.mapconductor.geopackage

import com.mapconductor.geopackage.GeoPackageGeometry.GeometryCollection
import com.mapconductor.geopackage.GeoPackageGeometry.LineString
import com.mapconductor.geopackage.GeoPackageGeometry.MultiLineString
import com.mapconductor.geopackage.GeoPackageGeometry.MultiPoint
import com.mapconductor.geopackage.GeoPackageGeometry.MultiPolygon
import com.mapconductor.geopackage.GeoPackageGeometry.Point
import com.mapconductor.geopackage.GeoPackageGeometry.Polygon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.sql.Connection
import java.sql.DriverManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/**
 * GeoPackage feature tables: geometry blobs, the R-tree, reading by area,
 * and the vector tiles cut from them.
 *
 * The fixtures are written with SQLite (sqlite-jdbc), R-tree included
 * (SQLite's own rtree module, as GDAL and every other writer use it), and
 * what the reader finds is compared with what SQLite finds. The geometry
 * blobs are written here to the standard's layout, both byte orders, every
 * envelope kind.
 *
 * js-sdk-core の `GeoPackageFeatures.test.mjs`、ios-geopackage の
 * `GeoPackageFeaturesTests` と 1 対 1 で対応する。
 */
class GeoPackageFeaturesTest {
    private val radius = 6378137.0

    /** mulberry32, as the web test seeds its data: the same rows on every platform. */
    private fun seeded(seed: Int): () -> Double {
        var s = seed
        return {
            s += 0x6d2b79f5
            var t = s
            t = (t xor (t ushr 15)) * (t or 1)
            t = t xor (t + (t xor (t ushr 7)) * (t or 61))
            ((t xor (t ushr 14)).toLong() and 0xffffffffL) / 4294967296.0
        }
    }

    private fun p(
        x: Double,
        y: Double,
    ) = GeoPackagePosition(x, y)

    /** WKB for a geometry, with [extra] dimensions (Z, M) written as 0. */
    private fun wkb(
        geometry: GeoPackageGeometry,
        little: Boolean = true,
        extra: Int = 0,
        ewkb: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val order = if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN

        fun u32(v: Long) =
            out.write(
                ByteBuffer
                    .allocate(4)
                    .order(order)
                    .putInt(v.toInt())
                    .array(),
            )

        fun f64(v: Double) =
            out.write(
                ByteBuffer
                    .allocate(8)
                    .order(order)
                    .putDouble(v)
                    .array(),
            )

        fun pos(position: GeoPackagePosition) {
            f64(position.x)
            f64(position.y)
            repeat(extra) { f64(0.0) }
        }

        fun write(g: GeoPackageGeometry) {
            out.write(if (little) 1 else 0)
            var code =
                when (g) {
                    is Point -> 1L
                    is LineString -> 2L
                    is Polygon -> 3L
                    is MultiPoint -> 4L
                    is MultiLineString -> 5L
                    is MultiPolygon -> 6L
                    is GeometryCollection -> 7L
                }
            if (ewkb) {
                code = code or (if (extra >= 1) 0x80000000L else 0) or (if (extra >= 2) 0x40000000L else 0)
            } else {
                code +=
                    if (extra == 1) {
                        1000
                    } else if (extra == 2) {
                        3000
                    } else {
                        0
                    }
            }
            u32(code)
            when (g) {
                is Point -> pos(g.coordinates)
                is LineString -> {
                    u32(g.coordinates.size.toLong())
                    g.coordinates.forEach(::pos)
                }
                is Polygon -> {
                    u32(g.coordinates.size.toLong())
                    for (ring in g.coordinates) {
                        u32(ring.size.toLong())
                        ring.forEach(::pos)
                    }
                }
                is MultiPoint -> {
                    u32(g.coordinates.size.toLong())
                    g.coordinates.forEach { write(Point(it)) }
                }
                is MultiLineString -> {
                    u32(g.coordinates.size.toLong())
                    g.coordinates.forEach { write(LineString(it)) }
                }
                is MultiPolygon -> {
                    u32(g.coordinates.size.toLong())
                    g.coordinates.forEach { write(Polygon(it)) }
                }
                is GeometryCollection -> {
                    u32(g.geometries.size.toLong())
                    g.geometries.forEach(::write)
                }
            }
        }
        write(geometry)
        return out.toByteArray()
    }

    /** A GeoPackage geometry blob: header, envelope of [envelopeKind], WKB. */
    private fun gpb(
        geometry: GeoPackageGeometry?,
        srsId: Int = 4326,
        envelopeKind: Int = 1,
        littleHeader: Boolean = true,
        empty: Boolean = false,
        little: Boolean = true,
        extra: Int = 0,
        ewkb: Boolean = false,
    ): ByteArray {
        val doubles = intArrayOf(0, 4, 6, 6, 8)[envelopeKind]
        val header =
            ByteBuffer
                .allocate(8 + doubles * 8)
                .order(if (littleHeader) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        header.put(0x47).put(0x50).put(0)
        header.put(((if (littleHeader) 1 else 0) or (envelopeKind shl 1) or (if (empty) 0x10 else 0)).toByte())
        header.putInt(srsId)
        if (envelopeKind > 0 && geometry != null) {
            val e = geometry.envelope()!!
            doubleArrayOf(e.minX, e.maxX, e.minY, e.maxY, 0.0, 0.0, 0.0, 0.0).take(doubles).forEach {
                header
                    .putDouble(it)
            }
        }
        val body =
            wkb(if (empty) Point(p(Double.NaN, Double.NaN)) else geometry!!, little, extra, ewkb)
        return header.array() + body
    }

    private val schema =
        listOf(
            """CREATE TABLE gpkg_spatial_ref_sys (srs_name TEXT NOT NULL, srs_id INTEGER NOT NULL PRIMARY KEY,
              organization TEXT NOT NULL, organization_coordsys_id INTEGER NOT NULL, definition TEXT NOT NULL, description TEXT)""",
            """INSERT INTO gpkg_spatial_ref_sys VALUES
              ('WGS 84 / Pseudo-Mercator', 3857, 'EPSG', 3857, 'PROJCS["WGS 84 / Pseudo-Mercator"]', NULL),
              ('WGS 84 geodetic', 4326, 'EPSG', 4326, 'GEOGCS["WGS 84"]', NULL),
              ('JGD2011 / Japan Plane Rectangular CS IX', 6677, 'EPSG', 6677, 'PROJCS["JGD2011 / Japan Plane Rectangular CS IX"]', NULL),
              ('Undefined geographic SRS', 0, 'NONE', 0, 'undefined', NULL)""",
            """CREATE TABLE gpkg_contents (table_name TEXT NOT NULL PRIMARY KEY, data_type TEXT NOT NULL,
              identifier TEXT UNIQUE, description TEXT DEFAULT '', last_change DATETIME NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),
              min_x DOUBLE, min_y DOUBLE, max_x DOUBLE, max_y DOUBLE, srs_id INTEGER)""",
            """CREATE TABLE gpkg_geometry_columns (table_name TEXT NOT NULL, column_name TEXT NOT NULL,
              geometry_type_name TEXT NOT NULL, srs_id INTEGER NOT NULL, z TINYINT NOT NULL, m TINYINT NOT NULL,
              CONSTRAINT pk_geom_cols PRIMARY KEY (table_name, column_name))""",
        )

    private class Row(
        val geometry: GeoPackageGeometry?,
        val blob: ByteArray?,
        val name: String? = null,
        val score: Double? = null,
        val n: Long? = null,
        val big: Long? = null,
        val flag: Long? = null,
        val raw: ByteArray? = null,
    )

    /**
     * A feature table as GDAL writes one: `fid`, a geometry column, attributes,
     * and (with [index]) the R-tree with the triggers' contents written directly.
     */
    private fun featureTable(
        db: Connection,
        name: String,
        rows: List<Row>,
        srsId: Int = 4326,
        column: String = "geom",
        type: String = "GEOMETRY",
        index: Boolean = true,
        bounds: List<Double>? = null,
    ) {
        db.exec(
            """CREATE TABLE "$name" (fid INTEGER PRIMARY KEY AUTOINCREMENT, "$column" BLOB, name TEXT,
              score REAL, n INTEGER, big INTEGER, flag BOOLEAN, raw BLOB)""",
        )
        db
            .prepareStatement(
                """INSERT INTO "$name" ("$column", name, score, n, big, flag, raw) VALUES (?, ?, ?, ?, ?, ?, ?)""",
            ).use { s ->
                for (row in rows) {
                    s.setObject(1, row.blob)
                    s.setObject(2, row.name)
                    s.setObject(3, row.score)
                    s.setObject(4, row.n)
                    s.setObject(5, row.big)
                    s.setObject(6, row.flag)
                    s.setObject(7, row.raw)
                    s.executeUpdate()
                }
            }
        db
            .prepareStatement(
                "INSERT INTO gpkg_contents (table_name, data_type, identifier, min_x, min_y, max_x, max_y, srs_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { s ->
                s.setString(1, name)
                s.setString(2, "features")
                s.setString(3, name)
                for (i in 0 until 4) s.setObject(4 + i, bounds?.get(i))
                s.setInt(8, srsId)
                s.executeUpdate()
            }
        db.exec("INSERT INTO gpkg_geometry_columns VALUES ('$name', '$column', '$type', $srsId, 0, 0)")
        if (!index) return
        db.exec("""CREATE VIRTUAL TABLE "rtree_${name}_$column" USING rtree(id, minx, maxx, miny, maxy)""")
        db.prepareStatement("""INSERT INTO "rtree_${name}_$column" VALUES (?, ?, ?, ?, ?)""").use { s ->
            rows.forEachIndexed { i, row ->
                val e = row.geometry?.envelope() ?: return@forEachIndexed
                s.setLong(1, i + 1L)
                s.setDouble(2, e.minX)
                s.setDouble(3, e.maxX)
                s.setDouble(4, e.minY)
                s.setDouble(5, e.maxY)
                s.executeUpdate()
            }
        }
    }

    private fun build(
        pageSize: Int = 4096,
        fill: (Connection) -> Unit,
    ): Fixture =
        Fixture.build(pageSize) { db ->
            db.exec("PRAGMA application_id = 1196444487")
            schema.forEach { db.exec(it) }
            // One transaction: row by row, every insert would be a sync to disk.
            db.autoCommit = false
            fill(db)
            db.commit()
        }

    private fun Fixture.open(): GeoPackage = GeoPackage.open(MemorySource(bytes))

    @Test
    fun everyGeometryTypeBothByteOrdersZAndMEveryEnvelopeKind() {
        val geometries =
            listOf(
                Point(p(139.7, 35.6)),
                LineString(listOf(p(0.0, 0.0), p(1.0, 1.0), p(2.0, 0.0))),
                Polygon(
                    listOf(
                        listOf(p(0.0, 0.0), p(4.0, 0.0), p(4.0, 4.0), p(0.0, 4.0), p(0.0, 0.0)),
                        listOf(p(1.0, 1.0), p(1.0, 2.0), p(2.0, 2.0), p(1.0, 1.0)),
                    ),
                ),
                MultiPoint(listOf(p(1.0, 2.0), p(3.0, 4.0))),
                MultiLineString(
                    listOf(listOf(p(0.0, 0.0), p(1.0, 1.0)), listOf(p(2.0, 2.0), p(3.0, 3.0), p(4.0, 2.0))),
                ),
                MultiPolygon(
                    listOf(
                        listOf(listOf(p(0.0, 0.0), p(1.0, 0.0), p(1.0, 1.0), p(0.0, 0.0))),
                        listOf(listOf(p(5.0, 5.0), p(6.0, 5.0), p(6.0, 6.0), p(5.0, 5.0))),
                    ),
                ),
                GeometryCollection(listOf(Point(p(9.0, 9.0)), LineString(listOf(p(0.0, 0.0), p(-1.0, -1.0))))),
            )
        for (geometry in geometries) {
            for (little in listOf(true, false)) {
                for (extra in 0..2) {
                    for (ewkb in listOf(false, true)) {
                        for (envelopeKind in 0..4) {
                            val blob =
                                gpb(
                                    geometry,
                                    srsId = 3857,
                                    envelopeKind = envelopeKind,
                                    littleHeader = !little,
                                    little = little,
                                    extra = extra,
                                    ewkb = ewkb,
                                )
                            val decoded = GeoPackageGeometry.decode(blob)
                            assertEquals("$geometry $little $extra $ewkb $envelopeKind", geometry, decoded.geometry)
                            assertEquals(3857, decoded.srsId)
                            assertEquals(geometry.envelope(), decoded.envelope)
                        }
                    }
                }
            }
        }
        assertNull(GeoPackageGeometry.decode(gpb(null, empty = true, envelopeKind = 0)).geometry)
        // A curve, and something that is not a GeoPackage geometry at all.
        val curve = gpb(Point(p(0.0, 0.0)), envelopeKind = 0)
        ByteBuffer.wrap(curve).order(ByteOrder.LITTLE_ENDIAN).putInt(9, 8)
        assertTrue(
            assertThrows(IllegalArgumentException::class.java) { GeoPackageGeometry.decode(curve) }
                .message!!
                .contains("curve"),
        )
        assertTrue(
            assertThrows(IllegalArgumentException::class.java) {
                GeoPackageGeometry.decode(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9))
            }.message!!.contains("GP header"),
        )
    }

    @Test
    fun theRTreeFindsExactlyWhatSqliteFindsThroughADeepTree() {
        val next = seeded(11)
        val rows = ArrayList<Row>()
        for (i in 0 until 4000) {
            val x = next() * 2 - 1
            val y = next() * 2 - 1
            val w = next() * 0.05
            val geometry =
                if (next() < 0.5) Point(p(x, y)) else LineString(listOf(p(x, y), p(x + w, y + w * next())))
            rows.add(Row(geometry, gpb(geometry), name = "f$i"))
        }
        // 1 KiB pages: a node holds about 40 boxes, so the tree is three levels deep.
        build(1024) { featureTable(it, "things", rows) }.use { fixture ->
            val table = fixture.open().featureTable("things")
            val index = table.spatialIndex
            assertNotNull(index)
            index!!
            assertTrue("depth ${index.depth}", index.depth >= 2)
            // The guess from the root is good to an order of magnitude.
            assertTrue("${table.estimatedCount}", table.estimatedCount!! in 401..39999)
            repeat(200) {
                val minX = next() * 2 - 1
                val minY = next() * 2 - 1
                val size = next() * next() * 0.5
                val box = GeoPackageEnvelope(minX, minX + size, minY, minY + size)
                val got = index.search(box).sorted()
                val want =
                    fixture
                        .query(
                            "SELECT id FROM rtree_things_geom WHERE maxx >= ? AND minx <= ? AND maxy >= ? AND miny <= ? ORDER BY id",
                            box.minX,
                            box.maxX,
                            box.minY,
                            box.maxY,
                        ).map { it["id"] as Long }
                assertEquals(box.toString(), want, got)
            }
        }
    }

    @Test
    fun featuresByAreaWithAndWithoutAnIndexWebMercatorInDegreesAttributes() {
        val next = seeded(5)
        val rows4326 = ArrayList<Row>()
        val rows3857 = ArrayList<Row>()
        val big = 1L shl 60
        for (i in 0 until 600) {
            val lon = 139 + next()
            val lat = 35 + next()
            val geometry = Point(p(lon, lat))
            val score = next()

            fun row(
                g: GeoPackageGeometry,
                blob: ByteArray,
            ) = Row(g, blob, "n$i", score, -i.toLong(), big + i, (i % 2).toLong(), byteArrayOf(1))
            rows4326.add(row(geometry, gpb(geometry)))
            val mercator = Point(p(lon * PI * radius / 180, radius * ln(tan(PI / 4 + lat * PI / 360))))
            rows3857.add(row(mercator, gpb(mercator, srsId = 3857)))
        }
        build { db ->
            featureTable(db, "indexed", rows4326, type = "POINT", bounds = listOf(139.0, 35.0, 140.0, 36.0))
            featureTable(db, "plain", rows4326, index = false)
            featureTable(db, "mercator", rows3857, srsId = 3857)
            featureTable(db, "grid", emptyList(), srsId = 6677)
            featureTable(db, "undefined", rows4326.take(3), srsId = 0, index = false)
        }.use { fixture ->
            val gp = fixture.open()
            assertEquals(
                listOf("indexed", "plain", "mercator", "grid", "undefined"),
                gp.featureTables().map {
                    it.tableName
                },
            )
            val indexed = gp.featureTable("INDEXED")
            val plain = gp.featureTable("plain")
            val mercator = gp.featureTable("mercator")
            assertNull(plain.spatialIndex)
            assertEquals(GeoPackageLonLatBounds(139.0, 35.0, 140.0, 36.0), indexed.bounds)
            assertEquals(listOf("name", "score", "n", "big", "flag", "raw"), indexed.attributeColumns.map { it.name })
            assertTrue(
                assertThrows(IllegalArgumentException::class.java) { gp.featureTable("grid") }
                    .message!!
                    .contains("Plane Rectangular CS IX (EPSG:6677)"),
            )
            assertEquals(3, gp.featureTable("undefined").features().size)

            repeat(40) {
                val west = 139 + next() * 0.9
                val south = 35 + next() * 0.9
                val area = GeoPackageLonLatBounds(west, south, west + next() * 0.2, south + next() * 0.2)
                val want =
                    rows4326
                        .mapIndexed { k, row -> (k + 1L) to (row.geometry as Point).coordinates }
                        .filter { (_, c) ->
                            c.x >= area.west &&
                                c.x <= area.east &&
                                c.y >= area.south &&
                                c.y <= area.north
                        }.map { it.first }
                assertEquals(want, indexed.features(area).map { it.id })
                assertEquals(want, plain.features(area).map { it.id })
                val fromMercator = mercator.features(area)
                // Rounding at the box's edge may move a point across it; nothing else may differ.
                assertTrue("${fromMercator.size} vs ${want.size}", abs(fromMercator.size - want.size) <= 1)
                for (feature in fromMercator) {
                    val c = (rows4326[(feature.id - 1).toInt()].geometry as Point).coordinates
                    val got = (feature.geometry as Point).coordinates
                    assertTrue(abs(got.x - c.x) < 1e-9)
                    assertTrue(abs(got.y - c.y) < 1e-9)
                }
            }
            val first = indexed.features(GeoPackageLonLatBounds(139.0, 35.0, 140.0, 36.0)).first()
            assertEquals(
                mapOf(
                    "name" to "n0",
                    "score" to rows4326[0].score,
                    "n" to 0L,
                    "big" to BigInteger.TWO.pow(60).toString(),
                    "flag" to false,
                ),
                first.properties,
            )
        }
    }

    /** A small MVT reader, enough to check what was written: layers, features, decoded commands. */
    private class MvtLayer(
        val name: String,
        val version: Long,
        val extent: Long,
        val features: List<MvtFeature>,
    )

    private class MvtFeature(
        val id: Long?,
        val type: Long,
        val properties: Map<String, Any?>,
        val rings: List<List<Pair<Long, Long>>>,
    )

    private fun readMvt(bytes: ByteArray): Map<String, MvtLayer> {
        class Buf(
            val bytes: ByteArray,
            var at: Int = 0,
        )

        fun varint(buf: Buf): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = buf.bytes[buf.at++].toLong() and 0xff
                result = result or ((b and 0x7f) shl shift)
                if (b < 0x80) return result
                shift += 7
            }
        }

        fun fields(bytes: ByteArray): List<Pair<Int, Any>> {
            val buf = Buf(bytes)
            val out = ArrayList<Pair<Int, Any>>()
            while (buf.at < bytes.size) {
                val key = varint(buf)
                val field = (key / 8).toInt()
                when ((key % 8).toInt()) {
                    0 -> out.add(field to varint(buf))
                    1 -> {
                        out.add(field to ByteBuffer.wrap(bytes, buf.at, 8).order(ByteOrder.LITTLE_ENDIAN).getDouble())
                        buf.at += 8
                    }
                    2 -> {
                        val n = varint(buf).toInt()
                        out.add(field to bytes.copyOfRange(buf.at, buf.at + n))
                        buf.at += n
                    }
                    else -> error("wire ${key % 8}")
                }
            }
            return out
        }

        fun packed(bytes: ByteArray): List<Long> {
            val buf = Buf(bytes)
            val out = ArrayList<Long>()
            while (buf.at < bytes.size) out.add(varint(buf))
            return out
        }

        fun unzig(n: Long): Long = if (n % 2 == 0L) n / 2 else -(n + 1) / 2

        val layers = LinkedHashMap<String, MvtLayer>()
        for ((field, value) in fields(bytes)) {
            if (field != 3) continue
            var name = ""
            var version = 0L
            var extent = 4096L
            val keys = ArrayList<String>()
            val values = ArrayList<Any?>()
            val rawFeatures = ArrayList<ByteArray>()
            for ((f, v) in fields(value as ByteArray)) {
                when (f) {
                    1 -> name = String(v as ByteArray)
                    2 -> rawFeatures.add(v as ByteArray)
                    3 -> keys.add(String(v as ByteArray))
                    4 -> {
                        val (vf, vv) = fields(v as ByteArray).single()
                        values.add(
                            when (vf) {
                                1 -> String(vv as ByteArray)
                                6 -> unzig(vv as Long)
                                7 -> vv == 1L
                                else -> vv
                            },
                        )
                    }
                    5 -> extent = v as Long
                    15 -> version = v as Long
                }
            }
            val features =
                rawFeatures.map { raw ->
                    var id: Long? = null
                    var type = 0L
                    var tags = emptyList<Long>()
                    var commands = emptyList<Long>()
                    for ((f, v) in fields(raw)) {
                        when (f) {
                            1 -> id = v as Long
                            2 -> tags = packed(v as ByteArray)
                            3 -> type = v as Long
                            4 -> commands = packed(v as ByteArray)
                        }
                    }
                    val properties = LinkedHashMap<String, Any?>()
                    for (i in tags.indices step 2) properties[keys[tags[i].toInt()]] = values[tags[i + 1].toInt()]
                    val rings = ArrayList<MutableList<Pair<Long, Long>>>()
                    var x = 0L
                    var y = 0L
                    var i = 0
                    while (i < commands.size) {
                        val command = (commands[i] and 7).toInt()
                        val count = (commands[i] shr 3).toInt()
                        i++
                        if (command == 7) continue
                        repeat(count) {
                            x += unzig(commands[i++])
                            y += unzig(commands[i++])
                            if (command == 1) rings.add(ArrayList())
                            rings.last().add(x to y)
                        }
                    }
                    MvtFeature(id, type, properties, rings)
                }
            layers[name] = MvtLayer(name, version, extent, features)
        }
        return layers
    }

    private fun ringArea(ring: List<Pair<Long, Long>>): Double {
        var sum = 0.0
        for (i in ring.indices) {
            val (x1, y1) = ring[i]
            val (x2, y2) = ring[(i + 1) % ring.size]
            sum += x1.toDouble() * y2 - x2.toDouble() * y1
        }
        return sum / 2
    }

    @Test
    fun vectorTilesClippedWoundSimplifiedOneLayerPerTableOnlyTheLayersAskedFor() {
        // One z10 tile around Tokyo, and geometry made to cross its edges.
        val z = 10
        val x = 909
        val y = 403

        fun lon(u: Double) = u / 2.0.pow(z) * 360 - 180

        fun lat(v: Double) = atan(sinh(PI * (1 - 2 * v / 2.0.pow(z)))) * 180 / PI

        fun at(
            fx: Double,
            fy: Double,
        ) = p(lon(x + fx), lat(y + fy))

        // The two windings: the tiler has to make shells positive and holes
        // negative in tile units whichever way the file wound them.
        fun square(
            a: Double,
            b: Double,
        ) = listOf(at(a, a), at(a, b), at(b, b), at(b, a), at(a, a))

        fun otherWay(
            a: Double,
            b: Double,
        ) = listOf(at(a, a), at(b, a), at(b, b), at(a, b), at(a, a))
        val lines =
            listOf(
                LineString(listOf(at(-0.5, 0.5), at(1.5, 0.5))),
                // In and out of the tile twice.
                LineString(
                    listOf(at(0.5, -0.5), at(0.5, 0.5), at(0.5, 1.5), at(0.6, 1.5), at(0.6, 0.5), at(0.6, -0.5)),
                ),
                // Nowhere near.
                LineString(listOf(at(3.0, 3.0), at(4.0, 4.0))),
                // A dense line that simplifies to its ends.
                LineString(List(200) { i -> at(0.1 + i * 0.004, 0.25) }),
            )
        val polygons =
            listOf(
                // Bigger than the tile, with a hole wound the same way as its shell.
                Polygon(listOf(square(-1.0, 2.0), square(0.25, 0.75))),
                // Wound the other way.
                Polygon(listOf(otherWay(0.1, 0.2))),
                // Collapses to nothing at this zoom.
                Polygon(listOf(listOf(at(0.5, 0.5), at(0.50001, 0.5), at(0.50001, 0.50001), at(0.5, 0.5)))),
            )
        val points =
            listOf(
                Point(at(0.5, 0.5)),
                Point(at(1.01, 0.5)), // in the buffer
                Point(at(1.5, 0.5)), // out
                MultiPoint(listOf(at(0.2, 0.2), at(5.0, 5.0))),
            )

        fun rowsOf(gs: List<GeoPackageGeometry>) =
            gs.mapIndexed { i, g -> Row(g, gpb(g), name = "g$i", n = i.toLong(), flag = 1, score = 0.5) }
        build { db ->
            featureTable(db, "lines", rowsOf(lines))
            featureTable(db, "polygons", rowsOf(polygons))
            featureTable(db, "points", rowsOf(points))
            featureTable(db, "grid", emptyList(), srsId = 6677)
        }.use { fixture ->
            val tiles = GeoPackageVectorTiles.open(fixture.open())
            assertEquals(listOf("lines", "polygons", "points"), tiles.layerNames)
            assertEquals(listOf("grid"), tiles.skipped.map { it.tableName })
            assertEquals(0, tiles.minZoom)
            val layers = readMvt(tiles.getTile(z, x, y))
            assertEquals(listOf("lines", "points", "polygons"), layers.keys.sorted())
            for (layer in layers.values) {
                assertEquals(2L, layer.version)
                assertEquals(4096L, layer.extent)
            }

            val lineFeatures = layers.getValue("lines").features
            assertEquals(listOf(1L, 2L, 4L), lineFeatures.map { it.id })
            assertEquals(listOf(listOf(-256L to 2048L, 4352L to 2048L)), lineFeatures[0].rings)
            // Straight, so simplified to its ends.
            assertEquals(
                listOf(listOf(2048L to -256L, 2048L to 4352L), listOf(2458L to 4352L, 2458L to -256L)),
                lineFeatures[1].rings,
            )
            assertEquals(listOf(listOf(410L to 1024L, 3670L to 1024L)), lineFeatures[2].rings)
            assertEquals(mapOf("name" to "g0", "score" to 0.5, "n" to 0L, "flag" to true), lineFeatures[0].properties)

            val polygonFeatures = layers.getValue("polygons").features
            assertEquals(2, polygonFeatures.size)
            val (bigPolygon, small) = polygonFeatures
            assertEquals(3L, bigPolygon.type)
            // The shell cut to the buffer, positive; the hole negative.
            assertEquals((4096.0 + 512).pow(2), ringArea(bigPolygon.rings[0]), 0.0)
            assertEquals(-(2048.0.pow(2)), ringArea(bigPolygon.rings[1]), 0.0)
            assertTrue(ringArea(small.rings[0]) > 0)

            assertEquals(
                listOf(
                    1L to listOf(listOf(2048L to 2048L)),
                    2L to listOf(listOf(4137L to 2048L)),
                    4L to listOf(listOf(819L to 819L)),
                ),
                layers.getValue("points").features.map { it.id to it.rings },
            )

            // Only the layers asked for; a tile with nothing is empty.
            assertEquals(listOf("points"), readMvt(tiles.getTile(z, x, y, listOf("POINTS"))).keys.toList())
            assertEquals(0, tiles.getTile(z, x + 10, y).size)
        }
    }

    @Test
    fun aDenseTableIsLeftOutOfZoomsWhereATileWouldNeedTooManyOfItsRows() {
        val next = seeded(3)
        val rows =
            List(20000) {
                val geometry = Point(p(139 + next() * 0.01, 35 + next() * 0.01))
                Row(geometry, gpb(geometry))
            }
        build { db ->
            featureTable(db, "dense", rows, bounds = listOf(139.0, 35.0, 139.01, 35.01))
            db
                .exec(
                    "CREATE TABLE gpkg_ogr_contents (table_name TEXT NOT NULL PRIMARY KEY, feature_count INTEGER DEFAULT NULL)",
                )
            db.exec("INSERT INTO gpkg_ogr_contents VALUES ('dense', 20000)")
        }.use { fixture ->
            val tiles = GeoPackageVectorTiles.open(fixture.open())
            assertEquals(20000L, tiles.tables[0].estimatedCount)
            // 0.01° is about a z15 tile: 20000 points fit 16384 a tile once they span two.
            val min = tiles.minZoomOf("dense")!!
            assertTrue("$min", min in 14..16)

            fun tileOf(zoom: Int): IntArray {
                val r = 35.005 * PI / 180
                return intArrayOf(
                    zoom,
                    floor((139.005 + 180) / 360 * 2.0.pow(zoom)).toInt(),
                    floor((1 - ln(tan(r) + 1 / cos(r)) / PI) / 2 * 2.0.pow(zoom)).toInt(),
                )
            }
            val below = tileOf(min - 1)
            val at = tileOf(min)
            assertEquals(0, tiles.getTile(below[0], below[1], below[2]).size)
            assertTrue(tiles.getTile(at[0], at[1], at[2]).isNotEmpty())
        }
    }

    @Test
    fun aFailedReadIsThrownNotTakenForAnEmptyTile() {
        // Android only: the web reader has the same rule, tested in TileServerSemantics.
        val geometry = Point(p(139.7671, 35.6812))
        // Rows elsewhere first, with bulk, so the one the tile needs is on a
        // page nothing before the tile has read.
        val far = Point(p(0.0, 0.0))
        val filler = List(50) { Row(far, gpb(far), raw = ByteArray(2048)) }
        build { featureTable(it, "spots", filler + Row(geometry, gpb(geometry))) }.use { fixture ->
            val source = MemorySource(fixture.bytes)
            val tiles = GeoPackageVectorTiles.open(GeoPackage.open(source, readAheadBytes = 1024, cacheBytes = 0))
            source.failing = true
            assertThrows(java.io.IOException::class.java) { tiles.getTile(16, 58211, 25806) }
            source.failing = false
            assertTrue(tiles.getTile(16, 58211, 25806).isNotEmpty())
        }
    }

    @Test
    fun aClickWhatItHitsOnScreenAndTheFeaturesAtAPoint() {
        // Zoom 16 near Tokyo: 1 px is about 0.0000215 degrees of longitude.
        val z = 16.0
        val px = 360 / (256 * 2.0.pow(z))

        fun square(
            x: Double,
            y: Double,
            d: Double,
        ) = listOf(p(x - d, y - d), p(x + d, y - d), p(x + d, y + d), p(x - d, y + d), p(x - d, y - d))
        val polygon = Polygon(listOf(square(139.7, 35.68, 0.001), square(139.7, 35.68, 0.0003)))
        val line = LineString(listOf(p(139.71, 35.68), p(139.712, 35.68)))
        val point = Point(p(139.72, 35.68))
        // Inside the polygon, not in its hole; near the outline counts, from outside too.
        assertTrue(geoPackageGeometryHit(polygon, 139.7006, 35.68, z, 8.0))
        assertFalse(geoPackageGeometryHit(polygon, 139.7, 35.68, z, 8.0))
        assertTrue(geoPackageGeometryHit(polygon, 139.701 + 5 * px, 35.68, z, 8.0))
        assertFalse(geoPackageGeometryHit(polygon, 139.701 + 12 * px, 35.68, z, 8.0))
        // Lines and points: within the tolerance, in screen pixels.
        assertTrue(geoPackageGeometryHit(line, 139.711, 35.68 + 6 * px * 0.81, z, 8.0))
        assertFalse(geoPackageGeometryHit(line, 139.711, 35.68 + 12 * px, z, 8.0))
        assertTrue(geoPackageGeometryHit(point, 139.72 + 7 * px, 35.68, z, 8.0))
        assertFalse(geoPackageGeometryHit(point, 139.72 + 9 * px, 35.68, z, 8.0))
        // The same distance in degrees is further on screen at a higher zoom.
        assertFalse(geoPackageGeometryHit(point, 139.72 + 7 * px, 35.68, z + 1, 8.0))
        assertTrue(geoPackageGeometryHit(GeometryCollection(listOf(line, point)), 139.72, 35.68, z, 8.0))
        val box = geoPackageClickBox(139.72, 35.68, z, 8.0)
        assertTrue(abs(box.east - box.west - 16 * px) < 1e-12 && box.north > 35.68 && box.south < 35.68)

        val rows =
            listOf(polygon, line, point, Point(p(139.72 + 3 * px, 35.68)))
                .mapIndexed { i, geometry -> Row(geometry, gpb(geometry), name = "f${i + 1}") }
        build { db ->
            featureTable(db, "indexed", rows)
            featureTable(db, "plain", rows, index = false)
        }.use { fixture ->
            val gp = fixture.open()
            for (name in listOf("indexed", "plain")) {
                val table = gp.featureTable(name)
                assertEquals(listOf("f1"), table.featuresAt(139.7006, 35.68, z, 8.0).map { it.properties["name"] })
                assertEquals(emptyList<Long>(), table.featuresAt(139.7, 35.68, z, 8.0).map { it.id })
                // Two points close together: both, in row order (the last is drawn on top).
                assertEquals(listOf(3L, 4L), table.featuresAt(139.72 + px, 35.68, z, 8.0).map { it.id })
                assertEquals(listOf(2L), table.featuresAt(139.711, 35.68, z, 8.0).map { it.id })
            }
        }
    }

    /** Real GeoPackages, when given: ./gradlew test -Pgeopackage.fixture=<dir> */
    @Test
    fun realGeoPackagesEveryRTreeSearchAgreesWithSqlite() {
        val dir = System.getProperty("geopackage.fixture").orEmpty()
        assumeTrue(dir.isNotEmpty())
        val files = File(dir).listFiles { f -> f.name.endsWith(".gpkg") }.orEmpty()
        for (file in files) {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}?open_mode=1").use { db ->
                val gp = GeoPackage.open(file.path)
                for (content in gp.featureTables()) {
                    val table = runCatching { gp.featureTable(content.tableName) }.getOrNull() ?: continue
                    val index = table.spatialIndex ?: continue
                    val name = "rtree_${content.tableName}_${table.geometryColumn.columnName}"
                    val extent =
                        db.createStatement().use { s ->
                            val sql = """SELECT min(minx), max(maxx), min(miny), max(maxy) FROM "$name""""
                            s.executeQuery(sql).use { rs ->
                                rs.next()
                                DoubleArray(4) { rs.getDouble(it + 1) }
                            }
                        }
                    val next = seeded(content.tableName.length)
                    repeat(50) {
                        val minX = extent[0] + (extent[1] - extent[0]) * next()
                        val minY = extent[2] + (extent[3] - extent[2]) * next()
                        val box =
                            GeoPackageEnvelope(
                                minX,
                                minX + (extent[1] - extent[0]) * next() * 0.2,
                                minY,
                                minY + (extent[3] - extent[2]) * next() * 0.2,
                            )
                        val want =
                            db
                                .prepareStatement(
                                    """SELECT id FROM "$name" WHERE maxx >= ? AND minx <= ? AND maxy >= ? AND miny <= ? ORDER BY id""",
                                ).use { s ->
                                    s.setDouble(1, box.minX)
                                    s.setDouble(2, box.maxX)
                                    s.setDouble(3, box.minY)
                                    s.setDouble(4, box.maxY)
                                    s.executeQuery().use { rs ->
                                        generateSequence { if (rs.next()) rs.getLong(1) else null }.toList()
                                    }
                                }
                        assertEquals("${file.name} ${content.tableName}", want, index.search(box).sorted())
                    }
                    assertTrue("${file.name} ${content.tableName}", table.features(table.bounds).isNotEmpty())
                }
                gp.close()
            }
        }
    }
}
