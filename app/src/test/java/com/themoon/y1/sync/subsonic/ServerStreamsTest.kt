package com.themoon.y1.sync.subsonic

import android.net.Uri
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.source.UnrecognizedInputFormatException
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.HttpDataSource
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ServerStreamsTest {

    private fun song(id: String) = ServerSong(id, "Title", "Artist", "Album", "album:1", "c", 1, 1, 61, 0L, "mp3", "")

    @Test
    fun aServerSong_hasAQueueEntryThatGivesItBack() {
        val file = ServerStreams.fileOf(song("song:recording:1/2?"))
        assertTrue(ServerStreams.isStream(file.path))
        assertEquals("song:recording:1/2?", ServerStreams.songAt(file.path)!!.id)
        assertEquals(file, ServerStreams.fileOf(song("song:recording:1/2?")))
        assertNotEquals(file, ServerStreams.fileOf(song("song:recording:2")))
        val item = ServerStreams.itemAt(file.path)!!
        assertEquals(listOf("Title", "Artist", "Album"), listOf(item.title, item.artist, item.album))
        assertEquals(61_000L, item.durationMs)
    }

    @Test
    fun aFile_isNotAServerSong() {
        assertNull(ServerStreams.songAt(File("/storage/sdcard1/Music/a.mp3").path))
        assertNull(ServerStreams.songAt(ServerStreams.PREFIX + "unknown"))
        assertFalse(ServerStreams.isStream(null))
    }

    private val spec = DataSpec(Uri.parse("https://m.example/rest/stream"))

    /** As ExoPlayer gives it: the network error in an HttpDataSourceException in an ExoPlaybackException. */
    private fun network(cause: IOException): Throwable = ExoPlaybackException.createForSource(
        HttpDataSource.HttpDataSourceException("Unable to connect", cause, spec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
    )

    private fun answer(code: Int): Throwable = ExoPlaybackException.createForSource(
        HttpDataSource.InvalidResponseCodeException(code, "x", emptyMap(), spec, ByteArray(0))
    )

    @Test
    fun noConnection_stopsTheQueue() {
        for (e in listOf(UnknownHostException("m"), SocketTimeoutException(), SocketException("Software caused connection abort"))) {
            assertEquals("Server unreachable", ServerStreamError.stopReason(network(e)))
        }
        assertEquals("API key refused", ServerStreamError.stopReason(network(SubsonicException(44, "No"))))
        assertEquals("HTTP 502", ServerStreamError.stopReason(answer(502)))
        assertEquals("The server sent another address. Check the URL.", ServerStreamError.stopReason(answer(302)))
    }

    @Test
    fun aSongThatTheServerDoesNotHave_orThatCannotPlay_isSkipped() {
        assertNull(ServerStreamError.stopReason(answer(404)))
        assertNull(ServerStreamError.stopReason(network(SubsonicException(70, "Not found"))))
        assertNull(ServerStreamError.stopReason(network(SubsonicException(50, "Friend library"))))
        assertNull(ServerStreamError.stopReason(ExoPlaybackException.createForSource(UnrecognizedInputFormatException("None of the extractors", Uri.parse("https://m.example")))))
        assertNull(ServerStreamError.stopReason(IllegalStateException("decoder")))
    }
}
