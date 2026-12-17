package com.themoon.y1.sync.subsonic

import com.themoon.y1.core.TimeFormat
import com.themoon.y1.navigation.ServerLevel

/**
 * One row of a server list. [cover]: the cover art id; null = a plain row with no art. [time]: the length of a song at
 * the right edge. [opens]: the list that the row opens, or null. [song]: the song that the row plays, or null.
 */
data class ServerRow(
    val title: String, val line2: String = "", val cover: String? = null, val time: String? = null, val opens: ServerLevel? = null,
    val song: ServerSong? = null
)

/** The rows of the server lists. No Android code, so unit tests can check it. */
object ServerRows {

    /** Loads the rows of [level]. [songs] gives "12 Songs" and [flow] the word for an Aurral Flow, both localized. */
    fun load(level: ServerLevel, library: ServerLibrary, songs: (Int) -> String, flow: String): List<ServerRow> = when (level) {
        // The menus have fixed rows (the controller makes them)
        ServerLevel.Root, ServerLevel.Favorites, ServerLevel.Downloads -> emptyList()
        ServerLevel.Artists -> library.artists().map(::artist)
        is ServerLevel.Artist -> library.artistAlbums(level.id, level.name).map { album(it, withArtist = false) }
        ServerLevel.Albums -> library.albums().map { album(it) }
        ServerLevel.Newest -> library.newestAlbums().map { album(it) }
        is ServerLevel.Album -> library.albumSongs(level.id).let { list ->
            val oneArtist = list.map { it.artist }.distinct().size <= 1
            list.map { ServerRow(it.title, if (oneArtist) "" else it.artist, null, time(it), song = it) }
        }
        ServerLevel.Playlists -> library.playlists().map { p ->
            val count = songs(p.songCount)
            ServerRow(p.name, if (p.isFlow) "$flow • $count" else count, p.coverArt, opens = ServerLevel.Playlist(p.id, p.name))
        }
        is ServerLevel.Playlist -> library.playlistSongs(level.id).map(::song)
        ServerLevel.Songs -> library.songs().map(::song)
        ServerLevel.FavoriteSongs -> library.favorites().songs.map(::song)
        ServerLevel.FavoriteAlbums -> library.favorites().albums.map { album(it) }
        ServerLevel.FavoriteArtists -> library.favorites().artists.map(::artist)
    }

    /** True for the lists that are A to Z: a fast wheel turn jumps from letter to letter. */
    fun isAToZ(level: ServerLevel): Boolean =
        level == ServerLevel.Artists || level == ServerLevel.Albums || level == ServerLevel.Playlists || level == ServerLevel.Songs

    private fun artist(a: ServerArtist) = ServerRow(a.name, opens = ServerLevel.Artist(a.id, a.name))

    private fun album(a: ServerAlbum, withArtist: Boolean = true) = ServerRow(
        a.name,
        listOfNotNull(a.artist.takeIf { withArtist && it.isNotEmpty() }, a.year.takeIf { it > 0 }?.toString()).joinToString(" • "),
        a.coverArt, opens = ServerLevel.Album(a.id, a.name)
    )

    private fun song(s: ServerSong) = ServerRow(s.title, s.artist, s.coverArt, time(s), song = s)

    private fun time(s: ServerSong) = TimeFormat.format(s.durationSec * 1000L)
}

/**
 * The lists that were loaded last, so that Back shows a list at once. A list counts for [MAX_AGE_MS]; another server or
 * sign-in ([stamp]) empties it. Not thread-safe: use it on the main thread.
 */
class ServerListCache(private val now: () -> Long) {
    private var stamp = ""
    private val lists = object : LinkedHashMap<ServerLevel, Pair<Long, List<ServerRow>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ServerLevel, Pair<Long, List<ServerRow>>>): Boolean = size > MAX_LISTS
    }

    fun use(stamp: String) {
        if (stamp != this.stamp) lists.clear()
        this.stamp = stamp
    }

    fun get(level: ServerLevel): List<ServerRow>? = lists[level]?.takeIf { now() - it.first in 0 until MAX_AGE_MS }?.second

    fun put(stamp: String, level: ServerLevel, rows: List<ServerRow>) {
        if (stamp == this.stamp) lists[level] = now() to rows
    }

    companion object {
        const val MAX_LISTS = 12
        const val MAX_AGE_MS = 5 * 60 * 1000L
    }
}
