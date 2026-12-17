package com.themoon.y1.controllers.sync

import android.app.Activity
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ListView
import com.themoon.y1.MainActivity
import com.themoon.y1.adapters.Mark
import com.themoon.y1.adapters.ServerListAdapter
import com.themoon.y1.controllers.ScreenController
import com.themoon.y1.controllers.settings.ActionScreens
import com.themoon.y1.controllers.settings.confirmScreen
import com.themoon.y1.core.extensions.onOff
import com.themoon.y1.lists.ListScreen
import com.themoon.y1.lists.ListSpec
import com.themoon.y1.lists.RowLook
import com.themoon.y1.lists.RowSpec
import com.themoon.y1.managers.AudioPlayerManager
import com.themoon.y1.managers.Plurals
import com.themoon.y1.managers.Texts
import com.themoon.y1.managers.Unplayable
import com.themoon.y1.models.SortName
import com.themoon.y1.navigation.NavigationManager
import com.themoon.y1.navigation.ScreenState
import com.themoon.y1.navigation.ServerLevel
import com.themoon.y1.sync.subsonic.CompleteAlbums
import com.themoon.y1.sync.subsonic.DownloadList
import com.themoon.y1.sync.subsonic.DownloadStore
import com.themoon.y1.sync.subsonic.OfflineLibrary
import com.themoon.y1.sync.subsonic.ServerAlbum
import com.themoon.y1.sync.subsonic.ServerAlbumFlow
import com.themoon.y1.sync.subsonic.ServerDownloads
import com.themoon.y1.sync.subsonic.ServerLibrary
import com.themoon.y1.sync.subsonic.ServerListCache
import com.themoon.y1.sync.subsonic.ServerRow
import com.themoon.y1.sync.subsonic.ServerRows
import com.themoon.y1.sync.subsonic.ServerSong
import com.themoon.y1.sync.subsonic.ServerStreams
import com.themoon.y1.sync.subsonic.SubsonicCovers
import com.themoon.y1.sync.subsonic.SubsonicLibrary
import com.themoon.y1.sync.subsonic.SubsonicSyncProvider
import com.themoon.y1.sync.subsonic.subsonicErrorText
import com.themoon.y1.views.Notice
import java.io.File

/**
 * Main menu → Aurral: the playlists, artists, albums and favorites of the Subsonic server. Each list is a back-stack
 * entry ([ServerLevel]). A song plays from its file on the player, else from the server, with the songs of its list as the
 * queue. A hold on an album, a playlist or a song downloads or removes it. A list loads on a worker thread; the last lists
 * are kept, so Back shows them at once. Offline ([ServerDownloads.isOffline]), the lists have only the downloads.
 */
