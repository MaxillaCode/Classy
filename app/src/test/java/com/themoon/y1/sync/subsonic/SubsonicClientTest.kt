package com.themoon.y1.sync.subsonic

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.UnknownHostException
import kotlin.concurrent.thread

class SubsonicClientTest {

    private var server: ServerSocket? = null

    /** The request line and the body of the last request. */
    @Volatile private var requestLine = ""
    @Volatile private var requestBody = ""

    @After
    fun stop() {
        server?.close()
    }

    /** A server that gives [answer] (a full HTTP answer) to one request. Returns its address. */
    private fun serve(answer: String): String {
        val socket = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).also { server = it }
        thread(isDaemon = true) {
            socket.accept().use { c ->
                val input = c.getInputStream().bufferedReader(Charsets.UTF_8)
                requestLine = input.readLine()
                var length = 0
                while (true) {
                    val line = input.readLine()
                    if (line.isNullOrEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                }
                val body = CharArray(length)
                var read = 0
                while (read < length) read += input.read(body, read, length - read)
                requestBody = String(body)
                c.getOutputStream().apply { write(answer.toByteArray(Charsets.UTF_8)); flush() }
            }
        }
        return "http://127.0.0.1:${socket.localPort}"
    }

    private fun http(status: String, body: String, vararg headers: String) =
        (listOf("HTTP/1.1 $status", "Content-Length: ${body.toByteArray().size}", "Connection: close") + headers).joinToString("\r\n") + "\r\n\r\n" + body

    private fun failure(answer: String, auth: SubsonicAuth = SubsonicAuth.ApiKey("k")): Throwable = try {
        SubsonicClient(serve(answer), auth, null).ping()
        throw AssertionError("no error")
    } catch (e: java.io.IOException) {
        e
    }

    private fun failed(code: Int) =
        http("200 OK", """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":$code,"message":"No"}}}""")

    @Test
    fun ping_readsTheServer_andKeepsTheKeyOutOfTheUrl() {
        val url = serve(http("200 OK", """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"aurral","serverVersion":"3.4.0","openSubsonic":true}}"""))
        val s = SubsonicClient(url, SubsonicAuth.ApiKey("secret+key"), null).ping()
        assertEquals("aurral 3.4.0", s.label)
        assertEquals("POST /rest/ping HTTP/1.1", requestLine)
        assertEquals("v=1.16.1&c=Classy&f=json&apiKey=secret%2Bkey", requestBody)
    }

    @Test
    fun token_isTheOneOfTheProtocol_andHasNoPassword() {
        // The example of the Subsonic API documentation
        val t = SubsonicAuth.Token.of("ann", "sesame", "c19b2d")
        assertEquals("26719a1196d2a940705a59634eb18eab", t.token)
        assertEquals(listOf("u" to "ann", "t" to t.token, "s" to "c19b2d"), t.params)
        assertEquals(32, newSalt().length)
        assertNotEquals(newSalt(), newSalt())
    }

    @Test
    fun url_keepsThePathOfTheServer() {
        val auth = SubsonicAuth.ApiKey("k")
        for (base in listOf("https://m.example/music", "https://m.example/music/", "https://m.example/music/?x=1")) {
            assertEquals("https://m.example/music/rest/ping", SubsonicClient(base, auth, null).urlOf("ping").toString())
        }
        assertEquals("https://m.example/rest/ping", SubsonicClient("https://m.example", auth, null).urlOf("ping").toString())
    }

    @Test
    fun anErrorWithHttp200_isAnError() {
        val e = failure(failed(44))
        assertEquals(44, (e as SubsonicException).code)
        assertEquals("API key refused", subsonicErrorText(e))
    }

    @Test
    fun aWebPage_isNotASubsonicServer() {
        assertTrue(failure(http("200 OK", "<html>Sign in</html>")) is NotSubsonic)
        assertTrue(failure(http("200 OK", """{"hello":1}""")) is NotSubsonic)
    }

    @Test
    fun aRedirect_isNotFollowed() {
        assertTrue(failure(http("302 Found", "", "Location: https://login.example/")) is SubsonicRedirect)
    }

    @Test
    fun errorTexts() {
        assertEquals("Check username/password", subsonicErrorText(SubsonicException(40, "x")))
        assertEquals("[This server does not accept API keys]", subsonicErrorText(SubsonicException(10, "x")) { "[$it]" })
        assertEquals("Not found", subsonicErrorText(SubsonicException(70, "Not found")))
        assertEquals("No Subsonic server at this address", subsonicErrorText(SubsonicHttpException(404)))
        assertEquals("HTTP 502", subsonicErrorText(SubsonicHttpException(502)))
        assertEquals("Server unreachable", subsonicErrorText(UnknownHostException("m")))
    }

    @Test
    fun aCover_isReadAsBytes_butAnErrorInJsonIsNot() {
        val ok = SubsonicClient(serve(http("200 OK", "JPEG", "Content-Type: image/jpeg")), SubsonicAuth.ApiKey("k"), null)
        assertEquals("JPEG", String(ok.bytes("getCoverArt", 10, "id" to "album:1")))
        assertTrue(requestBody.endsWith("&id=album%3A1"))
        server?.close()
        val answer = http("200 OK", """{"subsonic-response":{"status":"failed","error":{"code":70,"message":"No"}}}""", "Content-Type: application/json; charset=utf-8")
        try {
            SubsonicClient(serve(answer), SubsonicAuth.ApiKey("k"), null).bytes("getCoverArt", 1000, "id" to "x")
            fail("no error")
        } catch (e: SubsonicException) {
            assertEquals(70, e.code)
        }
    }

    /** Sends the stream request as the player does. */
    private fun stream(answer: String): String {
        val client = SubsonicClient(serve(answer), SubsonicAuth.ApiKey("k"), null)
        val r = client.streamRequest("song:recording:1")
        val body = okhttp3.RequestBody.create(null, r.form)
        val request = okhttp3.Request.Builder().url(r.url).header("Content-Type", StreamRequest.CONTENT_TYPE).post(body).build()
        return client.streamHttp.newCall(request).execute().use { it.body()!!.string() }
    }

    @Test
    fun aSong_isAskedAsTheOriginalFile() {
        assertEquals("ID3", stream(http("200 OK", "ID3", "Content-Type: audio/mpeg")))
        assertEquals("POST /rest/stream HTTP/1.1", requestLine)
        assertEquals("v=1.16.1&c=Classy&f=json&apiKey=k&id=song%3Arecording%3A1&format=raw", requestBody)
    }

    @Test
    fun anErrorInPlaceOfASong_isNotAudio() {
        try {
            stream(http("200 OK", """{"subsonic-response":{"status":"failed","error":{"code":44,"message":"No"}}}""", "Content-Type: application/json"))
            fail("no error")
        } catch (e: SubsonicException) {
            assertEquals(44, e.code)
        }
        server?.close()
        try {
            stream(http("200 OK", "<html>Sign in</html>", "Content-Type: text/html"))
            fail("no error")
        } catch (_: NotSubsonic) {
        }
    }

    @Test
    fun serverWithNoName() {
        assertEquals("Subsonic", SubsonicServer("", "").label)
    }
}
