package com.themoon.y1.managers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import com.themoon.y1.ClassyApplication
import com.themoon.y1.MainActivity
import com.themoon.y1.R
import com.themoon.y1.StoragePaths
import com.themoon.y1.models.AlbumKey
import com.themoon.y1.models.SongItem
import com.themoon.y1.views.Notice
import com.themoon.y1.sync.subsonic.ServerAlbumArt
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.HashSet
import java.util.concurrent.BlockingDeque
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * High-performance centralized album art and thumbnail manager for InniClassic on Y2.
 * Provides:
 * 1. Fast in-memory LRU caching of downsampled (256x256) album covers (Cover Flow draws the reflections from them).
 * 2. Pre-scaled disk caching in /storage/sdcard0/.y1_thumbs_cache/.
 * 3. Bounded, LIFO-priority background thread pool preventing thread storms and CPU/SD thrashing.
 * 4. Shared access for both Cover Flow and the Album List (CategoryListAdapter).
 */
class AlbumCoverManager private constructor() {

    private val memoryCache: LruCache<String, Bitmap>
    private val executor: ThreadPoolExecutor
    private val mainHandler: Handler = Handler(Looper.getMainLooper())
    /** The covers that load now, with the callbacks that wait for them: a second request does not decode again. */
    private val loading = HashMap<String, MutableList<CoverCallback>>()
    private val isPregeneratingFlag: AtomicBoolean = AtomicBoolean(false)

    // Albums that have no art (also marked on disk), or whose search failed in this run, so that they are not searched again.
    private val noArtKeys: MutableSet<String> = Collections.synchronizedSet(HashSet<String>())

    // Album list of the last complete pre-generation (see CoverCacheRules.albumListSignature).
    @Volatile
    private var pregeneratedSignature: Long? = null

    // Placeholder for albums without art, decoded one time for each theme.
    private var placeholder: Bitmap? = null

    interface CoverCallback {
        /** [reflection] is always null: Cover Flow draws the reflection from the cover. */
        fun onCoverLoaded(albumKey: String, cover: Bitmap?, reflection: Bitmap?)
    }

    init {
        val maxMemory = (Runtime.getRuntime().maxMemory() / 1024).toInt()
        // Before Android 5 the thumbnails are purgeable (pixels in ashmem, not in the Java heap): a larger cache costs no heap.
        val cacheSizeKb = if (android.os.Build.VERSION.SDK_INT < 21) PURGEABLE_CACHE_KB
        else Math.min(MEMORY_CACHE_MAX_KB, Math.max(2048, maxMemory / 8))

        memoryCache = object : LruCache<String, Bitmap>(cacheSizeKb) {
            override fun sizeOf(key: String, bitmap: Bitmap?): Int {
                if (bitmap == null) return 0
                return bitmap.byteCount / 1024
            }
        }

        val deque: BlockingDeque<Runnable> = object : LinkedBlockingDeque<Runnable>() {
            override fun offer(e: Runnable): Boolean {
                return super.offerFirst(e)
            }
        }

        val threadFactory = object : ThreadFactory {
            private val count = AtomicInteger(1)
            override fun newThread(r: Runnable): Thread {
                val t = Thread(r, "AlbumCoverWorker-" + count.getAndIncrement())
                t.priority = Thread.NORM_PRIORITY - 1
                return t
            }
        }

        executor = ThreadPoolExecutor(
            1, 2,
            30L, TimeUnit.SECONDS,
            deque,
            threadFactory,
            ThreadPoolExecutor.DiscardOldestPolicy()
        )
    }

    fun getDiskThumbFile(albumKey: String): File {
        val dir = StoragePaths.getThumbsCacheDir()
        return File(dir, getHashKey(albumKey) + ".jpg")
    }

    /** Empty file that records that the album has no art. */
    fun getNoArtMarkerFile(albumKey: String): File {
        return File(StoragePaths.getThumbsCacheDir(), getHashKey(albumKey) + NO_ART_SUFFIX)
    }

