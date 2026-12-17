package com.themoon.y1.sync.subsonic

import com.themoon.y1.models.ArtistNames
import com.themoon.y1.models.SortName

/** The lists of Main menu → Aurral with only the songs that are on the player, from [store]. No network. */
class OfflineLibrary(private val store: DownloadStore) : ServerLibrary {

    private val songs: List<ServerSong> = store.downloaded()

    private val names = SortName.order()

    private fun albumIdOf(s: ServerSong): String = s.albumId.ifEmpty { "offline:${s.album}\n${s.artist}" }

    /** The albums in the order of [songs]: the last downloaded first. */
    private val albums: List<ServerAlbum> by lazy {
        songs.groupBy(::albumIdOf).map { (id, list) ->
            val artist = list.groupingBy { ArtistNames.main(it.artist) }.eachCount().maxByOrNull { it.value }!!.key
            ServerAlbum(id, list.first().album, artist, 0, list.first().coverArt)
        }
    }

    override fun artists(): List<ServerArtist> =
        ArtistNames.distinctIgnoringCase(songs.flatMap { ArtistNames.listed(it.artist) }).sortedWith(names).map { ServerArtist("", it) }

    /** By name: the id of an online list tells nothing here. */
    override fun artistAlbums(id: String, name: String): List<ServerAlbum> {
        val own = songs.filter { ArtistNames.contains(it.artist, name) }.mapTo(HashSet(), ::albumIdOf)
        return albums.filter { it.id in own }.sortedWith { a, b -> names.compare(a.name, b.name) }
    }

    override fun albums(): List<ServerAlbum> = albums.sortedWith { a, b -> names.compare(a.name, b.name) }

    override fun newestAlbums(): List<ServerAlbum> = albums

    override fun albumSongs(id: String): List<ServerSong> =
        songsOf(DownloadList.keyOf(DownloadList.Kind.ALBUM, id))
            ?: songs.filter { albumIdOf(it) == id }.sortedWith(compareBy({ it.disc }, { it.track }))

    override fun playlists(): List<ServerPlaylist> = store.lists().filter { it.kind == DownloadList.Kind.PLAYLIST }
        .map { ServerPlaylist(it.id, it.name, store.countOf(it.songs), it.coverArt) }
        .sortedWith { a, b -> names.compare(a.name, b.name) }

    override fun playlistSongs(id: String): List<ServerSong> = songsOf(DownloadList.keyOf(DownloadList.Kind.PLAYLIST, id)).orEmpty()

    /** The favorites are on the server only. */
    override fun favorites() = ServerFavorites(emptyList(), emptyList(), emptyList())

    override fun songs(): List<ServerSong> = songs.sortedWith { a, b -> names.compare(a.title, b.title) }

    private fun songsOf(key: String): List<ServerSong>? {
        val list = store.list(key) ?: return null
        val byId = songs.associateBy { it.id }
        return list.songs.mapNotNull { byId[it] }
    }
}
