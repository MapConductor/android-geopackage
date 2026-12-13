package com.mapconductor.geopackage

import com.mapconductor.geopackage.sqlite.SqliteDatabase
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.roundToLong
import kotlin.math.sinh

/** A row of `gpkg_tile_matrix`: one zoom level of a pyramid. */
data class GeoPackageTileMatrix(
    val zoomLevel: Int,
    val matrixWidth: Long,
    val matrixHeight: Long,
    val tileWidth: Int,
    val tileHeight: Int,
    val pixelXSize: Double,
    val pixelYSize: Double,
)

/** What the tiles are, told from their first bytes. */
enum class GeoPackageTileFormat { PNG, JPEG, WEBP, MVT, UNKNOWN }

/** The area a pyramid covers, in degrees. */
data class GeoPackageLatLngBounds(
    val west: Double,
    val south: Double,
    val east: Double,
    val north: Double,
)

/**
 * A tile table seen through the map's XYZ grid: [getTile] finds the
 * GeoPackage tile that is that XYZ tile.
 *
 * A zoom level counts only where its tiles line up with XYZ tiles: Web
 * Mercator, square tiles whose span is the world divided by a power of two,
 * and a matrix origin on a tile corner. GDAL's GoogleMapsCompatible output is
 * like that at every level; a pyramid fitted to its data's own bounds may be
 * like that only at some, and the rest are left out rather than drawn in the
 * wrong place.
 *
 * js-sdk-core's `GeoPackageTilePyramid` is the same class.
 */
