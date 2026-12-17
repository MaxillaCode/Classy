package com.themoon.y1.sync.subsonic

import com.themoon.y1.sync.webdav.PinningTrustManager
import com.themoon.y1.sync.webdav.Propfind
import com.themoon.y1.sync.webdav.serverUri
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import okio.Buffer
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

/** What `ping` tells about the server ("aurral", "3.4.0"). Old Subsonic servers send no name. */
data class SubsonicServer(val type: String, val version: String) {
    /** "aurral 3.4.0", or "Subsonic" when the server sends no name. */
    val label: String get() = "${type.ifEmpty { "Subsonic" }} $version".trim()
}

/**
 * The `subsonic-response` object of [text]. A failed answer throws [SubsonicException], anything that is not a
 * Subsonic answer [NotSubsonic].
 */
internal fun parseSubsonic(text: String): JSONObject {
    val root = try {
        JSONObject(text).optJSONObject("subsonic-response")
    } catch (_: JSONException) {
        null
    } ?: throw NotSubsonic()
    if (root.optString("status") == "ok") return root
    val error = root.optJSONObject("error") ?: throw NotSubsonic()
    throw SubsonicException(error.optInt("code", 0), error.optString("message", ""))
}

/** The request of a song: a form POST of [form] to [url], so that the player can send it with its own byte range. */
class StreamRequest(val url: String, val form: ByteArray) {
    companion object {
        const val CONTENT_TYPE = "application/x-www-form-urlencoded"
    }
}

/**
 * Subsonic API over HTTP, as Aurral has it. Each request is a form POST, so the API key or token is not in the URL.
 * [trust]: the certificate check for HTTPS (it checks the host name itself, see CertPin), or null for HTTP.
 */
class SubsonicClient(baseUrl: String, private val auth: SubsonicAuth, trust: PinningTrustManager?) {

