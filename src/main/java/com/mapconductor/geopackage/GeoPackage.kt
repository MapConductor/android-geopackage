package com.mapconductor.geopackage

import com.mapconductor.geopackage.sqlite.SqliteDatabase
import com.mapconductor.geopackage.sqlite.SqliteFormatException
import com.mapconductor.pmtiles.PMTilesByteSource
import java.io.Closeable

/** An area in a content's own spatial reference system. */
data class GeoPackageBounds(
    val minX: Double,
    val minY: Double,
    val maxX: Double,
    val maxY: Double,
)

/** A row of `gpkg_contents`: one table of tiles or features. */
data class GeoPackageContent(
    val tableName: String,
    /** `"tiles"`, `"features"`, `"attributes"`, or an extension's own word such as `"vector-tiles"`. */
    val dataType: String,
    val identifier: String?,
    val description: String?,
    /** In the content's own spatial reference system; null when not given. */
    val bounds: GeoPackageBounds?,
    val srsId: Long?,
)

/** A row of `gpkg_spatial_ref_sys`. */
data class GeoPackageSpatialRefSys(
    val srsId: Long,
    val name: String,
    val organization: String,
    val organizationCoordsysId: Long,
    /** WKT, or `"undefined"`. */
    val definition: String,
)

/**
 * An OGC GeoPackage, read-only, through [SqliteDatabase]: a file on the
 * device, or a remote one read a page at a time with HTTP Range requests.
 *
 * js-sdk-core's `GeoPackage` and ios-geopackage's `GeoPackage` are the same
 * class.
 */
