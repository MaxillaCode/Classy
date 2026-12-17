package com.themoon.y1.sync.subsonic

import com.themoon.y1.io.SafeFiles
import com.themoon.y1.sync.webdav.fatSafe
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

/** An album or a playlist of the server that the user downloaded, or the songs that were downloaded one by one. */
data class DownloadList(val kind: Kind, val id: String, val name: String, val coverArt: String, val songs: List<String>) {
    enum class Kind { ALBUM, PLAYLIST, SONGS }

    val key: String get() = keyOf(kind, id)

    companion object {
        fun keyOf(kind: Kind, id: String) = "${kind.name}:$id"

        /** The key of the single songs. */
        val SONGS_KEY = keyOf(Kind.SONGS, "")
    }
}

/**
 * The songs of the server that the user wants on the player, and their files. It is one JSON file in [dir]
 * (Music/Aurral), so a firmware flash, which keeps the card, keeps the downloads too. [server] names the server: the
 * song ids of two servers have nothing to do with each other, so each has its own file.
 *
 * A song with no file yet is the download queue: it stays after a restart. A song is wanted while a list has it, so a
 * song in an album and in a playlist goes only when both are removed. Only files that this store recorded are ever
 * deleted. No Android code. Thread-safe.
 */
class DownloadStore(val dir: File, private val server: String) {

    /** [file]: the path below [dir], empty until the song is here. [error]: why the last try failed. */
    private class Entry(var song: ServerSong, var file: String, var lyrics: Boolean, var error: String, val added: Long)

    private val file = File(dir, ".downloads-$server.json")
    private val songs = LinkedHashMap<String, Entry>()
    private val lists = LinkedHashMap<String, DownloadList>()

    /** Of the file as it was last read or written: another card, or a change by a computer, is seen by it. */
    private var stamp = stampOnDisk()

    init {
        read()
    }

    private fun stampOnDisk() = file.lastModified() * 31 + file.length()

    fun isCurrent(): Boolean = synchronized(this) { stamp == stampOnDisk() }

    private fun read() {
        val text = SafeFiles.readStringFromFile(file) ?: return
        try {
            val root = JSONObject(text)
            for (o in root.list("songs")) {
                val song = songFrom(o)
                if (song.id.isNotEmpty()) songs[song.id] = Entry(song, o.text("file"), o.optBoolean("lrc"), o.text("error"), o.optLong("added"))
            }
            for (o in root.list("lists")) {
                val kind = DownloadList.Kind.values().firstOrNull { it.name == o.text("kind") } ?: continue
                val ids = o.optJSONArray("songs") ?: JSONArray()
                val list = DownloadList(kind, o.text("id"), o.text("name"), o.text("cover"),
                    (0 until ids.length()).map { ids.optString(it) }.filter { it in songs })
                lists[list.key] = list
            }
        } catch (_: JSONException) {
            // Kept aside and not overwritten: the files it names are then the user's own, and are never deleted
            songs.clear()
            lists.clear()
            file.renameTo(File(dir, file.name + ".bad"))
        }
    }

    /** Throws when the file cannot be written: the old one stays on the card. */
    @Synchronized
    fun save() {
        val root = JSONObject()
        root.put("songs", JSONArray().also { all ->
            for (e in songs.values) all.put(jsonOf(e.song).put("file", e.file).put("lrc", e.lyrics).put("error", e.error).put("added", e.added))
        })
        root.put("lists", JSONArray().also { all ->
            for (l in lists.values) all.put(JSONObject().put("kind", l.kind.name).put("id", l.id).put("name", l.name)
                .put("cover", l.coverArt).put("songs", JSONArray(l.songs)))
        })
        if (!SafeFiles.writeStringToFile(file, root.toString())) throw IOException("Cannot save the download list")
        stamp = stampOnDisk()
    }

    /** Adds the list, or gives a list that is there its new songs. The songs that are here already stay as they are. */
    @Synchronized
    fun put(kind: DownloadList.Kind, id: String, name: String, coverArt: String, content: List<ServerSong>, now: Long) {
        for (s in content) want(s, now)
        val list = DownloadList(kind, id, name, coverArt, content.map { it.id }.distinct())
        lists[list.key] = list
        dropUnwantedEntries()
    }

