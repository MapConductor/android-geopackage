# MapConductor GeoPackage

`android-geopackage` reads [GeoPackage](https://www.geopackage.org/) files for MapConductor map
views. A GeoPackage is a SQLite file; it is read here a page at a time by its own read-only SQLite
reader (`SqliteDatabase`) rather than the platform's SQLite, which can only open a file on the
device. So the same call opens a file on the device or a remote one over HTTP `Range` requests, and
a remote file can be any size and is never downloaded whole. The byte sources (HTTP, file) are
`android-pmtiles`'.

- **Tile tables** (PNG, JPEG, WebP) in Web Mercator are shown with `GeoPackageRasterLayer` on every
  map: the tiles are handed to the map through MapConductor's local tile server, as they are stored.
- Tiles in another projection (EPSG:4326, a national grid, …) are refused through `onError` rather
  than drawn in the wrong place. Feature tables and vector tiles are not shown yet.

js-sdk-core's `GeoPackage` / `SqliteDatabase` are the same code on the web.

## Raster layer

```kotlin
MapView(state = mapViewState) {
    GeoPackageRasterLayer(url = "https://example.com/aerial.gpkg")
}
```

`url` is an `http(s)://` URL, a `file://` URL or a path on the device. `table` picks a tile table
(the first one in `gpkg_contents` otherwise). The layer uses the zoom levels that line up with the
Web Mercator XYZ grid: every level of a GDAL `TILING_SCHEME=GoogleMapsCompatible` file, and the
aligned levels of a pyramid fitted to its data. Where the table has no tile the map gets a
transparent one; a read that fails is retried.

To make a suitable file with GDAL:

```shell
# An alpha band keeps the edges of the image transparent rather than black.
gdalbuildvrt -addalpha input.vrt input.tif
gdal_translate -of GPKG input.vrt output.gpkg -co TILING_SCHEME=GoogleMapsCompatible -co TILE_FORMAT=AUTO
gdaladdo output.gpkg 2 4 8 16
```

## Reading a GeoPackage directly

```kotlin
GeoPackage.open("https://example.com/aerial.gpkg").use { gp -> // does I/O
    gp.contents()                       // gpkg_contents
    val pyramid = gp.tilePyramid()      // the first tile table, through the XYZ grid
    val tile: ByteArray? = pyramid.getTile(z = 15, x = 29105, y = 12902) // null = no tile
}
```

`gp.database` is the `SqliteDatabase` underneath: `rows(table)`, `row(table, rowid)` and
`lookup(table, mapOf(column to value))` through an index. A lookup that no index serves is refused
rather than turned into a scan, which on a remote file would read all of it.

Not read: changes still in a `-wal` file (the main file is read as of its last checkpoint),
WITHOUT ROWID tables and indexes on expressions.

## Tests

```shell
./gradlew :android-geopackage:testDebugUnitTest
# also compare real GeoPackages (every tile against SQLite):
./gradlew :android-geopackage:testDebugUnitTest -Pgeopackage.fixture=<dir of .gpkg files>
```

The fixtures are written with SQLite itself (sqlite-jdbc, test only), and every row and lookup is
compared with what SQLite reads back.
