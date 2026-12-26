package io.legado.server.mobi.entities

data class ExthRecordType(
    val name: String,
    val type: String = "string",
    val many: Boolean = false
)
