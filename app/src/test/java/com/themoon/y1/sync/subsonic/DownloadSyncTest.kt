package com.themoon.y1.sync.subsonic

import com.themoon.y1.sync.subsonic.DownloadList.Kind.ALBUM
import com.themoon.y1.sync.subsonic.DownloadList.Kind.PLAYLIST
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DownloadSyncTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val store by lazy { DownloadStore(File(tmp.root, "Music/Aurral"), "s1") }
    private val playlists by lazy { File(tmp.root, "Playlists").apply { mkdirs() } }

    /** What the server has: list id → songs, and the songs of its library. */
    private val lists = HashMap<String, List<ServerSong>>()
    private val songs = HashSet<String>()
    private var isDown = false

    private fun song(id: String, title: String = "T$id", size: Long = 0) = ServerSong(id, title, "X", "A", "al", "", 1, 1, 60, size, "mp3", "")

    private val library = SubsonicLibrary { method, params ->
        if (isDown) throw IOException("down")
        val id = params.first().second
        fun json(s: ServerSong) = JSONObject().put("id", s.id).put("title", s.title).put("artist", s.artist).put("album", s.album)
            .put("track", s.track).put("duration", s.durationSec).put("size", s.size).put("suffix", s.suffix)
        fun content() = JSONArray((lists[id] ?: throw SubsonicException(70, "")).map(::json))
        when (method) {
            "getPlaylist" -> JSONObject().put("playlist", JSONObject().put("entry", content()))
            "getAlbum" -> JSONObject().put("album", JSONObject().put("song", content()))
            "getSong" -> if (id in songs) JSONObject() else throw SubsonicException(70, "")
            else -> throw AssertionError(method)
        }
    }

    private fun sync() = DownloadSync.run(store, library, 1)

    private fun downloadAll() {
        while (true) {
            val s = store.next(emptySet()) ?: return
            val f = store.newFile(s, "mp3")
            f.parentFile!!.mkdirs()
            f.writeText(s.id)
            store.setFile(s.id, f, false)
        }
    }

    private fun songsOf(kind: DownloadList.Kind, id: String) = store.list(DownloadList.keyOf(kind, id))?.songs

    @Test
    fun anAutomaticPlaylist_getsNewSongs_andLosesGoneOnesAtOnce() {
        store.put(PLAYLIST, "p", "Road", "", listOf(song("1"), song("2")), 1, auto = true)
        downloadAll()
        lists["p"] = listOf(song("2"), song("3"))
        sync()
        assertEquals(listOf("2", "3"), songsOf(PLAYLIST, "p"))
        assertEquals("3", store.next(emptySet())!!.id)
        assertEquals(1, store.deleteUnwanted { it.delete() })
    }

    @Test
    fun anAlbumSongThatComesBack_stays_andOneThatDoesNot_goesTheSecondTime() {
        store.put(ALBUM, "p", "Road", "", listOf(song("1"), song("2")), 1)
        lists["p"] = listOf(song("2"))
        sync()
        lists["p"] = listOf(song("1"), song("2"))
        sync()
        lists["p"] = listOf(song("2"))
        sync()
        assertEquals(listOf("2", "1"), songsOf(ALBUM, "p"))
        sync()
        assertEquals(listOf("2"), songsOf(ALBUM, "p"))
    }

    @Test
    fun anEmptyAnswer_orNoConnection_changesNothing() {
        store.put(PLAYLIST, "p", "Road", "", listOf(song("1")), 1, auto = true)
        lists["p"] = emptyList()
        repeat(3) { sync() }
        assertEquals(listOf("1"), songsOf(PLAYLIST, "p"))
        isDown = true
        try {
            sync()
            fail("no error")
        } catch (_: IOException) {
        }
        assertEquals(listOf("1"), songsOf(PLAYLIST, "p"))
    }

    @Test
    fun aPlaylistDownloadedOnce_losesOnlyWhatTheLibraryDoesNotHave() {
        store.put(PLAYLIST, "p", "Road", "", listOf(song("song:1"), song("song:2"), song("shared-song:3")), 1)
        lists["p"] = listOf(song("song:9"))
        songs += "song:1"
        repeat(2) { sync() }
        assertEquals(listOf("song:1", "shared-song:3"), songsOf(PLAYLIST, "p"))
    }

    @Test
    fun withRemoveDeletedOff_newSongsCome_andNothingGoes() {
        store.put(PLAYLIST, "p", "Road", "", listOf(song("1"), song("2")), 1, auto = true)
        store.put(ALBUM, "a", "Album", "", listOf(song("5")), 1)
        store.putSong(song("song:7"), 1)
        lists["p"] = listOf(song("2"), song("3"))
        repeat(3) { DownloadSync.run(store, library, 1, removes = false) }
        assertEquals(listOf("2", "3", "1"), songsOf(PLAYLIST, "p"))
        assertEquals(0 to 5, store.counts())
        sync() // on again
        assertEquals(listOf("2", "3"), songsOf(PLAYLIST, "p"))
        assertNotNull(songsOf(ALBUM, "a"))
    }

    @Test
    fun aDeletedAlbum_goesTheSecondTime() {
        store.put(ALBUM, "a", "Album", "", listOf(song("1")), 1)
        sync()
        assertNotNull(songsOf(ALBUM, "a"))
        sync()
        assertNull(songsOf(ALBUM, "a"))
    }

    @Test
    fun aServerThatLostEverything_deletesNothing() {
        for (id in listOf("a", "b", "c")) store.put(ALBUM, id, id, "", listOf(song("s$id")), 1)
        for (id in listOf("x", "y", "z")) store.putSong(song("song:$id"), 1)
        repeat(3) { sync() }
        assertEquals(4, store.lists().size)
        assertEquals(0 to 6, store.counts())
    }

    @Test
    fun aPlaylistSongThatComesIntoTheLibrary_keepsItsFile() {
        store.put(PLAYLIST, "p", "Road", "", listOf(song("shared-song:1", "One"), song("2")), 1, auto = true)
        downloadAll()
        val file = store.fileOf("shared-song:1")
        lists["p"] = listOf(song("song:1", "One"), song("2"))
        sync()
        assertEquals(listOf("song:1", "2"), songsOf(PLAYLIST, "p"))
        assertEquals(file, store.fileOf("song:1"))
        assertNull(store.next(emptySet()))
        assertFalse(store.hasUnwanted())
    }

    @Test
    fun aBetterFile_isDownloadedAgain() {
        store.put(PLAYLIST, "p", "Road", "", listOf(song("1", size = 100)), 1, auto = true)
        downloadAll()
        lists["p"] = listOf(song("1", size = 900))
        sync()
        assertTrue(store.has("1"))
        assertEquals("1", store.next(emptySet())!!.id)
        store.setFile("1", store.fileOf("1")!!, false)
        assertNull(store.next(emptySet()))
    }

    @Test
    fun aRestart_keepsTheSyncState() {
        store.put(ALBUM, "p", "Road", "", listOf(song("1"), song("2")), 1)
        lists["p"] = listOf(song("2"))
        sync()
        store.save()
        val again = DownloadStore(store.dir, "s1")
        assertEquals(store.lists(), again.lists())
        DownloadSync.run(again, library, 2)
        assertEquals(listOf("2"), again.lists().single().songs)
    }

    @Test
    fun thePlaylistFile_followsTheList_untilTheUserChangesIt() {
        store.put(PLAYLIST, "p", "Road: 1", "", listOf(song("1")), 1, auto = true)
        File(playlists, "Road_ 1.m3u8").writeText("mine")
        downloadAll()
        assertTrue(PlaylistFiles.update(store, playlists))
        val file = File(playlists, "Road_ 1 (2).m3u8")
        assertEquals("#EXTM3U\n${store.fileOf("1")!!.path}\n", file.readText())
        assertFalse(PlaylistFiles.update(store, playlists))
        lists["p"] = listOf(song("1"), song("2"))
        sync()
        downloadAll()
        assertTrue(PlaylistFiles.update(store, playlists))
        assertEquals(3, file.readLines().size)
        file.appendText("edited")
        lists["p"] = listOf(song("1"), song("2"), song("3"))
        sync()
        downloadAll()
        assertFalse(PlaylistFiles.update(store, playlists))
        store.removeAll()
        PlaylistFiles.update(store, playlists)
        assertTrue(file.exists())
        assertEquals("mine", File(playlists, "Road_ 1.m3u8").readText())
    }

    @Test
    fun thePlaylistFile_goesWithTheDownload() {
        store.put(PLAYLIST, "p", "Road", "", listOf(song("1")), 1)
        downloadAll()
        PlaylistFiles.update(store, playlists)
        assertTrue(File(playlists, "Road.m3u8").exists())
        store.remove(DownloadList.keyOf(PLAYLIST, "p"))
        assertTrue(PlaylistFiles.update(store, playlists))
        assertFalse(File(playlists, "Road.m3u8").exists())
    }

    @Test
    fun theGate_waitsForTheInterval_andAfterAFailedTry() {
        val hour = ServerSyncGate.HOUR_MS
        val now = 100 * hour
        assertEquals(0, ServerSyncGate.waitMs(1, now, 0, 0))
        assertEquals(5 * hour, ServerSyncGate.waitMs(6, now, now - hour, now - hour))
        assertEquals(ServerSyncGate.RETRY_MS, ServerSyncGate.waitMs(1, now, now - 2 * hour, now))
        assertEquals(0, ServerSyncGate.waitMs(1, now, now + hour, now + hour))
    }
}
