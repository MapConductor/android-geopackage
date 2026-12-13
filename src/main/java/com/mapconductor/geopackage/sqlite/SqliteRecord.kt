package com.mapconductor.geopackage.sqlite

import java.nio.ByteBuffer
import java.nio.charset.Charset

/*
 * The bytes of SQLite's file format below the B-tree: varints, records and the
 * order between values. https://www.sqlite.org/fileformat2.html#record_format
 *
 * A value is `null`, a [Long], a [Double], a [String] or a [ByteArray].
 *
 * js-sdk-core's `SqliteRecord.ts` is the same code.
 */

/** The database's text encoding, from byte 56 of the header. */
enum class SqliteTextEncoding(
    internal val charset: Charset,
) {
    UTF_8(Charsets.UTF_8),
    UTF_16LE(Charsets.UTF_16LE),
    UTF_16BE(Charsets.UTF_16BE),
}

/**
 * The varint at [offset]: 1 to 9 bytes, big-endian, seven bits a byte except
 * the ninth, which gives all eight. A 64-bit two's complement integer, so a
 * negative rowid is nine bytes.
 *
 * @return the value, and the number of bytes it took
 */
internal fun readVarint(
    bytes: ByteArray,
    offset: Int,
): Pair<Long, Int> {
    var value = 0L
    for (i in 0 until 8) {
        val index = offset + i
        if (index >= bytes.size) throw SqliteFormatException("varint runs past the end of the page")
        val byte = bytes[index].toInt() and 0xff
        value = (value shl 7) or (byte and 0x7f).toLong()
        if (byte and 0x80 == 0) return value to i + 1
    }
    val last = offset + 8
    if (last >= bytes.size) throw SqliteFormatException("varint runs past the end of the page")
    value = (value shl 8) or (bytes[last].toLong() and 0xff)
    return value to 9
}

/** The file is not a SQLite database, or not one this reader can read. */
class SqliteFormatException(
    message: String,
) : java.io.IOException(message)

/**
 * The values of a record: a header of serial types, then the values packed
 * one after another.
 */
internal fun decodeRecord(
    payload: ByteArray,
    encoding: SqliteTextEncoding,
): List<Any?> {
    val (headerSize, headerSizeLength) = readVarint(payload, 0)
    if (headerSize > payload.size) throw SqliteFormatException("record header is longer than the record")
    val buffer = ByteBuffer.wrap(payload)
    val values = ArrayList<Any?>()
    var typeOffset = headerSizeLength
    var bodyOffset = headerSize.toInt()
    while (typeOffset < headerSize) {
        val (serialType, length) = readVarint(payload, typeOffset)
        typeOffset += length
        val size = serialTypeSize(serialType)
        if (bodyOffset + size >
            payload.size
        ) {
            throw SqliteFormatException("record value runs past the end of the record")
        }
        values.add(readValue(buffer, payload, bodyOffset, serialType, size, encoding))
        bodyOffset += size
    }
    return values
}

private fun serialTypeSize(serialType: Long): Int =
    when (serialType) {
        0L, 8L, 9L -> 0
        1L -> 1
        2L -> 2
        3L -> 3
        4L -> 4
        5L -> 6
        6L, 7L -> 8
        10L, 11L -> throw SqliteFormatException("serial type $serialType is reserved")
        else -> (if (serialType % 2 == 0L) (serialType - 12) / 2 else (serialType - 13) / 2).toInt()
    }

private fun readValue(
    buffer: ByteBuffer,
    payload: ByteArray,
    offset: Int,
    serialType: Long,
    size: Int,
    encoding: SqliteTextEncoding,
): Any? =
    when (serialType) {
        0L -> null
        1L -> payload[offset].toLong()
        2L -> buffer.getShort(offset).toLong()
        3L ->
            (payload[offset].toLong() shl 16) or
                ((payload[offset + 1].toLong() and 0xff) shl 8) or
                (payload[offset + 2].toLong() and 0xff)
        4L -> buffer.getInt(offset).toLong()
        5L -> (buffer.getShort(offset).toLong() shl 32) or (buffer.getInt(offset + 2).toLong() and 0xffffffffL)
        6L -> buffer.getLong(offset)
        7L -> buffer.getDouble(offset)
        8L -> 0L
        9L -> 1L
        else -> {
            val bytes = payload.copyOfRange(offset, offset + size)
            if (serialType % 2 == 0L) bytes else String(bytes, encoding.charset)
        }
    }

/**
 * SQLite's order between two values under the BINARY collation: NULL, then
 * numbers (integers and reals compared by value), then text (by its UTF-8
 * bytes), then blobs (by bytes).
 */
internal fun compareValues(
    a: Any?,
    b: Any?,
): Int {
    val rankA = rank(a)
    val rankB = rank(b)
    if (rankA != rankB) return rankA - rankB
    return when (rankA) {
        0 -> 0
        1 -> compareNumbers(a as Number, b as Number)
        2 -> compareBytes((a as String).toByteArray(Charsets.UTF_8), (b as String).toByteArray(Charsets.UTF_8))
        else -> compareBytes(a as ByteArray, b as ByteArray)
    }
}

private fun rank(value: Any?): Int =
    when (value) {
        null -> 0
        is Long, is Int, is Double, is Float -> 1
        is String -> 2
        else -> 3
    }

private fun compareNumbers(
    a: Number,
    b: Number,
): Int =
    if ((a is Long || a is Int) && (b is Long || b is Int)) {
        a.toLong().compareTo(b.toLong())
    } else {
        a.toDouble().compareTo(b.toDouble())
    }

private fun compareBytes(
    a: ByteArray,
    b: ByteArray,
): Int {
    val length = minOf(a.size, b.size)
    for (i in 0 until length) {
        val x = a[i].toInt() and 0xff
        val y = b[i].toInt() and 0xff
        if (x != y) return x - y
    }
    return a.size - b.size
}
