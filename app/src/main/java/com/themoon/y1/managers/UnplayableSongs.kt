package com.themoon.y1.managers

/**
 * The songs that this player could not play, by a key (the path of a file, or the id of a server song). A song that the
 * decoder refuses is marked at once. One that failed for another reason (the audio output) is marked the second time. A
 * mark goes when the song plays after all. No Android code. Thread-safe. [load] and [save] keep the marks as text.
 */
class UnplayableSongs(load: () -> String, private val save: (String) -> Unit) {

    private val failures = object : LinkedHashMap<String, Int>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>): Boolean = size > MAX
    }

    init {
        for (line in load().split('\n')) {
            val count = line.substringBefore('\t').toIntOrNull() ?: continue
            failures[line.substringAfter('\t')] = count
        }
    }

    @Synchronized
    fun isMarked(key: String): Boolean = (failures[key] ?: 0) >= MARKED

    @get:Synchronized
    val isEmpty: Boolean get() = failures.isEmpty()

    /** [certain]: the decoder or the reader of the file refused it. */
    @Synchronized
    fun failed(key: String, certain: Boolean) {
        if (isMarked(key)) return
        failures[key] = if (certain) MARKED else (failures[key] ?: 0) + 1
        store()
    }

    @Synchronized
    fun played(key: String) {
        if (failures.remove(key) != null) store()
    }

    private fun store() = save(failures.entries.joinToString("\n") { "${it.value}\t${it.key}" })

    companion object {
        private const val MARKED = 2
        private const val MAX = 1000

        /** [list] without the songs that [isBad] says, but with the one at [index] (the user chose it), and its new index. */
        fun <T> playable(list: List<T>, index: Int, isBad: (T) -> Boolean): Pair<List<T>, Int> {
            val out = ArrayList<T>(list.size)
            var at = 0
            for ((i, item) in list.withIndex()) {
                if (i == index) at = out.size else if (isBad(item)) continue
                out.add(item)
            }
            return out to at
        }
    }
}
