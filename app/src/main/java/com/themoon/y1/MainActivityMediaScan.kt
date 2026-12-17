package com.themoon.y1

import com.themoon.y1.managers.MediaLibraryManager
import com.themoon.y1.managers.Texts
import com.themoon.y1.models.TvSeason
import com.themoon.y1.models.TvSeries
import com.themoon.y1.models.VideoItem
import com.themoon.y1.navigation.NavigationManager
import com.themoon.y1.navigation.ScreenState
import java.io.File
import java.util.Locale
import java.util.regex.Pattern

/**
 * Reads the library cache on a worker thread (it checks that each cached file exists, which is slow
 * on a large SD card) and applies it on the UI thread. [onLoaded] runs on the UI thread with true if
 * the cache was applied. Calls made while a load is running wait for that load.
 */
internal fun MainActivity.loadLibraryCacheInternal(onLoaded: ((Boolean) -> Unit)? = null) {
    if (onLoaded != null) libraryCacheLoadCallbacks.add(onLoaded)
    if (isLibraryCacheLoading) return
    isLibraryCacheLoading = true
    val scansBeforeLoad = mediaLibraryScanCount
    val mlm = MediaLibraryManager.getInstance()
    Thread({
        val cache = mlm.readLibraryCache()
        runOnUiThread {
            isLibraryCacheLoading = false
            // A scan rebuilds the lists from the files and replaces them when it completes. Do not
            // write the cache into the lists while a scan runs, or over the result of a newer scan.
            val scanStarted = isCustomScanning || mlm.isScanning || mediaLibraryScanCount != scansBeforeLoad
            val applied = if (cache != null && !scanStarted) {
                applyLibraryCache(mlm, cache)
                com.themoon.y1.navigation.NavigationManager.getInstance().activeController?.onLibraryLoaded()
                true
            } else {
                false
            }
            val callbacks = ArrayList(libraryCacheLoadCallbacks)
            libraryCacheLoadCallbacks.clear()
            for (callback in callbacks) callback(applied)
        }
    }, "y1-library-cache").start()
}

private fun MainActivity.applyLibraryCache(mlm: MediaLibraryManager, cache: MediaLibraryManager.LibraryCache) {
    mlm.applyLibraryCache(cache)
    synchronized(MainActivity.customLibrary) {
        MainActivity.customLibrary.clear()
        MainActivity.customLibrary.addAll(mlm.musicLibrary)
    }
    synchronized(MainActivity.audiobookLibrary) {
        MainActivity.audiobookLibrary.clear()
        MainActivity.audiobookLibrary.addAll(mlm.audiobookLibrary)
        MainActivity.audiobookLibraryVersion++
    }
    synchronized(MainActivity.trackNumberMap) {
        MainActivity.trackNumberMap.clear()
        MainActivity.trackNumberMap.putAll(mlm.trackNumberMap)
    }
    rebuildUniqueAlbumListInternal(libraryChanged = true)
    scanVideosInternal()
    refreshNowPlayingPreview()
}

