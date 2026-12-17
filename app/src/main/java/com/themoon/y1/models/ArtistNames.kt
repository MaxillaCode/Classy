package com.themoon.y1.models

import java.util.concurrent.ConcurrentHashMap

/**
 * The artists of a multi-artist tag. A tag with several values (Vorbis ARTIST twice, ID3v2.4 null-separated) is
 * read as one string with ";" or a null byte between the names, e.g. "Beau Black;Alex Cartana".
 *
 * Only those separators split: "," "&" and "/" are part of names such as "Earth, Wind & Fire" and "AC/DC".
 */
object ArtistNames {
    private val SEPARATORS = Regex("[;\\u0000]+")
    private val cache = ConcurrentHashMap<String, List<String>>()

    /** The names in [raw], trimmed, without empty ones or case-insensitive repeats. A blank [raw] gives no names. */
    fun split(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        cache[raw]?.let { return it }
        val seen = ignoringCase()
        val names = raw.split(SEPARATORS).map { it.trim() }
            .filter { it.isNotEmpty() && seen.add(it) }
        cache[raw] = names
        return names
    }

    /** [names] with one entry for each name ignoring case: the first spelling stays. */
    fun distinctIgnoringCase(names: Iterable<String>): List<String> {
        val seen = ignoringCase()
        return names.filter { seen.add(it) }
    }

    /**
     * A set that treats names as equal by the same rule as `equals(ignoreCase = true)` in [contains] (character by
     * character), so a name that matches the same songs is never listed twice (also "Σ" and "ς", which differ after
     * lowercase()).
     */
    private fun ignoringCase() = java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER)

    /** A guest in an artist tag: "Teddy Swims feat. U2", "Teddy Swims (ft. U2)". Without the dot, only in lower case. */
    private val GUEST = Regex("\\s+[(\\[]?\\s*(?:(?i:feat\\.|ft\\.|featuring)|feat|ft)\\s+\\S.*$")

    /** [name] without its guests: "Teddy Swims" for "Teddy Swims feat. U2". */
    fun main(name: String): String {
        // Most names have no guest: the slow expression only for those that can have one
        if (!name.contains("ft", ignoreCase = true) && !name.contains("feat", ignoreCase = true)) return name
        return name.replace(GUEST, "").trim().ifEmpty { name }
    }

    /** The names of [raw] for the artist lists, without guests: a song with a guest is under its main artist. */
    fun listed(raw: String?): List<String> = distinctIgnoringCase(split(raw).map(::main))

    /** The names of [raw] for a label: "Beau Black, Alex Cartana". */
    fun display(raw: String?): String = split(raw).joinToString(", ")

    /** True if [target] is one of the names in [raw], with or without its guests, or all of [raw] (ignoring case). */
    fun contains(raw: String?, target: String?): Boolean {
        val t = target?.trim()
        if (t.isNullOrEmpty() || raw == null) return false
        return raw.trim().equals(t, ignoreCase = true) || split(raw).any { it.equals(t, ignoreCase = true) || main(it).equals(t, ignoreCase = true) }
    }
}
