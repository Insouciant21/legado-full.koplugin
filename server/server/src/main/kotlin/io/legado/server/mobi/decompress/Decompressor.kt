package io.legado.server.mobi.decompress

interface Decompressor {

    fun decompress(data: ByteArray): ByteArray

}
