package dev.codediffinbox.ui

import dev.codediffinbox.git.Entry

/** Manual decisions are independent of scroll history. Only opaque diff identities persist. */
internal class ReviewedFiles(initial: List<String>) {
    private val keys = initial.toMutableSet()
    var saved: List<String> = initial
        private set

    val size get() = keys.size
    operator fun contains(entry: Entry) = entry.reviewKey?.let(keys::contains) == true

    fun toggle(entry: Entry): Boolean {
        val id = entry.reviewKey ?: return false
        if (!keys.remove(id)) {
            if (keys.size >= LIMIT) return false
            keys.add(id)
        }
        saved = keys.toList()
        return true
    }

    fun retain(entries: List<Entry>) {
        if (keys.isEmpty()) return
        val present = entries.mapNotNullTo(HashSet()) { it.reviewKey }
        if (keys.retainAll(present)) saved = keys.toList()
    }

    fun replace(current: List<String>, entries: List<Entry>) {
        keys.clear()
        keys.addAll(current)
        saved = current
        retain(entries)
    }

    fun clear() {
        keys.clear()
        saved = emptyList()
    }

    companion object {
        const val LIMIT = 2048
    }
}
