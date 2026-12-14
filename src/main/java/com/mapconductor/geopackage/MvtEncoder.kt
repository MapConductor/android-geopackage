package com.mapconductor.geopackage

import java.io.ByteArrayOutputStream

/**
 * Writes Mapbox Vector Tiles (spec 2.1): a layer per name, features with
 * integer geometry in tile units and attributes as shared keys and values.
 * https://github.com/mapbox/vector-tile-spec/tree/master/2.1
 *
 * Byte for byte what js-sdk-core's `encodeMvt` writes for the same input.
 */
internal object MvtEncoder {
    /** 1 point, 2 line string, 3 polygon. */
    class Feature(
        val id: Long?,
        val type: Int,
        /**
         * In tile units, already clipped and rounded, flat x, y pairs. Points:
         * one part per point. Lines: one part per line. Polygons: rings, each
         * exterior ring (positive area, y down) followed by its holes (negative
         * area), not closed -- the closing point is implied.
         */
        val parts: List<LongArray>,
        val properties: Map<String, Any?>,
    )

    class Layer(
        val name: String,
        val extent: Int,
        val features: List<Feature>,
    )

    /** The tile holding [layers]; layers without features are left out. */
    fun encode(layers: List<Layer>): ByteArray {
        val tile = Writer()
        for (layer in layers) {
            if (layer.features.isEmpty()) continue
            val body = Writer()
            body.tag(15, 0)
            body.varint(2)
            body.message(1, layer.name.toByteArray(Charsets.UTF_8))
            val keys = LinkedHashMap<String, Int>()
            val values = HashMap<String, Int>()
            val valueBodies = ArrayList<ByteArray>()
            for (feature in layer.features) {
                val geometry = geometryOf(feature)
                if (geometry.isEmpty()) continue
                val tags = ArrayList<Long>()
                for ((key, raw) in feature.properties) {
                    val value = jsValue(raw) ?: continue
                    val keyIndex = keys.getOrPut(key) { keys.size }
                    val valueKey = valueKey(value)
                    val valueIndex =
                        values.getOrPut(valueKey) {
                            valueBodies.add(encodeValue(value))
                            values.size
                        }
                    tags.add(keyIndex.toLong())
                    tags.add(valueIndex.toLong())
                }
                val f = Writer()
                val id = feature.id
                if (id != null && id in 0..MAX_SAFE_INTEGER) {
                    f.tag(1, 0)
                    f.varint(id)
                }
                f.packed(2, tags)
                f.tag(3, 0)
                f.varint(feature.type.toLong())
                f.packed(4, geometry)
                body.message(2, f.finish())
            }
            for (key in keys.keys) body.message(3, key.toByteArray(Charsets.UTF_8))
            for (value in valueBodies) body.message(4, value)
            body.tag(5, 0)
            body.varint(layer.extent.toLong())
            tile.message(3, body.finish())
        }
        return tile.finish()
    }

    private const val MAX_SAFE_INTEGER = 9007199254740991L

    /**
     * A value as JavaScript would hold it: one kind of number. Null for what
     * is not written -- null, and numbers that are not finite.
     */
    private fun jsValue(value: Any?): Any? =
        when (value) {
            null -> null
            is String -> value
            is Boolean -> value
            is Number -> value.toDouble().takeIf { it.isFinite() }
            else -> value.toString()
        }

    private fun isSafeInteger(value: Double): Boolean =
        value == Math.floor(value) && Math.abs(value) <= MAX_SAFE_INTEGER

    /** What tells two values apart: JavaScript's `typeof` and `String()`. */
    private fun valueKey(value: Any): String =
        when (value) {
            is String -> "string:$value"
            is Boolean -> "boolean:$value"
            is Double -> "number:" + if (isSafeInteger(value)) value.toLong().toString() else value.toString()
            else -> "other:$value"
        }

    private fun encodeValue(value: Any): ByteArray {
        val w = Writer()
        when (value) {
            is String -> w.message(1, value.toByteArray(Charsets.UTF_8))
            is Boolean -> {
                w.tag(7, 0)
                w.varint(if (value) 1 else 0)
            }
            is Double ->
                if (isSafeInteger(value)) {
                    val whole = value.toLong()
                    if (whole >= 0) {
                        w.tag(5, 0)
                        w.varint(whole)
                    } else {
                        w.tag(6, 0)
                        w.varint(zigzag(whole))
                    }
                } else {
                    w.tag(3, 1)
                    w.double(value)
                }
        }
        return w.finish()
    }

    private fun zigzag(value: Long): Long = if (value >= 0) value * 2 else -value * 2 - 1

    private fun command(
        id: Int,
        count: Int,
    ): Long = ((id and 7) or (count shl 3)).toLong()

    /** The geometry commands of a feature. */
    private fun geometryOf(feature: Feature): List<Long> {
        val out = ArrayList<Long>()
        var cx = 0L
        var cy = 0L

        fun moveTo(
            x: Long,
            y: Long,
        ) {
            out.add(zigzag(x - cx))
            out.add(zigzag(y - cy))
            cx = x
            cy = y
        }
        if (feature.type == 1) {
            val points = feature.parts.filter { it.size >= 2 }
            if (points.isEmpty()) return out
            out.add(command(1, points.size))
            for (point in points) moveTo(point[0], point[1])
            return out
        }
        for (part in feature.parts) {
            val count = part.size / 2
            if (count < (if (feature.type == 2) 2 else 3)) continue
            out.add(command(1, 1))
            moveTo(part[0], part[1])
            out.add(command(2, count - 1))
            var i = 2
            while (i < part.size) {
                moveTo(part[i], part[i + 1])
                i += 2
            }
            if (feature.type == 3) out.add(command(7, 1))
        }
        return out
    }

    /** Just what MVT needs of protobuf. */
    private class Writer {
        private val out = ByteArrayOutputStream(1024)

        fun varint(value: Long) {
            var v = value
            while (v >= 0x80 || v < 0) {
                out.write(((v and 0x7f) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }

        fun tag(
            field: Int,
            wire: Int,
        ) = varint((field * 8 + wire).toLong())

        fun double(value: Double) {
            val bits = java.lang.Double.doubleToRawLongBits(value)
            for (i in 0 until 8) out.write(((bits ushr (8 * i)) and 0xff).toInt())
        }

        /** A length-delimited field. */
        fun message(
            field: Int,
            bytes: ByteArray,
        ) {
            tag(field, 2)
            varint(bytes.size.toLong())
            out.write(bytes)
        }

        fun packed(
            field: Int,
            values: List<Long>,
        ) {
            if (values.isEmpty()) return
            val body = Writer()
            for (value in values) body.varint(value)
            message(field, body.finish())
        }

        fun finish(): ByteArray = out.toByteArray()
    }
}
