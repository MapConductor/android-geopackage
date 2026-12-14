package com.mapconductor.geopackage

import com.mapconductor.geopackage.sqlite.SqliteDatabase
import java.nio.ByteBuffer
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow

/**
 * A feature table's spatial index (the `gpkg_rtree_index` extension), read
 * from the shadow table SQLite keeps it in.
 *
 * An R-tree is a SQLite virtual table, so its rows are not in a B-tree of its
 * own: they are nodes in `rtree_<table>_<column>_node`, one blob per node, by
 * node number, with the root at 1. A node is a big-endian depth (meaningful
 * on the root only), a cell count, and cells of a 64-bit id and the box as
 * four 32-bit floats -- min x, max x, min y, max y. In a leaf the id is the
 * feature's rowid; above, it is a child node's number.
 * https://sqlite.org/src/file/ext/rtree/rtree.c
 *
 * The floats are rounded outwards when written, so a box found here may be a
 * little larger than the feature's own: a search can only find too much,
 * never too little.
 *
 * js-sdk-core's `GeoPackageRTree` and ios-geopackage's are the same class.
 */
class GeoPackageRTree private constructor(
    private val database: SqliteDatabase,
    private val nodeTable: String,
    /** Levels below the root; 0 when the root is a leaf. */
    val depth: Int,
    /** Cells in the root. */
    val rootCells: Int,
    /** Most cells a node can hold, from the node size. */
    val capacity: Int,
) {
    /**
     * About how many features the index holds, from the root alone: a guess
     * good to an order of magnitude, for choosing zoom levels without reading
     * the tree.
     */
    fun estimateCount(): Double {
        // Nodes run about two thirds full.
        return rootCells * max(2.0, capacity * 0.67).pow(depth)
    }

    /**
     * The rowids of the features whose boxes meet [box], in no particular
     * order. The nodes of a level are read together, so a search costs about
     * one round of reads per level.
     *
     * @throws java.io.IOException when a node cannot be read now
     */
    fun search(box: GeoPackageEnvelope): List<Long> {
        var level = listOf(1L)
        for (d in depth downTo 0) {
            val next = ArrayList<Long>()
            val nodes = GeoPackageReads.all(level) { node -> database.row(nodeTable, node) }
            for (node in nodes) {
                val data = node?.values?.get("data") as? ByteArray
                if (data == null || data.size < 4) throw IllegalStateException("$nodeTable is missing a node")
                val view = ByteBuffer.wrap(data)
                val cells = view.getShort(2).toInt() and 0xffff
                for (i in 0 until cells) {
                    val at = 4 + i * CELL_BYTES
                    if (at + CELL_BYTES > data.size) break
                    val minX = view.getFloat(at + 8)
                    val maxX = view.getFloat(at + 12)
                    val minY = view.getFloat(at + 16)
                    val maxY = view.getFloat(at + 20)
                    if (maxX < box.minX || minX > box.maxX || maxY < box.minY || minY > box.maxY) continue
                    next.add(view.getLong(at))
                }
            }
            if (d == 0) return next
            level = next
            if (level.isEmpty()) return emptyList()
        }
        return emptyList()
    }

    companion object {
        /** A cell: the 64-bit id and four 32-bit floats. */
        private const val CELL_BYTES = 8 + 4 * 4

        /** The index of [column] in [table], or null when the file has none. */
        @JvmStatic
        fun open(
            database: SqliteDatabase,
            table: String,
            column: String,
        ): GeoPackageRTree? {
            val nodeTable = "rtree_${table}_${column}_node"
            if (database.table(nodeTable) == null) return null
            val data = database.row(nodeTable, 1)?.values?.get("data") as? ByteArray
            if (data == null || data.size < 4) return null
            val view = ByteBuffer.wrap(data)
            return GeoPackageRTree(
                database,
                nodeTable,
                view.getShort(0).toInt() and 0xffff,
                view.getShort(2).toInt() and 0xffff,
                floor((data.size - 4).toDouble() / CELL_BYTES).toInt(),
            )
        }
    }
}
