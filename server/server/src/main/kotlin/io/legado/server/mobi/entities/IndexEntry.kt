package io.legado.server.mobi.entities

import io.legado.server.mobi.utils.SparseArray

data class IndexEntry(
    val label: String,
    val tags: List<IndexTag>,
    val tagMap: SparseArray<IndexTag>
)
