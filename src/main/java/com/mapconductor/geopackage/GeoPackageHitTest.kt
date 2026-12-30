@file:JvmName("GeoPackageHitTest")

package com.mapconductor.geopackage

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Whether a click hits a feature's geometry, measured on screen: in pixels of
 * a Web Mercator world `256 * 2^zoom` wide (the zoom MapConductor's cameras
 * use).
 *
 * - A polygon is hit inside it (not in a hole), or within [tolerancePx] of
 *   its outline.
 * - A line is hit within [tolerancePx] of it.
 * - A point is hit within [tolerancePx] of it.
 *
 * js-sdk-core's `geoPackageGeometryHit` and ios-geopackage's are the same
 * function.
 */
fun geoPackageGeometryHit(
    geometry: GeoPackageGeometry,
    longitude: Double,
    latitude: Double,
    zoom: Double,
    tolerancePx: Double,
): Boolean {
    val world = 256 * 2.0.pow(zoom)

    fun project(p: GeoPackagePosition): DoubleArray = doubleArrayOf(mercatorX(p.x, world), mercatorY(p.y, world))
    val at = doubleArrayOf(mercatorX(longitude, world), mercatorY(latitude, world))
    val tolerance = tolerancePx * tolerancePx

    fun nearPoint(p: GeoPackagePosition): Boolean = distanceSquared(at, project(p)) <= tolerance

    fun nearLine(line: List<GeoPackagePosition>): Boolean {
        for (i in 1 until line.size) {
            if (segmentDistanceSquared(at, project(line[i - 1]), project(line[i])) <= tolerance) return true
        }
        return line.size == 1 && nearPoint(line[0])
    }

    fun inPolygon(rings: List<List<GeoPackagePosition>>): Boolean {
        if (rings.isEmpty()) return false
        if (rings.any(::nearLine)) return true
        var inside = false
        for (ring in rings) if (inRing(at, ring.map(::project))) inside = !inside
        return inside
    }
    return when (geometry) {
        is GeoPackageGeometry.Point -> nearPoint(geometry.coordinates)
        is GeoPackageGeometry.MultiPoint -> geometry.coordinates.any(::nearPoint)
        is GeoPackageGeometry.LineString -> nearLine(geometry.coordinates)
        is GeoPackageGeometry.MultiLineString -> geometry.coordinates.any(::nearLine)
        is GeoPackageGeometry.Polygon -> inPolygon(geometry.coordinates)
        is GeoPackageGeometry.MultiPolygon -> geometry.coordinates.any(::inPolygon)
        is GeoPackageGeometry.GeometryCollection ->
            geometry.geometries.any { geoPackageGeometryHit(it, longitude, latitude, zoom, tolerancePx) }
    }
}

/** The degrees [tolerancePx] covers around a point at [zoom]: the box a click searches. */
fun geoPackageClickBox(
    longitude: Double,
    latitude: Double,
    zoom: Double,
    tolerancePx: Double,
): GeoPackageLonLatBounds {
    val world = 256 * 2.0.pow(zoom)
    val x = mercatorX(longitude, world)
    val y = mercatorY(latitude, world)
    return GeoPackageLonLatBounds(
        west = (x - tolerancePx) / world * 360 - 180,
        south = latitudeOf(y + tolerancePx, world),
        east = (x + tolerancePx) / world * 360 - 180,
        north = latitudeOf(y - tolerancePx, world),
    )
}

private const val HIT_MAX_LATITUDE = 85.05112878

private fun mercatorX(
    longitude: Double,
    world: Double,
): Double = (longitude + 180) / 360 * world

// StrictMath, as the rest of this package: the browser's results.
private fun mercatorY(
    latitude: Double,
    world: Double,
): Double {
    val lat = max(-HIT_MAX_LATITUDE, min(HIT_MAX_LATITUDE, latitude)) * PI / 180
    return (1 - StrictMath.log(StrictMath.tan(lat) + 1 / StrictMath.cos(lat)) / PI) / 2 * world
}

private fun latitudeOf(
    y: Double,
    world: Double,
): Double {
    val n = PI * (1 - 2 * y / world)
    return StrictMath.atan(StrictMath.sinh(n)) * 180 / PI
}

private fun distanceSquared(
    a: DoubleArray,
    b: DoubleArray,
): Double {
    val dx = a[0] - b[0]
    val dy = a[1] - b[1]
    return dx * dx + dy * dy
}

private fun segmentDistanceSquared(
    p: DoubleArray,
    a: DoubleArray,
    b: DoubleArray,
): Double {
    val dx = b[0] - a[0]
    val dy = b[1] - a[1]
    val length = dx * dx + dy * dy
    val t = if (length == 0.0) 0.0 else max(0.0, min(1.0, ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / length))
    return distanceSquared(p, doubleArrayOf(a[0] + t * dx, a[1] + t * dy))
}

/** Even-odd: whether [p] is inside the closed ring. */
private fun inRing(
    p: DoubleArray,
    ring: List<DoubleArray>,
): Boolean {
    var inside = false
    var j = ring.size - 1
    for (i in ring.indices) {
        val xi = ring[i][0]
        val yi = ring[i][1]
        val xj = ring[j][0]
        val yj = ring[j][1]
        if ((yi > p[1]) != (yj > p[1]) && p[0] < (xj - xi) * (p[1] - yi) / (yj - yi) + xi) inside = !inside
        j = i
    }
    return inside
}