    @Synchronized
    fun putSong(song: ServerSong, now: Long) {
        want(song, now)
        val old = lists[DownloadList.SONGS_KEY]?.songs.orEmpty()
        lists[DownloadList.SONGS_KEY] = DownloadList(DownloadList.Kind.SONGS, "", "", "", (old + song.id).distinct())
    }

    private fun want(song: ServerSong, now: Long) {
        val old = songs[song.id]
        if (old == null) songs[song.id] = Entry(song, "", false, "", now) else old.song = song
    }

    @Synchronized
    fun remove(key: String) {
        lists.remove(key)
        dropUnwantedEntries()
    }

    /** Removes [id] from the single songs. It stays when an album or a playlist has it. */
    @Synchronized
    fun removeSong(id: String) {
        val left = lists[DownloadList.SONGS_KEY]?.songs.orEmpty() - id
        if (left.isEmpty()) lists.remove(DownloadList.SONGS_KEY)
        else lists[DownloadList.SONGS_KEY] = DownloadList(DownloadList.Kind.SONGS, "", "", "", left)
        dropUnwantedEntries()
    }

    @Synchronized
    fun removeAll() {
        lists.clear()
        dropUnwantedEntries()
    }

    private fun wanted(): Set<String> = lists.values.flatMapTo(HashSet()) { it.songs }

    /** The entries with no file go at once; those with a file go when the file is deleted ([unwantedFiles]). */
    private fun dropUnwantedEntries() {
        val wanted = wanted()
        songs.entries.removeAll { it.key !in wanted && it.value.file.isEmpty() }
    }

    @Synchronized
    fun lists(): List<DownloadList> = lists.values.toList()

    @Synchronized
    fun list(key: String): DownloadList? = lists[key]

    /** The song is recorded as being here (no look at the card: for the marks of the rows). */
    @Synchronized
    fun has(id: String): Boolean = songs[id]?.file?.isNotEmpty() == true

    @Synchronized
    fun isSingle(id: String): Boolean = lists[DownloadList.SONGS_KEY]?.songs?.contains(id) == true

    /** The file of the song [id], or null when it is not on the player. */
    fun fileOf(id: String): File? = synchronized(this) { songs[id]?.file }?.let(::resolve)?.takeIf { it.isFile }

    /** The song of the file [path], or null when it is not a download. */
    @Synchronized
    fun songAt(path: String): ServerSong? {
        val rest = path.removePrefix(dir.path + "/")
        if (rest == path) return null
        return songs.values.firstOrNull { it.file == rest }?.song
    }

    /** Null for an empty path, and for one that leads out of [dir] (the JSON file is on shared storage). */
    private fun resolve(relative: String): File? = if (relative.isEmpty()) null else try {
        SafeFiles.resolve(dir, relative)
        File(dir, relative)
    } catch (_: IOException) {
        null
    }

    /** The wanted songs that are here, the last added first. */
    @Synchronized
    fun downloaded(): List<ServerSong> {
        val wanted = wanted()
        return songs.values.filter { it.file.isNotEmpty() && it.song.id in wanted }.sortedByDescending { it.added }.map { it.song }
    }

    /** How many songs of [ids] are here. */
    @Synchronized
    fun countOf(ids: List<String>): Int = ids.count { songs[it]?.file?.isNotEmpty() == true }

    /** The wanted songs that are here, and all wanted songs. */
    @Synchronized
    fun counts(): Pair<Int, Int> = wanted().let { w -> countOf(w.toList()) to w.size }

    @Synchronized
    fun failedCount(): Int = songs.values.count { it.file.isEmpty() && it.error.isNotEmpty() }

    /** The next song to download, in the order of the lists, without those of [skip]. */
    @Synchronized
    fun next(skip: Set<String>): ServerSong? {
        for (list in lists.values) for (id in list.songs) {
            val e = songs[id] ?: continue
            if (e.file.isEmpty() && id !in skip) return e.song
        }
        return null
    }

    /** Songs to download, or files to delete. */
    @Synchronized
    fun hasWork(): Boolean = next(emptySet()) != null || wanted().let { w -> songs.any { it.value.file.isNotEmpty() && it.key !in w } }

