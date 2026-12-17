package com.themoon.y1.sync.subsonic

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import com.themoon.y1.StoragePaths
import com.themoon.y1.core.ApiCompat
import com.themoon.y1.io.SafeFiles
import com.themoon.y1.managers.AudioPlayerManager
import com.themoon.y1.sync.SyncLocks
import com.themoon.y1.sync.webdav.NotEnoughSpace
import com.themoon.y1.sync.webdav.WebDavSync
import com.themoon.y1.sync.webdav.pruneEmptyDirs
import com.themoon.y1.sync.webdav.replaceFile
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

/**
 * Downloads the songs of the server that the user picked ([DownloadStore]) to Music/Aurral, one after the other on one
 * thread. The card, when the player has one that can be written to, else internal storage. The library is scanned again
 * after each run that changed files.
 */
class ServerDownloads private constructor(context: Context) {

    /** [title]: the song that downloads now, or empty. [percent]: of this song, -1 = not known. [error]: why the last run stopped. */
    data class Status(val title: String = "", val percent: Int = -1, val error: Throwable? = null) {
        val isRunning: Boolean get() = title.isNotEmpty()
    }

    private val app = context.applicationContext
    private val provider = SubsonicSyncProvider.getInstance(app)
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "y1-server-download") }
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    var status = Status()
        private set

    /** The server is asked for the songs of the downloaded lists. */
    @Volatile
    var isSyncing = false
        private set

    /** Called on the main thread after a change of [status] or of the downloads. [songs]: a song came or went. */
    var onChange: ((songs: Boolean) -> Unit)? = null

    private var current: Pair<String, DownloadStore>? = null

    private fun musicDir(): File {
        val card = StoragePaths.getCardRoot()
        return File(if (card.canWrite()) card else StoragePaths.getPrimaryRoot(), "Music")
    }

    /** The downloads of the server in the settings on the storage that is there now, or null with no server. */
    @Synchronized
    fun store(): DownloadStore? {
        val server = provider.serverKey() ?: return null
        val dir = File(musicDir(), FOLDER)
        val key = "$server ${dir.path}"
        current?.takeIf { it.first == key && (status.isRunning || it.second.isCurrent()) }?.let { return it.second }
        return DownloadStore(dir, server).also { current = key to it }
    }

    /** The kept cover of the download [track], or null. Worker thread. */
    fun coverOf(track: File): ByteArray? {
        if (!track.path.contains("/Music/$FOLDER/")) return null
        val store = store() ?: return null
        return store.songAt(track.path)?.let { SafeFiles.readBytesFromFile(store.coverFile(it.coverArt)) }
    }

    /** The server song that the file [track] is a download of, or null. */
    fun songAt(track: File): ServerSong? = if (track.path.contains("/Music/$FOLDER/")) store()?.songAt(track.path) else null

    /** The free bytes of the storage of the downloads, or null when it cannot be read. */
    fun freeBytes(): Long? = try {
        ApiCompat.availableBytes(StatFs(musicDir().parent))
    } catch (_: IllegalArgumentException) {
        null
    }

    fun isOnline(): Boolean {
        val net = (app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.activeNetworkInfo
        return net != null && net.isConnected
    }

    /** Aurral shows only the downloads: the user said so, or there is no connection. */
    fun isOffline(): Boolean = provider.offline || !isOnline()

    /**
     * Changes the downloads with [work] on a worker thread (it can ask the server), then starts the queue. [done] gets
     * the error, or null, on the main thread.
     */
    fun change(work: (DownloadStore) -> Unit, done: (Throwable?) -> Unit = {}) {
        Thread({
            val error = try {
                val store = store() ?: throw IOException("Not Configured")
                work(store)
                store.save()
                null
            } catch (e: Throwable) { // also an OutOfMemoryError of a very long list: a message, not a crash
                e
            }
            main.post {
                done(error)
                onChange?.invoke(true)
                if (error == null) start(byUser = false)
            }
        }, "y1-server-add").start()
    }

    /** Works on the queue, and deletes the files that were removed. [byUser]: also when the user stopped it before. */
    fun start(byUser: Boolean) {
        if (byUser) provider.downloadsPaused = false
        val store = store() ?: return
        executor.execute { run(store) }
    }

    /** Goes on with a queue that waits (the connection is back). Any thread. */
    fun resume() = executor.execute { store()?.takeIf { it.hasWork() }?.let(::run) }

    /**
     * Asks the server for the songs of the downloaded lists ([DownloadSync]), then downloads what is new and deletes what
     * is gone. [done] gets the error, or null, on the main thread.
     */
    fun sync(byUser: Boolean, done: (Throwable?) -> Unit = {}) {
        if (byUser) provider.downloadsPaused = false
        executor.execute {
            val store = store()
            if (store == null || store.lists().isEmpty() || provider.offline) {
                main.post { done(null) }
                return@execute
            }
            val error = try {
                isSyncing = true
                post(songs = false)
                SyncLocks.hold(app, "Classy:ServerSync", SYNC_LOCK_MS) {
                    val client = provider.client()
                    DownloadSync.run(store, SubsonicLibrary { method, params -> client.call(method, *params) }, System.currentTimeMillis(), provider.removesGone)
                    store.save()
                }
                provider.lastSync = System.currentTimeMillis()
                null
            } catch (e: Throwable) {
                Log.w(TAG, "Sync failed: ${e.javaClass.simpleName}")
                e
            } finally {
                isSyncing = false
            }
            main.post { done(error) }
            run(store)
        }
    }

    /** Stops after the bytes that come now. The part that is here is kept, and goes on later. */
    fun stop() {
        provider.downloadsPaused = true
    }

    private val later = Runnable { start(byUser = false) }

    private fun cancelled() = provider.offline || provider.downloadsPaused

    private fun post(songs: Boolean) = main.post { onChange?.invoke(songs) }

    private fun run(store: DownloadStore) {
        var changed = false
        var error: Throwable? = null
        try {
            if (store.dropMissingFiles()) store.save()
            if (deleteUnwanted(store)) changed = true
            if (!cancelled() && store.next(emptySet()) != null && isOnline()) {
                error = SyncLocks.hold(app, "Classy:ServerDownloads", WAKE_LOCK_MS) { downloadAll(store) { changed = true } }
            }
            if (deleteUnwanted(store)) changed = true // removed while the queue ran
            if (PlaylistFiles.update(store, StoragePaths.getPlaylistsDir())) store.save()
            // A removed song that plays now goes after it
            main.removeCallbacks(later)
            if (store.hasUnwanted()) main.postDelayed(later, LATER_MS)
        } catch (e: Throwable) {
            Log.w(TAG, "Downloads stopped: ${e.javaClass.simpleName}")
            error = e
        }
        status = Status(error = error)
        post(songs = true)
        if (changed) app.sendBroadcast(Intent(WebDavSync.ACTION_SYNCED).setPackage(app.packageName))
    }

    /** Returns the error that stopped the queue, or null at its end (or when the user stopped it). */
    private fun downloadAll(store: DownloadStore, onFile: () -> Unit): Throwable? {
        val failed = HashSet<String>()
        val client = provider.client()
        var tries = 0
        while (!cancelled()) {
            val song = store.next(failed) ?: break
            // A new version of the song that plays now: at the next run
            if (store.fileOf(song.id)?.let { AudioPlayerManager.getInstance().isFileCurrentlyPlaying(it) } == true) {
                failed += song.id
                continue
            }
            status = Status(song.title)
            post(songs = false)
            try {
                download(store, client, song)
                tries = 0
                onFile()
                post(songs = true)
            } catch (_: CancellationException) {
                break
            } catch (e: Throwable) {
                Log.w(TAG, "Download failed: ${e.javaClass.simpleName}")
                when (DownloadError.of(e)) {
                    DownloadError.SKIP -> {
                        failed += song.id
                        store.setError(song.id, e.message ?: e.javaClass.simpleName)
                        store.save()
                        tries = 0
                    }
                    DownloadError.STOP -> return e
                    DownloadError.RETRY -> {
                        requireSpace(store.dir, 0)
                        if (++tries > WAITS_S.size || !pause(WAITS_S[tries - 1])) return e.takeIf { !cancelled() }
                    }
                }
            }
        }
        return null
    }

    /** Waits [seconds]; false when the user stopped the downloads. */
    private fun pause(seconds: Int): Boolean {
        for (i in 0 until seconds * 2) {
            if (cancelled()) return false
            Thread.sleep(500)
        }
        return true
    }

    /** Throws [NotEnoughSpace] when [need] bytes and a reserve do not fit. */
    private fun requireSpace(dir: File, need: Long) {
        val free = ApiCompat.availableBytes(StatFs(dir.path))
        if (free < need + RESERVE) throw NotEnoughSpace(need + RESERVE, free)
    }

    private fun download(store: DownloadStore, client: SubsonicClient, song: ServerSong) {
        val parts = store.partDir
        if (!parts.isDirectory && !parts.mkdirs()) throw CannotWrite()
        val part = File(parts, md5Hex(song.id) + ".part")
        val tag = File(parts, md5Hex(song.id) + ".tag")
        requireSpace(store.dir, (song.size - part.length()).coerceAtLeast(0))
        var lastPost = 0L
        val type = client.download(song.id, part, tag, ::cancelled) { got, size ->
            val now = SystemClock.uptimeMillis()
            if (now - lastPost >= PROGRESS_MS) {
                // The size of the first answer: a song of a playlist can have no size in its list
                if (lastPost == 0L && size > 0) requireSpace(store.dir, size - got)
                lastPost = now
                status = Status(song.title, if (size > 0) (got * 100 / size).toInt() else -1)
                post(songs = false)
            }
        }
        val extension = DownloadError.extension(song.suffix, type)
        val old = store.fileOf(song.id)
        val target = old?.takeIf { it.extension.equals(extension, ignoreCase = true) } ?: store.newFile(song, extension)
        target.parentFile?.mkdirs()
        replaceFile(part, target)
        tag.delete()
        val lyrics = if (target == old && store.hasLyrics(song.id)) true else {
            if (old != null && store.hasLyrics(song.id)) DownloadStore.lyricsFile(old).delete()
            saveLyrics(client, song, target)
        }
        keepCover(store, client, song.coverArt)
        if (!store.setFile(song.id, target, lyrics)) { // the user removed it meanwhile
            target.delete()
            if (lyrics) DownloadStore.lyricsFile(target).delete()
            pruneEmptyDirs(target, listOf(store.dir))
        }
        try {
            store.save()
            if (old != null && old != target) old.delete()
        } catch (e: IOException) {
            // With no record the file would stay for ever: it goes, and the song stays in the queue
            store.dropFile(song.id)
            target.delete()
            if (lyrics) DownloadStore.lyricsFile(target).delete()
            throw e
        }
    }

    /** The lyrics are nice to have: a song without them is still complete. */
    private fun saveLyrics(client: SubsonicClient, song: ServerSong, file: File): Boolean = try {
        val target = DownloadStore.lyricsFile(file)
        val text = if (target.exists()) null else ServerLyrics.read(client, song.id)
        if (text != null) target.writeText(text)
        text != null
    } catch (_: IOException) {
        false
    }

    private fun keepCover(store: DownloadStore, client: SubsonicClient, id: String) {
        if (id.isEmpty()) return
        val file = store.coverFile(id)
        if (file.isFile) return
        try {
            val data = client.bytes("getCoverArt", MAX_COVER, "id" to id, "size" to SubsonicArt.PLAYER_PX.toString())
            SafeFiles.writeBytesToFile(file, data)
        } catch (_: IOException) {
            // no cover: the list shows the standard one
        }
    }

    /** Keeps the cover of a list for Offline Mode. Worker thread. */
    fun keepListCover(store: DownloadStore, id: String) = keepCover(store, provider.client(), id)

    private fun deleteUnwanted(store: DownloadStore): Boolean {
        val player = AudioPlayerManager.getInstance()
        val folders = ArrayList<File>()
        val gone = store.deleteUnwanted { file ->
            // The song that plays stays until a later run
            (!player.isFileCurrentlyPlaying(file) && file.delete()).also { if (it) folders += file }
        }
        if (gone == 0) return false
        for (f in folders) pruneEmptyDirs(f, listOf(store.dir))
        val covers = store.coverIds().mapTo(HashSet()) { store.coverFile(it).name }
        store.coverDir.listFiles()?.filter { it.name !in covers }?.forEach { it.delete() }
        store.save()
        return true
    }

    companion object {
        private const val TAG = "ServerDownloads"
        const val FOLDER = "Aurral"
        private const val PROGRESS_MS = 1000L
        private const val MAX_COVER = 2 * 1024 * 1024
        /** Left free on the storage: the player writes its library and its settings too. */
        private const val RESERVE = 50L * 1024 * 1024
        private const val SYNC_LOCK_MS = 30 * 60 * 1000L
        /** The wait before a removed song that still plays is tried again. */
        private const val LATER_MS = 30_000L
        private const val WAKE_LOCK_MS = 6 * 60 * 60 * 1000L
        /** The waits before the next tries of one song, with a bad connection. */
        private val WAITS_S = intArrayOf(3, 10, 30, 60)

        @Volatile
        private var instance: ServerDownloads? = null

        @Synchronized
        fun getInstance(context: Context): ServerDownloads = instance ?: ServerDownloads(context).also { instance = it }
    }
}
