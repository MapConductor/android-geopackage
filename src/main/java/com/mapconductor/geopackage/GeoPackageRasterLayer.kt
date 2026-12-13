package com.mapconductor.geopackage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.mapconductor.compose.MapViewScope
import com.mapconductor.compose.raster.RasterLayer
import com.mapconductor.core.map.AttributionRule
import com.mapconductor.core.raster.RasterLayerSource
import com.mapconductor.core.raster.RasterLayerState
import com.mapconductor.core.raster.TileScheme
import com.mapconductor.core.tileserver.TileServerRegistry
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Shows a tile table of a GeoPackage (PNG, JPEG or WebP tiles in Web
 * Mercator) as a raster layer.
 *
 * Works on every map: the file is read here and its tiles are handed to the
 * map through the local tile server, like any other raster layer. A remote
 * file is read a page at a time with HTTP `Range` requests, so it can be any
 * size; the server has to support ranges.
 *
 * ```kotlin
 * GeoPackageRasterLayer(url = "https://example.com/aerial.gpkg")
 * ```
 *
 * Tiles in another projection (EPSG:4326, say) are refused through
 * [onError], not drawn in the wrong place.
 *
 * android-pmtiles' `PMTilesRasterLayer` is the same component for PMTiles,
 * and react-geopackage's `GeoPackageRasterLayer` the same component on the
 * web.
 *
 * @param url an `http(s)://` URL, a `file://` URL or a path on the device
 * @param table the tile table to show; null shows the first one in `gpkg_contents`
 * @param headers sent with every request for the file
 * @param tileSize the tiles' width in pixels; null uses the table's own `tile_width`
 * @param attribution the credit to show; a GeoPackage carries none of its own
 * @param onError told when the file cannot be opened or its table cannot be shown
 */
@Composable
fun MapViewScope.GeoPackageRasterLayer(
    url: String,
    table: String? = null,
    headers: Map<String, String> = emptyMap(),
    tileSize: Int? = null,
    opacity: Float = 1.0f,
    visible: Boolean = true,
    zIndex: Int = 0,
    attribution: String? = null,
    onError: ((Throwable) -> Unit)? = null,
) {
    val tileServer = remember { TileServerRegistry.get() }
    val currentOnError by rememberUpdatedState(onError)

    var opened by remember(url, table, headers) { mutableStateOf<Opened?>(null) }

    LaunchedEffect(url, table, headers, tileSize, attribution) {
        val result =
            withContext(Dispatchers.IO) {
                runCatching { Opened.open(url, headers, table, tileSize, attribution) }
            }
        result
            .onSuccess { opened = it }
            .onFailure { currentOnError?.invoke(it) }
    }

    val current = opened ?: return

    DisposableEffect(current) {
        tileServer.register(current.routeId, current.provider)
        onDispose {
            tileServer.unregister(current.routeId)
            current.geoPackage.close()
        }
    }

    val state =
        remember(current) {
            RasterLayerState(
                id = current.routeId,
                source =
                    RasterLayerSource.UrlTemplate(
                        template = tileServer.urlTemplate(current.routeId, current.tileSize),
                        tileSize = current.tileSize,
                        minZoom = current.provider.pyramid.minZoom,
                        maxZoom = current.provider.pyramid.maxZoom,
                        attributionRules = listOfNotNull(current.attribution?.let { AttributionRule(it) }),
                        scheme = TileScheme.XYZ,
                    ),
                opacity = opacity.coerceIn(0f, 1f),
                visible = visible,
                zIndex = zIndex,
            )
        }
    LaunchedEffect(state, opacity, visible, zIndex) {
        state.opacity = opacity.coerceIn(0f, 1f)
        state.visible = visible
        state.zIndex = zIndex
    }

    RasterLayer(state = state)
}

/** A tile table opened for a raster layer, with what the layer needs to know about it. */
private class Opened(
    val geoPackage: GeoPackage,
    val provider: GeoPackageTileProvider,
    val tileSize: Int,
    val attribution: String?,
) {
    val routeId = "geopackage-${UUID.randomUUID()}"

    companion object {
        fun open(
            url: String,
            headers: Map<String, String>,
            table: String?,
            tileSize: Int?,
            attribution: String?,
        ): Opened {
            val geoPackage = GeoPackage.open(url, headers)
            try {
                val pyramid = geoPackage.tilePyramid(table)
                return Opened(geoPackage, GeoPackageTileProvider(pyramid), tileSize ?: pyramid.tileSize, attribution)
            } catch (e: Throwable) {
                geoPackage.close()
                throw e
            }
        }
    }
}
