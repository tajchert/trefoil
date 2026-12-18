package com.tajchert.trefoil.core.session

/**
 * Edits a batch of shell deltas make to [source] without rebuilding it per delta: the first change copies it once, an id
 * index is built once, and an updated row replaces its old one in place (a new one is appended). Ids listed more than once
 * (an archived row beside its active one) fall back to remove-and-append, as before. [result] is [source] itself when
 * nothing changed. Not thread-safe; one per flush.
 */
internal class ShellRowEdits<T : Any>(private val source: List<T>, private val id: (T) -> String) {
    private var rows: MutableList<T>? = null
    private var index: HashMap<String, Int>? = null
    private var duplicates: MutableSet<String>? = null

    val result: List<T> get() = rows ?: source

    private fun current(): List<T> = rows ?: source
    private fun mutable(): MutableList<T> = rows ?: ArrayList(source).also { rows = it }
    private fun indexOf(key: String): Int {
        val built = index ?: HashMap<String, Int>(current().size * 2).also { map ->
            val repeated = HashSet<String>()
            current().forEachIndexed { position, row -> if (map.put(id(row), position) != null) repeated += id(row) }
            index = map; duplicates = repeated
        }
        return built[key] ?: -1
    }

    /** The row listed once under [key], or null when it is absent or listed more than once. */
    fun single(key: String): T? {
        val position = indexOf(key)
        return if (position < 0 || key in duplicates.orEmpty()) null else current()[position]
    }

    fun contains(key: String): Boolean = indexOf(key) >= 0

    /** Puts [value] where the row of its id is, or at the end; returns the row it replaced (null when appended). */
    fun upsert(value: T): T? {
        val key = id(value)
        val position = indexOf(key)
        if (position >= 0 && key !in duplicates.orEmpty()) {
            val old = current()[position]
            if (old !== value) mutable()[position] = value
            return old
        }
        if (position >= 0) removeIf { id(it) == key }
        val list = mutable()
        list += value
        index?.put(key, list.size - 1)
        return null
    }

    /** Replaces the row listed once under [key] by [value] (same id). */
    fun replace(key: String, value: T) {
        val position = indexOf(key)
        check(position >= 0 && key !in duplicates.orEmpty())
        mutable()[position] = value
    }

    /** Replaces the row at [position] of [result] by [value] (same id, so the index stays valid). */
    fun setAt(position: Int, value: T) { mutable()[position] = value }

    /** Drops every row [predicate] matches; positions shift, so the index is rebuilt on its next use. */
    fun removeIf(predicate: (T) -> Boolean) {
        if (current().none(predicate)) return
        mutable().removeAll(predicate)
        index = null; duplicates = null
    }
}
