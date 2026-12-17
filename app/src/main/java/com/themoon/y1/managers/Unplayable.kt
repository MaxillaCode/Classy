package com.themoon.y1.managers

import android.content.Context
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.ParserException
import com.google.android.exoplayer2.audio.AudioSink
import com.themoon.y1.BuildConfig
import com.themoon.y1.ClassyApplication
import com.themoon.y1.sync.subsonic.ServerDownloads
import com.themoon.y1.sync.subsonic.ServerSong
import com.themoon.y1.sync.subsonic.ServerStreams
import java.io.File

/** The [UnplayableSongs] of this player: the lists show them grey, and a new queue leaves them out. */
object Unplayable {
    private val marks: UnplayableSongs by lazy {
        val prefs = ClassyApplication.appContext?.getSharedPreferences("Y1_UNPLAYABLE", Context.MODE_PRIVATE)
        // Another version can have more decoders: every song gets a new chance
        if (prefs != null && prefs.getInt("version", 0) != BuildConfig.VERSION_CODE) {
            prefs.edit().clear().putInt("version", BuildConfig.VERSION_CODE).apply()
        }
        UnplayableSongs({ prefs?.getString("songs", "").orEmpty() }, { prefs?.edit()?.putString("songs", it)?.apply() })
    }

    private fun keyOf(id: String) = "server:$id"

    /** The keys of a queue entry: a download is a file and a song of the server. */
    private fun keysOf(file: File): List<String> {
        val stream = ServerStreams.songAt(file.path)
        if (stream != null) return listOf(keyOf(stream.id))
        val download = ClassyApplication.appContext?.let { ServerDownloads.getInstance(it).songAt(file) }
        return listOfNotNull(file.path, download?.let { keyOf(it.id) })
    }

    fun isMarked(file: File): Boolean {
        if (marks.isEmpty) return false
        val stream = ServerStreams.songAt(file.path)
        return marks.isMarked(if (stream != null) keyOf(stream.id) else file.path)
    }

    /** Also a song of a type that the player does not know at all. */
    fun isMarked(song: ServerSong): Boolean =
        marks.isMarked(keyOf(song.id)) ||
            (song.suffix.isNotEmpty() && !MediaLibraryManager.getInstance().isAudioFile(File("a.${song.suffix}")))

    /** The track [file] stopped with [error]. Errors of the connection or of a file that is gone say nothing about the song. */
    fun onError(file: File, error: ExoPlaybackException) {
        val causes = generateSequence<Throwable>(error) { e -> e.cause?.takeIf { it !== e } }.take(10).toList()
        val certain = when {
            causes.any { it is ParserException } -> true
            error.type != ExoPlaybackException.TYPE_RENDERER -> return
            // The audio output can fail for a moment (a Bluetooth device that goes)
            else -> causes.none { it is AudioSink.InitializationException || it is AudioSink.WriteException }
        }
        for (key in keysOf(file)) marks.failed(key, certain)
    }

    /** The player has no decoder for [file]. */
    fun onNoDecoder(file: File) {
        for (key in keysOf(file)) marks.failed(key, certain = true)
    }

    /** [file] has been playing for some seconds. */
    fun onPlayed(file: File) {
        if (!marks.isEmpty) for (key in keysOf(file)) marks.played(key)
    }
}
