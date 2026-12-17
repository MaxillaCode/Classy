package com.themoon.y1.sync.subsonic

import com.themoon.y1.sync.webdav.NotEnoughSpace
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

class SubsonicDownloadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val part by lazy { File(tmp.root, "a.part") }
    private val tag by lazy { File(tmp.root, "a.tag") }
    private val heads = Collections.synchronizedList(ArrayList<String>())
    private val answers = ArrayDeque<String>()
    private lateinit var server: ServerSocket

    @Before
    fun start() {
        server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            try {
                while (true) server.accept().use { c ->
                    val input = c.getInputStream().bufferedReader(Charsets.UTF_8)
                    val head = StringBuilder()
                    var length = 0
                    while (true) {
                        val line = input.readLine()
                        if (line.isNullOrEmpty()) break
                        head.append(line).append('\n')
                        if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                    }
                    repeat(length) { input.read() }
                    heads += head.toString()
                    c.getOutputStream().apply { write(answers.removeFirst().toByteArray()); flush() }
                }
            } catch (_: IOException) {
                // the end of the test
            }
        }
    }

    @After
    fun stop() = server.close()

    private fun answer(status: String, length: Int, body: String, vararg headers: String) {
        answers += (listOf("HTTP/1.1 $status", "Content-Type: audio/mpeg", "Content-Length: $length", "Connection: close") + headers)
            .joinToString("\r\n") + "\r\n\r\n" + body
    }

    private fun download(cancelled: () -> Boolean = { false }) =
        SubsonicClient("http://127.0.0.1:${server.localPort}", SubsonicAuth.ApiKey("secret"), null).download("song:1", part, tag, cancelled) { _, _ -> }

    private fun failure(): Throwable = try {
        download()
        throw AssertionError("no error")
    } catch (e: IOException) {
        e
    }

    @Test
    fun aWholeFile() {
        answer("200 OK", 6, "abcdef", "ETag: \"v1\"")
        assertEquals("audio/mpeg", download())
        assertEquals("abcdef", part.readText())
        assertTrue(heads[0], heads[0].startsWith("POST /rest/download HTTP/1.1"))
        assertFalse(heads[0], heads[0].contains("Range"))
    }

    @Test
    fun aLostConnection_goesOnWhereItStopped() {
        answer("200 OK", 6, "abc", "ETag: W/\"v1\"")
        assertEquals(DownloadError.RETRY, DownloadError.of(failure()))
        assertEquals("abc", part.readText())
        answer("206 Partial Content", 3, "def", "Content-Range: bytes 3-5/6", "ETag: W/\"v1\"")
        download()
        assertEquals("abcdef", part.readText())
        assertTrue(heads[1], heads[1].contains("Range: bytes=3-\n") && heads[1].contains("If-Range: W/\"v1\"\n"))
    }

    @Test
    fun anotherFileOnTheServer_startsAgain() {
        part.writeText("old")
        tag.writeText("\"v1\"")
        answer("200 OK", 5, "fresh", "ETag: \"v2\"")
        download()
        assertEquals("fresh", part.readText())
        assertEquals("\"v2\"", tag.readText())
    }

    @Test
    fun aPartWithNoTag_startsAgain() {
        part.writeText("old")
        answer("200 OK", 3, "new")
        download()
        assertEquals("new", part.readText())
        assertFalse(tag.exists())
    }

    @Test
    fun aPartThatIsTooLong_isDeleted() {
        part.writeText("toolong")
        tag.writeText("\"v1\"")
        answer("416 Range Not Satisfiable", 0, "")
        assertEquals(DownloadError.RETRY, DownloadError.of(failure()))
        assertFalse(part.exists())
    }

    @Test
    fun anErrorInJson_isNotTheFile() {
        val body = """{"subsonic-response":{"status":"failed","error":{"code":50,"message":"No"}}}"""
        answers += "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        val e = failure()
        assertEquals(DownloadError.SKIP, DownloadError.of(e))
        assertFalse(part.exists())
    }

    @Test
    fun aCancel_keepsThePart() {
        answer("200 OK", 3, "abc", "ETag: \"v1\"")
        try {
            download { true }
            fail("no cancel")
        } catch (_: CancellationException) {
        }
        assertTrue(tag.exists())
    }

    @Test
    fun errors_saySkipStopOrRetry() {
        assertEquals(DownloadError.SKIP, DownloadError.of(SubsonicException(70, "")))
        assertEquals(DownloadError.SKIP, DownloadError.of(SubsonicHttpException(404)))
        for (e in listOf(SubsonicException(40, ""), SubsonicException(44, ""), SubsonicHttpException(403), NotEnoughSpace(2, 1), SubsonicRedirect(), NotSubsonic(), OutOfMemoryError())) {
            assertEquals(e.toString(), DownloadError.STOP, DownloadError.of(e))
        }
        for (e in listOf(SubsonicHttpException(429), SubsonicHttpException(502), UnknownHostException(), SocketTimeoutException())) {
            assertEquals(e.toString(), DownloadError.RETRY, DownloadError.of(e))
        }
    }

    @Test
    fun extension_isOfTheSong_elseOfTheAnswer() {
        assertEquals("m4a", DownloadError.extension("M4A", "audio/mpeg"))
        assertEquals("flac", DownloadError.extension("", "audio/flac"))
        assertEquals("m4a", DownloadError.extension("../x", "audio/mp4"))
        assertEquals("mp3", DownloadError.extension("", ""))
    }
}
