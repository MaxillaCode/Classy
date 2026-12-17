package com.themoon.y1.sync.subsonic

import com.themoon.y1.navigation.ServerLevel

/** The rows that the user selects in the list [level] to download them together. No Android code. */
class ServerSelection(val level: ServerLevel) {
    private val keys = LinkedHashSet<String>()

    val count: Int get() = keys.size

    operator fun contains(row: ServerRow): Boolean = keyOf(row) in keys

    fun toggle(row: ServerRow) {
        val key = keyOf(row) ?: return
        if (!keys.remove(key)) keys += key
    }

    /** Selects all [rows] but those that [isHere] (they are on the player already). */
    fun selectAll(rows: List<ServerRow>, isHere: (ServerRow) -> Boolean) {
        for (row in rows) if (!isHere(row)) keyOf(row)?.let { keys += it }
    }

    fun clear() = keys.clear()

    /** The selected rows of [rows], in the order of the list. A song that a playlist has twice comes once. */
    fun of(rows: List<ServerRow>): List<ServerRow> = rows.filter { it in this }.distinctBy { keyOf(it) }

    companion object {
        /** Null for a row that cannot be downloaded (an artist). */
        fun keyOf(row: ServerRow): String? = row.song?.let { "SONG " + it.id } ?: listOf(row)?.key

        /** The album or the playlist of [row], with no songs yet, or null. */
        fun listOf(row: ServerRow): DownloadList? = when (val level = row.opens) {
            is ServerLevel.Album -> DownloadList(DownloadList.Kind.ALBUM, level.id, level.name, row.cover.orEmpty(), emptyList())
            is ServerLevel.Playlist -> DownloadList(DownloadList.Kind.PLAYLIST, level.id, level.name, row.cover.orEmpty(), emptyList())
            else -> null
        }
    }
}
