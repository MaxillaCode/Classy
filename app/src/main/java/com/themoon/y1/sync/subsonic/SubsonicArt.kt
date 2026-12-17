package com.themoon.y1.sync.subsonic

import android.content.Context
import com.themoon.y1.io.SafeFiles
import java.io.File
import java.io.IOException
import java.util.Collections

/**
 * The bytes of a cover of the server, from the cache folder of the app or from the server.
 * shortcut: a cover that the server only has on another host (a redirect) counts as none.
 */
object SubsonicArt {
    private const val MAX_FILES = 1000
    private const val MAX_BYTES = 2 * 1024 * 1024

    /** The side of the cover on Now Playing. */
    const val PLAYER_PX = 400

    /** The covers that the server does not have: not asked again until the app starts again. */
    private val missing: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private fun dir(context: Context) = File(context.cacheDir, "subsonic_covers")

    fun isMissing(id: String): Boolean = id.isEmpty() || id in missing

    /** The cover [id] with sides of about [px], or null when there is none or no connection. Worker thread. */
    fun read(context: Context, id: String, px: Int): ByteArray? {
        if (id.isEmpty()) return null
        // The cover of a download is kept with it, for a player with no connection
        ServerDownloads.getInstance(context).store()?.coverFile(id)?.let { kept -> SafeFiles.readBytesFromFile(kept)?.let { return it } }
        if (isMissing(id) || SubsonicSyncProvider.getInstance(context).offline) return null
        val file = File(dir(context), md5Hex("$id\n$px"))
        return try {
            if (file.isFile) file.readBytes()
            else SubsonicSyncProvider.getInstance(context).client()
                .bytes("getCoverArt", MAX_BYTES, "id" to id, "size" to px.toString()).also { save(file, it) }
        } catch (e: IOException) {
            // The server answered and has no cover. With no connection, the next time may work
            if (e is SubsonicHttpException || e is SubsonicException || e is SubsonicRedirect || e is NotSubsonic) missing.add(id)
            null
        }
    }

    /** The bytes of [id] are not a picture: they are not used again. */
    fun reject(context: Context, id: String, px: Int) {
        missing.add(id)
        File(dir(context), md5Hex("$id\n$px")).delete()
    }

    private fun save(file: File, data: ByteArray) {
        try {
            file.parentFile?.mkdirs()
            val part = File.createTempFile("cover", ".part", file.parentFile)
            part.writeBytes(data)
            if (!part.renameTo(file)) part.delete()
        } catch (_: IOException) {
            // a full storage: the cover shows without the cache
        }
    }

    /** Deletes the oldest files when there are more than [MAX_FILES]. Worker thread. */
    fun trim(context: Context) {
        val files = dir(context).listFiles() ?: return
        if (files.size <= MAX_FILES) return
        files.map { it.lastModified() to it }.sortedBy { it.first }.take(files.size - MAX_FILES / 2).forEach { it.second.delete() }
    }
}
