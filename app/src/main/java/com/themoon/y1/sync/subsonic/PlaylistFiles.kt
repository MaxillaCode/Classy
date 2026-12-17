package com.themoon.y1.sync.subsonic

import com.themoon.y1.controllers.playlists.PlaylistNames
import com.themoon.y1.io.SafeFiles
import com.themoon.y1.sync.webdav.fatSafe
import java.io.File

/**
 * Writes each downloaded playlist as an .m3u8 file, so that Music → Playlists has it too. A file that the user changed
 * or deleted is left as it is. No Android code.
 */
object PlaylistFiles {

    /** Returns true when [store] changed (to save). */
    fun update(store: DownloadStore, dir: File): Boolean {
        var changed = store.dropOldFiles { path, hash ->
            val file = File(path)
            if (hashOf(file) == hash) file.delete()
        }
        for (list in store.lists()) {
            if (list.kind != DownloadList.Kind.PLAYLIST) continue
            val songs = list.songs.mapNotNull(store::fileOf)
            if (songs.isEmpty()) continue
            val text = "#EXTM3U\n" + songs.joinToString("") { it.path + "\n" }
            val hash = md5Hex(text)
            if (hash == list.fileHash) continue
            val file = if (list.file.isEmpty()) newFile(list.name, dir) else File(list.file)
            if (list.file.isNotEmpty() && hashOf(file) != list.fileHash) continue // the user's now
            if (!SafeFiles.writeStringToFile(file, text)) continue
            store.setPlaylistFile(list.key, file.path, hash)
            changed = true
        }
        return changed
    }

    private fun hashOf(file: File): String? = SafeFiles.readStringFromFile(file)?.let(::md5Hex)

    /** A name that no playlist has yet: "Road.m3u8", "Road (2).m3u8". */
    private fun newFile(name: String, dir: File): File {
        val base = fatSafe(name.replace('/', '_').trim().trimStart('.')).take(80)
        return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base ($it)" }
            .filter { !it.equals(PlaylistNames.ON_THE_GO, ignoreCase = true) }
            .map { File(dir, "$it.m3u8") }.first { !it.exists() }
    }
}
