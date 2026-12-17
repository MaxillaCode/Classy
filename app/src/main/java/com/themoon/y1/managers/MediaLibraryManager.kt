package com.themoon.y1.managers

import android.content.Context
import android.util.Log
import com.themoon.y1.StoragePaths
import com.themoon.y1.models.AlbumKey
import com.themoon.y1.models.SongItem
import com.themoon.y1.models.TextPool
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileReader
import java.io.FileWriter
import java.io.Writer
import java.util.Collections

/**
 * Manages media library scanning, persistence in .y1_library_cache.json,
 * tag extraction, category indexing, and unique album cache rebuilding.
 */
class MediaLibraryManager private constructor() {

    private val tag = "MediaLibraryManager"

    val musicLibrary = Collections.synchronizedList(ArrayList<SongItem>())
    val audiobookLibrary = Collections.synchronizedList(ArrayList<SongItem>())
    val trackNumberMap = Collections.synchronizedMap(HashMap<String, Int>())

    private val scans = ScanListeners()

    val isScanning: Boolean get() = scans.isRunning

    /** Sends the progress and the completion of scan [id] to all listeners of that scan ([ScanListeners]). */
    private fun listenersOf(id: Int) = object : ScanProgressListener {
        override fun onProgress(scanned: Int, total: Int) {
            for (l in scans.current()) l.onProgress(scanned, total)
        }
        override fun onComplete(musicCount: Int, booksCount: Int) {
            for (l in scans.finish(id)) l.onComplete(musicCount, booksCount)
        }
    }

    interface ScanProgressListener {
        fun onProgress(scanned: Int, total: Int)
        fun onComplete(musicCount: Int, booksCount: Int)
    }

    fun isAudioFile(file: File): Boolean {
        val name = file.name.lowercase(java.util.Locale.US)
        return name.endsWith(".mp3") || name.endsWith(".flac") || name.endsWith(".m4a") ||
                name.endsWith(".alac") || name.endsWith(".ogg") || name.endsWith(".opus") ||
                name.endsWith(".wav") || name.endsWith(".aac") || name.endsWith(".m4b") ||
                name.endsWith(".ac3") || name.endsWith(".eac3") || name.endsWith(".ec3") ||
                Aiff.isAiffName(name)
    }

