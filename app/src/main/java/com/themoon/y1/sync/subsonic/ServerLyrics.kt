package com.themoon.y1.sync.subsonic

import org.json.JSONObject
import java.util.Locale

/**
 * The lyrics of a server song (`getLyricsBySongId`, OpenSubsonic `songLyrics`) as the text of an .lrc file, so that Now
 * Playing reads them as the lyrics of a file. Aurral gives those of the file, else those that it finds online.
 */
object ServerLyrics {
    private const val MAX_KEPT = 30

    /** A slow answer must not hold up the lyrics of the next song for long. */
    private const val TIMEOUT_S = 25L

    /** The last answers by song id; empty = no lyrics. */
    private val kept = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > MAX_KEPT
    }

    /** The lyrics of [id], or null when the server has none. Throws with no connection. Worker thread. */
    fun read(client: SubsonicClient, id: String): String? {
        synchronized(kept) { kept[id] }?.let { return it.ifEmpty { null } }
        val text = try {
            toLrc(client.callWithin(TIMEOUT_S, "getLyricsBySongId", "id" to id))
        } catch (_: SubsonicException) {
            null // a server without this method, or a song that it does not have
        }
        synchronized(kept) { kept[id] = text.orEmpty() }
        return text
    }

    /** The synced lyrics of [response] as .lrc lines, else the plain ones as text, or null when there are none. */
    internal fun toLrc(response: JSONObject): String? {
        val found = response.child("lyricsList").list("structuredLyrics")
        val best = found.firstOrNull { it.optBoolean("synced") && it.list("line").isNotEmpty() }
            ?: found.firstOrNull { it.list("line").isNotEmpty() } ?: return null
        val synced = best.optBoolean("synced")
        val offset = best.optLong("offset", 0) // positive = the lyrics come sooner
        val text = best.list("line").joinToString("\n") { line ->
            val value = line.text("value")
            if (synced) stamp(line.optLong("start", 0) - offset) + value else value
        }
        return text.takeIf { it.isNotBlank() }
    }

    /** [ms] as "[mm:ss.xxx]". The reader takes two digits of minutes, so later lines stay at 99 minutes. */
    private fun stamp(ms: Long): String {
        val t = ms.coerceIn(0L, 100 * 60_000L - 1)
        return String.format(Locale.US, "[%02d:%02d.%03d]", t / 60_000, t / 1000 % 60, t % 1000)
    }
}
