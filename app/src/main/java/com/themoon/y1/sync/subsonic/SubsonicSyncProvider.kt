package com.themoon.y1.sync.subsonic

import android.content.Context
import android.content.SharedPreferences
import com.themoon.y1.StoragePaths
import com.themoon.y1.podcasts.PodcastTrust
import com.themoon.y1.sync.webdav.ConfigFileStays
import com.themoon.y1.sync.webdav.PinningTrustManager
import com.themoon.y1.sync.webdav.sameServer
import com.themoon.y1.sync.webdav.serverHost
import com.themoon.y1.sync.webdav.serverUri
import java.io.File
import java.io.IOException
import java.util.Locale
import javax.net.ssl.X509TrustManager

/**
 * The Subsonic server settings, in private preferences that Export Settings does not read (SettingsBackup.FILES).
 * The password is never stored: only the salt and the token made from it.
 */
class SubsonicSyncProvider private constructor(context: Context) {

    private val app = context.applicationContext
    private val prefs: SharedPreferences = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun text(key: String): String = prefs.getString(key, "") ?: ""

    /** Another server (scheme, host or port) drops the trusted certificate and the name of the old one. */
    var url: String
        get() = text("url")
        set(v) {
            val old = serverUri(url)
            val new = serverUri(v)
            val same = old != null && new != null && sameServer(old, new)
            prefs.edit().putString("url", v.trim()).apply { if (!same) remove("pin").remove("server") }.apply()
        }

    /** Sign in with the API key (the default), else with user name and password. */
    var usesApiKey: Boolean
        get() = prefs.getBoolean("uses_api_key", true)
        set(v) { prefs.edit().putBoolean("uses_api_key", v).remove("server").apply() }

    var apiKey: String
        get() = text("api_key")
        set(v) { prefs.edit().putString("api_key", v.trim()).remove("server").apply() }

    /** Another user name drops the token: it was made from the password of the old user. */
    var user: String
        get() = text("user")
        set(v) {
            val edit = prefs.edit().putString("user", v)
            if (v != user) edit.remove("salt").remove("token").remove("server")
            edit.apply()
        }

    val hasToken: Boolean get() = text("token").isNotEmpty()

    /** Keeps the salt and the token of [password], not the password. */
    fun setPassword(password: String) {
        val t = SubsonicAuth.Token.of(user, password)
        prefs.edit().putString("salt", t.salt).putString("token", t.token).remove("server").apply()
    }

    /** SHA-256 fingerprint of a certificate that the user trusts (a self-signed server). */
    var pin: String?
        get() = prefs.getString("pin", null)
        set(v) { prefs.edit().putString("pin", v).apply() }

    /** The server that the last Test Connection found ("aurral 3.4.0"), or empty. */
    var server: String
        get() = text("server")
        set(v) { prefs.edit().putString("server", v).apply() }

    /** The sign-in, or null when something is missing. */
    fun auth(): SubsonicAuth? = when {
        usesApiKey -> apiKey.takeIf { it.isNotEmpty() }?.let { SubsonicAuth.ApiKey(it) }
        user.isNotEmpty() && hasToken -> SubsonicAuth.Token(user, text("salt"), text("token"))
        else -> null
    }

    fun isConfigured(): Boolean = url.isNotEmpty() && auth() != null

    /** For the Settings row: an English key or a name. */
    fun statusSummary(): String = when {
        !isConfigured() -> "Not Configured"
        server.isNotEmpty() -> server
        !usesApiKey -> "@$user"
        else -> serverHost(url) ?: url
    }

    /** Offline Mode: Aurral shows and plays only what is on the player, and nothing is asked from the server. */
    var offline: Boolean
        get() = prefs.getBoolean("offline", false)
        set(v) { prefs.edit().putBoolean("offline", v).apply() }

    /** The user stopped the downloads: they go on only when the user says so. */
    var downloadsPaused: Boolean
        get() = prefs.getBoolean("downloads_paused", false)
        set(v) { prefs.edit().putBoolean("downloads_paused", v).apply() }

    /** The album lists and Cover Flow leave out the albums that miss a track. */
    var completeOnly: Boolean
        get() = prefs.getBoolean("complete_only", false)
        set(v) { prefs.edit().putBoolean("complete_only", v).apply() }