internal fun MainActivity.startMediaLibraryScanInternal() {
    if (isCustomScanning) return
    isCustomScanning = true
    mediaLibraryScanCount++
    showLoadingPopup(t("Getting ready to scan...\nOne moment."))
    val mlm = MediaLibraryManager.getInstance()
    mlm.startMediaLibraryScan(this, blacklist, object : MediaLibraryManager.ScanProgressListener {
        override fun onProgress(scanned: Int, total: Int) {
            if (total > 0) {
                val progress = ((scanned.toFloat() / total) * 100).toInt()
                runOnUiThread {
                    val template = t("Scanning Media: %d%%\n(%d / %d)")
                    updateLoadingProgress(progress, String.format(java.util.Locale.US, template, progress, scanned, total))
                }
            }
        }
        override fun onComplete(musicCount: Int, booksCount: Int) {
            com.themoon.y1.migrations.MigrationManager.getInstance(this@startMediaLibraryScanInternal).clearPendingMediaRescan()
            runOnUiThread {
                MainActivity.customLibrary.clear()
                MainActivity.customLibrary.addAll(mlm.musicLibrary)
                MainActivity.audiobookLibrary.clear()
                MainActivity.audiobookLibrary.addAll(mlm.audiobookLibrary)
                MainActivity.audiobookLibraryVersion++
                // With the lock: the order of Shuffle Albums reads the map on its own thread (AudioPlayerManager.albumPlaces)
                synchronized(MainActivity.trackNumberMap) {
                    MainActivity.trackNumberMap.clear()
                    MainActivity.trackNumberMap.putAll(mlm.trackNumberMap)
                }
                rebuildUniqueAlbumListInternal(libraryChanged = true)
                scanVideosInternal()
                isCustomScanning = false
                dismissLoadingOverlay()
                refreshNowPlayingPreview()
                if (isBrowserControllerInitialized() && NavigationManager.getInstance().currentState is ScreenState.Browser) {
                    browserController.buildFileBrowserUI()
                }
                if (isRescanWanted) {
                    isRescanWanted = false
                    startMediaLibraryScanInternal()
                }
            }
        }
    })
}

internal fun MainActivity.rebuildUniqueAlbumListInternal(libraryChanged: Boolean = false) {
    if (libraryChanged) {
        // After each library load, scan and sync: find the compilation albums once, not at each browse.
        com.themoon.y1.models.Compilations.mark(MainActivity.customLibrary)
        // The library index of this library (Music lists, Cover Flow), made now on a background thread from a copy of
        // the songs. The Cover Flow list follows when it is ready; until then the list of the last library stays.
        val version = ++MainActivity.musicLibraryVersion
        com.themoon.y1.models.LibraryIndexCache.prepare(
            version, synchronized(MainActivity.customLibrary) { ArrayList(MainActivity.customLibrary) }, com.themoon.y1.models.AlbumKey.byArtist
        ) { index ->
            runOnUiThread {
                if (version != MainActivity.musicLibraryVersion) return@runOnUiThread
                fillCoverFlowList(index)
                // An open Cover Flow shows the cards of the last list: show the new list.
                if (isCoverFlowControllerInitialized() &&
                    com.themoon.y1.navigation.NavigationManager.getInstance().activeController === coverFlowController
                ) coverFlowController.onLibraryLoaded()
            }
        }
        return
    }
    fillCoverFlowList(libraryIndex())
}

/** The library index of the music library now (LibraryIndexCache): made here only when the background one is not ready. */
internal fun libraryIndex(): com.themoon.y1.models.LibraryIndex =
    com.themoon.y1.models.LibraryIndexCache.get(MainActivity.musicLibraryVersion, com.themoon.y1.models.AlbumKey.byArtist) {
        synchronized(MainActivity.customLibrary) { ArrayList(MainActivity.customLibrary) }
    }

/** One song per album of [index], without the singles and EPs that Settings → Cover Flow hides, in Cover Flow order. */
private fun MainActivity.fillCoverFlowList(index: com.themoon.y1.models.LibraryIndex) {
    val filter = com.themoon.y1.controllers.coverflow.CoverFlowAlbums.Filter.of(AppPrefs.get(this))
    val albums = ArrayList(com.themoon.y1.controllers.coverflow.CoverFlowAlbums.select(index.albums, filter))
    com.themoon.y1.controllers.coverflow.CoverFlowOrder.sort(albums)
    uniqueAlbumList.clear()
    uniqueAlbumList.addAll(albums)
    // The first Cover Flow entry after a load is then as fast as the next ones.
    if (isCoverFlowControllerInitialized()) coverFlowController.prepareSoon()
}

