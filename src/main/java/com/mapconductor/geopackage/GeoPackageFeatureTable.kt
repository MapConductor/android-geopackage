package com.mapconductor.geopackage

import com.mapconductor.geopackage.sqlite.SqliteColumn
import com.mapconductor.geopackage.sqlite.SqliteDatabase
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** A row of a feature table, with its geometry in longitude and latitude. */
data class GeoPackageFeature(
    /** The row's id (its rowid). */
    val id: Long,
    /** In degrees, x longitude and y latitude; null when the row has none. */
    val geometry: GeoPackageGeometry?,
    /**
     * The attributes: text as [String], whole numbers as [Long] (as text
     * when too big for a double to hold exactly, as on the web), reals as
     * [Double], `BOOLEAN` columns as [Boolean], null as null. Blobs are left
     * out.
     */
    val properties: Map<String, Any?>,
)

/** An area in degrees. */
data class GeoPackageLonLatBounds(
    val west: Double,
    val south: Double,
    val east: Double,
    val north: Double,
)

/** A row of `gpkg_geometry_columns`. */
data class GeoPackageGeometryColumn(
    val tableName: String,
    val columnName: String,
    /** `"GEOMETRY"`, `"POINT"`, `"MULTIPOLYGON"`, … as written. */
    val geometryTypeName: String,
    val srsId: Long,
)

/** How a table's coordinates become degrees. */
internal enum class GeoPackageProjection { LON_LAT, MERCATOR }

/**
 * A feature table: rows with a geometry column, read by area through the
 * table's spatial index.
 *
 * Geometry comes out in longitude and latitude whatever the table is stored
 * in, as long as the map can show it as it is: WGS 84 and the national frames
 * that match it to a metre or two (JGD2011, ETRS89, NAD83, …), and Web
 * Mercator. Anything else -- a national grid, a UTM zone -- is refused by
 * name, for now, rather than drawn in the wrong place.
 *
 * Reads block: call it off the main thread. js-sdk-core's and
 * ios-geopackage's `GeoPackageFeatureTable` are the same class.
 */
