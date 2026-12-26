package io.legado.server.mobi.decompress

import io.legado.server.mobi.MobiBook
import io.legado.server.mobi.entities.MobiHeader
import io.legado.server.mobi.utils.readIntArray
import io.legado.server.mobi.utils.readString
import io.legado.server.mobi.utils.readUInt16
import io.legado.server.mobi.utils.readUInt32
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.min

private const val MAX_HUFF_OUTPUT_BYTES = 16 * 1024 * 1024
private const val MAX_HUFF_RECURSION_DEPTH = 32
private const val MAX_CDIC_ENTRIES = 1_000_000

@Suppress("SpellCheckingInspection")
class HuffcdicDecompressor(
    mobiBook: MobiBook,
    mobiHeader: MobiHeader,
) : Decompressor {

    private val magic: String
    private val offset1: Int
    private val offset2: Int
    private val table1: IntArray
    private val mincodeTable = LongArray(33)
    private val maxcodeTable = LongArray(33)
    private val dictionary = arrayListOf<CDICEntry>()

    init {
        val huff = mobiBook.getRecord(mobiHeader.huffcdic)
        magic = huff.readString(0, 4)
        if (magic != "HUFF") error("Invalid HUFF record")
        offset1 = huff.readUInt32(8)
        offset2 = huff.readUInt32(12)

        table1 = huff.readIntArray(offset1, 256)

        require(offset2 >= 0 && offset2.toLong() + 32L * 8L <= huff.limit().toLong()) {
            "Invalid HUFF min/max table offset: $offset2"
        }
        huff.position(offset2)

        for (i in 1..32) {
            val mincode = huff.readUInt32().toLong() and 0xFFFFFFFFL
            val maxcode = huff.readUInt32().toLong() and 0xFFFFFFFFL
            mincodeTable[i] = mincode shl (32 - i)
            maxcodeTable[i] = ((maxcode + 1) shl (32 - i)) - 1
        }

        require(mobiHeader.numHuffcdic in 1..1024) { "Invalid HUFF/CDIC record count: ${mobiHeader.numHuffcdic}" }
        for (i in 1..<mobiHeader.numHuffcdic) {
            val record = mobiBook.getRecord(mobiHeader.huffcdic + i)
            val cdicMagic = record.readString(0, 4)
            if (cdicMagic != "CDIC") error("Invalid CDIC record")
            val length = record.readUInt32(4)
            val numEntries = record.readUInt32(8)
            val codeLength = record.readUInt32(12)
            require(codeLength in 1..20) { "Invalid CDIC codeLength: $codeLength" }
            require(numEntries in 0..MAX_CDIC_ENTRIES) { "Invalid CDIC numEntries: $numEntries" }
            require(length >= 0 && length <= record.limit()) { "Invalid CDIC header length: $length" }

            val remaining = (numEntries - dictionary.size).coerceAtLeast(0)
            val n = min(1 shl codeLength, remaining)

            record.position(length)
            val buffer = record.slice()
            for (j in 0..<n) {
                val offset = buffer.readUInt16(j * 2)
                val x = buffer.readUInt16(offset)
                val len = x and 0x7fff
                val decompressed = x and 0x8000 != 0
                require(offset + 2 + len <= buffer.limit()) { "Truncated CDIC entry" }
                val data = ByteArray(len)
                buffer.position(offset + 2)
                buffer.get(data)
                dictionary.add(CDICEntry(data, decompressed))
            }
        }
    }

    override fun decompress(data: ByteArray): ByteArray = decompressInternal(data, 0)

    private fun decompressInternal(data: ByteArray, depth: Int): ByteArray {
        require(depth <= MAX_HUFF_RECURSION_DEPTH) { "HUFF/CDIC decompression recursion depth exceeded" }
        val bos = ByteArrayOutputStream()
        val buffer = ByteBuffer.wrap(data)

        var bitsleft = data.size * 8
        var pos = 0
        var x = buffer.readUIntX(pos, 8)
        var bitcount = 32

        while (bitsleft > 0) {
            if (bitcount <= 0) {
                pos += 4
                if (pos > data.size) break
                x = buffer.readUIntX(pos, 8)
                bitcount += 32
            }

            val code = (x ushr bitcount) and ((1L shl 32) - 1)
            val t1Index = ((code ushr 24) and 0xFFL).toInt()
            val t1 = table1[t1Index]
            var codelen = t1 and 0x1f
            var maxcode = (((t1.toLong() ushr 8) + 1L) shl (32 - codelen)) - 1L

            if (t1 and 0x80 == 0) {
                if (codelen < 1) codelen = 1
                while (codelen < 32 && code < mincodeTable[codelen]) {
                    codelen++
                }
                maxcode = maxcodeTable[codelen]
            }

            if (codelen !in 1..32) error("Invalid HUFF code length: $codelen")

            bitcount -= codelen
            bitsleft -= codelen

            if (bitsleft < 0) {
                break
            }

            val index = ((maxcode - code) ushr (32 - codelen)).toInt()
            if (index !in dictionary.indices) error("HUFF/CDIC dictionary index out of bounds: $index")
            val entry = dictionary[index]
            if (!entry.decompressed) {
                entry.data = decompressInternal(entry.data, depth + 1)
                entry.decompressed = true
            }

            if (bos.size() + entry.data.size > MAX_HUFF_OUTPUT_BYTES) {
                error("HUFF/CDIC decompressed record exceeds ${MAX_HUFF_OUTPUT_BYTES / 1024 / 1024} MiB limit")
            }
            bos.write(entry.data)
        }

        return bos.toByteArray()
    }

    private fun ByteBuffer.readUIntX(offset: Int, maxlen: Int): Long {
        if (offset < 0 || offset >= limit()) return 0L
        position(offset)
        var value = 0L
        var i = maxlen
        var bytesLeft = limit() - position()
        while (i-- > 0 && bytesLeft-- > 0) {
            value = value or ((get().toLong() and 0xFF) shl (i * 8))
        }
        return value
    }

    data class CDICEntry(
        var data: ByteArray,
        var decompressed: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false
            other as CDICEntry
            if (!data.contentEquals(other.data)) return false
            return decompressed == other.decompressed
        }

        override fun hashCode(): Int {
            var result = data.contentHashCode()
            result = 31 * result + decompressed.hashCode()
            return result
        }
    }
}
