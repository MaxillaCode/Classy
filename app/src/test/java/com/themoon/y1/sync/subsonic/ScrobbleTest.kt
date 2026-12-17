package com.themoon.y1.sync.subsonic

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import kotlin.concurrent.thread

class ScrobbleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val file by lazy { File(tmp.root, "plays.json") }
    private val queue by lazy { ScrobbleQueue(file) }

    /** What the server kept. [fail]: the error of the next send; [keepsIt]: the play came through all the same. */
    private val kept = ArrayList<Long>()
    private var fail: IOException? = null
    private var keepsIt = false
    private var canAsk = true

    private val server = object : ScrobbleServer {
        override fun send(play: Play) {
            // On the storage before the request
            assertTrue(ScrobbleQueue(file).first("s")!!.isUnsure)
            val e = fail
            fail = null
            if (e == null || keepsIt) kept += play.startedMs
            if (e != null) throw e
        }
        override fun has(play: Play): Boolean? = if (canAsk) play.startedMs in kept else null
    }

    private fun add(vararg times: Long) = times.forEach { queue.add(Play("s", "song:$it", "T", it)) }

    private fun run() = ScrobbleSender.run(queue, "s", server)

    @Test
    fun playsWait_andGoInTheirOrder_afterARestart() {
        add(1, 2, 3)
        assertNull(ScrobbleSender.run(ScrobbleQueue(file), "s", server))
        assertEquals(listOf(1L, 2L, 3L), kept)
        assertEquals(0, ScrobbleQueue(file).count("s"))
    }

    @Test
    fun noConnection_keepsThePlays_asNotSent() {
        add(1, 2)
        fail = UnknownHostException()
        assertNotNull(run())
        assertEquals(2, queue.count("s"))
        assertFalse(queue.first("s")!!.isUnsure)
        assertNull(run())
        assertEquals(listOf(1L, 2L), kept)
    }

    @Test
    fun aLostAnswer_doesNotCountThePlayTwice() {
        for (e in listOf(SocketTimeoutException(), EOFException(), SubsonicHttpException(502))) {
            kept.clear()
            add(1, 2)
            fail = e
            keepsIt = true
            assertNotNull(run())
            assertNull(run())
            assertEquals(e.toString(), listOf(1L, 2L), kept)
        }
    }

    @Test
    fun aLostRequest_isSentAgain() {
        add(1)
        fail = SocketTimeoutException()
        run()
        assertNull(run())
        assertEquals(listOf(1L), kept)
    }

    @Test
    fun aPlayThatCannotBeChecked_isDropped() {
        canAsk = false
        add(1, 2)
        fail = SocketTimeoutException()
        run()
        assertNull(run())
        assertEquals(listOf(2L), kept)
    }

    @Test
    fun aRefusedPlay_isDropped_butARefusedSignInIsNot() {
        add(1, 2)
        fail = SubsonicException(70, "")
        assertNull(run())
        assertEquals(listOf(2L), kept)
        add(3)
        fail = SubsonicException(44, "")
        assertNotNull(run())
        assertEquals(1, queue.count("s"))
        assertFalse(queue.first("s")!!.isUnsure)
    }

    @Test
    fun theQueue_isOfOneServer_andHasALimit() {
        queue.add(Play("other", "x", "T", 9))
        add(1)
        run()
        assertEquals(1, queue.count("other"))
        assertEquals(listOf(1L), kept)
    }

    private val requests = Collections.synchronizedList(ArrayList<String>())

    /** A server that gives [answers] in their order; null = it closes the connection with no answer. */
    private fun client(vararg answers: String?, auth: SubsonicAuth = SubsonicAuth.ApiKey("key")): SubsonicClient {
        val socket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            for (a in answers.toList() + listOf(null, null)) socket.accept().use { c ->
                val input = c.getInputStream().bufferedReader()
                val head = generateSequence { input.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                val length = head.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                requests += (head + String(CharArray(length) { input.read().toChar() })).joinToString("\n")
                if (a != null) c.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${a.toByteArray().size}\r\nConnection: close\r\n\r\n$a".toByteArray())
            }
        }
        return SubsonicClient("http://127.0.0.1:${socket.localPort}/music", auth, null)
    }

    @Test
    fun theRequest_hasTheStart_andIsSentOnce() {
        client("""{"subsonic-response":{"status":"ok"}}""").scrobble("song:1", 1_800_000_000_123)
        assertTrue(requests[0], requests[0].startsWith("POST /music/rest/scrobble") && requests[0].endsWith("id=song%3A1&submission=true&time=1800000000123"))
        requests.clear()
        try {
            client(null).scrobble("song:1", 0)
            fail("no error")
        } catch (e: IOException) {
            assertEquals(ScrobbleSender.After.UNSURE, ScrobbleSender.After.of(e))
        }
        Thread.sleep(200)
        assertEquals(1, requests.size)
        assertFalse(requests[0].contains("time="))
    }

    @Test
    fun theAlbumsThatMissATrack_comeFromTheApiOfAurral() {
        fun page(more: Boolean, vararg albums: String) = """{"kind":"albums","hasMore":$more,"albums":[${albums.joinToString(",")}]}"""
        val c = client(
            page(true, """{"identityKey":"a:1/ü","trackCount":12,"availableTrackCount":3}"""),
            page(false, """{"identityKey":"b","trackCount":5,"availableTrackCount":5}""")
        )
        val incomplete = c.incompleteAlbums()!!
        assertEquals(setOf("a:1/ü"), incomplete)
        assertTrue(requests[1], requests[1].contains("/api/library?kind=albums&status=missing") && requests[1].contains("page=2"))
        fun album(id: String) = ServerAlbum(id, id, "X", 0, "")
        val all = listOf(album("album:a:1%2F%C3%BC"), album("album:b"))
        val library = CompleteAlbums(object : ServerLibrary by SubsonicLibrary({ _, _ -> org.json.JSONObject() }) {
            override fun albums() = all
        }, incomplete)
        assertEquals(listOf("album:b"), library.albums().map { it.id })
        assertNull(client("<html>").incompleteAlbums())
        assertNull(client("{}", auth = SubsonicAuth.Token("u", "s", "t")).incompleteAlbums())
    }

    @Test
    fun theHistory_tellsIfAPlayIsThere() {
        val events = """{"events":[{"title":"B","playedAt":300},{"title":"A","playedAt":200}]}"""
        assertEquals(true, client(events).hasPlay(200))
        assertTrue(requests[0], requests[0].startsWith("GET /music/api/play-events?limit=100&offset=0 ") && requests[0].contains("X-Api-Key: key"))
        assertEquals(false, client(events).hasPlay(250))
        assertNull(client("<html>").hasPlay(200))
        assertNull(client(events, auth = SubsonicAuth.Token("u", "s", "t")).hasPlay(200))
    }
}