    fun findFolderCover(folder: File?): File? {
        if (folder == null || !folder.exists()) return null
        val files = folder.listFiles() ?: return null
        for (f in files) {
            val name = f.name.lowercase(java.util.Locale.US)
            if ((name.startsWith("cover.") || name.startsWith("folder.")) &&
                (name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png"))
            ) {
                return f
            }
        }
        return null
    }

    private fun countAudioFiles(folder: File): Int {
        if (!folder.exists()) return 0
        var count = 0
        val files = folder.listFiles() ?: return 0
        for (f in files) {
            if (isHiddenName(f.name)) continue
            if (f.isDirectory) {
                count += countAudioFiles(f)
            } else if (isAudioFile(f)) {
                if (f.length() >= 1024L) {
                    count++
                }
            }
        }
        return count
    }

    fun startMediaLibraryScan(
        context: Context,
        blacklist: Set<String> = emptySet(),
        listener: ScanProgressListener? = null
    ) {
        // A request while a scan runs joins that scan
        val scanId = scans.join(listener) ?: return
        val scanListeners = listenersOf(scanId)
        // The scan goes on with the screen off
        val wakeLock = ScanWakeLock.forScan(context).also { it.acquire() }

        val scanner = Thread({
            try {
                // 1. Remove missing files
                synchronized(musicLibrary) {
                    val it = musicLibrary.iterator()
                    while (it.hasNext()) {
                        val item = it.next()
                        if (!item.file.exists() || !StoragePaths.isUnderMusic(item.file) || hasHiddenPart(item.file.absolutePath)) {
                            trackNumberMap.remove(item.file.absolutePath)
                            it.remove()
                        }
                    }
                }

                synchronized(audiobookLibrary) {
                    val it = audiobookLibrary.iterator()
                    while (it.hasNext()) {
                        val item = it.next()
                        if (!item.file.exists() || !StoragePaths.isUnderAudiobooks(item.file) || hasHiddenPart(item.file.absolutePath)) {
                            trackNumberMap.remove(item.file.absolutePath)
                            it.remove()
                        }
                    }
                }

                deduplicateLibrary(musicLibrary)
                deduplicateLibrary(audiobookLibrary)

                val existingMusic = HashMap<String, SongItem>()
                synchronized(musicLibrary) {
                    for (item in musicLibrary) {
                        existingMusic[normalizePathKey(item.file)] = item
                        existingMusic[item.file.absolutePath.lowercase(java.util.Locale.US)] = item
                    }
                }

                val existingBooks = HashMap<String, SongItem>()
                synchronized(audiobookLibrary) {
                    for (item in audiobookLibrary) {
                        existingBooks[normalizePathKey(item.file)] = item
                        existingBooks[item.file.absolutePath.lowercase(java.util.Locale.US)] = item
                    }
                }

                StoragePaths.invalidate()

                var total = 0
                for (musicDir in StoragePaths.getMusicDirs()) total += countAudioFiles(musicDir)
                val bookDirs = if (com.themoon.y1.FeatureVisibility.isHidden(context, com.themoon.y1.FeatureVisibility.AUDIOBOOKS)) emptyList() else StoragePaths.getAudiobooksDirs()
                for (bookDir in bookDirs) total += countAudioFiles(bookDir)

                var scanned = 0
                for (musicDir in StoragePaths.getMusicDirs()) {
                    scanned = scanDirectory(musicDir, musicLibrary, existingMusic, blacklist, scanned, total, isAudiobook = false, scanListeners)
                }
                for (bookDir in bookDirs) {
                    scanned = scanDirectory(bookDir, audiobookLibrary, existingBooks, blacklist, scanned, total, isAudiobook = true, scanListeners)
                }

                deduplicateLibrary(musicLibrary)
                deduplicateLibrary(audiobookLibrary)
                saveLibraryCache()
                AlbumCoverManager.getInstance().pregenerateThumbnails(albumCoverItems())

                try {
                    com.themoon.y1.migrations.MigrationManager.getInstance(context).clearPendingMediaRescan()
                } catch (_: Throwable) {}

                scanListeners.onComplete(musicLibrary.size, audiobookLibrary.size)
            } catch (t: Throwable) {
                Log.e(tag, "Scan error: ${t.message}", t)
            } finally {
                scans.finish(scanId)
                wakeLock.release()
            }
        }, "y1-media-scanner")
        try {
            scanner.start()
        } catch (t: Throwable) {
            scans.finish(scanId)
            wakeLock.release()
            throw t
        }
    }

    private fun normalizePathKey(file: File): String {
        return try {
            file.canonicalPath.lowercase(java.util.Locale.US)
        } catch (_: Exception) {
            file.absolutePath.lowercase(java.util.Locale.US)
        }
    }

    fun deduplicateLibrary(list: MutableList<SongItem>) {
        synchronized(list) {
            val seen = HashSet<String>()
            val it = list.iterator()
            while (it.hasNext()) {
                val item = it.next()
                val key = normalizePathKey(item.file)
                if (!seen.add(key)) {
                    trackNumberMap.remove(item.file.absolutePath)
                    it.remove()
                }
            }
        }
    }

    internal data class ExtractedAudioMetadata(
        val title: String,
        val artist: String,
        val album: String,
        val year: String,
        val genre: String,
        val albumArtist: String,
        val composer: String,
        val compilationTag: Boolean,
        val mood: String,
        val trackNum: Int,
        val durationMs: Long = 0L,
        /** The release type tag, normalized ([com.themoon.y1.models.ReleaseTypes.normalize]); empty when none. */
        val releaseType: String = ""
    )

    internal fun extractAudioMetadata(f: File, isAudiobook: Boolean): ExtractedAudioMetadata {
        var title = f.name
        val dot = title.lastIndexOf(".")
        if (dot > 0) title = title.substring(0, dot)

        var artist = if (isAudiobook) "Unknown Author" else "Unknown Artist"
        var album = if (isAudiobook) "Unknown Book" else "Unknown Album"
        var year = "Unknown Year"
        var genre = "Unknown Genre"
        var albumArtist: String? = null
        var composer: String? = null
        var compilation = false
        var mood = ""
        var releaseType = ""
        var trackNum = 0
        var durationMs = 0L

        try {
            val lower = f.name.lowercase(java.util.Locale.US)
            var t: String? = null
            var a: String? = null
            var al: String? = null
            var y: String? = null
            var g: String? = null
            var aa: String? = null
            var cp: String? = null
            var cpl: String? = null
            var rt: String? = null
            var trackStr: String? = null

            val apm = AudioPlayerManager.getInstance()
            if (lower.endsWith(".opus")) {
                val tags = apm.extractOpusMetadata(f, false)
                if (tags[0] != null) t = tags[0] as? String
                if (tags[1] != null) a = tags[1] as? String
                if (tags[2] != null) al = tags[2] as? String
                if (tags[3] != null) y = tags[3] as? String
                if (tags[4] != null) g = tags[4] as? String
                if (tags.size > 6 && tags[6] != null) trackStr = tags[6] as? String
                if (tags.size > 8 && tags[8] != null) aa = tags[8] as? String
                if (tags.size > 9 && tags[9] != null) cp = tags[9] as? String
                if (tags.size > 10 && tags[10] != null) cpl = tags[10] as? String
                if (tags.size > 11) durationMs = tags[11] as? Long ?: 0L
                if (tags.size > 12 && tags[12] != null) mood = tags[12] as? String ?: ""
                if (tags.size > 13 && tags[13] != null) rt = tags[13] as? String
            } else if (lower.endsWith(".flac")) {
                val tags = apm.extractFlacMetadata(f, false)
                if (tags[0] != null) t = tags[0] as? String
                if (tags[1] != null) a = tags[1] as? String
                if (tags[2] != null) al = tags[2] as? String
                if (tags[3] != null) y = tags[3] as? String
                if (tags[4] != null) g = tags[4] as? String
                if (tags.size > 6 && tags[6] != null) trackStr = tags[6] as? String
                if (tags.size > 8 && tags[8] != null) aa = tags[8] as? String
                if (tags.size > 9 && tags[9] != null) cp = tags[9] as? String
                if (tags.size > 10 && tags[10] != null) cpl = tags[10] as? String
                if (tags.size > 11) durationMs = tags[11] as? Long ?: 0L
                if (tags.size > 12 && tags[12] != null) mood = tags[12] as? String ?: ""
                if (tags.size > 13 && tags[13] != null) rt = tags[13] as? String
            } else if (lower.endsWith(".m4a") || lower.endsWith(".m4b")) {
                val tags = apm.extractAlacMetadata(f, false)
                if (tags[0] != null) t = tags[0] as? String
                if (tags[1] != null) a = tags[1] as? String
                if (tags[2] != null) al = tags[2] as? String
                if (tags[3] != null) y = tags[3] as? String
                if (tags[4] != null) g = tags[4] as? String
                if (tags.size > 6 && tags[6] != null) trackStr = tags[6] as? String
                if (tags.size > 8 && tags[8] != null) aa = tags[8] as? String
                if (tags.size > 9 && tags[9] != null) cp = tags[9] as? String
                if (tags.size > 10 && tags[10] != null) cpl = tags[10] as? String
                if (tags.size > 11) durationMs = tags[11] as? Long ?: 0L
                if (tags.size > 13 && tags[13] != null) rt = tags[13] as? String
            } else if (lower.endsWith(".ogg")) {
                val tags = apm.extractOggVorbisMetadata(f, false)
                if (tags[0] != null) t = tags[0] as? String
                if (tags[1] != null) a = tags[1] as? String
                if (tags[2] != null) al = tags[2] as? String
                if (tags[3] != null) y = tags[3] as? String
                if (tags[4] != null) g = tags[4] as? String
                if (tags.size > 6 && tags[6] != null) trackStr = tags[6] as? String
                if (tags.size > 8 && tags[8] != null) aa = tags[8] as? String
                if (tags.size > 9 && tags[9] != null) cp = tags[9] as? String
                if (tags.size > 10 && tags[10] != null) cpl = tags[10] as? String
                if (tags.size > 11) durationMs = tags[11] as? Long ?: 0L
                if (tags.size > 12 && tags[12] != null) mood = tags[12] as? String ?: ""
                if (tags.size > 13 && tags[13] != null) rt = tags[13] as? String
            } else if (Aiff.isAiffName(lower)) {
                // Android cannot read AIFF: the ID3 chunk, the NAME/AUTH chunks and COMM
                val tags = Aiff.readTags(f, false)
                if (tags[0] != null) t = tags[0] as? String
                if (tags[1] != null) a = tags[1] as? String
                if (tags[2] != null) al = tags[2] as? String
                if (tags[3] != null) y = tags[3] as? String
                if (tags[4] != null) g = tags[4] as? String
                if (tags[6] != null) trackStr = tags[6] as? String
                if (tags[8] != null) aa = tags[8] as? String
                if (tags[9] != null) cp = tags[9] as? String
                if (tags[10] != null) cpl = tags[10] as? String
                durationMs = tags[11] as? Long ?: 0L
                if (tags[12] != null) mood = tags[12] as? String ?: ""
                if (tags[13] != null) rt = tags[13] as? String
            } else {
                var mmr: android.media.MediaMetadataRetriever? = null
                var fis: java.io.FileInputStream? = null
                try {
                    mmr = android.media.MediaMetadataRetriever()
                    fis = java.io.FileInputStream(f)
                    mmr.setDataSource(fis.fd)
                    t = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE)
                    a = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    if (a.isNullOrEmpty()) a = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_AUTHOR)
                    al = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    trackStr = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                    y = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE)
                    // v2.3 tags (TYER) come as YEAR, not DATE; on the Y2 a v2.4 tag (TDRC) gives neither
                    if (y.isNullOrBlank()) y = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_YEAR)
                    g = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_GENRE)
                    aa = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                    cp = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_COMPOSER)
                    cpl = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_COMPILATION)
                    durationMs = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } catch (_: Throwable) {
                } finally {
                    try { fis?.close() } catch (_: Throwable) {}
                    try { mmr?.release() } catch (_: Throwable) {}
                }
                // Android 4.4 gives no year for an ID3v2.4 tag (TDRC), and no TXXX frames (the release type), so read
                // them from the file. After the retriever is released, so nothing here costs the file its other tags
                if (lower.endsWith(".mp3")) {
                    val id3 = Id3.scanTags(f)
                    if (y.isNullOrBlank()) y = id3.year
                    rt = id3.releaseType
                }
            }

            if (!t.isNullOrBlank()) title = t
            if (!a.isNullOrBlank()) {
                artist = a
            } else {
                try {
                    val parentName = f.parentFile?.parentFile?.name
                    val folderName = f.parentFile?.name
                    if (!parentName.isNullOrEmpty() && !parentName.equals("Music", ignoreCase = true) && !parentName.equals("Audiobooks", ignoreCase = true) && !StoragePaths.isStorageVolumeName(parentName)) {
                        artist = parentName
                    } else if (!folderName.isNullOrEmpty() && !folderName.equals("Music", ignoreCase = true) && !folderName.equals("Audiobooks", ignoreCase = true) && !StoragePaths.isStorageVolumeName(folderName)) {
                        artist = folderName
                    }
                } catch (_: Exception) {}
            }

            if (!al.isNullOrBlank()) {
                album = al
            } else {
                val folderName = f.parentFile?.name
                if (!folderName.isNullOrEmpty() && !folderName.equals("Music", ignoreCase = true) && !folderName.equals("Audiobooks", ignoreCase = true) && !StoragePaths.isStorageVolumeName(folderName)) {
                    album = folderName
                }
            }

            if (!y.isNullOrBlank()) year = y
            if (!g.isNullOrBlank()) genre = g
            albumArtist = if (!aa.isNullOrBlank()) aa else artist
            if (!cp.isNullOrBlank()) composer = cp
            compilation = com.themoon.y1.models.Compilations.parseFlag(cpl)
            releaseType = com.themoon.y1.models.ReleaseTypes.normalize(rt)

            if (!trackStr.isNullOrEmpty()) {
                trackNum = try {
                    if (trackStr.contains("/")) trackStr.split("/")[0].trim().toInt()
                    else trackStr.trim().toInt()
                } catch (_: Exception) { 0 }
            }
        } catch (_: Throwable) {}

        return ExtractedAudioMetadata(
            title = title,
            artist = artist,
            album = album,
            year = year,
            genre = genre,
            albumArtist = albumArtist ?: artist,
            composer = composer ?: "Unknown Composer",
            compilationTag = compilation,
            mood = mood,
            trackNum = trackNum,
            durationMs = durationMs,
            releaseType = releaseType
        )
    }

    /**
     * Only the length of [f] in milliseconds; 0 if it cannot tell. FLAC, Ogg, Opus and MP4 from their headers,
     * other types (and a header with no length) from Android's MediaMetadataRetriever.
     */
    fun readLengthMs(f: File): Long {
        // A header with no length (0): Android's reader can still know it
        AudioLength.fromHeaders(f)?.takeIf { it > 0L }?.let { return it }
        var mmr: android.media.MediaMetadataRetriever? = null
        var fis: java.io.FileInputStream? = null
        return try {
            mmr = android.media.MediaMetadataRetriever()
            fis = java.io.FileInputStream(f)
            mmr.setDataSource(fis.fd)
            mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            try { fis?.close() } catch (_: Throwable) {}
            try { mmr?.release() } catch (_: Throwable) {}
        }
    }

    internal fun scanDirectory(
        folder: File,
        targetList: MutableList<SongItem>,
        existingMap: MutableMap<String, SongItem>,
        blacklist: Set<String>,
        startScanned: Int,
        total: Int,
        isAudiobook: Boolean,
        listener: ScanProgressListener?
    ): Int {
        if (!folder.exists()) return startScanned
        var scanned = startScanned
        val files = folder.listFiles() ?: return scanned

        for (f in files) {
            if (isHiddenName(f.name)) continue
            if (f.isDirectory) {
                scanned = scanDirectory(f, targetList, existingMap, blacklist, scanned, total, isAudiobook, listener)
            } else if (isAudioFile(f)) {
                if (f.length() < 1024L) {
                    android.util.Log.w("MediaLibraryManager", "Skipping empty/corrupted file (< 1024 bytes): ${f.absolutePath}")
                    continue
                }
                if (blacklist.contains(f.absolutePath)) continue

                val fileKey = normalizePathKey(f)
                val absKey = f.absolutePath.lowercase(java.util.Locale.US)
                val existingItem = existingMap[fileKey] ?: existingMap[absKey]

                val currentModified = f.lastModified()
                val currentSize = f.length()

                if (existingItem != null &&
                    existingItem.dateModified > 0L &&
                    Math.abs(existingItem.dateModified - currentModified) <= 2000L &&
                    existingItem.fileSize == currentSize
                ) {
                    scanned++
                    if (total > 0 && scanned % 10 == 0) {
                        listener?.onProgress(scanned, total)
                    }
                    continue
                }

                val meta = extractAudioMetadata(f, isAudiobook)

                if (existingItem != null) {
                    val oldAlbum = existingItem.album
                    val oldPath = existingItem.file.absolutePath
                    val oldModified = existingItem.dateModified
                    existingItem.file = f
                    existingItem.title = meta.title
                    existingItem.artist = meta.artist
                    existingItem.album = meta.album
                    existingItem.year = meta.year
                    existingItem.genre = meta.genre
                    existingItem.albumArtist = meta.albumArtist
                    existingItem.composer = meta.composer
                    existingItem.compilationTag = meta.compilationTag
                    existingItem.releaseType = meta.releaseType
                    existingItem.durationMs = meta.durationMs
                    existingItem.mood = meta.mood
                    existingItem.dateModified = currentModified
                    existingItem.fileSize = currentSize

                    if (oldPath != f.absolutePath) {
                        trackNumberMap.remove(oldPath)
                    }
                    trackNumberMap[f.absolutePath] = meta.trackNum

                    if (oldModified > 0L) {
                        val oldAlbumKey = AlbumCoverManager.getAlbumKey(f, oldAlbum)
                        AlbumCoverManager.getInstance().invalidateAlbum(oldAlbumKey)
                        if (oldAlbum != meta.album) {
                            val newAlbumKey = AlbumCoverManager.getAlbumKey(f, meta.album)
                            AlbumCoverManager.getInstance().invalidateAlbum(newAlbumKey)
                        }
                    }
                } else {
                    val song = SongItem(f, meta.title, meta.artist, meta.album, meta.year, meta.genre, meta.albumArtist, meta.composer)
                    song.compilationTag = meta.compilationTag
                    song.releaseType = meta.releaseType
                    song.durationMs = meta.durationMs
                    song.mood = meta.mood
                    song.dateModified = currentModified
                    song.fileSize = currentSize
                    targetList.add(song)
                    existingMap[fileKey] = song
                    existingMap[absKey] = song
                    trackNumberMap[f.absolutePath] = meta.trackNum
                }

                scanned++
                if (scanned % 500 == 0) {
                    saveLibraryCache()
                }
                if (total > 0) {
                    listener?.onProgress(scanned, total)
                }
            }
        }
        return scanned
    }

    /** One save at a time: each save writes the same temp file. */
    @Synchronized
    fun saveLibraryCache(): Boolean {
        val cacheFile = StoragePaths.primaryFile(".y1_library_cache.json")
        val tempFile = StoragePaths.primaryFile(".y1_library_cache.json.tmp")
        var bw: BufferedWriter? = null
        try {
            val parent = cacheFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            bw = BufferedWriter(FileWriter(tempFile), 32768)
            bw.write("{\"v\":$CACHE_VERSION,\"music\":[")
            writeSongListJson(bw, musicLibrary)
            bw.write("],\"books\":[")
            writeSongListJson(bw, audiobookLibrary)
            bw.write("]}")
            bw.flush()
            bw.close()
            bw = null

            if (tempFile.exists() && tempFile.length() > 0) {
                if (cacheFile.exists()) {
                    cacheFile.delete()
                }
                return tempFile.renameTo(cacheFile)
            }
        } catch (t: Throwable) {
            Log.e(tag, "Failed to save library cache: ${t.message}")
            try {
                if (tempFile.exists()) tempFile.delete()
            } catch (ignored: Throwable) {}
        } finally {
            try {
                bw?.close()
            } catch (ignored: Throwable) {}
        }
        return false
    }

    internal fun writeSongListJson(w: Writer, list: List<SongItem>) {
        var first = true
        synchronized(list) {
            for (song in list) {
                if (song.file == null) continue
                if (!first) w.write(",")
                first = false
                w.write("{\"path\":")
                w.write(JSONObject.quote(song.file.absolutePath))
                w.write(",\"title\":")
                w.write(JSONObject.quote(song.title ?: ""))
                w.write(",\"artist\":")
                w.write(JSONObject.quote(song.artist ?: ""))
                w.write(",\"album\":")
                w.write(JSONObject.quote(song.album ?: ""))
                w.write(",\"year\":")
                w.write(JSONObject.quote(song.year ?: ""))
                w.write(",\"genre\":")
                w.write(JSONObject.quote(song.genre ?: ""))
                w.write(",\"albumArtist\":")
                w.write(JSONObject.quote(song.albumArtist ?: ""))
                w.write(",\"composer\":")
                w.write(JSONObject.quote(song.composer ?: ""))
                val trackNum = trackNumberMap[song.file.absolutePath] ?: 0
                w.write(",\"trackNum\":")
                w.write(trackNum.toString())
                if (song.dateModified > 0L) {
                    w.write(",\"dateModified\":")
                    w.write(song.dateModified.toString())
                }
                if (song.fileSize > 0L) {
                    w.write(",\"fileSize\":")
                    w.write(song.fileSize.toString())
                }
                if (song.durationMs > 0L) {
                    w.write(",\"durationMs\":")
                    w.write(song.durationMs.toString())
                }
                // Only for compilation tracks: a missing field reads as false (also in caches from before).
                if (song.compilationTag) w.write(",\"compilation\":true")
                // Only when the file has a release type tag
                if (song.releaseType.isNotEmpty()) {
                    w.write(",\"releaseType\":")
                    w.write(JSONObject.quote(song.releaseType))
                }
                if (song.mood.isNotEmpty()) {
                    w.write(",\"mood\":")
                    w.write(JSONObject.quote(song.mood))
                }
                w.write("}")
            }
        }
    }

    /** Song lists read from .y1_library_cache.json, not yet applied to the shared library lists. */
    class LibraryCache(
        val music: List<SongItem>,
        val books: List<SongItem>,
        val trackNumbers: Map<String, Int>
    )

    /**
     * Reads the cache file and checks that each file still exists. This does file I/O for each
     * track, so call it on a worker thread. It does not change the shared library lists.
     */
    fun readLibraryCache(): LibraryCache? {
        var cacheFile = StoragePaths.primaryFile(".y1_library_cache.json")
        if (!cacheFile.exists() || cacheFile.length() == 0L) {
            val secFile = File(StoragePaths.SECONDARY_PATH, ".y1_library_cache.json")
            if (secFile.exists() && secFile.length() > 0L) {
                cacheFile = secFile
            } else {
                return null
            }
        }
        return try {
            val sb = StringBuilder()
            BufferedReader(FileReader(cacheFile), 32768).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    sb.append(line)
                }
            }
            val root = JSONObject(sb.toString())
            if (!isCurrentVersion(root)) {
                Log.i(tag, "Library cache of an older version: not used, a scan makes it again")
                return null
            }
            parseLibraryCache(root)
        } catch (t: Throwable) {
            Log.e(tag, "Failed to load library cache: ${t.message}")
            null
        }
    }

    internal fun parseLibraryCache(
        root: JSONObject,
        isUsable: (File, Boolean) -> Boolean = ::isUsableCachedFile
    ): LibraryCache {
        val trackNumbers = HashMap<String, Int>()
        val texts = TextPool()
        val music = jsonToSongList(root.optJSONArray("music"), trackNumbers, texts, isAudiobook = false, isUsable = isUsable)
        val books = jsonToSongList(root.optJSONArray("books"), trackNumbers, texts, isAudiobook = true, isUsable = isUsable)
        return LibraryCache(music, books, trackNumbers)
    }

    /** Puts [cache] into the shared library lists. Call it on the main thread when no scan is running. */
    fun applyLibraryCache(cache: LibraryCache) {
        synchronized(musicLibrary) {
            musicLibrary.clear()
            musicLibrary.addAll(cache.music)
        }
        synchronized(audiobookLibrary) {
            audiobookLibrary.clear()
            audiobookLibrary.addAll(cache.books)
        }
        trackNumberMap.putAll(cache.trackNumbers)
    }

    private fun isUsableCachedFile(f: File, isAudiobook: Boolean): Boolean {
        if (!f.exists() || f.length() < 1024L || hasHiddenPart(f.absolutePath)) return false
        return if (isAudiobook) StoragePaths.isUnderAudiobooks(f) else StoragePaths.isUnderMusic(f)
    }

    private fun jsonToSongList(
        arr: JSONArray?,
        trackNumbers: MutableMap<String, Int>,
        texts: TextPool,
        isAudiobook: Boolean,
        isUsable: (File, Boolean) -> Boolean
    ): List<SongItem> {
        val target = ArrayList<SongItem>()
        if (arr == null) return target
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            try {
                val o = arr.getJSONObject(i)
                val f = File(o.getString("path"))
                if (!isUsable(f, isAudiobook)) continue

                val key = normalizePathKey(f)
                if (!seen.add(key)) continue

                val song = SongItem(
                    f,
                    o.optString("title", f.name),
                    texts.of(o.optString("artist", if (isAudiobook) "Unknown Author" else "Unknown Artist")),
                    texts.of(o.optString("album", if (isAudiobook) "Unknown Book" else "Unknown Album")),
                    texts.of(o.optString("year", "Unknown Year")),
                    texts.of(o.optString("genre", "Unknown Genre")),
                    texts.of(o.optString("albumArtist", "")),
                    texts.of(o.optString("composer", ""))
                )
                song.compilationTag = o.optBoolean("compilation", false)
                song.releaseType = texts.of(o.optString("releaseType", ""))
                song.mood = texts.of(o.optString("mood", ""))
                song.dateModified = o.optLong("dateModified", o.optLong("modified", 0L))
                song.fileSize = o.optLong("fileSize", o.optLong("size", 0L))
                song.durationMs = o.optLong("durationMs", 0L)
                target.add(song)
                trackNumbers[f.absolutePath] = o.optInt("trackNum", 0)
            } catch (ignored: Throwable) {}
        }
        return target
    }

    /** One item for each album of the songs and audiobooks, with the most common artist, for the cover thumbnails. */
    internal fun albumCoverItems(): List<SongItem> {
        val combinedLibrary = ArrayList<SongItem>()
        synchronized(musicLibrary) {
            combinedLibrary.addAll(musicLibrary)
        }
        synchronized(audiobookLibrary) {
            combinedLibrary.addAll(audiobookLibrary)
        }

        val albumMap = LinkedHashMap<String, ArrayList<SongItem>>()
        for (song in combinedLibrary) {
            if (song.file == null) continue
            val key = AlbumKey.of(song)
            val list = albumMap.getOrPut(key) { ArrayList() }
            list.add(song)
        }

        val result = ArrayList<SongItem>()
        for (tracks in albumMap.values) {
            if (tracks.isEmpty()) continue
            val artistCounts = HashMap<String, Int>()
            var bestArtist: String? = null
            var maxCount = -1
            for (t in tracks) {
                val a = if (!t.albumArtist.isNullOrBlank()) t.albumArtist.trim()
                else if (!t.artist.isNullOrBlank()) t.artist.trim()
                else "Unknown Artist"
                val cnt = (artistCounts[a] ?: 0) + 1
                artistCounts[a] = cnt
                if (cnt > maxCount) {
                    maxCount = cnt
                    bestArtist = a
                }
            }
            val resolvedArtist = bestArtist ?: "Unknown Artist"
            val first = tracks[0]
            val rep = SongItem(
                first.file, first.title, resolvedArtist, first.album, first.year, first.genre, resolvedArtist, first.composer
            )
            result.add(rep)
        }

        com.themoon.y1.controllers.coverflow.CoverFlowOrder.sort(result)
        return result
    }

    companion object {
        /**
         * Version of the library cache file (`"v"`). Increase it when the scan reads a new tag: the start does not use a
         * cache of an older version ([isCurrentVersion]), and a scan makes it again. Keep `tools/build_library_cache.py`
         * at the same value.
         * 1: no `"v"` key. 2: MOOD tags of FLAC, Ogg and Opus files. 3: year of MP3 files from ID3v2.3/2.4 (Id3.year).
         * 4: release type of MP3, FLAC, Ogg, Opus and M4A files (`"releaseType"`, ReleaseTypes).
         * 5: genre of M4A files that give it as a number (gnre, iTunes Store files).
         */
        internal const val CACHE_VERSION = 5

        /**
         * True when the start must scan the library: no library cache was loaded (a new install has none) and no scan
         * runs. The scan makes the cache.
         */
        fun needsScanAtStart(cacheLoaded: Boolean, scanning: Boolean): Boolean = !cacheLoaded && !scanning

        /** True when the library cache [root] has the current [CACHE_VERSION] (or a newer one). */
        internal fun isCurrentVersion(root: JSONObject): Boolean = root.optInt("v", 1) >= CACHE_VERSION

        /**
         * Hidden files and folders (name starts with "."): the scan skips them. They are not songs: macOS writes a
         * "._<name>" AppleDouble file (about 4 KB, no audio) beside each file that it copies to a FAT or exFAT card,
         * and folders such as ".Trashes".
         */
        internal fun isHiddenName(name: String): Boolean = name.startsWith(".")

        /** A hidden file or folder is part of [path]: an entry of an older scan (or of the cache) to remove. */
        internal fun hasHiddenPart(path: String): Boolean = path.split('/').any(::isHiddenName)

        @Volatile
        private var instance: MediaLibraryManager? = null
        fun getInstance(): MediaLibraryManager {
            return instance ?: synchronized(this) {
                instance ?: MediaLibraryManager().also { instance = it }
            }
        }
    }
}
