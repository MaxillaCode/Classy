package com.themoon.y1.sync.subsonic

import com.themoon.y1.navigation.ServerLevel
import com.themoon.y1.sync.subsonic.DownloadList.Kind.ALBUM
import com.themoon.y1.sync.subsonic.DownloadList.Kind.PLAYLIST
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dir by lazy { File(tmp.root, "Music/Aurral") }

    private fun song(id: String, title: String = "T$id", artist: String = "X", album: String = "A", track: Int = 1, albumId: String = "al") =
        ServerSong(id, title, artist, album, albumId, "c$id", track, 1, 60, 0, "mp3", "")

    private fun store(server: String = "s1") = DownloadStore(dir, server)

    /** As a download does. */
    private fun DownloadStore.finish(s: ServerSong): File {
        val f = newFile(s, "mp3")
        f.parentFile!!.mkdirs()
        f.writeText(s.id)
        assertTrue(setFile(s.id, f, false))
        return f
    }

    @Test
    fun theQueue_isKeptAfterARestart_inTheOrderOfTheLists() {
        val s = store()
        s.put(ALBUM, "al", "Album", "c", listOf(song("1"), song("2", track = 2)), 1)
        s.finish(song("1"))
        s.save()
        val again = store()
        assertEquals("2", again.next(emptySet())!!.id)
        assertNull(again.next(setOf("2")))
        assertEquals(1 to 2, again.counts())
        assertTrue(again.has("1"))
        assertEquals("1", again.fileOf("1")!!.readText())
        assertEquals(song("1"), again.songAt(again.fileOf("1")!!.path))
    }

    @Test
    fun onlyTheListsWithSongsToCome_wait_andSingleSongsCanLeaveTheQueue() {
        val s = store()
        s.put(ALBUM, "al", "Album", "", listOf(song("1"), song("2")), 1)
        s.put(PLAYLIST, "p", "List", "", listOf(song("1")), 1)
        s.putSong(song("3"), 1)
        s.putSong(song("4"), 1)
        s.finish(song("1"))
        s.finish(song("3"))
        assertEquals(listOf("al" to 1, "" to 1), s.waiting().map { it.first.id to it.second })
        s.removeWaitingSongs()
        assertEquals(listOf("al" to 1), s.waiting().map { it.first.id to it.second })
        assertTrue(s.isSingle("3"))
        assertFalse(s.isSingle("4"))
        s.finish(song("2"))
        assertEquals(0, s.waiting().size)
    }

    @Test
    fun theSelection_isInTheOrderOfTheList_withNoSongTwice() {
        val rows = listOf("1", "2", "1", "3").map { ServerRow("T$it", song = song(it)) }
        val artist = ServerRow("X", opens = ServerLevel.Artist("x", "X"))
        val album = ServerRow("A", cover = "c", opens = ServerLevel.Album("1", "A"))
        val sel = ServerSelection(ServerLevel.Songs)
        sel.toggle(rows[3])
        sel.toggle(rows[0])
        sel.toggle(artist)
        assertEquals(2, sel.count)
        assertFalse(album in sel)
        assertEquals(listOf("1", "3"), sel.of(rows).map { it.song!!.id })
        sel.toggle(rows[2])
        assertEquals(listOf("3"), sel.of(rows).map { it.song!!.id })
        sel.clear()
        sel.selectAll(rows + album) { it.song?.id == "2" }
        assertEquals(listOf("1", "3", null), sel.of(rows + album).map { it.song?.id })
    }

    @Test
    fun aSongInTwoLists_goesOnlyWithTheLast() {
        val s = store()
        s.put(ALBUM, "al", "Album", "", listOf(song("1"), song("2")), 1)
        s.put(PLAYLIST, "p", "List", "", listOf(song("2"), song("3")), 2)
        for (id in listOf("1", "2", "3")) s.finish(song(id))
        s.remove(DownloadList.keyOf(ALBUM, "al"))
        assertEquals(1, s.deleteUnwanted { it.delete() })
        assertNull(s.fileOf("1"))
        assertNotNull(s.fileOf("2"))
        s.removeAll()
        assertEquals(2, s.deleteUnwanted { it.delete() })
        assertEquals(0 to 0, s.counts())
    }

    @Test
    fun aFileThatCannotGoNow_goesLater_andDoesNotShow() {
        val s = store()
        s.putSong(song("1"), 1)
        assertTrue(s.hasWork())
        s.finish(song("1"))
        assertFalse(s.hasWork())
        s.removeSong("1")
        assertEquals(0, s.deleteUnwanted { false })
        assertTrue(s.hasWork())
        assertTrue(s.downloaded().isEmpty())
        s.save()
        assertEquals(1, store().deleteUnwanted { it.delete() })
    }

    @Test
    fun filesOfTheUser_areNeverReplacedOrDeleted() {
        val own = File(dir, "X/A/01 T1.mp3").apply { parentFile!!.mkdirs(); writeText("own") }
        val s = store()
        s.putSong(song("1"), 1)
        val mine = s.finish(song("1"))
        assertEquals("01 T1 (2).mp3", mine.name)
        s.removeAll()
        s.deleteUnwanted { it.delete() }
        assertFalse(mine.exists())
        assertEquals("own", own.readText())
    }

    @Test
    fun aPathOutOfTheFolder_isNotUsed() {
        val own = File(tmp.root, "Music/own.mp3").apply { parentFile!!.mkdirs(); writeText("own") }
        dir.mkdirs()
        File(dir, ".downloads-s1.json").writeText("""{"songs":[{"id":"1","title":"T","file":"../own.mp3"}],"lists":[]}""")
        val s = store()
        assertNull(s.fileOf("1"))
        s.deleteUnwanted { it.delete() }
        assertTrue(own.exists())
    }

    @Test
    fun aDamagedFile_isKeptAside() {
        dir.mkdirs()
        File(dir, ".downloads-s1.json").writeText("{broken")
        assertEquals(0 to 0, store().counts())
        assertTrue(File(dir, ".downloads-s1.json.bad").exists())
    }

    @Test
    fun eachServer_hasItsOwnDownloads() {
        store().apply { putSong(song("1"), 1); finish(song("1")); save() }
        assertFalse(store("s2").has("1"))
        assertTrue(store("s1").has("1"))
    }

    @Test
    fun names_fitTheCard() {
        val f = store().newFile(song("1", title = "What? / .. " + "x".repeat(200), artist = "..", album = "AC/DC: Live"), "mp3")
        val parts = f.path.removePrefix(dir.path + "/").split("/")
        assertEquals(3, parts.size)
        assertEquals("_", parts[0])
        assertEquals("AC_DC_ Live", parts[1])
        assertTrue(parts[2], parts[2].startsWith("01 What_ _ .. xxx") && parts[2].length <= 84)
    }

    @Test
    fun aFileThatTheUserDeleted_isWantedAgain() {
        val s = store()
        s.putSong(song("1"), 1)
        s.finish(song("1")).delete()
        assertNull(s.fileOf("1"))
        assertTrue(s.dropMissingFiles())
        assertEquals("1", s.next(emptySet())!!.id)
    }

    @Test
    fun aSongRemovedDuringItsDownload_isNotRecorded() {
        val s = store()
        s.putSong(song("1"), 1)
        s.removeSong("1")
        assertFalse(s.setFile("1", File(dir, "X/A/1.mp3"), false))
    }

    @Test
    fun anUpdatedPlaylist_dropsTheSongsThatLeft() {
        val s = store()
        s.put(PLAYLIST, "p", "List", "", listOf(song("1"), song("2")), 1)
        s.finish(song("1")); s.finish(song("2"))
        s.put(PLAYLIST, "p", "List", "", listOf(song("2"), song("3")), 2)
        assertEquals(1, s.deleteUnwanted { it.delete() })
        assertEquals(1 to 2, s.counts())
    }

    @Test
    fun offline_showsOnlyWhatIsHere() {
        val s = store()
        val a = song("1", "One", "The Beatles", "Help", 2, "al1")
        val b = song("2", "Two", "The Beatles", "Help", 1, "al1")
        val c = song("3", "Three", "ABBA", "Gold", 1, "al2")
        val missing = song("4", "Four", "Cher", "Believe", 1, "al3")
        s.put(PLAYLIST, "p", "Road", "pc", listOf(c, missing, a), 5)
        s.putSong(b, 9)
        for (x in listOf(a, b, c)) s.finish(x)
        fun titles(level: ServerLevel) = ServerRows.load(level, OfflineLibrary(s), { "$it Songs" }, "Flow").map { it.title }
        assertEquals(listOf("ABBA", "The Beatles"), titles(ServerLevel.Artists))
        assertEquals(listOf("Gold", "Help"), titles(ServerLevel.Albums))
        assertEquals(listOf("Help", "Gold"), titles(ServerLevel.Newest))
        assertEquals(listOf("Two", "One"), titles(ServerLevel.Album("al1", "Help")))
        assertEquals(listOf("Help"), titles(ServerLevel.Artist("artist:9", "The Beatles")))
        assertEquals(listOf("Three", "One"), titles(ServerLevel.Playlist("p", "Road")))
        assertEquals(listOf("One", "Three", "Two"), titles(ServerLevel.Songs))
        assertEquals("2 Songs", ServerRows.load(ServerLevel.Playlists, OfflineLibrary(s), { "$it Songs" }, "Flow").single().line2)
    }
}
