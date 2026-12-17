package com.themoon.y1.sync.subsonic

import com.themoon.y1.io.SafeFiles
import com.themoon.y1.sync.webdav.findCertNotTrusted
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * One play of a song of the server [server]. [startedMs]: when it started, 0 = the clock of the player was wrong.
 * [isUnsure]: it was sent, but no answer came, so the server may have it.
 */
data class Play(val server: String, val songId: String, val title: String, val startedMs: Long, val isUnsure: Boolean = false)

/** The plays that the server does not have yet, in a file, the oldest first. No Android code. Thread-safe. */
class ScrobbleQueue(private val file: File) {
    private val plays = ArrayList<Play>()

    init {
        try {
            for (o in JSONObject(SafeFiles.readStringFromFile(file) ?: "{}").list("plays")) {
                plays += Play(o.text("server"), o.text("id"), o.text("title"), o.optLong("at"), o.optBoolean("unsure"))
            }
        } catch (_: JSONException) {
            plays.clear()
        }
    }

    @Synchronized
    fun first(server: String): Play? = plays.firstOrNull { it.server == server }

    @Synchronized
    fun count(server: String): Int = plays.count { it.server == server }

    @Synchronized
    fun add(play: Play) {
        plays += play
        while (plays.size > MAX) plays.removeAt(0)
        save()
    }

    /** Puts [new] in the place of [old], or removes [old] with null. */
    @Synchronized
    fun replace(old: Play, new: Play?) {
        val i = plays.indexOf(old)
        if (i < 0) return
        if (new == null) plays.removeAt(i) else plays[i] = new
        save()
    }

    private fun save() {
        val all = JSONArray()
        for (p in plays) all.put(JSONObject().put("server", p.server).put("id", p.songId).put("title", p.title)
            .put("at", p.startedMs).put("unsure", p.isUnsure))
        if (!SafeFiles.writeStringToFile(file, JSONObject().put("plays", all).toString())) throw IOException("Cannot save the plays")
    }

    companion object {
        const val MAX = 5000
    }
}

/** The server side of [ScrobbleSender]. */
interface ScrobbleServer {
    /** Sends [play] one time, with no second try. */
    fun send(play: Play)

    /** True when the server has [play], false when not, null when that cannot be asked. */
    fun has(play: Play): Boolean?
}

/**
 * Sends the plays of a [ScrobbleQueue] one by one. The server (Aurral) keeps and forwards each play that it gets, also
 * the same one twice. So a play is marked before it is sent, and one that got no answer is looked up in the history of
 * the server first. When that cannot be asked, the play is dropped: one play too few, not one too many.
 */
object ScrobbleSender {

    /** Returns the error that stopped it, or null when all plays of [serverKey] are sent. */
    fun run(queue: ScrobbleQueue, serverKey: String, server: ScrobbleServer): Throwable? {
        while (true) {
            val play = queue.first(serverKey) ?: return null
            if (play.isUnsure) {
                val isThere = try {
                    server.has(play)
                } catch (e: IOException) {
                    return e
                }
                if (isThere != false) {
                    queue.replace(play, null)
                    continue
                }
            }
            val sent = play.copy(isUnsure = true)
            try {
                queue.replace(play, sent) // on the storage before the request: the player can go off during it
            } catch (e: IOException) {
                return e
            }
            try {
                server.send(sent)
                queue.replace(sent, null)
            } catch (e: IOException) {
                when (After.of(e)) {
                    After.DROP -> queue.replace(sent, null)
                    After.AGAIN -> {
                        queue.replace(sent, play.copy(isUnsure = false))
                        return e
                    }
                    After.UNSURE -> return e
                }
            }
        }
    }

    /** What an error of a request tells about the play. */
    internal enum class After {
        /** The server does not want it, now or later. */
        DROP,

        /** The server did not take it: send it again later. */
        AGAIN,

        /** The server can have it. */
        UNSURE;

        companion object {
            fun of(e: IOException): After = when {
                // 0, 10, 70: an error of this play. Others are the sign-in, which the user can repair
                e is SubsonicException -> if (e.code == 0 || e.code == 10 || e.code == 70) DROP else AGAIN
                e is SubsonicHttpException -> if (e.code in 400..499 && e.code != 408) AGAIN else UNSURE
                e is SubsonicRedirect || e is NotSubsonic -> AGAIN
                e is UnknownHostException || e is ConnectException || e is NoRouteToHostException || e is SSLHandshakeException -> AGAIN
                findCertNotTrusted(e) != null -> AGAIN
                else -> UNSURE
            }
        }
    }
}