    private val base: HttpUrl =
        serverUri(baseUrl)?.let { HttpUrl.parse(it.toString()) } ?: throw IOException("Not a valid URL")

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        // No redirects: the credentials must not go to another host
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            if (trust != null) {
                val ctx = SSLContext.getInstance("TLS")
                ctx.init(null, arrayOf(trust), null)
                sslSocketFactory(ctx.socketFactory, trust)
                hostnameVerifier { _, _ -> true } // the trust manager checked the name, or the certificate is pinned
            }
        }
        .build()

    internal fun urlOf(method: String): HttpUrl =
        base.newBuilder().query(null).fragment(null).addPathSegment("rest").addPathSegment(method).build()

    /** Calls [method] and returns its `subsonic-response`. */
    fun call(method: String, vararg params: Pair<String, String>): JSONObject = callWithin(CALL_TIMEOUT_S, method, *params)

    /** [call], in at most [seconds]. */
    fun callWithin(seconds: Long, method: String, vararg params: Pair<String, String>): JSONObject = post(method, params, seconds) { body ->
        parseSubsonic(String(Propfind.readLimited(body.byteStream()), Charsets.UTF_8))
    }

    /**
     * Calls [method] for a small file (a cover) of at most [maxBytes]. An error of the server also comes with HTTP 200,
     * so an answer in JSON is never the file.
     */
    fun bytes(method: String, maxBytes: Int, vararg params: Pair<String, String>): ByteArray = post(method, params, FILE_TIMEOUT_S) { body ->
        if (body.contentType()?.subtype().orEmpty().contains("json")) {
            parseSubsonic(body.string())
            throw NotSubsonic()
        }
        if (body.contentLength() > maxBytes) throw IOException("The server answer is too large")
        val data = Propfind.readLimited(body.byteStream())
        if (data.size > maxBytes) throw IOException("The server answer is too large")
        data
    }

    /** The original file of the song [id] (`format=raw`: no conversion), which the server gives with byte ranges. */
    fun streamRequest(id: String): StreamRequest =
        StreamRequest(urlOf("stream").toString(), Buffer().also { formOf(arrayOf("id" to id, "format" to "raw")).writeTo(it) }.readByteArray())

    /**
     * The HTTP client of the songs. A Subsonic error also comes with HTTP 200: here it is an error, so that the player
     * does not read its text as audio.
     */
    val streamHttp: OkHttpClient by lazy {
        http.newBuilder().readTimeout(20, TimeUnit.SECONDS).addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val type = response.body()?.contentType()
            if (response.isSuccessful && type != null && (type.type() == "text" || type.subtype().contains("json") || type.subtype().contains("xml"))) {
                response.use { parseSubsonic(String(Propfind.readLimited(it.body()!!.byteStream()), Charsets.UTF_8)) }
                throw NotSubsonic()
            }
            response
        }.build()
    }

    /**
     * Downloads the original file of the song [id] into [part]. A [part] that is there already goes on where it
     * stopped, when the server still has the same file ([tag] keeps its ETag). [progress]: the bytes so far and the size
     * (-1 = not known). Returns the content type.
     */
    fun download(id: String, part: File, tag: File, cancelled: () -> Boolean, progress: (Long, Long) -> Unit): String {
        val etag = if (part.isFile && tag.isFile) tag.readText() else ""
        val have = if (etag.isEmpty()) 0L else part.length()
        val request = Request.Builder().url(urlOf("download")).post(formOf(arrayOf("id" to id)))
            .header("Accept-Encoding", "identity") // the bytes that come are the bytes of the file
        // If-Range: another file now = the answer is the whole new file, not the rest of it
        if (have > 0) request.header("Range", "bytes=$have-").header("If-Range", etag)
        streamHttp.newCall(request.build()).execute().use { response ->
            if (response.isRedirect) throw SubsonicRedirect()
            if (response.code() == 416) { // nothing is left of this file, or the part is too long: start again
                part.delete()
                throw IOException("Short download")
            }
            if (!response.isSuccessful) throw SubsonicHttpException(response.code())
            val body = response.body() ?: throw NotSubsonic()
            val goesOn = response.code() == 206 && response.header("Content-Range").orEmpty().startsWith("bytes $have-")
            if (response.code() == 206 && !goesOn) throw IOException("Wrong range")
            var total = if (goesOn) have else 0L
            val size = if (body.contentLength() >= 0) total + body.contentLength() else -1L
            if (!goesOn) {
                tag.delete()
                part.delete()
                response.header("ETag")?.let { tag.writeText(it) }
            }
            FileOutputStream(part, goesOn).use { out ->
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (cancelled()) throw CancellationException("Download cancelled")
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    total += n
                    progress(total, size)
                }
                out.fd.sync()
            }
            if (total == 0L || (size >= 0 && total != size)) throw IOException("Short download")
            return body.contentType()?.toString().orEmpty()
        }
    }

    /**
     * For a play: one new connection and no second try. OkHttp sends a request again by itself when a kept connection
     * was closed, and the server would count the play twice.
     */
    private val onceHttp: OkHttpClient by lazy {
        http.newBuilder().retryOnConnectionFailure(false).connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
    }

    /** Tells the server that the song [id] was played. [startedMs]: when it started, 0 = the server takes the time of now. */
    fun scrobble(id: String, startedMs: Long) {
        val params = arrayListOf("id" to id, "submission" to "true")
        if (startedMs > 0) params += "time" to startedMs.toString()
        post("scrobble", params.toTypedArray(), PLAY_TIMEOUT_S, onceHttp) { body ->
            parseSubsonic(String(Propfind.readLimited(body.byteStream()), Charsets.UTF_8))
        }
    }

    /**
     * True when the history of Aurral has a play that started at [startedMs] (to the millisecond); null when this cannot be asked
     * (another server, or a sign-in with no API key). This is the API of Aurral, not of Subsonic.
     */
    fun hasPlay(startedMs: Long): Boolean? {
        if (startedMs <= 0) return null
        for (page in 0 until HISTORY_PAGES) {
            val events = aurral("play-events", PLAY_TIMEOUT_S, "limit" to "$HISTORY_PAGE", "offset" to "${page * HISTORY_PAGE}")
                ?.takeIf { it.has("events") }?.list("events") ?: return null
            if (events.any { it.optLong("playedAt") == startedMs }) return true
            // The newest come first: the rest is older than this play
            if (events.size < HISTORY_PAGE || events.last().optLong("playedAt") < startedMs) return false
        }
        return null
    }

    /**
     * The keys of the albums of which Aurral knows tracks that it does not have; null when this cannot be asked (as for
     * [hasPlay]).
     */
    fun incompleteAlbums(): Set<String>? {
        val keys = HashSet<String>()
        for (page in 1..ALBUM_PAGES) {
            val answer = aurral("library", CALL_TIMEOUT_S, "kind" to "albums", "status" to "missing", "availableOnly" to "true",
                "compact" to "true", "pageSize" to "100", "page" to "$page")?.takeIf { it.has("albums") } ?: return null
            for (a in answer.list("albums")) {
                // Also looked at here: a version that does not know the status gives all albums
                if (a.optInt("availableTrackCount") < a.optInt("trackCount")) keys += a.text("identityKey")
            }
            if (!answer.optBoolean("hasMore")) break
        }
        return keys
    }

    /**
     * Asks [method] of the own API of Aurral. Null with no API key, or when the server does not have it (a server that is
     * not Aurral). Throws when it does not answer.
     */
    private fun aurral(method: String, timeoutS: Long, vararg query: Pair<String, String>): JSONObject? {
        val key = (auth as? SubsonicAuth.ApiKey)?.params?.first()?.second ?: return null
        val url = base.newBuilder().query(null).fragment(null).addPathSegment("api").addPathSegment(method)
            .apply { for ((name, value) in query) addQueryParameter(name, value) }.build()
        val request = Request.Builder().url(url).header("X-Api-Key", key).build()
        return http.newCall(request).apply { timeout().timeout(timeoutS, TimeUnit.SECONDS) }.execute().use { response ->
            if (response.code() >= 500 || response.code() == 429) throw SubsonicHttpException(response.code())
            val body = response.body()?.takeIf { response.isSuccessful } ?: return null
            try {
                JSONObject(String(Propfind.readLimited(body.byteStream()), Charsets.UTF_8))
            } catch (_: JSONException) {
                null
            }
        }
    }

    private fun formOf(params: Array<out Pair<String, String>>): FormBody {
        val form = FormBody.Builder().add("v", API_VERSION).add("c", CLIENT_NAME).add("f", "json")
        for ((name, value) in auth.params) form.add(name, value)
        for ((name, value) in params) form.add(name, value)
        return form.build()
    }

    /** At most [timeoutS] seconds in all. */
    private fun <T> post(
        method: String, params: Array<out Pair<String, String>>, timeoutS: Long, client: OkHttpClient = http, read: (ResponseBody) -> T
    ): T {
        val request = Request.Builder().url(urlOf(method)).post(formOf(params)).build()
        val call = client.newCall(request).apply { timeout().timeout(timeoutS, TimeUnit.SECONDS) }
        call.execute().use { response ->
            if (response.isRedirect) throw SubsonicRedirect()
            if (!response.isSuccessful) throw SubsonicHttpException(response.code())
            return read(response.body() ?: throw NotSubsonic())
        }
    }

    /** Checks the address and the sign-in. */
    fun ping(): SubsonicServer = call("ping").let { SubsonicServer(it.optString("type", ""), it.optString("serverVersion", "")) }

    companion object {
        /** The protocol version that Aurral has. */
        const val API_VERSION = "1.16.1"
        const val CLIENT_NAME = "Classy"
        private const val CALL_TIMEOUT_S = 120L
        private const val FILE_TIMEOUT_S = 20L
        private const val PLAY_TIMEOUT_S = 30L
        private const val HISTORY_PAGE = 100
        private const val HISTORY_PAGES = 10
        private const val ALBUM_PAGES = 200
    }
}