class GeoPackageTilePyramid private constructor(
    private val database: SqliteDatabase,
    /** The `gpkg_contents` row of the table. */
    val content: GeoPackageContent,
    /** The zoom levels as written, shallowest first. */
    val matrices: List<GeoPackageTileMatrix>,
    private val levels: Map<Int, XyzLevel>,
    /** What the tiles are, from the first one stored. */
    val format: GeoPackageTileFormat,
    /** The tiles' edge in pixels, at the shallowest level the map can use. */
    val tileSize: Int,
    /** The area covered, in degrees. */
    val bounds: GeoPackageLatLngBounds,
) {
    /** Where a GeoPackage zoom level sits in the map's XYZ grid. */
    private class XyzLevel(
        val zoomLevel: Int,
        val columnOffset: Long,
        val rowOffset: Long,
        val matrixWidth: Long,
        val matrixHeight: Long,
    )

    /** The XYZ zooms the pyramid has tiles for, shallowest first. */
    val zooms: List<Int> get() = levels.keys.sorted()

    val minZoom: Int get() = zooms.first()

    val maxZoom: Int get() = zooms.last()

    /**
     * The XYZ tile [z]/[x]/[y] (y down, as GeoPackage rows are), as stored --
     * an image, or an MVT tile with any gzip taken off; null when there is no
     * tile there.
     *
     * @throws java.io.IOException when it cannot be read now -- the network,
     *   not the file
     */
    fun getTile(
        z: Int,
        x: Int,
        y: Int,
    ): ByteArray? {
        val level = levels[z] ?: return null
        val column = x - level.columnOffset
        val row = y - level.rowOffset
        if (column < 0 || row < 0 || column >= level.matrixWidth || row >= level.matrixHeight) return null
        val found =
            database
                .lookup(
                    content.tableName,
                    mapOf("zoom_level" to level.zoomLevel.toLong(), "tile_column" to column, "tile_row" to row),
                ).firstOrNull()
        val data = found?.values?.get("tile_data") as? ByteArray ?: return null
        if (data.isEmpty()) return null
        return if (isGzip(data)) gunzip(data) else data
    }

    companion object {
        /** The width of the Web Mercator world in metres: 2πr, r = 6,378,137 m. */
        private const val WORLD = 2 * Math.PI * 6378137.0

        /** EPSG and ESRI codes that mean spherical Web Mercator. */
        private val WEB_MERCATOR_CODES = setOf(3857L, 900913L, 3785L, 102100L, 102113L)

        private val WEB_MERCATOR_NAME = Regex("Pseudo[- ]Mercator|Popular Visuali[sz]ation", RegexOption.IGNORE_CASE)

        /** Is [srs] the spherical Mercator the map draws in? */
        @JvmStatic
        fun isWebMercator(srs: GeoPackageSpatialRefSys?): Boolean {
            if (srs == null) return false
            val organization = srs.organization.uppercase()
            if ((organization == "EPSG" || organization == "ESRI") &&
                srs.organizationCoordsysId in WEB_MERCATOR_CODES
            ) {
                return true
            }
            return WEB_MERCATOR_NAME.containsMatchIn(srs.definition)
        }

        /** Whole when within a millionth: a matrix written in floating point is never exact. */
        private fun whole(value: Double): Long? {
            val rounded = value.roundToLong()
            return if (abs(value - rounded) < 1e-6 * maxOf(1.0, abs(value))) rounded else null
        }

        internal fun create(
            database: SqliteDatabase,
            content: GeoPackageContent,
            srs: GeoPackageSpatialRefSys?,
            set: GeoPackageBounds,
            matrices: List<GeoPackageTileMatrix>,
        ): GeoPackageTilePyramid {
            if (!isWebMercator(srs)) {
                val name =
                    srs?.let { "${it.name} (${it.organization}:${it.organizationCoordsysId})" } ?: "an unknown system"
                throw IllegalArgumentException(
                    "the tiles of ${content.tableName} are in $name; only Web Mercator (EPSG:3857) tiles can be shown",
                )
            }
            val sorted = matrices.sortedBy { it.zoomLevel }
            val levels = LinkedHashMap<Int, XyzLevel>()
            for (matrix in sorted) {
                val spanX = matrix.tileWidth * matrix.pixelXSize
                val spanY = matrix.tileHeight * matrix.pixelYSize
                if (spanX <= 0 || abs(spanX - spanY) > 1e-6 * spanX) continue
                val tilesAcross = whole(WORLD / spanX) ?: continue
                if (tilesAcross <= 0 || tilesAcross and (tilesAcross - 1) != 0L) continue
                val z = java.lang.Long.numberOfTrailingZeros(tilesAcross)
                val columnOffset = whole((set.minX + WORLD / 2) / spanX) ?: continue
                val rowOffset = whole((WORLD / 2 - set.maxY) / spanY) ?: continue
                levels.getOrPut(z) {
                    XyzLevel(matrix.zoomLevel, columnOffset, rowOffset, matrix.matrixWidth, matrix.matrixHeight)
                }
            }
            if (levels.isEmpty()) {
                throw IllegalArgumentException(
                    "no zoom level of ${content.tableName} lines up with the Web Mercator XYZ grid",
                )
            }

            val first =
                database
                    .rows(content.tableName)
                    .firstOrNull()
                    ?.values
                    ?.get("tile_data") as? ByteArray
            val format = first?.let { detectFormat(it) } ?: GeoPackageTileFormat.UNKNOWN
            val shallowest = levels.keys.min()
            val tileSize = sorted.find { it.zoomLevel == levels.getValue(shallowest).zoomLevel }?.tileWidth ?: 256
            // The matrix set may cover the whole world (GoogleMapsCompatible);
            // gpkg_contents gives the data's own extent, when it is in the
            // same system.
            val extent = content.bounds?.takeIf { content.srsId == srs?.srsId } ?: set
            val bounds =
                GeoPackageLatLngBounds(
                    west = mercatorXToLongitude(extent.minX),
                    south = mercatorYToLatitude(extent.minY),
                    east = mercatorXToLongitude(extent.maxX),
                    north = mercatorYToLatitude(extent.maxY),
                )
            return GeoPackageTilePyramid(database, content, sorted, levels, format, tileSize, bounds)
        }

        private fun isGzip(bytes: ByteArray): Boolean =
            bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()

        private fun gunzip(bytes: ByteArray): ByteArray = GZIPInputStream(bytes.inputStream()).use { it.readBytes() }

        private fun detectFormat(bytes: ByteArray): GeoPackageTileFormat {
            fun at(i: Int) = bytes.getOrNull(i)?.toInt()?.and(0xff) ?: -1
            if (at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4e && at(3) == 0x47) return GeoPackageTileFormat.PNG
            if (at(0) == 0xff && at(1) == 0xd8 && at(2) == 0xff) return GeoPackageTileFormat.JPEG
            if (bytes.size >= 12 &&
                String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
            ) {
                return GeoPackageTileFormat.WEBP
            }
            val plain = if (isGzip(bytes)) gunzip(bytes) else bytes
            // An MVT tile is a protobuf whose fields are layers: field 3, length-delimited.
            if (plain.isEmpty() || (plain[0].toInt() and 0xff) == 0x1a) return GeoPackageTileFormat.MVT
            return GeoPackageTileFormat.UNKNOWN
        }

        private fun mercatorXToLongitude(x: Double): Double = (x / (WORLD / 2) * 180.0).coerceIn(-180.0, 180.0)

        private fun mercatorYToLatitude(y: Double): Double {
            val clamped = y.coerceIn(-WORLD / 2, WORLD / 2)
            return Math.toDegrees(atan(sinh(clamped / (WORLD / 2) * Math.PI)))
        }
    }
}