    /** Invalidates all cached thumbnail entries (memory and disk) for an album so it is freshly searched. */
    fun invalidateAlbum(albumKey: String) {
        if (albumKey.isBlank()) return
        memoryCache.remove(albumKey)
        noArtKeys.remove(albumKey)
        try {
            getDiskThumbFile(albumKey).delete()
        } catch (_: Throwable) {}
        try {
            getNoArtMarkerFile(albumKey).delete()
        } catch (_: Throwable) {}
    }

    /** True when the album is known to have no art (memory only, no file access). */
    fun hasNoArt(albumKey: String?): Boolean {
        return albumKey != null && noArtKeys.contains(albumKey)
    }

    private fun markNoArt(albumKey: String, marker: File) {
        noArtKeys.add(albumKey)
        try {
            if (!marker.exists()) {
                marker.parentFile?.let { if (!it.exists()) it.mkdirs() }
                marker.createNewFile()
            }
        } catch (ignored: Throwable) {}
    }

    /** Forgets all "no art" records (memory and disk), so that these albums are searched again. */
    private fun clearNoArtNow() {
        noArtKeys.clear()
        try {
            StoragePaths.getThumbsCacheDir().listFiles()?.forEach { f ->
                if (f.name.endsWith(NO_ART_SUFFIX) || f.name.endsWith(OLD_NO_ART_SUFFIX)) f.delete()
            }
        } catch (ignored: Throwable) {}
    }

    /**
     * Placeholder for albums without art: R.drawable.default_album, decoded one time at the
     * thumbnail size, so that changing between it and a thumbnail does not need a new layout.
     * Call on the main thread.
     */
    fun getPlaceholder(context: Context): Bitmap? {
        placeholder?.let { return it }
        val src = try {
            BitmapFactory.decodeResource(context.resources, R.drawable.default_album)
        } catch (_: Exception) {
            null
        } ?: return null
        val out = try {
            val config = if (src.hasAlpha()) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
            Bitmap.createBitmap(THUMB_SIZE, THUMB_SIZE, config).also { dst ->
                Canvas(dst).drawBitmap(
                    src,
                    android.graphics.Rect(0, 0, src.width, src.height),
                    android.graphics.Rect(0, 0, THUMB_SIZE, THUMB_SIZE),
                    Paint(Paint.FILTER_BITMAP_FLAG)
                )
                src.recycle()
            }
        } catch (t: Throwable) {
            src
        }
        placeholder = out
        return out
    }

    private fun signatureFile(): File = File(StoragePaths.getThumbsCacheDir(), PREGEN_SIGNATURE_FILE)

