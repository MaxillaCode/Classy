package com.themoon.y1.sync.subsonic

import com.themoon.y1.sync.webdav.NotEnoughSpace
import com.themoon.y1.sync.webdav.findCertNotTrusted
import java.io.IOException
import java.util.Locale

/** The storage of the downloads cannot be written to (a card with write protection). */
class CannotWrite : IOException("Cannot write to the SD card")

/** What the download queue does after an error. */
enum class DownloadError {
    /** Only this song: go on with the next. */
    SKIP,

    /** Each next song fails too (the sign-in, a full card). */
    STOP,

    /** The connection: try the same song again after a while. */
    RETRY;

    companion object {
        fun of(e: Throwable): DownloadError = when {
            e is NotEnoughSpace || e is CannotWrite || e is SubsonicRedirect || e is NotSubsonic || findCertNotTrusted(e) != null -> STOP
            // 70 = not found, 50 = not allowed for this song (Aurral: a song of a friend's library), 0 = any other error
            e is SubsonicException -> if (e.code == 70 || e.code == 50 || e.code == 0) SKIP else STOP
            e is SubsonicHttpException -> when {
                e.code == 404 || e.code == 410 -> SKIP
                e.code == 429 || e.code == 408 || e.code >= 500 -> RETRY // busy, or the server starts again
                else -> STOP
            }
            e is IOException -> RETRY
            else -> STOP
        }

        /** The file extension from the [suffix] of the song, else from the content [type] of the answer. */
        fun extension(suffix: String, type: String): String {
            val s = suffix.lowercase(Locale.ROOT).trimStart('.')
            if (s.matches(Regex("[a-z0-9]{2,5}"))) return s
            val t = type.lowercase(Locale.ROOT)
            return when {
                "flac" in t -> "flac"
                "mp4" in t || "m4a" in t || "aac" in t -> "m4a"
                "opus" in t -> "opus"
                "ogg" in t -> "ogg"
                "wav" in t -> "wav"
                else -> "mp3"
            }
        }
    }
}
