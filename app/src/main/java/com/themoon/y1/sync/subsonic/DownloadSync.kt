package com.themoon.y1.sync.subsonic

/**
 * Brings the downloaded lists ([DownloadStore]) to what the server has now. A playlist that syncs by itself, and an album,
 * get the songs of the server. A playlist that was downloaded once, and single songs, only lose the songs that the
 * server does not have any more. With [run]'s removes = false, nothing is removed. An error of the connection stops the sync, and what was not asked stays as it is.
 */
object DownloadSync {

    /** With this many lists that are all gone at once, the server has a problem (its music folder is not there). */
    private const val ALL_GONE = 3

    fun run(store: DownloadStore, library: SubsonicLibrary, now: Long, removes: Boolean = true) {
        val lists = store.lists()
        val goneLists = ArrayList<String>()
        for (list in lists) {
            val follows = list.auto || list.kind == DownloadList.Kind.ALBUM
            if (!removes && !follows) continue // it only loses songs
            if (list.kind == DownloadList.Kind.SONGS) {
                goneSongs(list, emptySet(), library)?.let { store.markGone(list.key, it) }
                continue
            }
            val content = try {
                if (list.kind == DownloadList.Kind.ALBUM) library.albumSongs(list.id) else library.playlistSongs(list.id)
            } catch (e: SubsonicException) {
                if (e.code != SubsonicLibrary.NOT_FOUND) throw e
                goneLists += list.key
                continue
            }
            if (follows) store.sync(list.key, content, now, removes)
            else goneSongs(list, content.mapTo(HashSet()) { it.id }, library)?.let { store.markGone(list.key, it) }
        }
        if (!removes) return
        val asked = lists.count { it.kind != DownloadList.Kind.SONGS }
        if (asked < ALL_GONE || goneLists.size < asked) goneLists.forEach(store::markListGone)
    }

    /** The songs of [list] that the server does not have; null when it has none of several: a problem of the server. */
    private fun goneSongs(list: DownloadList, there: Set<String>, library: SubsonicLibrary): Set<String>? {
        // The id of a song that is only in an Aurral playlist goes with the playlist, not with the song
        val ask = list.songs.filter { it !in there && !it.startsWith("shared-song:") && !it.startsWith("flow-song:") }
        val gone = ask.filterTo(HashSet()) { library.isGone(it) }
        return if (there.isEmpty() && list.songs.size >= ALL_GONE && gone.size == list.songs.size) null else gone
    }
}