class GeoPackageFeatureTable private constructor(
    private val database: SqliteDatabase,
    /** The `gpkg_contents` row of the table. */
    val content: GeoPackageContent,
    /** The table's row in `gpkg_geometry_columns`. */
    val geometryColumn: GeoPackageGeometryColumn,
    /** The columns other than the id and the geometry: what goes in `properties`. */
    val attributeColumns: List<SqliteColumn>,
    /** The table's spatial index; null when it has none, and is read whole on first use. */
    val spatialIndex: GeoPackageRTree?,
    private val projection: GeoPackageProjection,
    /** The geometry column's name as the table spells it. */
    private val geometryKey: String,
    /** What the table covers, in degrees; null when nobody wrote it down. */
    val bounds: GeoPackageLonLatBounds?,
    /** How many features, when the file says (GDAL's `gpkg_ogr_contents`) or the index can guess. */
    val estimatedCount: Long?,
) {
    val tableName: String get() = content.tableName

    /** Rowids and boxes of a table without an index, read once. */
    @Volatile
    private var everything: List<Pair<Long, GeoPackageEnvelope>>? = null

    /**
     * The features whose extent meets [area] (in degrees), or every feature
     * when it is null, in rowid order.
     *
     * With a spatial index this reads the index nodes along the way and the
     * rows found, nothing else. A table without one is read whole the first
     * time, and its rows' extents kept for the searches after.
     *
     * @throws java.io.IOException when the file cannot be read now
     */
    fun features(area: GeoPackageLonLatBounds? = null): List<GeoPackageFeature> {
        val box = area?.let { boxInTable(projection, it) }
        val index = spatialIndex
        val rowids =
            if (index != null && box != null) {
                index.search(box)
            } else {
                withoutIndex().filter { box == null || it.second.meets(box) }.map { it.first }
            }.sorted()
        val rows = GeoPackageReads.all(rowids) { rowid -> database.row(tableName, rowid) }
        return rows.mapNotNull { row -> row?.let { toFeature(it.rowid, it.values, box) } }
    }

    /**
     * The features a click at a point hits, at the camera's [zoom]: inside a
     * polygon, or within [tolerancePx] of a line, a point or an outline (see
     * [geoPackageGeometryHit]). Reads only the index nodes and rows near the
     * point. In the table's row order: the last is drawn on top.
     *
     * @throws java.io.IOException when the file cannot be read now
     */
    fun featuresAt(
        longitude: Double,
        latitude: Double,
        zoom: Double,
        tolerancePx: Double,
    ): List<GeoPackageFeature> {
        val near = features(geoPackageClickBox(longitude, latitude, zoom, tolerancePx))
        return near.filter { feature ->
            val geometry = feature.geometry
            geometry != null && geoPackageGeometryHit(geometry, longitude, latitude, zoom, tolerancePx)
        }
    }

    /**
     * A row as a feature; null when a box is given and the geometry's own
     * extent misses it (the index's boxes are a little generous).
     */
    private fun toFeature(
        rowid: Long,
        values: Map<String, Any?>,
        box: GeoPackageEnvelope?,
    ): GeoPackageFeature? {
        val blob = values[geometryKey]
        var geometry: GeoPackageGeometry? = null
        if (blob is ByteArray && blob.isNotEmpty()) {
            val decoded = GeoPackageGeometry.decode(blob)
            if (box != null && decoded.envelope != null && !decoded.envelope.meets(box)) return null
            geometry =
                if (projection ==
                    GeoPackageProjection.MERCATOR
                ) {
                    decoded.geometry?.mapPositions(::mercatorToLonLat)
                } else {
                    decoded.geometry
                }
        }
        val properties = LinkedHashMap<String, Any?>()
        for (column in attributeColumns) {
            val value = values[column.name]
            properties[column.name] =
                when {
                    value is ByteArray -> continue
                    value is Number && BOOLEAN.containsMatchIn(column.type) -> value.toDouble() != 0.0
                    value is Long -> if (value in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) value else value.toString()
                    value is Int -> value.toLong()
                    else -> value
                }
        }
        return GeoPackageFeature(rowid, geometry, properties)
    }

    private fun withoutIndex(): List<Pair<Long, GeoPackageEnvelope>> {
        everything?.let { return it }
        synchronized(this) {
            everything?.let { return it }
            // A read that fails is not kept: the next search tries again.
            val all = ArrayList<Pair<Long, GeoPackageEnvelope>>()
            for (row in database.rows(tableName)) {
                val blob = row.values[geometryKey] as? ByteArray ?: continue
                if (blob.isEmpty()) continue
                val envelope = GeoPackageGeometry.decode(blob).envelope ?: continue
                all.add(row.rowid to envelope)
            }
            everything = all
            return all
        }
    }

    internal companion object {
        /** The radius of the spherical Mercator, in metres. */
        private const val RADIUS = 6378137.0

        /** How far north and south Web Mercator reaches, in degrees. */
        internal const val MAX_LATITUDE = 85.0511287798066

        /** The largest whole number a double -- a JavaScript number -- holds exactly. */
        private const val MAX_SAFE_INTEGER = 9007199254740991L

        private val BOOLEAN = Regex("^BOOL", RegexOption.IGNORE_CASE)

        /**
         * Geographic systems whose longitude and latitude are WGS 84's to within
         * a metre or two -- national realisations of the same frame -- so they
         * are drawn as they are. A datum that differs by more (Tokyo, NAD27,
         * ED50) is refused.
         */
        private val WGS84_LIKE =
            setOf(
                4326L, // WGS 84
                4258L, // ETRS89
                4269L, // NAD83
                4283L, // GDA94
                7844L, // GDA2020
                4612L, // JGD2000
                6668L, // JGD2011
                4167L, // NZGD2000
                4490L, // CGCS2000
            )

        private val CRS84 = Regex("CRS84", RegexOption.IGNORE_CASE)

        /** The projection the map can turn [srs] into, or null when it cannot. */
        fun projectionOf(
            srsId: Long,
            srs: GeoPackageSpatialRefSys?,
        ): GeoPackageProjection? {
            // 0 is the standard's "undefined geographic" system: degrees, frame unsaid.
            if (srsId == 0L) return GeoPackageProjection.LON_LAT
            if (srs == null) return null
            if (GeoPackageTilePyramid.isWebMercator(srs)) return GeoPackageProjection.MERCATOR
            val organization = srs.organization.uppercase()
            if (organization == "EPSG" && srs.organizationCoordsysId in WGS84_LIKE) return GeoPackageProjection.LON_LAT
            if (organization == "OGC" && (srs.organizationCoordsysId == 84L || CRS84.containsMatchIn(srs.name))) {
                return GeoPackageProjection.LON_LAT
            }
            return null
        }

        private fun mercatorToLonLat(position: GeoPackagePosition): GeoPackagePosition =
            GeoPackagePosition(
                position.x / RADIUS * (180 / PI),
                // StrictMath: the browser's results, so the same tile bytes.
                StrictMath.atan(StrictMath.sinh(position.y / RADIUS)) * 180 / PI,
            )

        private fun boxInTable(
            projection: GeoPackageProjection,
            area: GeoPackageLonLatBounds,
        ): GeoPackageEnvelope {
            if (projection == GeoPackageProjection.LON_LAT) {
                return GeoPackageEnvelope(area.west, area.east, area.south, area.north)
            }

            fun y(latitude: Double): Double {
                val clamped = max(-MAX_LATITUDE, min(MAX_LATITUDE, latitude))
                return RADIUS * StrictMath.log(StrictMath.tan(PI / 4 + clamped * PI / 360))
            }
            // A box reaching a pole reaches the edge of the Mercator world, and
            // beyond: geometry written past ±85° is still found.
            val north = if (area.north >= MAX_LATITUDE) Double.POSITIVE_INFINITY else y(area.north)
            val south = if (area.south <= -MAX_LATITUDE) Double.NEGATIVE_INFINITY else y(area.south)
            return GeoPackageEnvelope(
                minX = area.west * PI * RADIUS / 180,
                maxX = area.east * PI * RADIUS / 180,
                minY = south,
                maxY = north,
            )
        }

        /** Built by [GeoPackage.featureTable]. */
        fun create(
            database: SqliteDatabase,
            content: GeoPackageContent,
            geometryColumn: GeoPackageGeometryColumn,
            srs: GeoPackageSpatialRefSys?,
        ): GeoPackageFeatureTable {
            val projection =
                projectionOf(geometryColumn.srsId, srs)
                    ?: throw IllegalArgumentException(
                        "the features of ${content.tableName} are in " +
                            (
                                srs?.let { "${it.name} (${it.organization}:${it.organizationCoordsysId})" }
                                    ?: "srs ${geometryColumn.srsId}"
                            ) +
                            "; only longitude/latitude (WGS 84 and frames like it) and Web Mercator can be shown",
                    )
            val info =
                database.table(content.tableName)
                    ?: throw IllegalArgumentException("no table named ${content.tableName}")
            val geometryKey =
                info.columns.find { it.name.equals(geometryColumn.columnName, ignoreCase = true) }?.name
                    ?: throw IllegalArgumentException("${content.tableName} has no column ${geometryColumn.columnName}")
            val attributeColumns = info.columns.filter { it.name != info.rowidColumn && it.name != geometryKey }
            val index = GeoPackageRTree.open(database, content.tableName, geometryColumn.columnName)

            var bounds: GeoPackageLonLatBounds? = null
            val written = content.bounds
            if (written != null && (content.srsId == null || content.srsId == geometryColumn.srsId)) {
                val convert: (GeoPackagePosition) -> GeoPackagePosition =
                    if (projection == GeoPackageProjection.MERCATOR) ::mercatorToLonLat else { p -> p }
                val (west, south) = convert(GeoPackagePosition(written.minX, written.minY))
                val (east, north) = convert(GeoPackagePosition(written.maxX, written.maxY))
                if (listOf(west, south, east, north).all { it.isFinite() } && west <= east && south <= north) {
                    bounds = GeoPackageLonLatBounds(west, south, east, north)
                }
            }

            var estimatedCount: Long? = null
            if (database.table("gpkg_ogr_contents") != null) {
                val row =
                    runCatching { database.lookup("gpkg_ogr_contents", mapOf("table_name" to content.tableName)) }
                        .getOrNull()
                        ?.firstOrNull()
                estimatedCount = (row?.values?.get("feature_count") as? Number)?.toLong()
            }
            if (estimatedCount == null && index != null) estimatedCount = index.estimateCount().roundToLong()

            return GeoPackageFeatureTable(
                database,
                content,
                geometryColumn,
                attributeColumns,
                index,
                projection,
                geometryKey,
                bounds,
                estimatedCount,
            )
        }
    }
}
