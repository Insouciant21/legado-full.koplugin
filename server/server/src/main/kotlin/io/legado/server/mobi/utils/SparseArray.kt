package io.legado.server.mobi.utils

import java.util.TreeMap

/**
 * Pure JVM replacement for `android.util.SparseArray` used by the ported MOBI/KF8 parser.
 */
class SparseArray<E> {
    private val map = TreeMap<Int, E>()

    val size: Int
        get() = map.size

    operator fun get(key: Int): E? = map[key]

    fun get(key: Int, valueIfKeyNotFound: E): E = map[key] ?: valueIfKeyNotFound

    operator fun set(key: Int, value: E) {
        map[key] = value
    }

    fun put(key: Int, value: E) {
        map[key] = value
    }

    fun append(key: Int, value: E) {
        map[key] = value
    }

    fun containsKey(key: Int): Boolean = map.containsKey(key)

    fun indexOfKey(key: Int): Int {
        var idx = 0
        for (k in map.keys) {
            if (k == key) return idx
            idx++
        }
        return -1
    }

    fun keyAt(index: Int): Int = map.keys.elementAt(index)

    fun valueAt(index: Int): E = map.values.elementAt(index)

    fun size(): Int = map.size
}
