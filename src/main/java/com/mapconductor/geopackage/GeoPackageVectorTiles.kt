package com.mapconductor.geopackage

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** A feature table that could not be opened, and why. */
data class GeoPackageSkippedTable(
    val tableName: String,
    val reason: String,
)

/**
 * Feature tables cut into Mapbox Vector Tiles as the map asks for them: one
 * MVT layer per table, named after it, with the table's columns as
 * attributes and the rowid as the feature id.
 *
 * Nothing is prepared ahead: a tile is a search of each table's spatial index
 * for the tile's area, the rows found, and the geometry projected, clipped and
 * simplified into the tile. So a remote file of any size costs only the rows
 * a tile needs -- and a table dense enough to need too many rows in one
 * tile is left out of the shallow zooms ([minZoom]).
 *
 * Reads block: call it off the main thread. js-sdk-core's and
 * ios-geopackage's `GeoPackageVectorTiles` are the same class, and write the
 * same bytes for the same file.
 */
class GeoPackageVectorTiles private constructor(
    /** The tables served, a layer each. */
    val tables: List<GeoPackageFeatureTable>,
    /** Tables asked for (or found) that cannot be shown. */
    val skipped: List<GeoPackageSkippedTable>,
    /** Per table, the shallowest zoom it is put in tiles at. */
    private val minZooms: Map<String, Int>,
) {
    /** The layer names: the tables' names. */
    val layerNames: List<String> get() = tables.map { it.tableName }

    /** The shallowest zoom any table is in tiles at. */
    val minZoom: Int get() = if (tables.isEmpty()) 0 else minZooms.values.min()

    /** The deepest zoom tiles are made for; deeper, a map magnifies these. */
    val maxZoom: Int get() = DEFAULT_MAX_ZOOM

    /** The shallowest zoom [table] is put in tiles at, or null when it is not served. */
    fun minZoomOf(table: String): Int? =
        tables.find { it.tableName.equals(table, ignoreCase = true) }?.let { minZooms[it.tableName] }

    /** What the tables cover, in degrees; null when any table does not say. */
    val bounds: GeoPackageLonLatBounds?
        get() {
            if (tables.isEmpty() || tables.any { it.bounds == null }) return null
            return GeoPackageLonLatBounds(
                west = tables.minOf { it.bounds!!.west },
                south = tables.minOf { it.bounds!!.south },
                east = tables.maxOf { it.bounds!!.east },
                north = tables.maxOf { it.bounds!!.north },
            )
        }

    /**
     * The tile [z]/[x]/[y] (XYZ, y down) as MVT; empty -- zero bytes, which
     * every reader takes as a tile with nothing in it -- when no feature is
     * there.
     *
     * @param layers only these tables, when given: what a style draws, so
     *   tables it does not draw are not read
     * @throws java.io.IOException when it cannot be read now -- the network,
     *   not the file
     */
    @JvmOverloads
    fun getTile(
        z: Int,
        x: Int,
        y: Int,
        layers: List<String>? = null,
    ): ByteArray {
        val wanted = layers?.map { it.lowercase() }
        val chosen =
            tables.filter { table ->
                (wanted == null || table.tableName.lowercase() in wanted) && z >= (minZooms[table.tableName] ?: 0)
            }
        if (chosen.isEmpty()) return ByteArray(0)
        val transform = TileTransform(z, x, y)
        val area = transform.area()
        val encoded =
            chosen.map { table ->
                val features = ArrayList<MvtEncoder.Feature>()
                for (feature in table.features(area)) cutFeature(feature, transform, features)
                MvtEncoder.Layer(table.tableName, TILE_EXTENT, features)
            }
        return MvtEncoder.encode(encoded)
    }

    companion object {
        /** Tile units per tile edge. */
        const val TILE_EXTENT = 4096

        /** How far past its edges a tile carries geometry, in tile units, so strokes and labels meet across the seam. */
        private const val BUFFER = 256

        /**
         * How far a simplified line may stray, in tile units: half a pixel of a
         * 512-pixel tile, a quarter on a 2x screen.
         */
        private const val TOLERANCE = 4.0

        /** About how many features one tile is allowed to need at the shallowest zoom. */
        private const val FEATURES_PER_TILE = 16384

        /** The deepest zoom tiles are made for; deeper, the map magnifies these. */
        private const val DEFAULT_MAX_ZOOM = 18

        private const val LOW = -BUFFER.toDouble()
        private const val HIGH = (TILE_EXTENT + BUFFER).toDouble()

        /**
         * Opens the feature tables [tables] of [geoPackage] -- every one the
         * map can show when null. A table that cannot be shown is in
         * [skipped], with the reason.
         */
        @JvmStatic
        @JvmOverloads
        fun open(
            geoPackage: GeoPackage,
            tables: List<String>? = null,
        ): GeoPackageVectorTiles {
            val names = tables ?: geoPackage.featureTables().map { it.tableName }
            val opened = ArrayList<GeoPackageFeatureTable>()
            val skipped = ArrayList<GeoPackageSkippedTable>()
            val minZooms = HashMap<String, Int>()
            for (name in names) {
                try {
                    val table = geoPackage.featureTable(name)
                    opened.add(table)
                    minZooms[table.tableName] = shallowestZoom(table)
                } catch (e: java.io.IOException) {
                    throw e
                } catch (e: Exception) {
                    skipped.add(GeoPackageSkippedTable(name, e.message ?: e.toString()))
                }
            }
            return GeoPackageVectorTiles(opened, skipped, minZooms)
        }

        /**
         * The shallowest zoom at which [table] needs no more than about
         * [FEATURES_PER_TILE] features in a tile, its features taken as spread
         * evenly over its bounds. A table without an index is read whole
         * anyway, so it is in every zoom.
         */
        private fun shallowestZoom(table: GeoPackageFeatureTable): Int {
            val count = table.estimatedCount
            if (table.spatialIndex == null || count == null || count <= FEATURES_PER_TILE) return 0
            val bounds =
                table.bounds ?: GeoPackageLonLatBounds(
                    -180.0,
                    -GeoPackageFeatureTable.MAX_LATITUDE,
                    180.0,
                    GeoPackageFeatureTable.MAX_LATITUDE,
                )
            for (z in 0 until DEFAULT_MAX_ZOOM) {
                val n = Math.pow(2.0, z.toDouble())
                // Tiles the bounds span, at least one each way.
                val across = max(1.0, ceil((bounds.east - bounds.west) / 360 * n))
                val down = max(1.0, ceil(abs(mercatorY(bounds.south) - mercatorY(bounds.north)) * n))
                if (count / (across * down) <= FEATURES_PER_TILE) return z
            }
            return DEFAULT_MAX_ZOOM
        }

        /** Latitude to the Mercator y of the unit square, 0 at the top. */
        private fun mercatorY(latitude: Double): Double {
            val clamped = max(-GeoPackageFeatureTable.MAX_LATITUDE, min(GeoPackageFeatureTable.MAX_LATITUDE, latitude))
            val r = clamped * Math.PI / 180
            // StrictMath: the same results as the browser's, so the same tile bytes.
            return (1 - StrictMath.log(StrictMath.tan(r) + 1 / StrictMath.cos(r)) / Math.PI) / 2
        }

        /** Degrees to the units of one tile, and the tile's area back in degrees. */
        private class TileTransform(
            z: Int,
            private val x: Int,
            private val y: Int,
        ) {
            private val scale = Math.pow(2.0, z.toDouble())

            fun project(position: GeoPackagePosition): DoubleArray =
                doubleArrayOf(
                    ((position.x + 180) / 360 * scale - x) * TILE_EXTENT,
                    (mercatorY(position.y) * scale - y) * TILE_EXTENT,
                )

            /** The tile and its buffer, in degrees. */
            fun area(): GeoPackageLonLatBounds {
                val margin = BUFFER.toDouble() / TILE_EXTENT

                fun lon(u: Double): Double = u / scale * 360 - 180

                fun lat(v: Double): Double {
                    val n = Math.PI * (1 - 2 * v / scale)
                    return StrictMath.atan(StrictMath.sinh(n)) * 180 / Math.PI
                }
                return GeoPackageLonLatBounds(
                    west = lon(x - margin),
                    east = lon(x + 1 + margin),
                    north = lat(max(0.0, y - margin)),
                    south = lat(min(scale, y + 1 + margin)),
                )
            }
        }

        /** Adds [feature], cut to the tile, to [out]: one MVT feature per kind of geometry it holds. */
        private fun cutFeature(
            feature: GeoPackageFeature,
            transform: TileTransform,
            out: MutableList<MvtEncoder.Feature>,
        ) {
            val geometry = feature.geometry ?: return
            val points = ArrayList<LongArray>()
            val lines = ArrayList<LongArray>()
            val rings = ArrayList<LongArray>()
            collect(geometry, transform, points, lines, rings)
            if (points.isNotEmpty()) out.add(MvtEncoder.Feature(feature.id, 1, points, feature.properties))
            if (lines.isNotEmpty()) out.add(MvtEncoder.Feature(feature.id, 2, lines, feature.properties))
            if (rings.isNotEmpty()) out.add(MvtEncoder.Feature(feature.id, 3, rings, feature.properties))
        }

        private fun collect(
            geometry: GeoPackageGeometry,
            transform: TileTransform,
            points: MutableList<LongArray>,
            lines: MutableList<LongArray>,
            rings: MutableList<LongArray>,
        ) {
            when (geometry) {
                is GeoPackageGeometry.Point -> addPoint(geometry.coordinates, transform, points)
                is GeoPackageGeometry.MultiPoint -> geometry.coordinates.forEach { addPoint(it, transform, points) }
                is GeoPackageGeometry.LineString -> addLine(geometry.coordinates, transform, lines)
                is GeoPackageGeometry.MultiLineString -> geometry.coordinates.forEach { addLine(it, transform, lines) }
                is GeoPackageGeometry.Polygon -> addPolygon(geometry.coordinates, transform, rings)
                is GeoPackageGeometry.MultiPolygon -> geometry.coordinates.forEach { addPolygon(it, transform, rings) }
                is GeoPackageGeometry.GeometryCollection ->
                    geometry.geometries.forEach { collect(it, transform, points, lines, rings) }
            }
        }

        private fun addPoint(
            position: GeoPackagePosition,
            transform: TileTransform,
            out: MutableList<LongArray>,
        ) {
            val (x, y) = transform.project(position)
            if (x < LOW || x > HIGH || y < LOW || y > HIGH) return
            out.add(longArrayOf(Math.round(x), Math.round(y)))
        }

        private fun addLine(
            line: List<GeoPackagePosition>,
            transform: TileTransform,
            out: MutableList<LongArray>,
        ) {
            if (line.size < 2) return
            val projected = line.map { transform.project(it) }
            for (part in clipLine(projected)) {
                val rounded = simplify(dedupe(part), TOLERANCE)
                if (rounded.size >= 4) out.add(rounded)
            }
        }

        private fun addPolygon(
            polygon: List<List<GeoPackagePosition>>,
            transform: TileTransform,
            out: MutableList<LongArray>,
        ) {
            var exterior = true
            for (ring in polygon) {
                val isExterior = exterior
                exterior = false
                if (ring.size < 4) {
                    if (isExterior) return
                    continue
                }
                var projected = ring.map { transform.project(it) }
                // Rings are closed in the file; the clipper and MVT want them open.
                val first = projected.first()
                val last = projected.last()
                if (first[0] == last[0] && first[1] == last[1]) projected = projected.dropLast(1)
                var flat = simplifyRing(dedupeRing(clipRing(projected)), TOLERANCE)
                if (flat.size < 6) {
                    // A shell that vanishes takes its holes with it.
                    if (isExterior) return
                    continue
                }
                val area = signedArea(flat)
                if (area == 0.0) {
                    if (isExterior) return
                    continue
                }
                // Exterior rings have positive area in tile units (y down), holes negative.
                if ((area > 0) != isExterior) flat = reverseRing(flat)
                out.add(flat)
            }
        }

        /** The parts of a projected line inside the buffered tile (Liang–Barsky per segment). */
        private fun clipLine(line: List<DoubleArray>): List<List<DoubleArray>> {
            val parts = ArrayList<List<DoubleArray>>()
            var current = ArrayList<DoubleArray>()
            for (i in 0 until line.size - 1) {
                val segment = clipSegment(line[i], line[i + 1])
                if (segment == null) {
                    if (current.isNotEmpty()) parts.add(current)
                    current = ArrayList()
                    continue
                }
                val (a, b) = segment
                val tail = current.lastOrNull()
                if (tail == null || tail[0] != a[0] || tail[1] != a[1]) {
                    if (current.isNotEmpty()) parts.add(current)
                    current = arrayListOf(a)
                }
                // A segment that left the tile is followed by one that misses it, or
                // comes back in somewhere else: either way a new part starts.
                current.add(b)
            }
            if (current.isNotEmpty()) parts.add(current)
            return parts
        }

        private fun clipSegment(
            a: DoubleArray,
            b: DoubleArray,
        ): Pair<DoubleArray, DoubleArray>? {
            val dx = b[0] - a[0]
            val dy = b[1] - a[1]
            var t0 = 0.0
            var t1 = 1.0
            val edges =
                arrayOf(
                    doubleArrayOf(-dx, a[0] - LOW),
                    doubleArrayOf(dx, HIGH - a[0]),
                    doubleArrayOf(-dy, a[1] - LOW),
                    doubleArrayOf(dy, HIGH - a[1]),
                )
            for ((p, q) in edges) {
                if (p == 0.0) {
                    if (q < 0) return null
                    continue
                }
                val t = q / p
                if (p < 0) {
                    if (t > t1) return null
                    if (t > t0) t0 = t
                } else {
                    if (t < t0) return null
                    if (t < t1) t1 = t
                }
            }
            val start = if (t0 == 0.0) a else doubleArrayOf(a[0] + t0 * dx, a[1] + t0 * dy)
            val end = if (t1 == 1.0) b else doubleArrayOf(a[0] + t1 * dx, a[1] + t1 * dy)
            return start to end
        }

        /** A ring cut to the buffered tile (Sutherland–Hodgman); open in, open out. */
        private fun clipRing(ring: List<DoubleArray>): List<DoubleArray> {
            var points = ring
            val edges: List<Pair<(DoubleArray) -> Boolean, (DoubleArray, DoubleArray) -> DoubleArray>> =
                listOf(
                    Pair({ p -> p[0] >= LOW }, { a, b -> atX(a, b, LOW) }),
                    Pair({ p -> p[0] <= HIGH }, { a, b -> atX(a, b, HIGH) }),
                    Pair({ p -> p[1] >= LOW }, { a, b -> atY(a, b, LOW) }),
                    Pair({ p -> p[1] <= HIGH }, { a, b -> atY(a, b, HIGH) }),
                )
            for ((inside, cross) in edges) {
                if (points.isEmpty()) break
                val next = ArrayList<DoubleArray>()
                var previous = points.last()
                var previousInside = inside(previous)
                for (point in points) {
                    val pointInside = inside(point)
                    if (pointInside) {
                        if (!previousInside) next.add(cross(previous, point))
                        next.add(point)
                    } else if (previousInside) {
                        next.add(cross(previous, point))
                    }
                    previous = point
                    previousInside = pointInside
                }
                points = next
            }
            return points
        }

        private fun atX(
            a: DoubleArray,
            b: DoubleArray,
            x: Double,
        ): DoubleArray = doubleArrayOf(x, a[1] + (b[1] - a[1]) * (x - a[0]) / (b[0] - a[0]))

        private fun atY(
            a: DoubleArray,
            b: DoubleArray,
            y: Double,
        ): DoubleArray = doubleArrayOf(a[0] + (b[0] - a[0]) * (y - a[1]) / (b[1] - a[1]), y)

        /** Rounded to whole units, flat, consecutive repeats dropped. */
        private fun dedupe(points: List<DoubleArray>): LongArray {
            val out = ArrayList<Long>(points.size * 2)
            for (point in points) {
                val rx = Math.round(point[0])
                val ry = Math.round(point[1])
                val n = out.size
                if (n >= 2 && out[n - 2] == rx && out[n - 1] == ry) continue
                out.add(rx)
                out.add(ry)
            }
            return out.toLongArray()
        }

        /** [dedupe], and the last point dropped when it is the first again. */
        private fun dedupeRing(points: List<DoubleArray>): LongArray {
            var out = dedupe(points)
            while (out.size >= 4 && out[0] == out[out.size - 2] && out[1] == out[out.size - 1]) {
                out = out.copyOf(out.size - 2)
            }
            return out
        }

        /** Douglas–Peucker over a flat line, ends kept. */
        private fun simplify(
            flat: LongArray,
            tolerance: Double,
        ): LongArray {
            val n = flat.size / 2
            if (n <= 2) return flat
            val keep = BooleanArray(n)
            keep[0] = true
            keep[n - 1] = true
            val stack = ArrayDeque<IntArray>()
            stack.addLast(intArrayOf(0, n - 1))
            val squared = tolerance * tolerance
            while (stack.isNotEmpty()) {
                val (first, last) = stack.removeLast()
                var farthest = -1
                var maxDistance = squared
                for (i in first + 1 until last) {
                    val d = segmentDistanceSquared(flat, i, first, last)
                    if (d > maxDistance) {
                        maxDistance = d
                        farthest = i
                    }
                }
                if (farthest >= 0) {
                    keep[farthest] = true
                    stack.addLast(intArrayOf(first, farthest))
                    stack.addLast(intArrayOf(farthest, last))
                }
            }
            val out = ArrayList<Long>()
            for (i in 0 until n) {
                if (keep[i]) {
                    out.add(flat[i * 2])
                    out.add(flat[i * 2 + 1])
                }
            }
            return out.toLongArray()
        }

        /** [simplify] for an open ring: split at the point farthest from the first, so both halves have fixed ends. */
        private fun simplifyRing(
            flat: LongArray,
            tolerance: Double,
        ): LongArray {
            val n = flat.size / 2
            if (n <= 4) return flat
            var far = 0
            var maxDistance = -1.0
            for (i in 1 until n) {
                val dx = (flat[i * 2] - flat[0]).toDouble()
                val dy = (flat[i * 2 + 1] - flat[1]).toDouble()
                val d = dx * dx + dy * dy
                if (d > maxDistance) {
                    maxDistance = d
                    far = i
                }
            }
            val first = simplify(flat.copyOfRange(0, far * 2 + 2), tolerance)
            val second = simplify(flat.copyOfRange(far * 2, flat.size) + longArrayOf(flat[0], flat[1]), tolerance)
            // The halves share the far point; the second ends where the first began.
            return first + second.copyOfRange(2, second.size - 2)
        }

        private fun segmentDistanceSquared(
            flat: LongArray,
            i: Int,
            a: Int,
            b: Int,
        ): Double {
            val px = flat[i * 2].toDouble()
            val py = flat[i * 2 + 1].toDouble()
            val ax = flat[a * 2].toDouble()
            val ay = flat[a * 2 + 1].toDouble()
            val dx = flat[b * 2] - ax
            val dy = flat[b * 2 + 1] - ay
            val length = dx * dx + dy * dy
            var t = if (length == 0.0) 0.0 else ((px - ax) * dx + (py - ay) * dy) / length
            t = max(0.0, min(1.0, t))
            val ex = ax + t * dx - px
            val ey = ay + t * dy - py
            return ex * ex + ey * ey
        }

        /** The surveyor's formula over an open flat ring, in tile units (y down). */
        private fun signedArea(flat: LongArray): Double {
            var sum = 0.0
            val n = flat.size / 2
            for (i in 0 until n) {
                val j = (i + 1) % n
                sum += flat[i * 2].toDouble() * flat[j * 2 + 1] - flat[j * 2].toDouble() * flat[i * 2 + 1]
            }
            return sum / 2
        }

        private fun reverseRing(flat: LongArray): LongArray {
            val n = flat.size / 2
            val out = LongArray(flat.size)
            for (i in 0 until n) {
                out[i * 2] = flat[(n - 1 - i) * 2]
                out[i * 2 + 1] = flat[(n - 1 - i) * 2 + 1]
            }
            return out
        }
    }
}
