package com.mapconductor.geopackage

import com.mapconductor.core.tileserver.TileProviderInterface
import com.mapconductor.core.tileserver.TileRequest

/**
 * Serves the image tiles of a GeoPackage tile table through the local tile
 * server.
 *
 * The tile goes out as it is stored -- PNG, JPEG or WebP -- so nothing is
 * decoded or drawn here. Where the table has no tile the server answers with
 * a transparent one; a read that failed is thrown, which the server answers
 * with 503 so the map asks again.
 *
 * android-pmtiles' `PMTilesTileProvider` is the same class for PMTiles, and
 * js-geopackage's `GeoPackageTileProvider` the same class on the web.
 */
class GeoPackageTileProvider(
    /** The tile table the tiles are read from. */
    val pyramid: GeoPackageTilePyramid,
) : TileProviderInterface {
    init {
        require(pyramid.format != GeoPackageTileFormat.MVT) {
            "${pyramid.content.tableName} holds vector tiles, which have no images to show; draw it with VectorTileLayer"
        }
    }

    override fun renderTile(request: TileRequest): ByteArray? = pyramid.getTile(request.z, request.x, request.y)
}