class GeoPackage private constructor(
    /** The database underneath, for tables this class does not cover. */
    val database: SqliteDatabase,
    private val contentRows: List<GeoPackageContent>,
    private val srs: Map<Long, GeoPackageSpatialRefSys>,
    private val geometryColumnRows: List<GeoPackageGeometryColumn>,
) : Closeable {
    /** What the GeoPackage holds, one entry per table. */
    fun contents(): List<GeoPackageContent> = contentRows

    /** The spatial reference system [srsId] names, or null. */
    fun spatialRefSys(srsId: Long): GeoPackageSpatialRefSys? = srs[srsId]

    /**
     * The tile tables: every content with a tile matrix set, raster or vector.
     * The kind of tile is told from the tiles themselves, not `data_type`,
     * which the vector tile extensions spell in more than one way.
     */
    fun tileTables(): List<GeoPackageContent> {
        if (database.table("gpkg_tile_matrix_set") == null) return emptyList()
        return contentRows.filter { it.dataType.contains("tile", ignoreCase = true) }
    }

    /**
     * The tile pyramid in [tableName], or the first tile table when it is
     * null.
     *
     * @throws IllegalArgumentException when there is no such table, or its
     *   tiles are not in a projection the map can show as they are (Web
     *   Mercator only, for now)
     */
    fun tilePyramid(tableName: String? = null): GeoPackageTilePyramid {
        val tables = tileTables()
        val content =
            (
                if (tableName !=
                    null
                ) {
                    tables.find { it.tableName.equals(tableName, ignoreCase = true) }
                } else {
                    tables.firstOrNull()
                }
            )
                ?: throw IllegalArgumentException(
                    if (tableName != null) "no tile table named $tableName" else "the GeoPackage has no tile table",
                )
        val set =
            runCatching { database.lookup("gpkg_tile_matrix_set", mapOf("table_name" to content.tableName)) }
                .getOrElse {
                    // Some writers drop the primary key's index; the table is tiny.
                    database
                        .rows("gpkg_tile_matrix_set")
                        .filter { (it.values["table_name"] as? String).equals(content.tableName, ignoreCase = true) }
                        .toList()
                }.firstOrNull()
                ?: throw IllegalArgumentException("${content.tableName} has no row in gpkg_tile_matrix_set")
        val srsId = num(set.values["srs_id"])?.toLong() ?: -1L
        val matrices =
            database
                .rows("gpkg_tile_matrix")
                .filter { (it.values["table_name"] as? String).equals(content.tableName, ignoreCase = true) }
                .map { row ->
                    val v = row.values
                    GeoPackageTileMatrix(
                        zoomLevel = num(v["zoom_level"])?.toInt() ?: 0,
                        matrixWidth = num(v["matrix_width"])?.toLong() ?: 0,
                        matrixHeight = num(v["matrix_height"])?.toLong() ?: 0,
                        tileWidth = num(v["tile_width"])?.toInt() ?: 0,
                        tileHeight = num(v["tile_height"])?.toInt() ?: 0,
                        pixelXSize = num(v["pixel_x_size"])?.toDouble() ?: 0.0,
                        pixelYSize = num(v["pixel_y_size"])?.toDouble() ?: 0.0,
                    )
                }.toList()
        val bounds =
            GeoPackageBounds(
                num(set.values["min_x"])?.toDouble() ?: 0.0,
                num(set.values["min_y"])?.toDouble() ?: 0.0,
                num(set.values["max_x"])?.toDouble() ?: 0.0,
                num(set.values["max_y"])?.toDouble() ?: 0.0,
            )
        return GeoPackageTilePyramid.create(database, content, srs[srsId], bounds, matrices)
    }

    /** The feature tables: every content with a geometry column. */
    fun featureTables(): List<GeoPackageContent> = contentRows.filter { geometryColumn(it.tableName) != null }

    /** The row of `gpkg_geometry_columns` for [tableName], or null. */
    fun geometryColumn(tableName: String): GeoPackageGeometryColumn? =
        geometryColumnRows.find { it.tableName.equals(tableName, ignoreCase = true) }

    /**
     * The feature table [tableName], or the first feature table when it is
     * null. Reads the root of its spatial index: call it off the main thread.
     *
     * @throws IllegalArgumentException when there is no such table, or its
     *   features are in a system the map cannot show as it is
     */
    fun featureTable(tableName: String? = null): GeoPackageFeatureTable {
        val tables = featureTables()
        val content =
            (
                if (tableName !=
                    null
                ) {
                    tables.find { it.tableName.equals(tableName, ignoreCase = true) }
                } else {
                    tables.firstOrNull()
                }
            )
                ?: throw IllegalArgumentException(
                    if (tableName !=
                        null
                    ) {
                        "no feature table named $tableName"
                    } else {
                        "the GeoPackage has no feature table"
                    },
                )
        val column = geometryColumn(content.tableName)!!
        return GeoPackageFeatureTable.create(database, content, column, srs[column.srsId])
    }

    override fun close() {
        database.close()
    }

    companion object {
        /**
         * Opens the GeoPackage at [location]: an `http(s)://` URL, a
         * `file://` URL or a path on the device.
         *
         * @param headers sent with every HTTP request, for auth tokens
         * @throws SqliteFormatException when the file is not SQLite, or has
         *   no `gpkg_contents` table
         */
        @JvmStatic
        @JvmOverloads
        fun open(
            location: String,
            headers: Map<String, String> = emptyMap(),
        ): GeoPackage = from(SqliteDatabase.open(location, headers))

        /** Opens the GeoPackage read through [source]. */
        @JvmStatic
        @JvmOverloads
        fun open(
            source: PMTilesByteSource,
            readAheadBytes: Int = 64 * 1024,
            cacheBytes: Long = 16L * 1024 * 1024,
        ): GeoPackage = from(SqliteDatabase.open(source, readAheadBytes, cacheBytes))

        private fun from(database: SqliteDatabase): GeoPackage {
            try {
                if (database.table("gpkg_contents") == null || database.table("gpkg_spatial_ref_sys") == null) {
                    throw SqliteFormatException(
                        "not a GeoPackage: it has no gpkg_contents or gpkg_spatial_ref_sys table",
                    )
                }
                val contents =
                    database
                        .rows("gpkg_contents")
                        .map { row ->
                            val v = row.values
                            val minX = num(v["min_x"])?.toDouble()
                            val minY = num(v["min_y"])?.toDouble()
                            val maxX = num(v["max_x"])?.toDouble()
                            val maxY = num(v["max_y"])?.toDouble()
                            GeoPackageContent(
                                tableName = v["table_name"].toString(),
                                dataType = v["data_type"].toString(),
                                identifier = v["identifier"] as? String,
                                description = v["description"] as? String,
                                bounds =
                                    if (minX != null && minY != null && maxX != null && maxY != null) {
                                        GeoPackageBounds(minX, minY, maxX, maxY)
                                    } else {
                                        null
                                    },
                                srsId = num(v["srs_id"])?.toLong(),
                            )
                        }.toList()
                val srs =
                    database
                        .rows("gpkg_spatial_ref_sys")
                        .mapNotNull { row ->
                            val v = row.values
                            val srsId = num(v["srs_id"])?.toLong() ?: return@mapNotNull null
                            GeoPackageSpatialRefSys(
                                srsId = srsId,
                                name = v["srs_name"]?.toString() ?: "",
                                organization = v["organization"]?.toString() ?: "",
                                organizationCoordsysId = num(v["organization_coordsys_id"])?.toLong() ?: -1,
                                definition = v["definition"]?.toString() ?: "undefined",
                            )
                        }.associateBy { it.srsId }
                val geometryColumns =
                    if (database.table("gpkg_geometry_columns") == null) {
                        emptyList()
                    } else {
                        database
                            .rows("gpkg_geometry_columns")
                            .map { row ->
                                val v = row.values
                                GeoPackageGeometryColumn(
                                    tableName = v["table_name"].toString(),
                                    columnName = v["column_name"].toString(),
                                    geometryTypeName = v["geometry_type_name"]?.toString() ?: "GEOMETRY",
                                    srsId = num(v["srs_id"])?.toLong() ?: 0,
                                )
                            }.toList()
                    }
                return GeoPackage(database, contents, srs, geometryColumns)
            } catch (e: Throwable) {
                database.close()
                throw e
            }
        }

        private fun num(value: Any?): Number? = value as? Number
    }
}
