package com.themoon.y1.controllers.sync

import android.app.Activity
import android.view.ViewGroup
import com.themoon.y1.R
import com.themoon.y1.controllers.ScreenController
import com.themoon.y1.controllers.settings.ActionScreens
import com.themoon.y1.core.extensions.onOff
import com.themoon.y1.lists.ListScreen
import com.themoon.y1.lists.ListSpec
import com.themoon.y1.lists.RowLook
import com.themoon.y1.lists.RowSpec
import com.themoon.y1.managers.LastFmScrobbler
import com.themoon.y1.managers.Plurals
import com.themoon.y1.navigation.KeyboardTarget
import com.themoon.y1.navigation.NavigationManager
import com.themoon.y1.navigation.ScreenState
import com.themoon.y1.sync.subsonic.ServerAutoSync
import com.themoon.y1.sync.subsonic.ServerScrobbler
import com.themoon.y1.sync.subsonic.ServerSyncGate
import com.themoon.y1.sync.subsonic.SubsonicSyncProvider
import com.themoon.y1.sync.subsonic.subsonicErrorText
import com.themoon.y1.sync.webdav.findCertNotTrusted
import com.themoon.y1.views.Notice
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Settings → Library → Subsonic Sync: the server, the sign-in and Test Connection. */
class SubsonicUiController(
    private val activity: Activity,
    override val rootView: ViewGroup,
    clickFeedback: () -> Unit,
    private val onOpenKeyboard: (target: KeyboardTarget) -> Unit,
    private val onRequestWifi: () -> Unit,
    private val isNetworkConnected: () -> Boolean,
    private val localize: (String) -> String
) : ScreenController {

    private val screen = ListScreen(rootView.findViewById(R.id.container_settings_items), null, clickFeedback)

    override val listScreen: ListScreen get() = screen

    private val provider: SubsonicSyncProvider get() = SubsonicSyncProvider.getInstance(activity)

    /** The fingerprint that waits for Trust Certificate, and the Server URL that it was read from. */
    private var pendingFingerprint: String? = null
    private var pendingFor = ""

    override fun onEnter(state: ScreenState) {
        provider.importConfigIfPresent()?.let { Notice.error(activity, it) }
        screen.show(spec())
    }

    override fun onExit() {
        screen.clear()
    }

    override fun onThemeChanged() {
        screen.show(spec())
    }

    private fun refresh() {
        if (NavigationManager.getInstance().currentState == ScreenState.Subsonic) screen.update(spec())
    }

    private fun header(title: String) = RowSpec(title, RowLook.HEADER, key = "\u0000header $title")

    private fun value(label: String, value: String, onClick: () -> Unit) =
        RowSpec(label, RowLook.VALUE, value = value, onClick = onClick)

    private fun spec(): ListSpec {
        val p = provider
        val notSet = localize("Not Configured")
        fun secret(isSet: Boolean) = if (isSet) "••••••••" else notSet
        val rows = ArrayList<RowSpec>()
        rows += header(localize("Server"))
        rows += value(localize("Server URL"), p.url.ifEmpty { notSet }) { onOpenKeyboard(KeyboardTarget.SubsonicUrl) }
        rows += value(localize("Auth Mode"), localize(if (p.usesApiKey) "API Key" else "Password")) {
            p.usesApiKey = !p.usesApiKey
            refresh()
        }
        if (p.usesApiKey) {
            rows += value(localize("API Key"), secret(p.apiKey.isNotEmpty())) { onOpenKeyboard(KeyboardTarget.SubsonicApiKey) }
        } else {
            rows += value(localize("Username"), p.user.ifEmpty { notSet }) { onOpenKeyboard(KeyboardTarget.SubsonicUser) }
            rows += value(localize("Password"), secret(p.hasToken)) {
                // The token is made for a user name, so that comes first
                onOpenKeyboard(if (p.user.isEmpty()) KeyboardTarget.SubsonicUser else KeyboardTarget.SubsonicPassword(p.user))
            }
        }
        rows += RowSpec(localize("Test Connection"), onClick = { testConnection() })
        if (p.server.isNotEmpty()) rows += RowSpec(localize("Connected") + ": " + p.server, RowLook.INFO, key = "\u0000server")
        pendingFingerprint?.takeIf { pendingFor == p.url }?.let { fp ->
            rows += header(localize("Certificate"))
            // 32 hex pairs: four lines of eight, so it fits the screen
            fp.split(":").chunked(8).forEachIndexed { i, part -> rows += RowSpec(part.joinToString(":"), RowLook.INFO, key = "\u0000fp $i") }
            rows += RowSpec(localize("Trust Certificate"), onClick = {
                p.pin = fp
                pendingFingerprint = null
                Notice.show(activity, localize("Certificate trusted"))
                refresh()
            })
        }
        rows += header(localize("Albums"))
        rows += value(localize("Complete Albums Only"), onOff(p.completeOnly, localize)) {
            p.completeOnly = !p.completeOnly
            refresh()
        }
        rows += header(localize("Playlists"))
        rows += value(localize("Automatic Sync"), hoursText(p.syncHours)) {
            val all = ServerSyncGate.HOURS
            p.syncHours = all[(all.indexOf(p.syncHours) + 1) % all.size]
            ServerAutoSync.evaluate(activity.applicationContext)
            refresh()
        }
        rows += value(localize("Remove Deleted"), onOff(p.removesGone, localize)) {
            p.removesGone = !p.removesGone
            refresh()
        }
        rows += RowSpec(
            localize("Last Synced") + ": " +
                if (p.lastSync > 0) SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(p.lastSync)) else localize("Never"),
            RowLook.INFO, key = "\u0000last"
        )
        rows += header(localize("Scrobbling"))
        rows += value(localize("Scrobble to Aurral"), onOff(p.scrobbles, localize)) {
            p.scrobbles = !p.scrobbles
            refresh()
        }
        if (p.scrobbles) {
            val waiting = ServerScrobbler.getInstance(activity).waiting()
            if (waiting > 0) rows += RowSpec(Plurals.format(localize, "%d Plays wait for a connection.", waiting), RowLook.INFO, key = "\u0000plays")
            if (LastFmScrobbler.getInstance(activity).isEnabled()) {
                rows += RowSpec(localize("Last.fm gets these plays too. If it is linked to ListenBrainz, they count twice there."), RowLook.INFO)
            }
        }
        rows += value(localize("Log Out / Reset"), "") {
            ActionScreens.open(ActionScreens.Spec(
                localize("Subsonic Sync"),
                listOfNotNull(p.url.takeIf { it.isNotEmpty() }),
                listOf(ActionScreens.Action(localize("Log Out / Reset")) {
                    p.reset()
                    pendingFingerprint = null
                    refresh()
                }),
                selectAction = false
            ))
        }
        return ListSpec(localize("Subsonic Sync"), rows)
    }

    private fun hoursText(hours: Int): String =
        if (hours == 0) localize("Off") else Plurals.format(localize, "Every %d Hours", hours)

    private fun testConnection() {
        val p = provider
        if (!p.isConfigured()) return Notice.show(activity, localize("Not Configured"))
        if (!isNetworkConnected()) return onRequestWifi()
        val key = ActionScreens.open(ActionScreens.Spec(localize("Test Connection"), listOf(localize("Connecting..."))))
        val url = p.url
        Thread {
            val result = try {
                Result.success(p.client().ping())
            } catch (e: Throwable) { // also an OutOfMemoryError of a very large answer: a message, not a crash
                Result.failure(e)
            }
            activity.runOnUiThread {
                ActionScreens.close(key)
                if (p.url != url) return@runOnUiThread // the URL changed meanwhile: this answer is of another server
                result.onSuccess {
                    p.server = it.label
                    pendingFingerprint = null
                    Notice.show(activity, localize("Connected") + ": " + it.label)
                }
                result.onFailure { e ->
                    p.server = ""
                    val cert = findCertNotTrusted(e)
                    if (cert != null) {
                        pendingFingerprint = cert.fingerprint
                        pendingFor = url
                        Notice.error(activity, localize("Check the certificate fingerprint, then Trust Certificate."))
                    } else {
                        Notice.error(activity, subsonicErrorText(e, localize))
                    }
                }
                refresh()
            }
        }.start()
    }
}
