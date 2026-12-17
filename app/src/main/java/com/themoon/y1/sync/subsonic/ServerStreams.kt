package com.themoon.y1.sync.subsonic

import com.themoon.y1.models.SongItem
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The server songs that the play queue holds. The queue is a list of files, so a server song has a file name that is not
 * on any storage ("/SUBSONIC_STREAM/<id>"): [ServerStreamResolver] makes the request of the song from it when the player
 * opens it. So the queue, shuffle, repeat and gapless play are the same as for files.
 *
 * The songs stay in memory while the app runs. After a restart the queue of server songs is gone (the saved queue keeps
 * only files that exist).
 */
object ServerStreams {
    const val PREFIX = "/SUBSONIC_STREAM/"

    private val songs = ConcurrentHashMap<String, ServerSong>()

    fun isStream(path: String?): Boolean = path != null && path.startsWith(PREFIX)

    /** The queue entry of [song]. */
    fun fileOf(song: ServerSong): File {
        val file = File(PREFIX + md5Hex(song.id))
        songs[file.path] = song
        return file
    }

    /** The server song of the queue entry [path], or null for a file. */
    fun songAt(path: String?): ServerSong? = if (path != null && isStream(path)) songs[path] else null

    /** The song as the library gives it, for the titles of Now Playing, the Queue and Bluetooth. */
    fun itemAt(path: String): SongItem? =
        songAt(path)?.let { s -> SongItem(File(path), s.title, s.artist, s.album).apply { durationMs = s.durationSec * 1000L } }
}