    /** A sync removes the downloads that the server does not have any more. */
    var removesGone: Boolean
        get() = prefs.getBoolean("removes_gone", true)
        set(v) { prefs.edit().putBoolean("removes_gone", v).apply() }

    /** The server gets the plays of its songs (Aurral sends them on to ListenBrainz). */
    var scrobbles: Boolean
        get() = prefs.getBoolean("scrobbles", true)
        set(v) { prefs.edit().putBoolean("scrobbles", v).apply() }

    /** The hours between two automatic syncs of the playlists, 0 = off. */
    var syncHours: Int
        get() = prefs.getInt("sync_hours", 1)
        set(v) { prefs.edit().putInt("sync_hours", v).apply() }

    /** The end of the last sync that worked, and the start of the last automatic try. */
    var lastSync: Long
        get() = prefs.getLong("last_sync", 0)
        set(v) { prefs.edit().putLong("last_sync", v).apply() }

    var lastTry: Long
        get() = prefs.getLong("last_try", 0)
        set(v) { prefs.edit().putLong("last_try", v).apply() }

    /** The same for each address and sign-in of one server: the name of its downloads on the card. */
    fun serverKey(): String? = serverUri(url)?.let { u ->
        md5Hex(serverHost(url).orEmpty().lowercase(Locale.ROOT) + u.path.orEmpty().trimEnd('/')).take(12)
    }

    /** Changes with the server, the sign-in and the trusted certificate. */
    fun stamp(): String = md5Hex(listOf(url, pin.orEmpty(), auth()?.params.toString()).joinToString("\n"))

    private var lastClient: Pair<String, SubsonicClient>? = null

    /** The client of the settings as they are now, kept while they stay. Reads certificates: call it on a worker thread. */
    @Synchronized
    fun client(): SubsonicClient {
        val stamp = stamp()
        lastClient?.takeIf { it.first == stamp }?.let { return it.second }
        return newClient().also { lastClient = stamp to it }
    }

    private fun newClient(): SubsonicClient {
        val url = url
        val auth = auth() ?: throw IOException("Not Configured")
        val https = serverUri(url)?.scheme.equals("https", ignoreCase = true)
        return SubsonicClient(url, auth, if (https) PinningTrustManager(pin, authorities(app), serverHost(url)) else null)
    }

    fun reset() = prefs.edit().clear().apply()

    /** Imports [SubsonicConfigFile.FILE_NAME] from internal storage or the card. Returns an error text, or null. */
    fun importConfigIfPresent(): String? {
        val file = listOfNotNull(StoragePaths.getPrimaryRoot(), StoragePaths.getSecondaryRoot())
            .map { File(it, SubsonicConfigFile.FILE_NAME) }.firstOrNull { it.isFile } ?: return null
        return SubsonicConfigFile.importFrom(file).fold(
            onSuccess = { c ->
                url = c.url
                usesApiKey = c.apiKey.isNotEmpty()
                if (c.apiKey.isNotEmpty()) {
                    apiKey = c.apiKey
                } else {
                    user = c.user
                    setPassword(c.password)
                }
                null
            },
            onFailure = { "${SubsonicConfigFile.FILE_NAME}: " + if (it is ConfigFileStays) "cannot delete it, delete it by hand" else "invalid" }
        )
    }

    companion object {
        private const val PREFS_NAME = "Y1_SUBSONIC"

        @Volatile
        private var instance: SubsonicSyncProvider? = null

        @Synchronized
        fun getInstance(context: Context): SubsonicSyncProvider =
            instance ?: SubsonicSyncProvider(context).also { instance = it }

        private var authorities: X509TrustManager? = null

        /**
         * The authorities of Android and the bundled Mozilla roots: those of Android 4.4 are from 2013 and do not have
         * Let's Encrypt, which most home servers use. Made once, because reading them is slow on the player.
         */
        @Synchronized
        private fun authorities(app: Context): X509TrustManager = authorities ?: PodcastTrust.trustManager(
            PodcastTrust.loadCertificates(PodcastTrust.ROOT_ASSETS.map { { app.assets.open(it) } })
        ).also { authorities = it }
    }
}
