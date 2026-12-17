package com.themoon.y1.sync.subsonic

import com.themoon.y1.io.SafeFiles
import com.themoon.y1.sync.webdav.fatSafe
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * An album or a playlist of the server that the user downloaded, or the songs that were downloaded one by one.
 * [auto]: a playlist that the sync keeps as on the server. [missing]: the songs that the last sync did not find; the next
 * one that does not find them either removes them. [misses]: the same for the list itself. [file] and [fileHash]: its
 * playlist file, and what was written to it.
 */
data class DownloadList(
    val kind: Kind, val id: String, val name: String, val coverArt: String, val songs: List<String>,
    val auto: Boolean = false, val missing: Set<String> = emptySet(), val misses: Int = 0,
    val file: String = "", val fileHash: String = ""
) {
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
    private class Entry(
        var song: ServerSong, var file: String, var lyrics: Boolean, var error: String, val added: Long,
        /** The server has another file now (a better quality): it is downloaded again. */
        var outdated: Boolean = false
    )

    private val file = File(dir, ".downloads-$server.json")
    private val songs = LinkedHashMap<String, Entry>()
    private val lists = LinkedHashMap<String, DownloadList>()

    /** The playlist files of lists that were removed, with their hash: to delete. */
    private val oldFiles = LinkedHashMap<String, String>()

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
                if (song.id.isNotEmpty()) songs[song.id] = Entry(song, o.text("file"), o.optBoolean("lrc"), o.text("error"), o.optLong("added"), o.optBoolean("outdated"))
            }
            for (o in root.list("lists")) {
                val kind = DownloadList.Kind.values().firstOrNull { it.name == o.text("kind") } ?: continue
                val list = DownloadList(
                    kind, o.text("id"), o.text("name"), o.text("cover"), o.texts("songs").filter { it in songs },
                    o.optBoolean("auto"), o.texts("missing").toSet(), o.optInt("misses"), o.text("file"), o.text("hash")
                )
                lists[list.key] = list
            }
            for (o in root.list("oldFiles")) oldFiles[o.text("file")] = o.text("hash")
        } catch (_: JSONException) {
            // Kept aside and not overwritten: the files it names are then the user's own, and are never deleted
            songs.clear()
            lists.clear()
            oldFiles.clear()
            file.renameTo(File(dir, file.name + ".bad"))
        }
    }

    /** Throws when the file cannot be written: the old one stays on the card. */
    @Synchronized
    fun save() {
        val root = JSONObject()
        root.put("songs", JSONArray().also { all ->
            for (e in songs.values) all.put(jsonOf(e.song).put("file", e.file).put("lrc", e.lyrics).put("error", e.error).put("added", e.added)
                .put("outdated", e.outdated))
        })
        root.put("lists", JSONArray().also { all ->
            for (l in lists.values) all.put(JSONObject().put("kind", l.kind.name).put("id", l.id).put("name", l.name)
                .put("cover", l.coverArt).put("songs", JSONArray(l.songs)).put("auto", l.auto).put("missing", JSONArray(l.missing))
                .put("misses", l.misses).put("file", l.file).put("hash", l.fileHash))
        })
        root.put("oldFiles", JSONArray().also { all -> for ((f, h) in oldFiles) all.put(JSONObject().put("file", f).put("hash", h)) })
        if (!SafeFiles.writeStringToFile(file, root.toString())) throw IOException("Cannot save the download list")
        stamp = stampOnDisk()
    }

    /** Adds the list, or gives a list that is there its new songs. The songs that are here already stay as they are. */
    @Synchronized
    fun put(kind: DownloadList.Kind, id: String, name: String, coverArt: String, content: List<ServerSong>, now: Long, auto: Boolean = false) {
        val key = DownloadList.keyOf(kind, id)
        keepMoved(lists[key]?.songs.orEmpty(), content)
        for (s in content) want(s, now)
        val old = lists[key] ?: DownloadList(kind, id, name, coverArt, emptyList())
        lists[key] = old.copy(
            name = name, coverArt = coverArt, songs = content.map { it.id }.distinct(), auto = auto || old.auto, missing = emptySet(), misses = 0
        )
        dropUnwantedEntries()
    }

    @Synchronized
    fun setAuto(key: String, auto: Boolean) {
        lists[key]?.let { lists[key] = it.copy(auto = auto) }
    }

    /**
     * The server has [content] for the list [key] now. New songs go in the queue. A song that is gone from a playlist that
     * syncs by itself goes at once. One of an album stays for one more sync, because a server can miss songs for a
     * moment. With [removes] false, all stay. An empty answer for a list with songs changes nothing.
     */
    @Synchronized
    fun sync(key: String, content: List<ServerSong>, now: Long, removes: Boolean = true) {
        if (content.isEmpty()) return
        keepMoved(lists[key]?.songs.orEmpty(), content)
        val old = lists[key] ?: return // removed while the server answered
        for (s in content) want(s, now)
        val ids = content.map { it.id }.distinct()
        val gone = old.songs - ids.toSet()
        val stay = if (!removes) gone else if (old.auto) emptyList() else gone.filter { it !in old.missing }
        // Not counted while nothing is removed: turning it on later starts with the first time
        lists[key] = old.copy(songs = ids + stay, missing = if (removes) stay.toSet() else emptySet(), misses = 0)
        dropUnwantedEntries()
    }

    /** The server does not have the songs [gone] of the list [key] any more: they go the second time. */
    @Synchronized
    fun markGone(key: String, gone: Set<String>) {
        val old = lists[key] ?: return
        val left = old.songs.filter { it !in gone || it !in old.missing }
        if (left.isEmpty()) return dropList(key)
        lists[key] = old.copy(songs = left, missing = gone.filterTo(HashSet()) { it in left }, misses = 0)
        dropUnwantedEntries()
    }

    /** The server does not have the list [key] any more: it goes the second time. */
    @Synchronized
    fun markListGone(key: String) {
        val old = lists[key] ?: return
        if (old.misses > 0) dropList(key) else lists[key] = old.copy(misses = 1)
    }

    private fun dropList(key: String) {
        lists.remove(key)?.let { if (it.file.isNotEmpty()) oldFiles[it.file] = it.fileHash }
        dropUnwantedEntries()
    }

    /**
     * Aurral gives a playlist song a new id when it comes into its library. The file of such a song of [old] stays with
     * the new id: the same recording, and the old id is not in [content] any more.
     */
    private fun keepMoved(old: List<String>, content: List<ServerSong>) {
        val ids = content.mapTo(HashSet()) { it.id }
        val left = old.filter { it !in ids }.mapNotNull { songs[it] }.filter { it.file.isNotEmpty() }
        if (left.isEmpty()) return
        val byRecording = left.associateByTo(HashMap()) { it.song.recording }
        for (s in content) {
            if (songs[s.id]?.file?.isNotEmpty() == true) continue
            val e = byRecording.remove(s.recording) ?: continue
            val from = e.song.id
            songs.remove(from)
            songs[s.id] = Entry(s, e.file, e.lyrics, "", e.added)
            for ((k, l) in lists.entries.toList()) if (from in l.songs) {
                lists[k] = l.copy(songs = l.songs.map { if (it == from) s.id else it }.distinct(), missing = l.missing - from)
            }
        }
    }

    @Synchronized
    fun setPlaylistFile(key: String, path: String, hash: String) {
        lists[key]?.let { lists[key] = it.copy(file = path, fileHash = hash) }
    }

    /** Gives each playlist file of a removed list to [delete], and forgets it. */
    @Synchronized
    fun dropOldFiles(delete: (path: String, hash: String) -> Unit): Boolean {
        if (oldFiles.isEmpty()) return false
        for ((path, hash) in oldFiles) delete(path, hash)
        oldFiles.clear()
        return true
    }

    @Synchronized
    fun putSong(song: ServerSong, now: Long) {
        want(song, now)
        val old = lists[DownloadList.SONGS_KEY] ?: DownloadList(DownloadList.Kind.SONGS, "", "", "", emptyList())
        lists[DownloadList.SONGS_KEY] = old.copy(songs = (old.songs + song.id).distinct(), missing = old.missing - song.id)
    }

    private fun want(song: ServerSong, now: Long) {
        val old = songs[song.id]
        if (old == null) {
            songs[song.id] = Entry(song, "", false, "", now)
            return
        }
        if (old.file.isNotEmpty() && song.size > 0 && old.song.size > 0 && song.size != old.song.size) old.outdated = true
        old.song = song
    }

    @Synchronized
    fun remove(key: String) = dropList(key)

    /** Removes [id] from the single songs. It stays when an album or a playlist has it. */
    @Synchronized
    fun removeSong(id: String) {
        val old = lists[DownloadList.SONGS_KEY] ?: return
        val left = old.songs - id
        if (left.isEmpty()) lists.remove(DownloadList.SONGS_KEY) else lists[DownloadList.SONGS_KEY] = old.copy(songs = left)
        dropUnwantedEntries()
    }

    @Synchronized
    fun removeAll() {
        for (key in lists.keys.toList()) dropList(key)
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

    /** The lists with songs that are not here yet, with the number of these songs. */
    @Synchronized
    fun waiting(): List<Pair<DownloadList, Int>> = lists.values.map { it to it.songs.size - countOf(it.songs) }.filter { it.second > 0 }

    /** Takes the single songs that are not here yet out of the queue. Those that are here stay. */
    @Synchronized
    fun removeWaitingSongs() {
        for (id in lists[DownloadList.SONGS_KEY]?.songs.orEmpty()) if (!has(id)) removeSong(id)
    }

    @Synchronized
    fun failedCount(): Int = songs.values.count { it.file.isEmpty() && it.error.isNotEmpty() }

    /** The next song to download, in the order of the lists, without those of [skip]. */
    @Synchronized
    fun next(skip: Set<String>): ServerSong? {
        for (list in lists.values) for (id in list.songs) {
            val e = songs[id] ?: continue
            if ((e.file.isEmpty() || e.outdated) && id !in skip) return e.song
        }
        return null
    }

    /** Songs to download, or files to delete. */
    @Synchronized
    fun hasWork(): Boolean = next(emptySet()) != null || hasUnwanted()

    /** Files to delete. */
    @Synchronized
    fun hasUnwanted(): Boolean = wanted().let { w -> songs.any { it.value.file.isNotEmpty() && it.key !in w } }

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

    /** The song has lyrics that were saved with it. */
    @Synchronized
    fun hasLyrics(id: String): Boolean = songs[id]?.lyrics == true

    /** Records the file of [id]. False when the song is not wanted any more: the caller deletes the file. */
    @Synchronized
    fun setFile(id: String, file: File, lyrics: Boolean): Boolean {
        val e = songs[id] ?: return false
        e.file = file.path.removePrefix(dir.path + "/")
        e.lyrics = lyrics
        e.error = ""
        e.outdated = false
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

        private fun JSONObject.texts(name: String): List<String> =
            optJSONArray(name)?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()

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
