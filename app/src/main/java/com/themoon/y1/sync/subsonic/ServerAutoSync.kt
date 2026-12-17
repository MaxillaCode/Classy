package com.themoon.y1.sync.subsonic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper

/** When the automatic sync runs. No Android code. */
object ServerSyncGate {
    const val HOUR_MS = 60 * 60 * 1000L

    /** After a try that failed. */
    const val RETRY_MS = 10 * 60 * 1000L
    const val MIN_BATTERY = 20

    /** The choices of Settings, in hours; 0 = off. */
    val HOURS = intArrayOf(0, 1, 6, 12, 24)

    /** The wait in ms until the next sync, 0 = now. A time after [now] (the clock was set back) does not count. */
    fun waitMs(hours: Int, now: Long, lastSync: Long, lastTry: Long): Long {
        fun left(since: Long, length: Long) = if (since > now) 0L else (since + length - now).coerceAtLeast(0)
        return maxOf(left(lastSync, hours * HOUR_MS), left(lastTry, RETRY_MS))
    }
}

/**
 * Syncs the downloaded lists by itself: when Wi-Fi comes, at the start of the player, and each time the interval of the
 * settings ends on Wi-Fi. It also goes on with downloads that waited for the connection. Registered in the running
 * process, as [com.themoon.y1.sync.webdav.WebDavAutoSyncReceiver] (see there).
 */
class ServerAutoSync : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) = evaluate(context.applicationContext)

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private var app: Context? = null
        private val recheck = Runnable { app?.let(::evaluate) }

        /** The first broadcast (it is sticky) comes at once: the check at the start of the player. */
        fun register(app: Context) {
            app.registerReceiver(ServerAutoSync(), IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION))
        }

        fun evaluate(app: Context) {
            this.app = app
            main.removeCallbacks(recheck)
            val provider = SubsonicSyncProvider.getInstance(app)
            if (!provider.isConfigured() || provider.offline) return
            val net = (app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.activeNetworkInfo
            if (net == null || !net.isConnected || net.type != ConnectivityManager.TYPE_WIFI) return
            ServerScrobbler.getInstance(app).flush()
            val downloads = ServerDownloads.getInstance(app)
            val hours = provider.syncHours
            val now = System.currentTimeMillis()
            val wait = ServerSyncGate.waitMs(hours, now, provider.lastSync, provider.lastTry)
            if (hours > 0 && wait == 0L && hasPower(app)) {
                provider.lastTry = now
                downloads.sync(byUser = false)
            } else {
                downloads.resume()
            }
            // shortcut: this timer stands still while the player sleeps deeply; the next Wi-Fi connection checks again
            if (hours > 0) main.postDelayed(recheck, wait.coerceAtLeast(ServerSyncGate.RETRY_MS))
        }

        private fun hasPower(app: Context): Boolean {
            val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return true
            if (battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) return true
            val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            return battery.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) * 100 / scale >= ServerSyncGate.MIN_BATTERY
        }
    }
}