    /** The signature of the last complete pre-generation, also after an app restart. */
    private fun lastPregenSignature(): Long? {
        pregeneratedSignature?.let { return it }
        return try {
            val f = signatureFile()
            if (f.exists()) CoverCacheRules.parseSignature(f.readText()) else null
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun savePregenSignature(signature: Long) {
        pregeneratedSignature = signature
        try {
            val f = signatureFile()
            f.parentFile?.let { if (!it.exists()) it.mkdirs() }
            f.writeText(CoverCacheRules.formatSignature(signature))
        } catch (ignored: Throwable) {}
    }

    fun getMemoryCover(albumKey: String?): Bitmap? {
        if (albumKey == null) return null
        return memoryCache.get(albumKey)
    }

    /** The cover of [albumKey] from the memory cache, else from its disk thumbnail; it does not make a thumbnail. */
    fun getThumbnailDirect(albumKey: String?): Bitmap? {
        if (albumKey == null) return null
        return memoryCache.get(albumKey) ?: cacheDiskThumb(albumKey, getDiskThumbFile(albumKey))
    }

    /** The disk thumbnail [file] of [albumKey], decoded and put in the memory cache; null when there is none. */
    private fun cacheDiskThumb(albumKey: String, file: File): Bitmap? {
        val bmp = try {
            ArtDecode.decodeThumb(file)
        } catch (t: Throwable) {
            null
        } ?: return null
        memoryCache.put(albumKey, bmp)
        return bmp
    }

    fun loadCoverAsync(song: SongItem?, callback: CoverCallback?) {
        if (song?.file == null) return
        val albumKey = getAlbumKey(song.file, song.album)

        val memBmp = getMemoryCover(albumKey)
        if (memBmp != null) {
            callback?.onCoverLoaded(albumKey, memBmp, null)
            return
        }
        if (noArtKeys.contains(albumKey)) {
            callback?.onCoverLoaded(albumKey, null, null)
            return
        }

        synchronized(loading) {
            val waiting = loading[albumKey]
            if (waiting != null) {
                if (callback != null) waiting.add(callback)
                return
            }
            loading[albumKey] = ArrayList<CoverCallback>(2).also { if (callback != null) it.add(callback) }
        }

        executor.execute {
            var bmp: Bitmap? = null
            try {
                bmp = loadCover(song, albumKey)
            } catch (t: Throwable) {
                Log.w(TAG, "cover load failed: $albumKey", t)
            } finally {
                // Always: else the requests that wait for this key never get an answer
                val callbacks = synchronized(loading) { loading.remove(albumKey) }
                val finalBmp = bmp
                if (!callbacks.isNullOrEmpty()) mainHandler.post {
                    for (c in callbacks) c.onCoverLoaded(albumKey, finalBmp, null)
                }
            }
        }
    }

    /** The cover of [albumKey] (disk thumbnail, else made from the song), put in the memory cache; worker thread. */
    private fun loadCover(song: SongItem, albumKey: String): Bitmap? {
        val diskThumb = getDiskThumbFile(albumKey)
        cacheDiskThumb(albumKey, diskThumb)?.let { return it }

        val marker = getNoArtMarkerFile(albumKey)
        if (marker.exists()) {
            noArtKeys.add(albumKey)
            return null
        }
        val search = extractAndSaveThumbnail(song, diskThumb)
        val made = search.cover ?: run {
            // After a failed read only this run skips the album: the next start searches it again
            if (search.recordsNoArt) markNoArt(albumKey, marker) else noArtKeys.add(albumKey)
            return null
        }
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            memoryCache.put(albumKey, made)
            return made
        }
        // A new thumbnail is in the Java heap: the 24 MB cache is only for purgeable bitmaps. Decode the saved file
        // again (purgeable); if that fails, show the new one without a place in the cache.
        val purgeable = cacheDiskThumb(albumKey, diskThumb) ?: return made
        made.recycle()
        return purgeable
    }

    /**
     * Makes the thumbnail of the album of [item] and saves it in [targetThumbFile]. The search reads the track of [item],
     * then, when it has no cover, some other tracks of the album ([otherAlbumTracks]). The search result tells a clean
     * "no cover" ([CoverCacheRules.CoverSearch.recordsNoArt]) from a failed read. Worker thread.
     */
    private fun extractAndSaveThumbnail(item: SongItem, targetThumbFile: File?): CoverCacheRules.CoverSearch<Bitmap> {
        val trackPath = item.file.absolutePath
        val readFolders = HashSet<String>()
        val search = CoverCacheRules.firstCover(item.file, { otherAlbumTracks(item) }) { track -> readTrackCover(track, readFolders) }
        val rawBmp = search.cover ?: return search

        var finalThumb = rawBmp
        if (rawBmp.width != THUMB_SIZE || rawBmp.height != THUMB_SIZE) {
            try {
                // The middle square of a cover that is not square, as Now Playing shows it
                val part = ArtSampling.centreSquare(rawBmp.width, rawBmp.height)
                val scale = android.graphics.Matrix().apply { setScale(THUMB_SIZE / part.side.toFloat(), THUMB_SIZE / part.side.toFloat()) }
                finalThumb = Bitmap.createBitmap(rawBmp, part.left, part.top, part.side, part.side, scale, true)
                if (finalThumb !== rawBmp) {
                    rawBmp.recycle()
                }
            } catch (t: Throwable) {
                finalThumb = rawBmp
            }
        }

        if (finalThumb != null && targetThumbFile != null) {
            var fos: FileOutputStream? = null
            try {
                val parent = targetThumbFile.parentFile
                if (parent != null && !parent.exists()) {
                    parent.mkdirs()
                }
                fos = FileOutputStream(targetThumbFile)
                finalThumb.compress(Bitmap.CompressFormat.JPEG, 85, fos)
                fos.flush()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed writing thumb cache for " + trackPath + ": " + t.message)
            } finally {
                try { fos?.close() } catch (ignored: Throwable) {}
            }
        }

        return CoverCacheRules.CoverSearch(finalThumb, false)
    }

    /**
     * The cover of [track] at about the thumbnail size: the cover file of an older version, the file in the Covers
     * folder, the folder cover (cover.jpg, folder.jpg; only for a folder not in [readFolders]), else the embedded
     * cover. Null when the track has none; throws on a read error (also OutOfMemoryError), and when a cover is there
     * but does not decode and no other source gives one. Worker thread.
     */
    private fun readTrackCover(track: File, readFolders: MutableSet<String>): Bitmap? {
        if (ServerAlbumArt.isAlbum(track)) {
            val context = ClassyApplication.appContext ?: return null
            val data = ServerAlbumArt.read(context, track, THUMB_SIZE) ?: return null
            return sampledFromBytes(data, THUMB_SIZE, THUMB_SIZE) ?: throw java.io.IOException("cover does not decode")
        }
        var undecoded: String? = null
        fun decodeFile(file: File): Bitmap? =
            sampledFromFile(file.absolutePath, THUMB_SIZE, THUMB_SIZE).also { if (it == null) undecoded = file.path }

        MainActivity.instance?.prefs?.getString("album_art_${track.absolutePath}", null)?.let { path ->
            val file = File(path)
            if (file.exists()) decodeFile(file)?.let { return it }
        }
        val coversFile = File(StoragePaths.getCoversDir(), track.nameWithoutExtension + ".jpg")
        if (coversFile.exists()) decodeFile(coversFile)?.let { return it }
        val folder = track.parentFile
        if (folder != null && readFolders.add(folder.absolutePath)) {
            MediaLibraryManager.getInstance().findFolderCover(folder)?.let { folderCover -> decodeFile(folderCover)?.let { return it } }
        }
        val embedded = AudioPlayerManager.getInstance().readEmbeddedArt(track)
        if (embedded != null) {
            sampledFromBytes(embedded, THUMB_SIZE, THUMB_SIZE)?.let { return it }
            undecoded = "the embedded cover of ${track.path}"
        }
        // A cover that does not decode is a failed read, not "no art": the album is searched again at the next start
        undecoded?.let { throw java.io.IOException("cover does not decode: $it") }
        return null
    }

    /**
     * The other tracks of the album of [song] to read when its track has no cover (at most [MAX_OTHER_ART_TRACKS], in
     * the order of [CoverCacheRules.artCandidates]): the tracks of its folder with the same album title, and the tracks
     * of other folders (CD1, CD2) with the same album title and album artist. Worker thread.
     */
    private fun otherAlbumTracks(song: SongItem): List<File> {
        if (CoverCacheRules.isUnknownAlbum(song.album)) return emptyList()
        val album = song.album.trim()
        val folder = song.file.parent
        val artist = AlbumKey.artistOf(song)
        val tracks = ArrayList<File>()
        val mlm = MediaLibraryManager.getInstance()
        for (list in listOf(mlm.musicLibrary, mlm.audiobookLibrary)) synchronized(list) {
            for (s in list) {
                if (!s.album.trim().equals(album, ignoreCase = true)) continue
                if (s.file.parent == folder || AlbumKey.artistOf(s).equals(artist, ignoreCase = true)) tracks.add(s.file)
            }
        }
        return CoverCacheRules.artCandidates(song.file, tracks, MAX_OTHER_ART_TRACKS)
    }

    fun isPregenerating(): Boolean {
        return isPregeneratingFlag.get()
    }

    fun clearDiskCache() {
        try {
            val dir = StoragePaths.getThumbsCacheDir()
            if (dir.exists()) {
                val files = dir.listFiles()
                if (files != null) {
                    for (f in files) {
                        f.delete()
                    }
                }
            }
        } catch (ignored: Throwable) {}
    }

    fun clearCache(memoryOnly: Boolean) {
        memoryCache.evictAll()
        // The files can have changed, so search the albums without art again.
        noArtKeys.clear()
        pregeneratedSignature = null
        try { signatureFile().delete() } catch (ignored: Throwable) {}
        if (!memoryOnly) {
            clearDiskCache()
        } else {
            executor.execute { clearNoArtNow() }
        }
    }

    /** After a library scan: the art can have changed, so albums without art are searched again. */
    fun pregenerateThumbnails(uniqueAlbums: List<SongItem>?) {
        startPregeneration(uniqueAlbums, force = false, retryNoArt = true, onlyIfChanged = false)
    }

    fun pregenerateThumbnails(uniqueAlbums: List<SongItem>?, force: Boolean) {
        startPregeneration(uniqueAlbums, force, retryNoArt = force, onlyIfChanged = false)
    }

    /**
     * Pre-generates only when the album list is not the same as at the last complete pre-generation
     * (for example after a sync). Use when a screen opens; a scan pre-generates by itself.
     */
    fun pregenerateThumbnailsIfChanged(uniqueAlbums: List<SongItem>?) {
        startPregeneration(uniqueAlbums, force = false, retryNoArt = false, onlyIfChanged = true)
    }

    private fun startPregeneration(uniqueAlbums: List<SongItem>?, force: Boolean, retryNoArt: Boolean, onlyIfChanged: Boolean) {
        if (uniqueAlbums.isNullOrEmpty()) return
        if (!isPregeneratingFlag.compareAndSet(false, true)) {
            Log.d(TAG, "pregenerateThumbnails: already running, skipping request.")
            return
        }

        val copy: List<SongItem>
        synchronized(uniqueAlbums) {
            copy = ArrayList(uniqueAlbums)
        }

        Thread({
            // The UI keeps the CPU. Y1 (Android 4.2, MT6572): ~1100 albums at the first start gave GC pauses up to 300 ms.
            val pauseMs = if (android.os.Build.VERSION.SDK_INT < 19) 150L else 20L
            try {
                // Below Android 4.4 only: the Y2 keeps the default priority it had before
                if (android.os.Build.VERSION.SDK_INT < 19) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                }
                val keys = ArrayList<String>(copy.size)
                for (item in copy) keys.add(if (item.file != null) getAlbumKey(item.file, item.album) else "")
                val signature = CoverCacheRules.albumListSignature(keys)
                if (onlyIfChanged && signature == lastPregenSignature()) {
                    Log.d(TAG, "pregenerateThumbnails: album list not changed, skipping.")
                    return@Thread
                }
                if (retryNoArt) clearNoArtNow()

                val startTime = System.currentTimeMillis()
                val total = copy.size
                var generated = 0
                var skipped = 0
                var failed = 0
                Log.i(TAG, "Starting album thumbnail pregeneration for $total albums (force=$force)...")

                try {
                    Thread.sleep(800)
                } catch (ignored: InterruptedException) {}

                for (i in 0 until total) {
                    val item = copy[i]
                    if (item.file == null) continue
                    val albumKey = keys[i]
                    val diskThumb = getDiskThumbFile(albumKey)
                    // Only albums without a thumbnail need the marker (one more file check).
                    val marker by lazy { getNoArtMarkerFile(albumKey) }
                    val hasThumb = diskThumb.exists() && diskThumb.length() > 0L

                    if (CoverCacheRules.pregenAction(force, hasThumb) { marker.exists() } == CoverCacheRules.PregenAction.EXTRACT) {
                        val search = extractAndSaveThumbnail(item, diskThumb)
                        if (search.cover != null) {
                            generated++
                            if (noArtKeys.remove(albumKey) || force) marker.delete()
                        } else if (search.recordsNoArt) {
                            markNoArt(albumKey, marker)
                        } else {
                            failed++
                            noArtKeys.add(albumKey)
                        }
                        try {
                            Thread.sleep(pauseMs)
                        } catch (ignored: InterruptedException) {}
                    } else {
                        skipped++
                    }

                    if ((i + 1) % 50 == 0 || i == total - 1) {
                        Log.i(
                            TAG, "Thumbnail pregeneration progress: " + (i + 1) + "/" + total
                                    + " (" + ((i + 1) * 100 / total) + "%) - generated=" + generated + ", skipped=" + skipped + ", failed=" + failed
                        )
                    }
                }

                if (failed == 0) {
                    savePregenSignature(signature)
                } else {
                    // The albums with a failed read have no marker: the next Cover Flow entry pre-generates again
                    pregeneratedSignature = null
                    try { signatureFile().delete() } catch (ignored: Throwable) {}
                }
                val elapsed = System.currentTimeMillis() - startTime
                val finalGenerated = generated
                val finalSkipped = skipped
                Log.i(
                    TAG, "Thumbnail pregeneration complete in " + (elapsed / 1000f) + "s! Generated: "
                            + finalGenerated + ", Skipped: " + finalSkipped
                )

                if (finalGenerated > 0) {
                    MainActivity.instance?.let { act ->
                        act.runOnUiThread {
                            Notice.show(
                                act,
                                "Cover cache updated ($finalGenerated thumbnails ready)"
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Error during thumbnail pregeneration: " + t.message, t)
            } finally {
                isPregeneratingFlag.set(false)
            }
        }, "AlbumCoverPregen").start()
    }

    companion object {
        private const val TAG = "AlbumCoverManager"
        const val THUMB_SIZE: Int = 256
        // ".noart2": an older version also wrote ".noart" after a read error (for example out of memory on the Y1).
        // Those markers are not used, so that each album without a cover is searched again one time.
        private const val NO_ART_SUFFIX = ".noart2"
        private const val OLD_NO_ART_SUFFIX = ".noart"
        // Other tracks that the search reads when the first track of an album has no cover: a small cost on the Y1.
        private const val MAX_OTHER_ART_TRACKS = 4
        // 12 MB: approx. 96 covers. A larger cache made more GCs while it filled (thumbnails in the Java heap).
        private const val MEMORY_CACHE_MAX_KB = 12288
        // 24 MB: approx. 190 covers, for purgeable thumbnails (before Android 5), which are not in the Java heap.
        private const val PURGEABLE_CACHE_KB = 24576
        // Signature of the album list at the last complete pre-generation (deleted with the disk cache).
        private const val PREGEN_SIGNATURE_FILE = "pregen-albums.sig"

        @Volatile
        private var sInstance: AlbumCoverManager? = null
        fun getInstance(): AlbumCoverManager {
            var inst = sInstance
            if (inst == null) {
                synchronized(AlbumCoverManager::class.java) {
                    inst = sInstance
                    if (inst == null) {
                        inst = AlbumCoverManager()
                        sInstance = inst
                    }
                }
            }
            return inst!!
        }
        fun getAlbumKey(file: File?, album: String?): String {
            val parent = file?.parentFile?.absolutePath ?: ""
            val safeAlbum = album ?: "Unknown Album"
            return "$parent - $safeAlbum"
        }
        fun getHashKey(input: String?): String {
            val s = input ?: ""
            return try {
                CoverCacheRules.md5Hex(s)
            } catch (t: Throwable) {
                s.hashCode().toString()
            }
        }
        fun decodeSampledBitmapFromFile(path: String, reqWidth: Int, reqHeight: Int): Bitmap? =
            try { sampledFromFile(path, reqWidth, reqHeight) } catch (t: Throwable) { null }

        fun decodeSampledBitmapFromByteArray(data: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? =
            try { sampledFromBytes(data, reqWidth, reqHeight) } catch (t: Throwable) { null }

        /** As [decodeSampledBitmapFromFile], but an error (also OutOfMemoryError) is thrown: it is not "no cover". */
        private fun sampledFromFile(path: String, reqWidth: Int, reqHeight: Int): Bitmap? {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, options)
            options.inSampleSize = calculateInSampleSize(options, reqWidth, reqHeight)
            options.inJustDecodeBounds = false
            options.inPreferredConfig = Bitmap.Config.RGB_565
            return BitmapFactory.decodeFile(path, options)
        }

        /** As [decodeSampledBitmapFromByteArray], but an error (also OutOfMemoryError) is thrown: it is not "no cover". */
        private fun sampledFromBytes(data: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            options.inSampleSize = calculateInSampleSize(options, reqWidth, reqHeight)
            options.inJustDecodeBounds = false
            options.inPreferredConfig = Bitmap.Config.RGB_565
            return BitmapFactory.decodeByteArray(data, 0, data.size, options)
        }

        fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
            val height = options.outHeight
            val width = options.outWidth
            var inSampleSize = 1

            if (height > reqHeight || width > reqWidth) {
                val halfHeight = height / 2
                val halfWidth = width / 2
                while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                    inSampleSize *= 2
                }
            }
            return Math.max(1, inSampleSize)
        }
    }
}
