package com.themoon.y1.controllers.sync

import android.app.Activity
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ListView
import com.themoon.y1.MainActivity
import com.themoon.y1.adapters.ServerListAdapter
import com.themoon.y1.controllers.ScreenController
import com.themoon.y1.controllers.settings.ActionScreens
import com.themoon.y1.lists.ListScreen
import com.themoon.y1.lists.ListSpec
import com.themoon.y1.lists.RowLook
import com.themoon.y1.lists.RowSpec
import com.themoon.y1.managers.AudioPlayerManager
import com.themoon.y1.managers.Plurals
import com.themoon.y1.navigation.ScreenState
import com.themoon.y1.navigation.ServerLevel
import com.themoon.y1.sync.subsonic.ServerListCache
import com.themoon.y1.sync.subsonic.ServerRow
import com.themoon.y1.sync.subsonic.ServerRows
import com.themoon.y1.sync.subsonic.ServerStreams
import com.themoon.y1.sync.subsonic.SubsonicCovers
import com.themoon.y1.sync.subsonic.SubsonicLibrary
import com.themoon.y1.sync.subsonic.SubsonicSyncProvider
import com.themoon.y1.sync.subsonic.subsonicErrorText
import com.themoon.y1.views.Notice

/**
 * Main menu → Aurral: the playlists, artists, albums and favorites of the Subsonic server. Each list is a back-stack
 * entry ([ServerLevel]). A song plays from the server, with the songs of its list as the queue. A list loads on a worker thread; the last lists are kept, so Back shows them at once.
 */
class ServerBrowserController(
    private val activity: Activity,
    override val rootView: ViewGroup,
    rows: LinearLayout,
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

    override fun onEnter(state: ScreenState) {
        val level = (state as? ScreenState.Server)?.level ?: ServerLevel.Root
        shown = level
        cache.use(provider.stamp())
        val menu = menuRows(level)
        val kept = cache.get(level)
        when {
            menu != null -> screen.show(ListSpec(titleOf(level), menu))
            kept != null -> showRows(level, kept)
            else -> load(level)
        }
    }

    override fun onExit() {
        request++
        shown = null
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
        ServerLevel.FavoriteSongs -> localize("Songs")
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
                listOf(ServerLevel.Playlists, ServerLevel.Artists, ServerLevel.Albums, ServerLevel.Newest, ServerLevel.Favorites)
                    .map(::menuRow) + settings
            } else {
                listOf(RowSpec(localize("Add your server in Settings."), RowLook.INFO), settings)
            }
        }
        ServerLevel.Favorites -> listOf(ServerLevel.FavoriteSongs, ServerLevel.FavoriteAlbums, ServerLevel.FavoriteArtists).map(::menuRow)
        else -> null
    }

    private fun load(level: ServerLevel) {
        screen.show(ListSpec(titleOf(level), listOf(RowSpec(localize("Loading..."), RowLook.INFO))))
        val mine = ++request
        val stamp = provider.stamp()
        val p = provider
        Thread({
            val result = try {
                val client = p.client()
                val library = SubsonicLibrary { method, params -> client.call(method, *params) }
                Result.success(ServerRows.load(level, library, { Plurals.format(localize, "%d Songs", it) }, localize("Flow")))
            } catch (e: Throwable) { // also an OutOfMemoryError of a very large library: a message, not a crash
                Result.failure(e)
            }
            activity.runOnUiThread {
                result.onSuccess { cache.put(stamp, level, it) }
                if (mine != request || shown != level) return@runOnUiThread
                result.onSuccess { showRows(level, it) }
                result.onFailure { showError(level, it) }
            }
        }, "y1-server-list").start()
    }

    private fun showRows(level: ServerLevel, rows: List<ServerRow>) {
        val adapter = ServerListAdapter(
            activity, rows, covers, clickFeedback,
            onOpen = { position, row -> if (row.opens != null) open(ScreenState.Server(row.opens)) else play(rows, position) },
            onHoldSong = { row -> showSongMenu(rows, row) }
        )
        screen.show(ListSpec(titleOf(level), adapter = adapter, empty = localize("No results found."), letters = ServerRows.isAToZ(level)))
    }

    /** Plays the songs of [rows], from the one at [position]. */
    private fun play(rows: List<ServerRow>, position: Int) {
        val songs = rows.mapNotNull { it.song }
        if (songs.size != rows.size) return // a list of songs has only songs
        // An audiobook that played before leaves this on: the queue would then be a book
        MainActivity.instance?.isAudiobookLibraryMode = false
        AudioPlayerManager.getInstance().playTrackList(songs.map(ServerStreams::fileOf), position)
        open(ScreenState.Player)
    }

    private fun showSongMenu(rows: List<ServerRow>, row: ServerRow) {
        val song = row.song ?: return
        MainActivity.instance?.isLongPressConsumed = true
        ActionScreens.open(ActionScreens.Spec(row.title, actions = listOf(
            ActionScreens.Action(localize("Shuffle Play")) { play(rows.shuffled(), 0) },
            ActionScreens.Action(localize("Add to Queue")) {
                // With nothing playing, the song just starts: no "Added" notice
                if (!AudioPlayerManager.getInstance().enqueue(listOf(ServerStreams.fileOf(song)))) {
                    Notice.show(activity, localize("Added to Queue"))
                }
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