    /** Where the song goes: "Artist/Album/03 Title.mp3", with " (2)" when another file has this name. */
    @Synchronized
    fun newFile(song: ServerSong, extension: String): File {
        val number = when {
            song.track <= 0 -> ""
            song.disc > 1 -> String.format(Locale.US, "%d-%02d ", song.disc, song.track)
            else -> String.format(Locale.US, "%02d ", song.track)
        }
        val folder = part(song.artist.ifEmpty { "Unknown Artist" }) + "/" + part(song.album.ifEmpty { "Unknown Album" })
        val name = part(number + song.title.ifEmpty { "Song" })
        val used = songs.values.mapTo(HashSet()) { it.file.lowercase(Locale.ROOT) }
        return generateSequence(1) { it + 1 }
            .map { "$folder/$name${if (it == 1) "" else " ($it)"}.$extension" }
            .first { it.lowercase(Locale.ROOT) !in used && !File(dir, it).exists() }
            .let { File(dir, it) }
    }

    /** One name of a path: good for the card, not hidden and not too long. */
    private fun part(text: String): String {
        val name = fatSafe(text.replace('/', '_').trim()).take(MAX_NAME).trimEnd('.', ' ').ifEmpty { "_" }
        return if (name.startsWith(".")) "_" + name.drop(1) else name
    }

    /** Records the file of [id]. False when the song is not wanted any more: the caller deletes the file. */
    @Synchronized
    fun setFile(id: String, file: File, lyrics: Boolean): Boolean {
        val e = songs[id] ?: return false
        e.file = file.path.removePrefix(dir.path + "/")
        e.lyrics = lyrics
        e.error = ""
        return true
    }

    /** The file of [id] is gone: the song waits in the queue again. */
    @Synchronized
    fun dropFile(id: String) {
        songs[id]?.file = ""
    }

    @Synchronized
    fun setError(id: String, text: String) {
        songs[id]?.error = text
    }

    /** A wanted song whose file went (deleted by a computer) is wanted again. Returns true when there was one. */
    @Synchronized
    fun dropMissingFiles(): Boolean {
        var any = false
        for (e in songs.values) if (e.file.isNotEmpty() && resolve(e.file)?.isFile != true) {
            e.file = ""
            any = true
        }
        if (any) dropUnwantedEntries()
        return any
    }

    /**
     * Deletes the files of the songs that no list has any more, with [delete] (false = it stays for now, for example
     * because it plays). Returns how many went.
     */
    @Synchronized
    fun deleteUnwanted(delete: (File) -> Boolean): Int {
        val wanted = wanted()
        var gone = 0
        val all = songs.entries.iterator()
        while (all.hasNext()) {
            val (id, e) = all.next()
            if (id in wanted || e.file.isEmpty()) continue
            val file = resolve(e.file)
            if (file != null && file.exists()) {
                if (!delete(file)) continue
                if (e.lyrics) lyricsFile(file).delete()
                gone++
            }
            all.remove()
        }
        return gone
    }

    /** The covers that the lists and the songs show. */
    @Synchronized
    fun coverIds(): Set<String> =
        (lists.values.map { it.coverArt } + songs.values.map { it.song.coverArt }).filterTo(HashSet()) { it.isNotEmpty() }

    val coverDir: File get() = File(dir, ".covers")

    fun coverFile(id: String): File = File(coverDir, md5Hex(id))

    val partDir: File get() = File(dir, ".parts")

    companion object {
        private const val MAX_NAME = 80

        fun lyricsFile(song: File): File = File(song.parentFile, song.nameWithoutExtension + ".lrc")

        private fun jsonOf(s: ServerSong): JSONObject = JSONObject()
            .put("id", s.id).put("title", s.title).put("artist", s.artist).put("album", s.album).put("albumId", s.albumId)
            .put("cover", s.coverArt).put("track", s.track).put("disc", s.disc).put("duration", s.durationSec)
            .put("size", s.size).put("suffix", s.suffix).put("mbid", s.musicBrainzId)

        private fun songFrom(o: JSONObject) = ServerSong(
            o.text("id"), o.text("title"), o.text("artist"), o.text("album"), o.text("albumId"), o.text("cover"),
            o.optInt("track"), o.optInt("disc", 1), o.optInt("duration"), o.optLong("size"), o.text("suffix"), o.text("mbid")
        )
    }
}
