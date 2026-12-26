package io.legado.server.mobi

import io.legado.server.mobi.utils.readString
import io.legado.server.mobi.utils.readUInt16
import io.legado.server.mobi.utils.readUInt32
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

class PDBFile(file: File) : Closeable {
    private val raf: RandomAccessFile = RandomAccessFile(file, "r")
    private val fc: FileChannel = raf.channel
    private val offsets: IntArray
    val name: String
    val type: String
    val creator: String
    val recordCount: Int

    init {
        try {
            var buffer = ByteBuffer.allocate(79)
            readFully(buffer, 0L)
            name = buffer.readString(0, 32)
            type = buffer.readString(60, 4)
            creator = buffer.readString(64, 4)
            recordCount = buffer.readUInt16(76)
            require(recordCount in 1..1_000_000) { "Invalid PDB record count: $recordCount" }

            buffer = ByteBuffer.allocate(recordCount * 8)
            readFully(buffer, 78L)
            offsets = IntArray(recordCount) {
                buffer.readUInt32(it * 8)
            }
        } catch (error: Throwable) {
            runCatching { close() }
            throw error
        }
    }

    private fun readFully(buffer: ByteBuffer, startPosition: Long) {
        var pos = startPosition
        while (buffer.hasRemaining()) {
            val read = fc.read(buffer, pos)
            if (read <= 0) break
            pos += read
        }
    }

    fun getRecordData(index: Int): ByteBuffer {
        if (index !in 0..<recordCount) {
            throw IndexOutOfBoundsException("Record index out of bounds: $index")
        }
        val start = offsets[index].toLong() and 0xFFFFFFFFL
        val end = if (index + 1 < recordCount) {
            offsets[index + 1].toLong() and 0xFFFFFFFFL
        } else {
            fc.size()
        }
        val len = (end - start).coerceAtLeast(0L)
        require(len <= 64L * 1024 * 1024) { "PDB record $index exceeds safety limit ($len bytes)" }
        val buffer = ByteBuffer.allocate(len.toInt())
        readFully(buffer, start)
        buffer.position(0)
        return buffer
    }

    override fun close() {
        runCatching { fc.close() }
        runCatching { raf.close() }
    }
}
