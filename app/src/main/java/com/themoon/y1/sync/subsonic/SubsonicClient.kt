package com.themoon.y1.sync.subsonic

import com.themoon.y1.sync.webdav.PinningTrustManager
import com.themoon.y1.sync.webdav.Propfind
import com.themoon.y1.sync.webdav.serverUri
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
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
    fun call(method: String, vararg params: Pair<String, String>): JSONObject = post(method, params) { body ->
        parseSubsonic(String(Propfind.readLimited(body.byteStream()), Charsets.UTF_8))
    }

    /**
     * Calls [method] for a small file (a cover) of at most [maxBytes]. An error of the server also comes with HTTP 200,
     * so an answer in JSON is never the file.
     */
    fun bytes(method: String, maxBytes: Int, vararg params: Pair<String, String>): ByteArray = post(method, params) { body ->
        if (body.contentType()?.subtype().orEmpty().contains("json")) {
            parseSubsonic(body.string())
            throw NotSubsonic()
        }
        if (body.contentLength() > maxBytes) throw IOException("The server answer is too large")
        val data = Propfind.readLimited(body.byteStream())
        if (data.size > maxBytes) throw IOException("The server answer is too large")
        data
    }

    /** At most [CALL_TIMEOUT_S] seconds in all. */
    private fun <T> post(method: String, params: Array<out Pair<String, String>>, read: (ResponseBody) -> T): T {
        val form = FormBody.Builder().add("v", API_VERSION).add("c", CLIENT_NAME).add("f", "json")
        for ((name, value) in auth.params) form.add(name, value)
        for ((name, value) in params) form.add(name, value)
        val request = Request.Builder().url(urlOf(method)).post(form.build()).build()
        val call = http.newCall(request).apply { timeout().timeout(CALL_TIMEOUT_S, TimeUnit.SECONDS) }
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
    }
}
