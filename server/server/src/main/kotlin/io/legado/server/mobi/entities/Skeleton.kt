package io.legado.server.mobi.entities

data class Skeleton(
    val index: Int,
    val name: String,
    val numFrag: Int,
    val offset: Int,
    val length: Int
)
