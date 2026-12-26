package io.legado.server.mobi.utils

import java.nio.ByteBuffer
import java.nio.charset.Charset

private const val MAX_MOBI_ALLOC_BYTES = 32 * 1024 * 1024

private fun ByteBuffer.checkRange(offset: Int, byteLength: Long) {
    require(offset >= 0) { "Negative MOBI buffer offset: $offset" }
    require(byteLength >= 0L && byteLength <= MAX_MOBI_ALLOC_BYTES) {
        "MOBI field length out of bounds: $byteLength"
    }
    require(offset.toLong() + byteLength <= limit().toLong()) {
        "MOBI buffer truncated: offset=$offset len=$byteLength limit=${limit()}"
    }
}

fun ByteBuffer.readByteArray(offset: Int, len: Int): ByteArray {
    checkRange(offset, len.toLong())
    position(offset)
    val b = ByteArray(len)
    get(b)
    return b
}

fun ByteBuffer.readByteArray(len: Int): ByteArray {
    checkRange(position(), len.toLong())
    val b = ByteArray(len)
    get(b)
    return b
}

fun ByteBuffer.readIntArray(offset: Int, len: Int): IntArray {
    require(len >= 0) { "Negative MOBI int array length: $len" }
    checkRange(offset, len.toLong() * 4L)
    position(offset)
    return IntArray(len) {
        getInt()
    }
}

fun ByteBuffer.readUInt16Array(offset: Int, len: Int): IntArray {
    require(len >= 0) { "Negative MOBI uint16 array length: $len" }
    checkRange(offset, len.toLong() * 2L)
    position(offset)
    return IntArray(len) {
        getShort() and 0xFFFF
    }
}

fun ByteBuffer.readString(len: Int): String {
    return String(readByteArray(len))
}

fun ByteBuffer.readString(offset: Int, len: Int): String {
    return String(readByteArray(offset, len))
}

fun ByteBuffer.readString(offset: Int, len: Int, charset: Charset): String {
    return String(readByteArray(offset, len), charset)
}

fun ByteBuffer.readUInt8(offset: Int): Int {
    checkRange(offset, 1L)
    position(offset)
    return get() and 0xFF
}

fun ByteBuffer.readUInt8(): Int {
    checkRange(position(), 1L)
    return get() and 0xFF
}

fun ByteBuffer.readUInt16(offset: Int): Int {
    checkRange(offset, 2L)
    position(offset)
    return getShort() and 0xFFFF
}

fun ByteBuffer.readUInt32(offset: Int): Int {
    checkRange(offset, 4L)
    position(offset)
    return getInt()
}

fun ByteBuffer.readUInt32(): Int {
    checkRange(position(), 4L)
    return getInt()
}

fun ByteBuffer.readUInt64(offset: Int): Long {
    checkRange(offset, 8L)
    position(offset)
    return getLong()
}
