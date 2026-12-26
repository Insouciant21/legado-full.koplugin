package io.legado.server.mobi.entities

import io.legado.server.mobi.utils.SparseArray

data class IndexData(
    val table: List<IndexEntry>,
    val cncx: SparseArray<String>
)
