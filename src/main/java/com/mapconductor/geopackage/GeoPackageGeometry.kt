package com.mapconductor.geopackage

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A position: x and y in the geometry's own system. Z and M are dropped. */
data class GeoPackagePosition(
    val x: Double,
    val y: Double,
)

/** The extent of a geometry, or the extent a geometry blob carries in its header. */
data class GeoPackageEnvelope(
    val minX: Double,
    val maxX: Double,
    val minY: Double,
    val maxY: Double,
) {
    /** Whether this and [other] share any point, edges included. */
    fun meets(other: GeoPackageEnvelope): Boolean =
        maxX >= other.minX && minX <= other.maxX && maxY >= other.minY && minY <= other.maxY
}

/**
 * A geometry in GeoJSON's shape: points, line strings, polygons (exterior
 * ring first, then holes), their multi forms and collections.
 *
 * js-sdk-core's `GeoPackageGeometry` and ios-geopackage's are the same type.
 */
sealed interface GeoPackageGeometry {
    data class Point(
        val coordinates: GeoPackagePosition,
    ) : GeoPackageGeometry

    data class MultiPoint(
        val coordinates: List<GeoPackagePosition>,
    ) : GeoPackageGeometry

    data class LineString(
        val coordinates: List<GeoPackagePosition>,
    ) : GeoPackageGeometry

    data class MultiLineString(
        val coordinates: List<List<GeoPackagePosition>>,
    ) : GeoPackageGeometry

    data class Polygon(
        val coordinates: List<List<GeoPackagePosition>>,
    ) : GeoPackageGeometry

    data class MultiPolygon(
        val coordinates: List<List<List<GeoPackagePosition>>>,
    ) : GeoPackageGeometry

    data class GeometryCollection(
        val geometries: List<GeoPackageGeometry>,
    ) : GeoPackageGeometry

    /** Calls [visit] with every position. */
    fun forEachPosition(visit: (GeoPackagePosition) -> Unit) {
        when (this) {
            is Point -> visit(coordinates)
            is MultiPoint -> coordinates.forEach(visit)
            is LineString -> coordinates.forEach(visit)
            is MultiLineString -> coordinates.forEach { it.forEach(visit) }
            is Polygon -> coordinates.forEach { it.forEach(visit) }
            is MultiPolygon -> coordinates.forEach { polygon -> polygon.forEach { it.forEach(visit) } }
            is GeometryCollection -> geometries.forEach { it.forEachPosition(visit) }
        }
    }

    /** This geometry with every position passed through [map]. */
    fun mapPositions(map: (GeoPackagePosition) -> GeoPackagePosition): GeoPackageGeometry =
        when (this) {
            is Point -> Point(map(coordinates))
            is MultiPoint -> MultiPoint(coordinates.map(map))
            is LineString -> LineString(coordinates.map(map))
            is MultiLineString -> MultiLineString(coordinates.map { it.map(map) })
            is Polygon -> Polygon(coordinates.map { it.map(map) })
            is MultiPolygon -> MultiPolygon(coordinates.map { polygon -> polygon.map { it.map(map) } })
            is GeometryCollection -> GeometryCollection(geometries.map { it.mapPositions(map) })
        }

