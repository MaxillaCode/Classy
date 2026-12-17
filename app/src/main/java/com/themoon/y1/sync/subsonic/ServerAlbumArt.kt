package com.themoon.y1.sync.subsonic

import android.content.Context
import com.themoon.y1.models.SongItem
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The albums of the server for Cover Flow, which shows songs with files. Each album gets a file name that is on no
 * storage, "/SUBSONIC_ALBUM/<cover>/<album>"; [com.themoon.y1.managers.AlbumCoverManager] gets the cover for it here.
 */
object ServerAlbumArt {
    private const val PREFIX = "/SUBSONIC_ALBUM/"

    /** The cover ids by folder. */
    private val covers = ConcurrentHashMap<String, String>()

    fun isAlbum(file: File): Boolean = file.path.startsWith(PREFIX)

    fun itemOf(album: ServerAlbum): SongItem {
        val folder = PREFIX + md5Hex(album.coverArt)
        covers[folder] = album.coverArt
        return SongItem(File(folder, md5Hex(album.id)), "", album.artist, album.name)
    }

    /** The bytes of the cover of [file], null when the album has none. Throws with no connection. Worker thread. */
    fun read(context: Context, file: File, px: Int): ByteArray? {
        val id = covers[file.parent.orEmpty()].orEmpty()
        if (id.isEmpty()) return null
        return SubsonicArt.read(context, id, px) ?: if (SubsonicArt.isMissing(id)) null else throw IOException("No connection")
    }
}

/** What Cover Flow shows of the server: [items], and the album of each. Main thread. */
class ServerAlbumFlow {
    val items = ArrayList<SongItem>()
    private val albums = HashMap<String, ServerAlbum>()

    fun set(list: List<ServerAlbum>) {
        items.clear()
        albums.clear()
        for (a in list) {
            val item = ServerAlbumArt.itemOf(a)
            if (albums.put(item.file.path, a) == null) items += item
        }
    }

    fun albumOf(item: SongItem): ServerAlbum? = albums[item.file.path]
}
