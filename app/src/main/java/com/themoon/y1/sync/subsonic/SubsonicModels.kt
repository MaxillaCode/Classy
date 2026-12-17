package com.themoon.y1.sync.subsonic

import com.themoon.y1.models.SortName
import org.json.JSONArray
import org.json.JSONObject

data class ServerArtist(val id: String, val name: String)

data class ServerAlbum(val id: String, val name: String, val artist: String, val year: Int, val coverArt: String)

/** [isFlow]: an Aurral Flow, a playlist that the server fills with new songs at each run. */
data class ServerPlaylist(val id: String, val name: String, val songCount: Int, val coverArt: String) {
    val isFlow: Boolean get() = id.startsWith("flow:")
}

/** [size] is 0 when the server does not know it (Aurral: a playlist song that is not in its library). */
data class ServerSong(
    val id: String, val title: String, val artist: String, val album: String, val albumId: String, val coverArt: String,
    val track: Int, val disc: Int, val durationSec: Int, val size: Long, val suffix: String, val musicBrainzId: String
) {
    /** The same for each album copy of one recording. */
    internal val recording: String
        get() = musicBrainzId.ifEmpty { "${title.lowercase()}\n${artist.lowercase()}\n$durationSec" }
}

data class ServerFavorites(val artists: List<ServerArtist>, val albums: List<ServerAlbum>, val songs: List<ServerSong>)

/** Where the lists of Main menu → Aurral come from: the server ([SubsonicLibrary]) or the player ([OfflineLibrary]). */
interface ServerLibrary {
    fun artists(): List<ServerArtist>
    fun artistAlbums(id: String, name: String): List<ServerAlbum>
    fun albums(): List<ServerAlbum>
    fun newestAlbums(): List<ServerAlbum>
    fun albumSongs(id: String): List<ServerSong>
    fun playlists(): List<ServerPlaylist>
    fun playlistSongs(id: String): List<ServerSong>
    fun favorites(): ServerFavorites
    /** All songs, A to Z: only of the player (the server has no such list). */
    fun songs(): List<ServerSong>
}

/**
 * The lists of the server, from [call] (the method and its parameters; [SubsonicClient.call]). Only the fields of the
 * standard API are needed; a missing field is empty. Each function does network requests: call it on a worker thread.
 */
class SubsonicLibrary(private val call: (method: String, params: Array<out Pair<String, String>>) -> JSONObject) : ServerLibrary {

    private fun get(method: String, vararg params: Pair<String, String>): JSONObject = call(method, params)

    /** All artists, A to Z. */
    override fun artists(): List<ServerArtist> =
        get("getArtists").child("artists").list("index").flatMap { it.list("artist") }.map(::artist).sortedByName { it.name }

    /** The albums of an artist, in the order of the server. */
    override fun artistAlbums(id: String, name: String): List<ServerAlbum> = get("getArtist", "id" to id).child("artist").list("album").map(::album)

    /** All albums, A to Z. The server gives at most [PAGE] at a time. */
    override fun albums(): List<ServerAlbum> {
        val all = LinkedHashMap<String, ServerAlbum>()
        var offset = 0
        while (true) {
            val page = albumPage("alphabeticalByName", PAGE, offset)
            val before = all.size
            for (a in page) all[a.id] = a
            // The end, or a server that ignores the offset and sends the same page again
            if (page.size < PAGE || all.size == before) break
            offset += PAGE
        }
        return all.values.toList().sortedByName { it.name }
    }

    /** The albums that the server got last, the newest first. */
    override fun newestAlbums(): List<ServerAlbum> = albumPage("newest", 50, 0)

    private fun albumPage(type: String, size: Int, offset: Int): List<ServerAlbum> =
        get("getAlbumList2", "type" to type, "size" to size.toString(), "offset" to offset.toString())
            .child("albumList2").list("album").map(::album)

    /** The songs of an album, by disc and track. */
    override fun albumSongs(id: String): List<ServerSong> =
        get("getAlbum", "id" to id).child("album").list("song").map(::song).sortedWith(compareBy({ it.disc }, { it.track }))

    override fun playlists(): List<ServerPlaylist> = get("getPlaylists").child("playlists").list("playlist").map {
        ServerPlaylist(it.text("id"), it.text("name"), it.optInt("songCount", 0), it.text("coverArt"))
    }.sortedByName { it.name }

    /** The songs of a playlist, in its order. */
    override fun playlistSongs(id: String): List<ServerSong> =
        get("getPlaylist", "id" to id).child("playlist").list("entry").map(::song)

    override fun songs(): List<ServerSong> = emptyList()

    /** True when the server does not have the song [id] any more. */
    fun isGone(id: String): Boolean = try {
        get("getSong", "id" to id)
        false
    } catch (e: SubsonicException) {
        if (e.code != NOT_FOUND) throw e
        true
    }

    /** The starred artists, albums and songs. A song that is on several albums comes once for each: kept once. */
    override fun favorites(): ServerFavorites = get("getStarred2").child("starred2").let { s ->
        ServerFavorites(
            s.list("artist").map(::artist), s.list("album").map(::album), s.list("song").map(::song).distinctBy { it.recording }
        )
    }

    private fun artist(o: JSONObject) = ServerArtist(o.text("id"), o.text("name"))

    private fun album(o: JSONObject) =
        ServerAlbum(o.text("id"), o.text("name"), o.text("artist"), o.optInt("year", 0), o.text("coverArt"))

    private fun song(o: JSONObject) = ServerSong(
        o.text("id"), o.text("title"), o.text("artist"), o.text("album"), o.text("albumId"), o.text("coverArt"),
        o.optInt("track", 0), o.optInt("discNumber", 1), o.optInt("duration", 0), o.optLong("size", 0L),
        o.text("suffix"), o.text("musicBrainzId")
    )

    private fun <T> List<T>.sortedByName(name: (T) -> String): List<T> {
        val order = SortName.order()
        return sortedWith { a, b -> order.compare(name(a), name(b)) }
    }

    companion object {
        const val PAGE = 500

        /** The Subsonic error of something that the server does not have. */
        const val NOT_FOUND = 70
    }
}

/** The object [name], empty when it is not there. */
internal fun JSONObject.child(name: String): JSONObject = optJSONObject(name) ?: JSONObject()

/** The objects of the array [name]. Some servers send one object in place of an array with one entry. */
internal fun JSONObject.list(name: String): List<JSONObject> = when (val v = opt(name)) {
    is JSONArray -> (0 until v.length()).mapNotNull { v.optJSONObject(it) }
    is JSONObject -> listOf(v)
    else -> emptyList()
}

/** Android gives the text "null" for a JSON null. */
internal fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name, "")
