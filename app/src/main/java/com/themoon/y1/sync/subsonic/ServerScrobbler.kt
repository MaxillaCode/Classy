package com.themoon.y1.sync.subsonic

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Tells the server which of its songs were played, streamed or downloaded ([ScrobbleQueue]). Aurral sends them on to
 * ListenBrainz; this player never does that itself, so a play is there once. With no connection the plays wait.
 * [com.themoon.y1.managers.PlayHistoryManager] gives the plays: the same rule as for the play history and Last.fm.
 */
class ServerScrobbler private constructor(context: Context) {

    private val app = context.applicationContext
    private val provider = SubsonicSyncProvider.getInstance(app)
    private val downloads = ServerDownloads.getInstance(app)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "y1-server-scrobble") }
    private val queue by lazy { ScrobbleQueue(File(app.filesDir, "server_plays.json")) }

    private fun isOn() = provider.scrobbles && provider.isConfigured()

    private fun songOf(path: String): ServerSong? = ServerStreams.songAt(path) ?: downloads.songAt(File(path))

    /** A play of the file or stream [path] counts; it started at [startedMs]. Any thread. */
    fun onPlayCounted(path: String, startedMs: Long) {
        if (!isOn()) return
        worker.execute {
            val server = provider.serverKey() ?: return@execute
            val song = songOf(path) ?: return@execute
            val isClockRight = startedMs > CLOCK_MIN
            // With a wrong clock the server gives the time, which is right only now
            if (!isClockRight && downloads.isOffline()) return@execute
            try {
                queue.add(Play(server, song.id, song.title, if (isClockRight) startedMs else 0L))
            } catch (e: IOException) {
                Log.w(TAG, "Play not saved: ${e.javaClass.simpleName}")
            }
            send()
        }
    }

    /** [path] plays now: the server shows it ("listening now"). Not kept for later. */
    fun onTrackStarted(path: String) {
        if (!isOn()) return
        worker.execute {
            if (downloads.isOffline()) return@execute
            val song = songOf(path) ?: return@execute
            try {
                provider.client().callWithin(NOW_PLAYING_S, "scrobble", "id" to song.id, "submission" to "false")
            } catch (_: IOException) {
                // only for show
            }
        }
    }

    /** Sends what waits, when there is a connection. Any thread. */
    fun flush() {
        if (isOn()) worker.execute { send() }
    }

    /** How many plays wait for the server in the settings. Reads the file the first time. */
    fun waiting(): Int = provider.serverKey()?.let { queue.count(it) } ?: 0

    private fun send() {
        if (!isOn() || downloads.isOffline()) return
        val server = provider.serverKey() ?: return
        try {
            if (queue.first(server) == null) return
            val client = provider.client()
            ScrobbleSender.run(queue, server, object : ScrobbleServer {
                override fun send(play: Play) = client.scrobble(play.songId, play.startedMs)
                override fun has(play: Play): Boolean? = client.hasPlay(play.startedMs)
            })?.let { Log.w(TAG, "Plays wait: ${it.javaClass.simpleName}") }
        } catch (e: Throwable) { // the next play or connection tries again
            Log.w(TAG, "Plays not sent: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "ServerScrobbler"
        private const val NOW_PLAYING_S = 15L

        /** 2026-01-01: an earlier time is a player whose clock was not set. */
        private const val CLOCK_MIN = 1_767_225_600_000L

        @Volatile
        private var instance: ServerScrobbler? = null

        @Synchronized
        fun getInstance(context: Context): ServerScrobbler = instance ?: ServerScrobbler(context).also { instance = it }
    }
}
