package com.themoon.y1.sync.subsonic

import android.content.Context
import android.net.Uri
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.DefaultDataSourceFactory
import com.google.android.exoplayer2.upstream.HttpDataSource
import com.google.android.exoplayer2.upstream.ResolvingDataSource
import com.google.android.exoplayer2.ext.okhttp.OkHttpDataSource
import com.google.android.exoplayer2.ParserException
import okhttp3.Call
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException

/**
 * Turns the queue entry of a server song into the request of the song, when the player opens it (on the loader thread).
 * Every other address stays as it is.
 */
class ServerStreamResolver(private val provider: SubsonicSyncProvider) : ResolvingDataSource.Resolver {

    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        val path = dataSpec.uri.path
        if (!ServerStreams.isStream(path)) return dataSpec
        val song = ServerStreams.songAt(path) ?: throw FileNotFoundException(path)
        val request = provider.client().streamRequest(song.id)
        return dataSpec.buildUpon()
            .setUri(Uri.parse(request.url))
            .setHttpMethod(DataSpec.HTTP_METHOD_POST)
            .setHttpBody(request.form)
            .setHttpRequestHeaders(mapOf("Content-Type" to StreamRequest.CONTENT_TYPE))
            .build()
    }

    companion object {
        /** The data source of the player: files, and the server songs of [ServerStreams]. */
        fun dataSourceFactory(context: Context): DataSource.Factory {
            val app = context.applicationContext
            val provider = SubsonicSyncProvider.getInstance(app)
            // The client of the settings at the time of the request: they can change while the player lives
            val calls = Call.Factory { request -> provider.client().streamHttp.newCall(request) }
            return ResolvingDataSource.Factory(
                DefaultDataSourceFactory(app, OkHttpDataSource.Factory(calls)), ServerStreamResolver(provider)
            )
        }
    }
}

/** What to do when a server song does not play. */
object ServerStreamError {

    /**
     * The reason to stop the queue, or null to skip this song. A song that the server does not have or that the player
     * cannot read is skipped. With no connection or a refused sign-in every next song fails too, so the queue stops at
     * this song, and Play tries it again.
     */
    fun stopReason(error: Throwable, localize: (String) -> String = { it }): String? {
        val causes = generateSequence(error) { e -> e.cause?.takeIf { it !== e } }.take(10).toList()
        if (causes.any { it is ParserException || it is FileNotFoundException }) return null
        causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.let { e ->
            return when (e.responseCode) {
                404, 416 -> null
                in 300..399 -> subsonicErrorText(SubsonicRedirect(), localize)
                else -> "HTTP ${e.responseCode}"
            }
        }
        // 70 = not found, 50 = not allowed for this song (Aurral: a song of a friend's library)
        causes.filterIsInstance<SubsonicException>().firstOrNull()?.let { e ->
            return if (e.code == 70 || e.code == 50) null else subsonicErrorText(e, localize)
        }
        val io = causes.filterIsInstance<IOException>().lastOrNull() ?: return null // the decoder, not the connection
        return if (io is SocketException || io is EOFException || io is ProtocolException) localize("Server unreachable")
        else subsonicErrorText(io, localize)
    }
}
