package com.themoon.y1.sync.subsonic

import com.themoon.y1.navigation.ServerLevel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServerRowsTest {

    private val calls = ArrayList<String>()

    /** A library whose server gives [answers] (method → answer); [calls] has the requests. */
    private fun library(vararg answers: Pair<String, String>) = SubsonicLibrary { method, params ->
        calls += (listOf(method) + params.map { "${it.first}=${it.second}" }).joinToString(" ")
        JSONObject(answers.toMap().getValue(method))
    }

    private fun load(level: ServerLevel, library: SubsonicLibrary) = ServerRows.load(level, library, { "$it Songs" }, "Flow")

    @Test
    fun artists_areInOneList_AToZ_withoutThe() {
        val lib = library("getArtists" to """{"artists":{"index":[
            {"name":"B","artist":[{"id":"artist:2","name":"The Beatles"},{"id":"artist:3","name":"Björk"}]},
            {"name":"A","artist":{"id":"artist:1","name":"ABBA"}}]}}""")
        val rows = load(ServerLevel.Artists, lib)
        assertEquals(listOf("ABBA", "The Beatles", "Björk"), rows.map { it.title })
        assertEquals(ServerLevel.Artist("artist:2", "The Beatles"), rows[1].opens)
        assertNull(rows[1].cover)
    }

    @Test
    fun albums_areReadPageByPage() {
        fun page(from: Int, n: Int) = (from until from + n).joinToString(",", """{"albumList2":{"album":[""", "]}}") {
            """{"id":"album:$it","name":"Album ${1000 + it}","artist":"X","year":1999,"coverArt":"album:$it"}"""
        }
        val lib = SubsonicLibrary { _, params ->
            val offset = params.first { it.first == "offset" }.second.toInt()
            calls += offset.toString()
            JSONObject(if (offset == 0) page(0, SubsonicLibrary.PAGE) else page(offset, 3))
        }
        val albums = lib.albums()
        assertEquals(listOf("0", "500"), calls)
        assertEquals(503, albums.size)
    }

    @Test
    fun albums_aServerThatIgnoresTheOffset_endsTheLoad() {
        val same = (0 until SubsonicLibrary.PAGE).joinToString(",", """{"albumList2":{"album":[""", "]}}") { """{"id":"$it","name":"$it"}""" }
        assertEquals(SubsonicLibrary.PAGE, library("getAlbumList2" to same).albums().size)
        assertEquals(2, calls.size)
    }

    @Test
    fun anAlbumRow_hasTheArtistAndTheYear() {
        val lib = library("getAlbumList2" to """{"albumList2":{"album":[{"id":"a","name":"Blue","artist":"Joni","year":1971,"coverArt":"c"},{"id":"b","name":"Red","artist":null}]}}""")
        val rows = load(ServerLevel.Newest, lib)
        assertEquals(ServerRow("Blue", "Joni • 1971", "c", null, ServerLevel.Album("a", "Blue")), rows[0])
        assertEquals("", rows[1].line2)
        assertEquals("getAlbumList2 type=newest size=50 offset=0", calls.single())
    }

    @Test
    fun albumSongs_areByDiscAndTrack_withTheArtistOnlyWhenTheyDiffer() {
        val one = """{"album":{"song":[{"id":"2","title":"B","artist":"X","track":2,"duration":61},{"id":"3","title":"C","artist":"X","track":1,"discNumber":2,"duration":5},{"id":"1","title":"A","artist":"X","track":1,"duration":200}]}}"""
        val rows = load(ServerLevel.Album("album:1", "One"), library("getAlbum" to one))
        assertEquals(listOf("A", "B", "C"), rows.map { it.title })
        assertEquals(listOf("3:20", "1:01", "0:05"), rows.map { it.time })
        assertTrue(rows.all { it.line2.isEmpty() && it.cover == null && it.opens == null })
        val two = """{"album":{"song":[{"id":"1","title":"A","artist":"X","track":1},{"id":"2","title":"B","artist":"Y","track":2}]}}"""
        assertEquals(listOf("X", "Y"), load(ServerLevel.Album("a", "Two"), library("getAlbum" to two)).map { it.line2 })
    }

    @Test
    fun playlists_showTheCount_andWhichAreFlows() {
        val lib = library("getPlaylists" to """{"playlists":{"playlist":[{"id":"shared:1","name":"Road","songCount":12},{"id":"flow:2","name":"Daily","songCount":30}]}}""")
        assertEquals(listOf("Flow • 30 Songs", "12 Songs"), load(ServerLevel.Playlists, lib).map { it.line2 })
    }

    @Test
    fun playlistSongs_keepTheOrderOfThePlaylist() {
        val lib = library("getPlaylist" to """{"playlist":{"entry":[{"id":"9","title":"Z","artist":"X","track":9},{"id":"1","title":"A","artist":"Y","track":1}]}}""")
        assertEquals(listOf("Z", "A"), load(ServerLevel.Playlist("shared:1", "Road"), lib).map { it.title })
        assertEquals("getPlaylist id=shared:1", calls.single())
    }

    @Test
    fun aFavoriteSongOnTwoAlbums_showsOnce() {
        val lib = library("getStarred2" to """{"starred2":{"song":[
            {"id":"song:r1","title":"A","artist":"X","duration":10,"musicBrainzId":"r1"},
            {"id":"album-song:5:r1","title":"A","artist":"X","duration":10,"musicBrainzId":"r1"},
            {"id":"song:n1","title":"B","artist":"X","duration":10,"musicBrainzId":""},
            {"id":"song:n2","title":"B","artist":"X","duration":99,"musicBrainzId":""}]}}""")
        assertEquals(listOf("song:r1", "song:n1", "song:n2"), lib.favorites().songs.map { it.id })
    }

    @Test
    fun anEmptyServer_givesEmptyLists() {
        val empty = SubsonicLibrary { _, _ -> JSONObject("{}") }
        for (level in listOf(ServerLevel.Artists, ServerLevel.Albums, ServerLevel.Newest, ServerLevel.Playlists, ServerLevel.FavoriteSongs)) {
            assertTrue(level.toString(), load(level, empty).isEmpty())
        }
    }

    @Test
    fun cache_keepsAListForFiveMinutes_andForOneServer() {
        var now = 1000L
        val cache = ServerListCache { now }
        val rows = listOf(ServerRow("A"))
        cache.use("s1")
        cache.put("s1", ServerLevel.Artists, rows)
        assertEquals(rows, cache.get(ServerLevel.Artists))
        now += ServerListCache.MAX_AGE_MS
        assertNull(cache.get(ServerLevel.Artists))
        cache.put("s1", ServerLevel.Artists, rows)
        cache.use("s2")
        assertNull(cache.get(ServerLevel.Artists))
        // A load of the old server that ends late
        cache.put("s1", ServerLevel.Artists, rows)
        assertNull(cache.get(ServerLevel.Artists))
    }

    @Test
    fun cache_hasALimit() {
        val cache = ServerListCache { 0L }
        for (i in 0..ServerListCache.MAX_LISTS) cache.put("", ServerLevel.Album("$i", ""), emptyList())
        assertNull(cache.get(ServerLevel.Album("0", "")))
        assertNotNull(cache.get(ServerLevel.Album("1", "")))
    }
}