internal fun MainActivity.scanVideosInternal() {
    if (FeatureVisibility.isHidden(this, FeatureVisibility.VIDEOS)) return
    var anyMigrated = false
    for (root in StoragePaths.getAllRoots()) {
        val v1 = File(root, "Videos")
        val v2 = File(root, "Video")
        if (v1.exists() || v2.exists()) {
            if (com.themoon.y1.migrations.Migration003MigrateVideoDirectories.migrateVolume(root)) {
                anyMigrated = true
            }
        }
    }
    if (anyMigrated) {
        com.themoon.y1.migrations.Migration003MigrateVideoDirectories.updateSyncLedgerPaths()
    }

    videoFiles.clear()
    movieVideos.clear()
    tvSeriesList.clear()

    val videoExtensions = setOf("mp4", "mkv", "avi", "mov", "m4v", "webm", "3gp", "ts", "wmv")
    val tvRegex1 = Pattern.compile("(?i)(?:s|season\\s*)(\\d{1,2})\\s*(?:e|ep|episode\\s*)(\\d{1,3})")
    val tvRegex2 = Pattern.compile("(?i)(\\d{1,2})x(\\d{2,3})")
    val seasonDirRegex = Pattern.compile("(?i)(?:season|series|s)\\s*(\\d+)")
    val leadingNumRegex = Pattern.compile("^(\\d{1,3})\\s*[-._]?\\s*(.*)")

    fun findCoverForFile(file: File): File? {
        val parent = file.parentFile ?: return null
        val baseName = file.nameWithoutExtension
        val c1 = File(parent, "$baseName.jpg")
        if (c1.exists()) return c1
        val c2 = File(parent, "$baseName.png")
        if (c2.exists()) return c2
        val c3 = File(parent, "$baseName.jpeg")
        if (c3.exists()) return c3
        return null
    }

    fun findPosterForDir(dir: File): File? {
        val f1 = File(dir, "folder.jpg")
        if (f1.exists()) return f1
        val f2 = File(dir, "poster.jpg")
        if (f2.exists()) return f2
        val f3 = File(dir, "cover.jpg")
        if (f3.exists()) return f3
        val f4 = File(dir, "folder.png")
        if (f4.exists()) return f4
        val f5 = File(dir, "poster.png")
        if (f5.exists()) return f5
        return null
    }

    fun collectVideoFiles(dir: File, result: MutableList<File>) {
        if (!dir.exists() || !dir.isDirectory) return
        val children = dir.listFiles() ?: return
        for (f in children) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                collectVideoFiles(f, result)
            } else if (f.isFile) {
                val ext = f.extension.lowercase(Locale.US)
                if (videoExtensions.contains(ext)) {
                    result.add(f)
                }
            }
        }
    }

    // 1. Scan Movies
    val foundMovies = ArrayList<VideoItem>()
    for (moviesDir in StoragePaths.getMoviesDirs()) {
        val files = ArrayList<File>()
        collectVideoFiles(moviesDir, files)
        for (f in files) {
            val title = f.nameWithoutExtension
            val cover = findCoverForFile(f) ?: f.parentFile?.let { findPosterForDir(it) }
            foundMovies.add(VideoItem(file = f, title = title, isTvEpisode = false, coverFile = cover))
            videoFiles.add(f)
        }
    }
    foundMovies.sortBy { it.title.lowercase(Locale.US) }
    movieVideos.addAll(foundMovies)

    // 2. Scan TV Shows
    val seriesMap = LinkedHashMap<String, MutableMap<Int, MutableList<VideoItem>>>()
    val seriesPosterMap = HashMap<String, File?>()

    for (tvDir in StoragePaths.getTvShowsDirs()) {
        val files = ArrayList<File>()
        collectVideoFiles(tvDir, files)
        for (f in files) {
            videoFiles.add(f)
            val parent = f.parentFile
            val grandparent = parent?.parentFile

            var seriesName = "Unknown Series"
            var seriesDir: File? = null

            val pName = parent?.name ?: ""
            val gpName = grandparent?.name ?: ""
            val isParentSeason = seasonDirRegex.matcher(pName).find()

            if (gpName.equals("Jellyfin", ignoreCase = true)) {
                if (isParentSeason) {
                    seriesName = grandparent?.parentFile?.name ?: pName
                    seriesDir = grandparent?.parentFile
                } else {
                    seriesName = pName
                    seriesDir = parent
                }
            } else if (pName.equals("Jellyfin", ignoreCase = true)) {
                seriesName = f.nameWithoutExtension
                seriesDir = parent
            } else if (isParentSeason) {
                seriesName = gpName
                seriesDir = grandparent
            } else if (parent != null && !parent.absolutePath.equals(tvDir.absolutePath, ignoreCase = true)) {
                seriesName = pName
                seriesDir = parent
            } else {
                seriesName = "TV Shows"
                seriesDir = tvDir
            }

            if (seriesDir != null && !seriesPosterMap.containsKey(seriesName)) {
                seriesPosterMap[seriesName] = findPosterForDir(seriesDir)
            }

            var seasonNum = 1
            var epNum = 0
            var cleanTitle = f.nameWithoutExtension

            val m1 = tvRegex1.matcher(f.name)
            val m2 = tvRegex2.matcher(f.name)
            if (m1.find()) {
                seasonNum = m1.group(1)?.toIntOrNull() ?: 1
                epNum = m1.group(2)?.toIntOrNull() ?: 0
                val after = f.nameWithoutExtension.substring(m1.end()).trim()
                cleanTitle = after.removePrefix("-").removePrefix(".").removePrefix("_").trim().ifEmpty { f.nameWithoutExtension }
            } else if (m2.find()) {
                seasonNum = m2.group(1)?.toIntOrNull() ?: 1
                epNum = m2.group(2)?.toIntOrNull() ?: 0
                val after = f.nameWithoutExtension.substring(m2.end()).trim()
                cleanTitle = after.removePrefix("-").removePrefix(".").removePrefix("_").trim().ifEmpty { f.nameWithoutExtension }
            } else {
                val sm = seasonDirRegex.matcher(pName)
                if (sm.find()) {
                    seasonNum = sm.group(1)?.toIntOrNull() ?: 1
                }
                val lm = leadingNumRegex.matcher(cleanTitle)
                if (lm.find()) {
                    epNum = lm.group(1)?.toIntOrNull() ?: 0
                    val rest = lm.group(2)?.trim() ?: ""
                    if (rest.isNotEmpty()) cleanTitle = rest
                }
            }

            val epCover = findCoverForFile(f)
            val item = VideoItem(
                file = f,
                title = cleanTitle,
                isTvEpisode = true,
                seriesName = seriesName,
                seasonNumber = seasonNum,
                episodeNumber = epNum,
                coverFile = epCover
            )

            val seasons = seriesMap.getOrPut(seriesName) { LinkedHashMap() }
            val epList = seasons.getOrPut(seasonNum) { ArrayList() }
            epList.add(item)
        }
    }

    val builtSeriesList = ArrayList<TvSeries>()
    for ((sName, seasons) in seriesMap) {
        val builtSeasons = ArrayList<TvSeason>()
        for ((sNum, episodes) in seasons.toSortedMap()) {
            episodes.sortWith { e1, e2 ->
                val ep1 = e1.episodeNumber ?: 0
                val ep2 = e2.episodeNumber ?: 0
                if (ep1 != ep2 && ep1 > 0 && ep2 > 0) ep1.compareTo(ep2)
                else e1.title.compareTo(e2.title, ignoreCase = true)
            }
            val seasonTitle = Texts.format({ t(it) }, "Season %d", sNum)
            builtSeasons.add(TvSeason(seriesName = sName, seasonNumber = sNum, seasonTitle = seasonTitle, episodes = episodes))
        }
        builtSeriesList.add(TvSeries(name = sName, seasons = builtSeasons, posterFile = seriesPosterMap[sName]))
    }
    builtSeriesList.sortBy { it.name.lowercase(Locale.US) }
    tvSeriesList.addAll(builtSeriesList)

    if (isVideosControllerInitialized()) {
        runOnUiThread {
            videoBrowserController.clearThumbCache()
            // The rebuild sets the status-bar title and width, so only do it while Videos shows.
            // Videos rebuilds its list in onEnter.
            if (NavigationManager.getInstance().currentState is ScreenState.Videos) {
                videoBrowserController.buildCurrentModeUI()
            }
        }
    }
}