class ServerBrowserController(
    private val activity: Activity,
    override val rootView: ViewGroup,
    private val rows: LinearLayout,
    list: ListView,
    private val clickFeedback: () -> Unit,
    private val open: (ScreenState) -> Unit,
    private val localize: (String) -> String
) : ScreenController {

    private val screen = ListScreen(rows, list, clickFeedback)

    override val listScreen: ListScreen get() = screen

    private val provider: SubsonicSyncProvider get() = SubsonicSyncProvider.getInstance(activity)
    private val covers by lazy { SubsonicCovers(activity) }
    private val cache = ServerListCache { SystemClock.elapsedRealtime() }

    /** The list that shows, or null when another screen shows. */
    private var shown: ServerLevel? = null

    /** The number of the last load: an older one that ends late does not show. */
    private var request = 0

    /** The list of the server that shows, for its marks. */
    private var adapter: ServerListAdapter? = null

    /** The rows of the offline list that shows, or null for a list of the server or a menu. */
    private var offlineShown: List<ServerRow>? = null

    /** The albums that Cover Flow shows ([ScreenState.ServerCoverFlow]). */
    val coverFlow = ServerAlbumFlow()

    /** The [listStamp] and the time of the albums in [coverFlow]. */
    private var coverFlowOf = "" to 0L

    /** Changes with all that changes the lists. */
    private fun listStamp() = "${provider.stamp()} ${provider.completeOnly}"

    private val downloads: ServerDownloads get() = ServerDownloads.getInstance(activity)

    override fun onEnter(state: ScreenState) {
        val level = (state as? ScreenState.Server)?.level ?: ServerLevel.Root
        shown = level
        adapter = null
        offlineShown = null
        downloads.onChange = ::onDownloadsChanged
        cache.use(listStamp())
        val menu = menuRows(level)
        val kept = cache.get(level)
        when {
            menu != null -> screen.show(ListSpec(titleOf(level), menu))
            downloads.isOffline() -> showOffline(level)
            kept != null -> showRows(level, kept)
            else -> load(level)
        }
        // Downloads that a restart or a lost connection stopped go on
        if (level == ServerLevel.Root && provider.isConfigured() && !downloads.status.isRunning && downloads.store()?.hasWork() == true) downloads.start(byUser = false)
    }

    private fun showOffline(level: ServerLevel) {
        val store = downloads.store()
        val rows = if (store == null) emptyList() else offlineRows(store, level)
        offlineShown = rows
        showRows(level, rows)
    }

    private fun offlineRows(store: DownloadStore, level: ServerLevel) =
        ServerRows.load(level, OfflineLibrary(store), ::songCount, localize("Flow"))

    private fun songCount(n: Int): String = Plurals.format(localize, "%d Songs", n)

    private fun onDownloadsChanged(songs: Boolean) {
        val level = shown ?: return
        // New rows would lose the press of the center button that is going on: after it
        if (rows.findFocus()?.isPressed == true) {
            rows.postDelayed({ onDownloadsChanged(songs) }, 200)
            return
        }
        if (level == ServerLevel.Downloads || (level == ServerLevel.Root && songs)) menuRows(level)?.let { screen.update(ListSpec(titleOf(level), it)) }
        if (!songs) return
        val old = offlineShown
        if (old == null) adapter?.refreshMarks()
        else if (downloads.store()?.let { offlineRows(it, level) } != old) showOffline(level)
    }

    override fun onExit() {
        request++
        shown = null
        adapter = null
        offlineShown = null
        downloads.onChange = null
        screen.clear()
    }

    override fun onThemeChanged() {
        shown?.let { onEnter(ScreenState.Server(it)) }
    }

    private fun titleOf(level: ServerLevel): String = when (level) {
        ServerLevel.Root -> localize("Aurral")
        ServerLevel.Artists, ServerLevel.FavoriteArtists -> localize("Artists")
        ServerLevel.Albums, ServerLevel.FavoriteAlbums -> localize("Albums")
        ServerLevel.Newest -> localize("Recently Added")
        ServerLevel.Playlists -> localize("Playlists")
        ServerLevel.Favorites -> localize("Favorites")
        ServerLevel.FavoriteSongs, ServerLevel.Songs -> localize("Songs")
        ServerLevel.Downloads -> localize("Downloads")
        is ServerLevel.Artist -> level.name
        is ServerLevel.Album -> level.name
        is ServerLevel.Playlist -> level.name
    }

    private fun menuRow(level: ServerLevel) = RowSpec(titleOf(level), onClick = { open(ScreenState.Server(level)) })

    /** The fixed rows of a menu, or null for a list of the server. */
    private fun menuRows(level: ServerLevel): List<RowSpec>? = when (level) {
        ServerLevel.Root -> {
            val settings = RowSpec(localize("Settings"), onClick = { open(ScreenState.Subsonic) })
            if (provider.isConfigured()) {
                val offline = downloads.isOffline()
                val lists = if (offline) listOf(ServerLevel.Playlists, ServerLevel.Artists, ServerLevel.Albums, ServerLevel.Songs)
                else listOf(ServerLevel.Playlists, ServerLevel.Artists, ServerLevel.Albums, ServerLevel.Newest, ServerLevel.Favorites)
                val (here, all) = downloads.store()?.counts() ?: (0 to 0)
                lists.flatMap {
                    val row = menuRow(it)
                    if (it == ServerLevel.Albums) listOf(row, RowSpec(localize("Cover Flow"), onClick = { openCoverFlow() })) else listOf(row)
                } + listOf(
                    RowSpec(localize("Downloads"), RowLook.VALUE, value = if (here == all) "$here" else "$here/$all",
                        opens = true, onClick = { open(ScreenState.Server(ServerLevel.Downloads)) }),
                    RowSpec(localize("Offline Mode"), RowLook.VALUE, value = onOff(provider.offline, localize), onClick = { toggleOffline() }),
                    settings
                ) + listOfNotNull(RowSpec(localize("No connection: only downloads are shown."), RowLook.INFO).takeIf { offline && !provider.offline })
            } else {
                listOf(RowSpec(localize("Add your server in Settings."), RowLook.INFO), settings)
            }
        }
        ServerLevel.Downloads -> downloadRows()
        ServerLevel.Favorites -> listOf(ServerLevel.FavoriteSongs, ServerLevel.FavoriteAlbums, ServerLevel.FavoriteArtists).map(::menuRow)
        else -> null
    }

    /** The lists of the server, with only the complete albums when [completeOnly]. Worker thread. */
    private fun serverLibrary(completeOnly: Boolean): ServerLibrary {
        val client = provider.client()
        val library = SubsonicLibrary { method, params -> client.call(method, *params) }
        if (!completeOnly) return library
        val incomplete = client.incompleteAlbums()
        if (incomplete == null) {
            activity.runOnUiThread { Notice.error(activity, localize("Complete albums need the API key sign-in of Aurral.")) }
            return library
        }
        return CompleteAlbums(library, incomplete)
    }

    /** Aurral → Cover Flow: loads the albums, then opens it. Back while they load cancels. */
    private fun openCoverFlow() {
        if (downloads.isOffline()) {
            coverFlow.set(flowOrder(downloads.store()?.let { OfflineLibrary(it).albums() }.orEmpty()))
            coverFlowOf = "" to 0L
            return open(ScreenState.ServerCoverFlow)
        }
        val stamp = listStamp()
        val now = SystemClock.elapsedRealtime()
        if (coverFlowOf.first == stamp && now - coverFlowOf.second < ServerListCache.MAX_AGE_MS) return open(ScreenState.ServerCoverFlow)
        var isCancelled = false
        val key = ActionScreens.open(ActionScreens.Spec(localize("Cover Flow"), listOf(localize("Loading...")), onCancel = { isCancelled = true }))
        Thread({
            val result = try {
                Result.success(flowOrder(serverLibrary(provider.completeOnly).albums()))
            } catch (e: Throwable) { // also an OutOfMemoryError of a very large library
                Result.failure(e)
            }
            activity.runOnUiThread {
                if (isCancelled) return@runOnUiThread
                ActionScreens.close(key)
                result.onSuccess {
                    coverFlow.set(it)
                    coverFlowOf = stamp to SystemClock.elapsedRealtime()
                    open(ScreenState.ServerCoverFlow)
                }
                result.onFailure { Notice.error(activity, subsonicErrorText(it, localize)) }
            }
        }, "y1-server-flow").start()
    }

    /** The order of Cover Flow: by artist, then by album. */
    private fun flowOrder(albums: List<ServerAlbum>): List<ServerAlbum> {
        val names = SortName.order()
        return albums.sortedWith(compareBy(names) { a: ServerAlbum -> a.artist }.thenBy(names) { it.name })
    }

    private fun toggleOffline() {
        provider.offline = !provider.offline
        if (!provider.offline) downloads.start(byUser = false) // the queue waited
        screen.update(ListSpec(titleOf(ServerLevel.Root), menuRows(ServerLevel.Root)!!))
    }

    /** The state of the queue, then the downloaded playlists and albums. */
    private fun downloadRows(): List<RowSpec> {
        val store = downloads.store()
        val lists = store?.lists().orEmpty()
        if (store == null || lists.isEmpty()) {
            return listOf(RowSpec(localize("Hold the center button on an album, a playlist or a song to download it."), RowLook.INFO))
        }
        val rows = ArrayList<RowSpec>()
        val status = downloads.status
        val (here, all) = store.counts()
        if (downloads.isSyncing) rows += RowSpec(localize("Syncing..."), RowLook.INFO, key = "\u0000syncing")
        else rows += RowSpec(localize("Sync Now"), key = "\u0000sync", onClick = { syncNow() })
        if (status.isRunning) {
            rows += RowSpec("$here/$all • ${status.title}", RowLook.INFO, key = "\u0000now", progress = status.percent.takeIf { it >= 0 })
            rows += RowSpec(localize("Stop Downloads"), key = "\u0000queue", onClick = { downloads.stop() })
        } else {
            status.error?.let { rows += RowSpec(subsonicErrorText(it, localize), RowLook.INFO, key = "\u0000error") }
            store.failedCount().takeIf { it > 0 }?.let {
                rows += RowSpec(Plurals.format(localize, "%d Songs could not be downloaded.", it), RowLook.INFO, key = "\u0000failed")
            }
            if (here < all) rows += RowSpec(localize("Continue Downloads"), key = "\u0000queue", onClick = {
                when {
                    provider.offline -> Notice.show(activity, localize("Turn off Offline Mode first."))
                    !downloads.isOnline() -> Notice.show(activity, localize("Server unreachable"))
                    else -> downloads.start(byUser = true)
                }
            })
        }
        downloads.freeBytes()?.let {
            rows += RowSpec(Texts.format(localize, "%s Free", JellyfinLabels.formatSize(it)), RowLook.INFO, key = "\u0000free")
        }
        for (list in lists.sortedBy { it.kind }) {
            val name = if (list.kind == DownloadList.Kind.SONGS) localize("Songs") else list.name
            rows += RowSpec(name, RowLook.VALUE, value = "${store.countOf(list.songs)}/${list.songs.size}" + if (list.auto) " • " + localize("Auto") else "", key = list.key, onClick = { confirmRemove(name, list.key) })
        }
        rows += RowSpec(localize("Remove All Downloads"), key = "\u0000all", onClick = {
            ActionScreens.open(confirmScreen(
                localize("Remove All Downloads"), localize("The songs are deleted from this player, not from the server."),
                localize("Remove"), selectAction = false
            ) { removeDownloads { it.removeAll() } })
        })
        return rows
    }

    private fun syncNow() {
        if (downloads.isOffline()) return Notice.show(activity, localize(if (provider.offline) "Turn off Offline Mode first." else "Server unreachable"))
        downloads.sync(byUser = true) { e ->
            if (e != null) Notice.error(activity, subsonicErrorText(e, localize)) else Notice.show(activity, localize("Sync Complete"))
        }
    }

    private fun confirmRemove(name: String, key: String) {
        ActionScreens.open(confirmScreen(
            name, localize("The songs are deleted from this player, not from the server."), localize("Remove Download"), selectAction = false
        ) { removeDownloads { it.remove(key) } })
    }

    private fun removeDownloads(work: (DownloadStore) -> Unit) = downloads.change(work) { e ->
        if (e != null) Notice.error(activity, subsonicErrorText(e, localize))
    }

    /** Puts something in the download queue; [work] can ask the server. */
    private fun download(work: (DownloadStore) -> Unit) {
        if (downloads.isOffline()) return Notice.show(activity, localize(if (provider.offline) "Turn off Offline Mode first." else "Server unreachable"))
        provider.downloadsPaused = false
        downloads.change(work) { e ->
            if (e != null) Notice.error(activity, subsonicErrorText(e, localize)) else Notice.show(activity, localize("Added to Downloads"))
        }
    }

    private fun load(level: ServerLevel) {
        screen.show(ListSpec(titleOf(level), listOf(RowSpec(localize("Loading..."), RowLook.INFO))))
        val mine = ++request
        val stamp = listStamp()
        Thread({
            val result = try {
                val onlyAlbums = level == ServerLevel.Albums || level == ServerLevel.Newest
                Result.success(ServerRows.load(level, serverLibrary(onlyAlbums && provider.completeOnly), ::songCount, localize("Flow")))
            } catch (e: Throwable) { // also an OutOfMemoryError of a very large library: a message, not a crash
                Result.failure(e)
            }
            activity.runOnUiThread {
                result.onSuccess { cache.put(stamp, level, it) }
                if (mine != request || shown != level) return@runOnUiThread
                // The connection went while the list loaded: the downloads
                if (result.isFailure && downloads.isOffline()) return@runOnUiThread showOffline(level)
                result.onSuccess { showRows(level, it) }
                result.onFailure { showError(level, it) }
            }
        }, "y1-server-list").start()
    }

    private fun showRows(level: ServerLevel, rows: List<ServerRow>) {
        val offline = downloads.isOffline()
        val store = downloads.store()
        val adapter = ServerListAdapter(
            activity, rows, covers, clickFeedback,
            onOpen = { position, row -> if (row.opens != null) open(ScreenState.Server(row.opens)) else play(rows, position) },
            mark = { row -> if (store == null) Mark(false) else markOf(store, row) },
            onHold = { row -> showRowMenu(rows, row) }
        )
        this.adapter = adapter
        val empty = localize(if (offline) "Nothing is downloaded here." else "No results found.")
        screen.show(ListSpec(titleOf(level), adapter = adapter, empty = empty, letters = ServerRows.isAToZ(level)))
    }

    private fun markOf(store: DownloadStore, row: ServerRow): Mark {
        if (row.song != null) return Mark(store.has(row.song.id))
        val songs = listKey(row)?.let { store.list(it.key) }?.songs ?: return Mark(false)
        val here = store.countOf(songs)
        return if (here == songs.size) Mark(true) else Mark(false, "$here/${songs.size}")
    }

    /** The album or the playlist of [row], with no songs yet, or null. */
    private fun listKey(row: ServerRow): DownloadList? = when (val level = row.opens) {
        is ServerLevel.Album -> DownloadList(DownloadList.Kind.ALBUM, level.id, level.name, row.cover.orEmpty(), emptyList())
        is ServerLevel.Playlist -> DownloadList(DownloadList.Kind.PLAYLIST, level.id, level.name, row.cover.orEmpty(), emptyList())
        else -> null
    }

    /** Plays the songs of [rows], from the one at [position]. */
    private fun play(rows: List<ServerRow>, position: Int) {
        val store = downloads.store()
        val offline = downloads.isOffline()
        // The file on the player, else the stream of the server
        fun fileOf(row: ServerRow): File? =
            row.song?.let { s -> store?.fileOf(s.id) ?: if (offline) null else ServerStreams.fileOf(s) }

        // The queue leaves out the songs that the player cannot play, but not the one that the user chose
        fun inQueue(row: ServerRow): File? = fileOf(row)?.takeIf { row.song?.let(Unplayable::isMarked) != true }
        val chosen = fileOf(rows[position]) ?: return Notice.error(activity, localize("This song is not on the player."))
        val before = rows.take(position).mapNotNull(::inQueue)
        val after = rows.drop(position + 1).mapNotNull(::inQueue)
        // An audiobook that played before leaves this on: the queue would then be a book
        MainActivity.instance?.isAudiobookLibraryMode = false
        AudioPlayerManager.getInstance().playTrackList(before + chosen + after, before.size)
        open(ScreenState.Player)
    }

    /** The hold on an album, a playlist or a song. False for an artist. */
    private fun showRowMenu(rows: List<ServerRow>, row: ServerRow): Boolean {
        val list = listKey(row)
        if (row.song == null && list == null) return false
        MainActivity.instance?.isLongPressConsumed = true
        if (row.song != null) showSongMenu(rows, row, row.song) else if (list != null) showListMenu(list)
        return true
    }

    private fun showListMenu(list: DownloadList) {
        val there = downloads.store()?.list(list.key)
        val isThere = there != null
        val actions = ArrayList<ActionScreens.Action>()
        actions += ActionScreens.Action(localize(if (isThere) "Update Download" else "Download")) {
            downloadList(list, auto = false)
        }
        if (list.kind == DownloadList.Kind.PLAYLIST) {
            if (there?.auto == true) {
                actions += ActionScreens.Action(localize("Stop Automatic Sync")) {
                    downloads.change({ it.setAuto(list.key, false) }) { e -> if (e != null) Notice.error(activity, subsonicErrorText(e, localize)) }
                }
            } else {
                actions += ActionScreens.Action(localize("Sync Automatically")) { downloadList(list, auto = true) }
            }
        }
        // Only for the lists that it changes
        if (!downloads.isOffline() && (shown == ServerLevel.Albums || shown == ServerLevel.Newest)) {
            actions += ActionScreens.Action(localize(if (provider.completeOnly) "Show All Albums" else "Show Complete Albums Only")) {
                provider.completeOnly = !provider.completeOnly
                val level = NavigationManager.getInstance().currentState as? ScreenState.Server
                if (level != null) onEnter(level)
            }
        }
        if (isThere) actions += ActionScreens.Action(localize("Remove Download")) { confirmRemove(list.name, list.key) }
        ActionScreens.open(ActionScreens.Spec(list.name, actions = actions))
    }

    private fun downloadList(list: DownloadList, auto: Boolean) = download { store ->
        val client = provider.client()
        val library = SubsonicLibrary { method, params -> client.call(method, *params) }
        val songs = if (list.kind == DownloadList.Kind.ALBUM) library.albumSongs(list.id) else library.playlistSongs(list.id)
        store.put(list.kind, list.id, list.name, list.coverArt, songs, System.currentTimeMillis(), auto)
        downloads.keepListCover(store, list.coverArt)
    }

    private fun showSongMenu(rows: List<ServerRow>, row: ServerRow, song: ServerSong) {
        val store = downloads.store()
        ActionScreens.open(ActionScreens.Spec(row.title, actions = listOfNotNull(
            ActionScreens.Action(localize("Shuffle Play")) { play(rows.shuffled(), 0) },
            ActionScreens.Action(localize("Add to Queue")) {
                // With nothing playing, the song just starts: no "Added" notice
                if (!AudioPlayerManager.getInstance().enqueue(listOf(store?.fileOf(song.id) ?: ServerStreams.fileOf(song)))) {
                    Notice.show(activity, localize("Added to Queue"))
                }
            },
            when {
                store?.isSingle(song.id) == true -> ActionScreens.Action(localize("Remove Download")) { removeDownloads { it.removeSong(song.id) } }
                // A song of a downloaded album or playlist goes with that one
                store?.has(song.id) == true -> null
                else -> ActionScreens.Action(localize("Download")) { download { it.putSong(song, System.currentTimeMillis()) } }
            }
        )))
    }

    private fun showError(level: ServerLevel, e: Throwable) {
        screen.show(ListSpec(titleOf(level), listOf(
            RowSpec(subsonicErrorText(e, localize), RowLook.INFO),
            RowSpec(localize("Try Again"), onClick = { load(level) })
        )))
    }
}