    /** The extent; null when there is no position. */
    fun envelope(): GeoPackageEnvelope? {
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        forEachPosition { (x, y) ->
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        return if (minX <= maxX) GeoPackageEnvelope(minX, maxX, minY, maxY) else null
    }

    companion object {
        /**
         * Decodes a GeoPackage geometry blob: the `GP` header, then the
         * geometry as ISO WKB (or with the EWKB-style Z/M flags some writers
         * use). https://www.geopackage.org/spec/#gpb_format
         *
         * Points, line strings, polygons, their multi forms and collections, in
         * 2D or with Z and/or M (which are dropped). Curves are refused.
         *
         * @throws IllegalArgumentException when the blob is not a GeoPackage
         *   geometry, or holds a curve
         */
        @JvmStatic
        fun decode(blob: ByteArray): DecodedGeoPackageGeometry {
            require(blob.size >= 8 && blob[0] == 0x47.toByte() && blob[1] == 0x50.toByte()) {
                "not a GeoPackage geometry: no GP header"
            }
            val flags = blob[3].toInt() and 0xff
            val header =
                ByteBuffer.wrap(blob).order(
                    if (flags and 1 ==
                        1
                    ) {
                        ByteOrder.LITTLE_ENDIAN
                    } else {
                        ByteOrder.BIG_ENDIAN
                    },
                )
            val envelopeKind = (flags shr 1) and 7
            val empty = flags and 0x10 != 0
            require(flags and 0x20 == 0) { "an ExtendedGeoPackageBinary geometry cannot be read" }
            require(envelopeKind < ENVELOPE_DOUBLES.size) { "unknown envelope kind $envelopeKind" }
            val srsId = header.getInt(4)
            var envelope: GeoPackageEnvelope? = null
            if (envelopeKind > 0) {
                envelope =
                    GeoPackageEnvelope(
                        minX = header.getDouble(8),
                        maxX = header.getDouble(16),
                        minY = header.getDouble(24),
                        maxY = header.getDouble(32),
                    )
            }
            if (empty) return DecodedGeoPackageGeometry(srsId, envelope, null)
            val geometry = WkbReader(blob, 8 + ENVELOPE_DOUBLES[envelopeKind] * 8).geometry()
            return DecodedGeoPackageGeometry(
                srsId,
                envelope ?: geometry.envelope(),
                if (isEmpty(geometry)) null else geometry,
            )
        }

        /** Doubles in the header's envelope, by the envelope indicator in the flags. */
        private val ENVELOPE_DOUBLES = intArrayOf(0, 4, 6, 6, 8)

        private fun isEmpty(geometry: GeoPackageGeometry): Boolean =
            when (geometry) {
                is Point -> geometry.coordinates.x.isNaN()
                is GeometryCollection -> geometry.geometries.all(::isEmpty)
                is MultiPoint -> geometry.coordinates.isEmpty()
                is LineString -> geometry.coordinates.isEmpty()
                is MultiLineString -> geometry.coordinates.isEmpty()
                is Polygon -> geometry.coordinates.isEmpty()
                is MultiPolygon -> geometry.coordinates.isEmpty()
            }
    }
}

/** A geometry column value, decoded. */
data class DecodedGeoPackageGeometry(
    val srsId: Int,
    val envelope: GeoPackageEnvelope?,
    /** Null for an empty geometry. */
    val geometry: GeoPackageGeometry?,
)

private val TYPE_NAMES =
    arrayOf("", "Point", "LineString", "Polygon", "MultiPoint", "MultiLineString", "MultiPolygon", "GeometryCollection")

/** Reads ISO WKB, and the EWKB-style Z/M flags some writers use instead. */
private class WkbReader(
    blob: ByteArray,
    start: Int,
) {
    private val buffer = ByteBuffer.wrap(blob).also { it.position(start) }

    fun geometry(): GeoPackageGeometry {
        val little = (buffer.get().toInt() and 0xff) == 1
        buffer.order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        val raw = buffer.getInt().toLong() and 0xffffffffL
        // ISO: 1000s for Z, M, ZM. EWKB: high bits.
        var dimensions = 2
        if (raw and 0x80000000L != 0L) dimensions += 1
        if (raw and 0x40000000L != 0L) dimensions += 1
        val iso = (raw and 0x0fffffffL).toInt()
        val base = iso % 1000
        when (iso / 1000) {
            1, 2 -> dimensions += 1
            3 -> dimensions += 2
        }
        require(base in 1..7) {
            "WKB geometry type $base (${if (base in 8..17) "a curve or surface" else "unknown"}) cannot be read"
        }

        fun count(): Int {
            buffer.order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
            return buffer.getInt()
        }

        fun position(): GeoPackagePosition {
            buffer.order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
            val x = buffer.getDouble()
            val y = buffer.getDouble()
            buffer.position(buffer.position() + (dimensions - 2) * 8)
            return GeoPackagePosition(x, y)
        }

        fun positions(): List<GeoPackagePosition> = List(count()) { position() }

        fun parts(expected: Int): List<GeoPackageGeometry> =
            List(count()) {
                val part = geometry()
                require(expected == 0 || TYPE_NAMES[expected] == part.javaClass.simpleName) {
                    "a ${TYPE_NAMES[base]} holds a ${part.javaClass.simpleName}"
                }
                part
            }
        return when (base) {
            1 -> GeoPackageGeometry.Point(position())
            2 -> GeoPackageGeometry.LineString(positions())
            3 -> GeoPackageGeometry.Polygon(List(count()) { positions() })
            4 ->
                GeoPackageGeometry.MultiPoint(
                    parts(1).map { (it as GeoPackageGeometry.Point).coordinates }.filter { !it.x.isNaN() },
                )
            5 -> GeoPackageGeometry.MultiLineString(parts(2).map { (it as GeoPackageGeometry.LineString).coordinates })
            6 -> GeoPackageGeometry.MultiPolygon(parts(3).map { (it as GeoPackageGeometry.Polygon).coordinates })
            else -> GeoPackageGeometry.GeometryCollection(parts(0))
        }
    }
}
