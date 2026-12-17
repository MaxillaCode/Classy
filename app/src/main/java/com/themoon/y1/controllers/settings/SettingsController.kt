package com.themoon.y1.controllers.settings

import com.themoon.y1.lists.ListScreen
import android.app.Activity
import android.content.Context
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.themoon.y1.ClockSettings
import com.themoon.y1.Prefs
import com.themoon.y1.battery.BatteryUsageView
import com.themoon.y1.MainActivity
import com.themoon.y1.controllers.player.LyricsScript
import com.themoon.y1.R
import com.themoon.y1.changeTheme
import com.themoon.y1.FeatureVisibility
import com.themoon.y1.ThemeManager
import com.themoon.y1.controllers.ScreenController
import com.themoon.y1.controllers.coverflow.CoverFlowAlbums
import com.themoon.y1.controllers.menu.MainMenuItems
import com.themoon.y1.controllers.menu.MenuItem
import com.themoon.y1.controllers.menu.MenuItems
import com.themoon.y1.controllers.menu.MusicMenuItems
import com.themoon.y1.managers.AudioEffectManager
import com.themoon.y1.managers.AudioPlayerManager
import com.themoon.y1.managers.AutoThemeManager
import com.themoon.y1.managers.ClickVolume
import com.themoon.y1.managers.PowerBacklightManager
import com.themoon.y1.managers.VolumeSteps
import com.themoon.y1.managers.LanguageManager
import com.themoon.y1.managers.LanguageNames
import com.themoon.y1.managers.LastFmScrobbler
import com.themoon.y1.managers.PowerMenu
import com.themoon.y1.managers.SleepTimer
import com.themoon.y1.managers.SleepTimerMath
import com.themoon.y1.managers.WirelessAdbManager
import com.themoon.y1.managers.RadioSwitch
import com.themoon.y1.managers.UpdateChannel
import com.themoon.y1.managers.UsbDrive
import com.themoon.y1.managers.ShuffleMode
import com.themoon.y1.lists.Focus
import com.themoon.y1.lists.ListSpec
import com.themoon.y1.lists.Pane
import com.themoon.y1.lists.RowLook
import com.themoon.y1.lists.RowSpec
import com.themoon.y1.models.AlbumKey
import com.themoon.y1.navigation.LetterJump
import com.themoon.y1.navigation.NavigationManager
import com.themoon.y1.navigation.PadWheel
import com.themoon.y1.navigation.ScreenState
import com.themoon.y1.navigation.SettingsSubMode
import com.themoon.y1.sync.jellyfin.JellyfinSyncProvider
import com.themoon.y1.sync.subsonic.SubsonicSyncProvider
import com.themoon.y1.sync.webdav.WebDavSyncProvider
import com.themoon.y1.views.ListEdges
import com.themoon.y1.views.ListItemViewFactory
import com.themoon.y1.views.Notice
import com.themoon.y1.views.ToggleStyle
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import com.themoon.y1.views.ClassyTextView

/**
 * The Settings screens: the top level (one row for each group), the group pages, and the screens that the rows open
 * (value lists, Date & Time, Main Menu Items...). Each list is a back-stack entry (ScreenState.Settings(page)).
 * The rows are one spec ([groups], A11): a setting is one line, and its group is where the line is.
 */
class SettingsController(
    private val activity: Activity,
    override val rootView: ViewGroup,
    private val eqPresetNames: List<String>,
    private val clickFeedback: () -> Unit,
    private val onNavigateBack: () -> Unit,
    private val onNavigateToScreen: (Int) -> Unit,
    private val onOpenEqualizer: () -> Unit,
    private val onOpenJellyfin: () -> Unit,
    private val onOpenWebDav: () -> Unit,
    private val onOpenSubsonic: () -> Unit,
    private val onOpenUpdateCheck: () -> Unit,
    private val onClearCacheConfirmed: () -> Unit,
    private val resetBacklightTimer: () -> Unit,
    private val applySoundSetting: () -> Unit,
    private val applyAlbumTiltSetting: () -> Unit,
    private val setShuffle: (Int) -> Unit,
    private val setRepeatMode: (Int) -> Unit,
    private val localize: (String) -> String,
    /** Puts the art into the cover pane of the top level (each time it shows). */
    onShowPane: () -> Unit
) : ScreenController {

    private val containerSettingsItems: LinearLayout = rootView.findViewById(R.id.container_settings_items)
    private val prefs = activity.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
    private val mainActivity: MainActivity? get() = activity as? MainActivity
    override val listScreen: ListScreen get() = screen

    private val screen = ListScreen(containerSettingsItems, clickFeedback = clickFeedback)

    /** The cover pane at the right of the top level, as in the main menu and Music. The group pages are full width. */
    private val pane = Pane(
        activity, rootView.findViewById(R.id.layout_settings_list_pane), rootView.findViewById(R.id.frame_settings_cover),
        rootView.findViewById(R.id.iv_settings_cover), onShowPane
    )

    private val rows = SettingRows(prefs, localize) { refresh() }

    // The two kinds of the Wheel Mode row (in the groups below)
    private val wheelModes by lazy {
        val labels = PadWheel.modeLabels()
        rows.cycle("Wheel Mode", Prefs.WHEEL_MODE, labels, { if (it in labels.indices) it else PadWheel.DEFAULT_MODE })
    }
    private val wheelFirmware = rows.action("Wheel Mode", value = { localize("Classic") }, opens = false) {
        Notice.show(activity, localize("For Smooth and Quick, install the new firmware with Innioasis Updater CE (innioasis.app)."))
    }

    private var isUiActive = false
    /** The open action screen (Power, or a screen in place of a dialog: ActionScreen.kt), or null. Back goes to the screen before it. */
    private var actionPage: SettingsSubMode? = null
    private val isActionScreen: Boolean get() = actionPage != null

    // The values of the Date & Time rows (Year...Minute): read from the clock when Date & Time opens and after a change
    var dtYear: Int = 2026
    var dtMonth: Int = 1
    var dtDay: Int = 1
    var dtHour: Int = 0
    var dtMinute: Int = 0

    companion object {
        /** The page of Settings → Battery. */
        const val BATTERY_USAGE = "BatteryUsage"

        /** The values of each Date & Time row's screen (Settings → Date & Time → Year...). */
        val DATE_TIME_RANGES = mapOf("Year" to 2020..2035, "Month" to 1..12, "Day" to 1..31, "Hour" to 0..23, "Minute" to 0..59)

        /** Backlight Timer is the one screen timer: it also sets Android's SCREEN_OFF_TIMEOUT (see BacklightTimer). */
        val BACKLIGHT_TIMER_LABELS = com.themoon.y1.managers.BacklightTimer.LABELS
        val VIBE_STRENGTH_NAMES = com.themoon.y1.managers.ButtonVibration.LABELS
        val SPEED_LABELS = arrayOf("1.0x", "1.2x", "1.5x", "2.0x")
        val SPEED_VALUES = floatArrayOf(1.0f, 1.2f, 1.5f, 2.0f)

        // Common IANA zones covering the main UTC offsets, short enough to scroll with the wheel
        val TIME_ZONE_IDS = arrayOf(
            "Pacific/Honolulu", "America/Anchorage", "America/Los_Angeles", "America/Denver",
            "America/Chicago", "America/Mexico_City", "America/New_York", "America/Bogota",
            "America/Halifax", "America/St_Johns", "America/Sao_Paulo", "America/Argentina/Buenos_Aires",
            "Atlantic/South_Georgia", "Atlantic/Azores", "GMT", "Europe/London", "Europe/Lisbon",
            "Europe/Paris", "Europe/Berlin", "Europe/Madrid", "Europe/Rome", "Europe/Warsaw",
            "Africa/Lagos", "Europe/Athens", "Europe/Helsinki", "Africa/Cairo", "Africa/Johannesburg",
            "Europe/Moscow", "Europe/Istanbul", "Asia/Riyadh", "Asia/Tehran", "Asia/Dubai",
            "Asia/Karachi", "Asia/Kolkata", "Asia/Kathmandu", "Asia/Dhaka", "Asia/Bangkok",
            "Asia/Jakarta", "Asia/Shanghai", "Asia/Hong_Kong", "Asia/Singapore", "Australia/Perth",
            "Asia/Tokyo", "Asia/Seoul", "Australia/Adelaide", "Australia/Brisbane", "Australia/Sydney",
            "Pacific/Auckland"
        )

        fun timeZoneCityName(zoneId: String): String = zoneId.substringAfterLast('/').replace('_', ' ')

        // e.g. "UTC+01:00 London" (offset at the given time, so it includes summer time)
        fun timeZoneLabel(zoneId: String, nowMs: Long): String {
            val offsetMin = TimeZone.getTimeZone(zoneId).getOffset(nowMs) / 60000
            val sign = if (offsetMin < 0) "-" else "+"
            val absMin = Math.abs(offsetMin)
            return String.format(
                Locale.US, "UTC%s%02d:%02d %s",
                sign, absMin / 60, absMin % 60, timeZoneCityName(zoneId)
            )
        }
    }

    /**
     * The Settings groups and their rows, in the order of the top level. One line for each setting: its label (the
     * shown English text), its pref or value, and its effect.
     */
    private val groups: List<SettingsGroup> by lazy { with(rows) { listOf(
        SettingsGroup("Playback", listOf(
            cycle("Shuffle", { ShuffleMode.get(prefs) }, setShuffle, ShuffleMode.LABELS),
            cycle("Repeat", { Prefs.REPEAT_MODE.get(prefs).let { if (it in 0..2) it else 0 } }, setRepeatMode, arrayOf("Off", "One", "All")),
            // Previous after a few seconds of a song goes back to its start (PreviousButton)
            toggle("Previous Restarts Song", Prefs.PREVIOUS_RESTARTS),
            action("EQ", { eqName() }, opens = true) { onOpenEqualizer() },
            // Not on the EQ list: Bass Boost there was easy to mix up with the Bass Booster preset
            action("Sound Effects", { localize(if (soundEffectsOn()) "On" else "Off") }, opens = true) { openPage("SoundEffects") },
            toggle("Sound Check", Prefs.SOUND_CHECK) { AudioEffectManager.getInstance().applySoundCheck() },
            // Left and right mixed on both channels, for one earbud
            toggle("Mono Audio", Prefs.MONO_AUDIO) { AudioEffectManager.getInstance().applyAudioEffects() },
            action("Volume Limit", { volumeLimitText() }, opens = true) { openPage("VolumeLimit") },
            cycle("Playback Speed", { speedIndex() }, { setSpeed(it) }, SPEED_LABELS),
            // The same timer and list as Power → Sleep Timer, for each player (the Y1 has no Power button)
            action("Sleep Timer", { sleepTimerValue() }, opens = true) { showSleepTimerList() },
            // The end of the sleep timer: pause and screen off, or power off
            cycle("After Sleep Timer", Prefs.SLEEP_TIMER_END, arrayOf("Pause", "Power Off")),
        )),
        // What Now Playing shows (the cover tilt is only on Now Playing: the group gives the place)
        SettingsGroup("Now Playing", listOf(
            toggle("Spectrum", { mainActivity?.isVisualizerShowing == true }, { mainActivity?.toggleVisualizer() }),
            toggle("Total Time", Prefs.TOTAL_TIME),
            // Original (native script), Romanized (pinyin, romaji) or both lines, for songs with a .romanised.lrc file
            cycle("Lyrics Script", Prefs.LYRICS_SCRIPT, Array(3) { LyricsScript.label(it) }, LyricsScript::normalize),
            // The screen stays on while the lyrics show on Now Playing and music plays (LyricsKeepScreenOn)
            toggle("Lyrics Keep Screen On", Prefs.LYRICS_KEEP_SCREEN_ON),
            toggle("Cover Tilt", Prefs.ALBUM_TILT) { applyAlbumTiltSetting() },
        )),
        // The photo slideshow: the same rows as Photos → Slideshow Settings
        SettingsGroup("Photos", com.themoon.y1.controllers.photos.PhotoSettings.rows(rows)),
        // The ebook reader: the same rows as Reader Settings in a book
        SettingsGroup("Books", com.themoon.y1.controllers.books.ReaderSettings.rows(rows, prefs)),
        SettingsGroup("Status Bar", listOf(
            toggle("Clock", Prefs.TIME_IN_TITLE) { mainActivity?.onClockSettingsChanged() },
            toggle("Battery Icon", Prefs.SHOW_BATTERY) { mainActivity?.let { StatusBarSettings.applyBattery(it) } },
            // Grey, and the wheel skips it, while the battery icon is hidden
            toggle("Battery Percentage", Prefs.BATTERY_PERCENTAGE, enabled = { Prefs.SHOW_BATTERY.get(prefs) }) {
                mainActivity?.batteryIconView?.setShowPercentage(it)
            },
        )),
        // The screen and the look of the lists
        SettingsGroup("Display", listOf(
            action("Brightness", { brightnessText() }, opens = true) { onNavigateToScreen(MainActivity.STATE_BRIGHTNESS) },
            cycle("Backlight", Prefs.BACKLIGHT_TIMER, BACKLIGHT_TIMER_LABELS) {
                PowerBacklightManager.getInstance(activity).backlightTimerIndex = it
                resetBacklightTimer()
            },
            action("Theme", { AutoThemeManager.settingsRowValue(prefs, localize) }, opens = true) { openPage("Theme") },
            toggle("Toggle Style", { ToggleStyle.isSwitch(activity) }, { ToggleStyle.setSwitch(activity, it) }, { ToggleStyle.label(it, localize) }),
            toggle("List Edges", { ListEdges.isFade(activity) }, { ListEdges.setFade(activity, it) }, { localize(if (it) "Fade" else "Cut") }),
            // Slow pan and zoom of the art in the split screens (main menu, Music, Audiobooks, Videos), as on the iPod
            toggle("Menu Cover Motion", Prefs.MENU_COVER_MOTION),
            toggle("Fill Video Screen", Prefs.VIDEO_FILL),
        )),
        SettingsGroup("Menus", listOf(
            action("Main Menu Items") { openPage("MainMenuItems") },
            action("Music Menu Items") { openPage("MusicMenuItems") },
            toggle("Group Albums", Prefs.GROUP_ALBUMS_BY_ARTIST, { localize(if (it) "Title + Artist" else "Title") }) {
                applyAlbumGrouping()
            },
            // Which albums Cover Flow shows: without the singles and EPs (issue #140). Albums and Artists keep them
            action("Cover Flow", { localize(CoverFlowAlbums.summary(CoverFlowAlbums.Filter.of(prefs))) }, opens = true) {
                openPage("CoverFlow")
            },
            // The Series Cover Flow item in the Audiobooks menu
            toggle("Series Cover Flow", Prefs.AUDIOBOOK_SERIES_COVER_FLOW),
        )),
        SettingsGroup("Click Wheel", listOf(
            // The wheel from its touch pads (PadWheel): Classic = its step keys, Smooth and Quick = more rows a turn. A Y1
            // without the wheel kit of the Classy ROM (only the app updated) shows Classic, and a push tells how to get it.
            SettingRow("Wheel Mode", visible = { PadWheel.isSupported() || PadWheel.needsFirmware() }) {
                if (PadWheel.needsFirmware()) wheelFirmware.make() else wheelModes.make()
            },
            // Grey in Wheel Mode Fine: its lists stop at their ends
            toggle("Wheel Loop Scroll", Prefs.LOOP_SCROLL, enabled = { !PadWheel.isFine(prefs) }),
            // A wheel step glides the highlight and the rows (ListGlide)
            toggle("List Glide", Prefs.LIST_GLIDE),
            // The iPod letter jump: a fast wheel turn in an A–Z list or Cover Flow goes letter by letter (LetterJump)
            toggle("Letter Jump", Prefs.LETTER_JUMP),
            // How fast the turn must be (High: a slower turn starts it). Grey, and the wheel skips it, while Letter Jump is off
            cycle("Letter Jump Speed", Prefs.LETTER_JUMP_SENSITIVITY, LetterJump.Sensitivity.LABELS,
                { LetterJump.Sensitivity.of(it).ordinal }, enabled = { Prefs.LETTER_JUMP.get(prefs) }),
        )),
        // The rows that change the click sound or vibration give the click after the change: it plays the new value
        SettingsGroup("Buttons", listOf(
            toggle("Button Sound", Prefs.BUTTON_SOUND, feedbackAfter = true) { applySoundSetting() },
            // Grey, and the wheel skips it, while Button Sound is off
            cycle("Click Volume", Prefs.CLICK_VOLUME, ClickVolume.LABELS, ClickVolume::validLevel,
                enabled = { Prefs.BUTTON_SOUND.get(prefs) }, feedbackAfter = true),
            toggle("Button Vibration", Prefs.VIBRATE, feedbackAfter = true) {
                // Always off, as in MainActivity: else Android also vibrates on each key press
                try {
                    Settings.System.putInt(activity.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 0)
                } catch (_: Exception) {}
            },
            // Grey, and the wheel skips it, while Button Vibration is off
            cycle("Vibration Strength", Prefs.VIBRATE_STRENGTH, VIBE_STRENGTH_NAMES, { if (it in VIBE_STRENGTH_NAMES.indices) it else 1 },
                enabled = { Prefs.VIBRATE.get(prefs) }, feedbackAfter = true),
            toggle("Screen-Off Control", Prefs.SCREEN_OFF_CONTROL),
            toggle("Double-Click to Favorite", Prefs.DOUBLE_CLICK_FAVORITE),
            toggle("Hold Back for Now Playing", Prefs.BACK_HOLD_NOW_PLAYING),
        )),
        // Hold Play/Pause, and the speech model that it needs (VoiceSettings)
        SettingsGroup("Voice", listOf(
            // On: the model loads now (about 8 s), or the question to download it; Off: its memory is free again
            toggle("Voice Search", { Prefs.VOICE_SEARCH.get(prefs) }, { on -> mainActivity?.let { VoiceSettings.setVoiceSearch(it, on) } }),
            action("Speech Model", { VoiceSettings.modelValue(activity, localize) }, opens = true) {
                mainActivity?.let { VoiceSettings.openModel(it) }
            },
        )),
        SettingsGroup("Connectivity", listOf(
            // On, Off or Wait..., as on the Power screen (onRadioStateChanged shows a change)
            action("Bluetooth", { RadioSwitch.valueText(RadioSwitch.bluetoothState(), localize) }, opens = true) {
                onNavigateToScreen(MainActivity.STATE_BLUETOOTH)
            },
            action("Wi-Fi", { RadioSwitch.valueText(RadioSwitch.wifiState(activity), localize) }, opens = true) {
                onNavigateToScreen(MainActivity.STATE_WIFI)
            },
            action("Web Server") { onNavigateToScreen(MainActivity.STATE_WEBSERVER) },
            // What a cable plug to a computer does with the microSD card: the question, a USB drive at once, or nothing
            cycle("Auto USB Drive", Prefs.USB_DRIVE, UsbDrive.LABELS, UsbDrive::normalize),
            // Only while a computer is connected (without a card, the share gives the notice No microSD card.)
            action("Use as USB Drive", visible = { mainActivity?.usbStorageManager?.isComputerConnected == true }) {
                mainActivity?.startUsbStorage()
            },
        )),
        // Battery level, charging, screen on and screen off playing of the last 24 hours or 10 days (BatteryUsageView):
        // on the top level, as Settings → Battery of iOS and macOS (macOS: after the connections)
        SettingsGroup("Battery", listOf(
            action("Battery") { openPage(BATTERY_USAGE) },
        ), direct = true),
        SettingsGroup("Library", listOf(
            action("Jellyfin Sync", { JellyfinSyncProvider.getInstance(activity).getStatusSummary() }, opens = true) { onOpenJellyfin() },
            action("WebDAV Sync", { WebDavSyncProvider.getInstance(activity).getStatusSummary() }, opens = true) { onOpenWebDav() },
            action("Subsonic Sync", { localize(SubsonicSyncProvider.getInstance(activity).statusSummary()) }, opens = true) { onOpenSubsonic() },
            toggle("No Playlist Duplicates", Prefs.PLAYLIST_NO_DUPLICATES),
            // The account first, then the switch that uses it
            action("Last.fm Account", { lastFmAccountText() }, opens = true) { openLastFmAccount() },
            toggle("Scrobble to Last.fm", { scrobbler().isEnabled() }, { scrobbler().setEnabled(it) }),
            // It deletes data: last
            action("Clear Album Art & Info") {
                ActionScreens.open(confirmScreen(
                    localize("Clear Album Art & Info"),
                    localize("Delete every downloaded cover and the saved song details (title and artist)?"),
                    localize("Clear")
                ) { onClearCacheConfirmed() })
            },
        )),
        SettingsGroup("Date & Time", listOf(
            action("Date & Time") {
                readClock()
                openPage("DateTime")
            },
        ), direct = true),
        SettingsGroup("General", listOf(
            action("Language", { LanguageNames.of(LanguageManager.getInstance(activity).currentLangFileName) }, opens = true) { openPage("Language") },
            // It acts at once (no arrow)
            action("Export Settings", opens = false) { SettingsBackupUi.exportSettings(activity, localize) },
            action("Import Settings") { SettingsBackupUi.confirmImport(activity, localize) },
            action("Reset Settings") {
                ActionScreens.open(confirmScreen(
                    localize("Reset All Settings"),
                    localize("Reset all settings to their default values? This won't delete any music or playlists."),
                    localize("Reset")
                ) { resetAllAppSettings() })
            },
            // They ask first: a push in a list can be a mistake. The Power screen is only for a long press of the Power button.
            action("Restart", opens = false) { confirmPower(PowerMenu.Action.RESTART, "Restart the player?") },
            action("Power Off", opens = false) { confirmPower(PowerMenu.Action.POWER_OFF, "Power off the player?") },
        )),
        // The player and the app, as About on Android: 7 quick pushes on Software Version turn on Developer
        SettingsGroup("About", listOf(
            SettingRow("Software Version") {
                RowSpec(localize("Software Version"), RowLook.VALUE, value = versionName().removePrefix("v"), onClick = { versionPushed() })
            },
            // Which releases Check for Updates offers: a push goes Stable ↔ Beta (Beta asks first)
            action("Update Channel", { localize(UpdateChannel.label(updateChannel())) }, opens = false) { cycleUpdateChannel() },
            action("Check for Updates") { onOpenUpdateCheck() },
            // The library counts, the storage and the player (StorageController)
            action("Library & Storage") { onNavigateToScreen(MainActivity.STATE_STORAGE) },
            action("Legal") { openPage("Legal") },
        )),
        // Developer options: shown after 7 pushes on About → Software Version (as Build number on Android)
        SettingsGroup("Developer", listOf(
            // On top, as on Android: Off hides the group again
            toggle("Developer Options", Prefs.DEVELOPER_OPTIONS),
            // adb over Wi-Fi (root): Off, or the address for adb connect; a restart goes back to USB adb
            action("Wireless ADB", { wirelessAdbValue() }, opens = false) { toggleWirelessAdb() },
            // The wheel's touch pads as a ring, with the mask and the position (WheelTestView)
            action("Wheel Test", visible = { PadWheel.isSupported() }) { openPage("WheelTest") },
        ), visible = { Prefs.DEVELOPER_OPTIONS.get(prefs) }),
    ) } }

    /** The list that shows, as its route key: the top level, a group, or the screen of a row (a back-stack entry). */
    private var page: SettingsSubMode = SettingsSubMode.Root

    /** Builds the list of [state]: when it opens going down, and when Back comes back to it (NavigationManager). */
    override fun onEnter(state: ScreenState) {
        page = (state as? ScreenState.Settings)?.subMode ?: SettingsSubMode.Root
        isUiActive = true
        actionPage = null
        when (val shown = page) {
            is SettingsSubMode.Power -> buildPowerUI()
            is SettingsSubMode.Action -> buildActionUI(shown, ActionScreens.spec(shown.key))
            else -> screen.show(pageSpec(shown))
        }
    }

    /** The list of a route key. A key that this build has no list for (an old group) shows the top level. */
    private fun pageSpec(shown: SettingsSubMode): ListSpec {
        if (shown is SettingsSubMode.Group) {
            val group = groups.firstOrNull { it.title == shown.title && it.rows.isNotEmpty() }
            if (group != null) return ListSpec(localize(group.title), group.rows.filter { it.visible() }.map { it.make() })
        }
        if (shown is SettingsSubMode.Page) {
            when (shown.id) {
                "Language" -> return languageList()
                "Theme" -> return themeList()
                "DateTime" -> {
                    val range = DATE_TIME_RANGES[shown.arg]
                    return if (range == null) dateTimeSpec() else dateTimeValueList(shown.arg, range)
                }
                "TimeZone" -> return timeZoneList()
                "VolumeLimit" -> return volumeLimitList()
                "Legal" -> return legalSpec()
                "WheelTest" -> return ListSpec(localize("Wheel Test"),
                    listOf(RowSpec("wheel", RowLook.CUSTOM, view = com.themoon.y1.views.WheelTestView(activity))))
                "MainMenuItems" -> return mainMenuItemsSpec()
                "MusicMenuItems" -> return musicMenuItemsSpec()
                "CoverFlow" -> return ListSpec(localize("Cover Flow"), coverFlowRows.filter { it.visible() }.map { it.make() })
                "SoundEffects" -> return ListSpec(localize("Sound Effects"), soundEffectRows.map { it.make() })
                BATTERY_USAGE -> return batteryUsageSpec()
            }
        }
        return topLevelSpec()
    }

    /**
     * The top level: one menu row for each group that has rows in this build (a direct group: the row that opens its
     * screen), with the cover pane, as the main menu.
     */
    private fun topLevelSpec(): ListSpec = ListSpec(localize("Settings"), groups.filter { it.rows.isNotEmpty() && it.visible() }.map { group ->
        if (group.direct) group.rows.first().make().let { RowSpec(it.label, onClick = it.onClick) }
        else RowSpec(localize(group.title), onClick = {
            mainActivity?.changeScreen(ScreenState.Settings(SettingsSubMode.Group(group.title)))
        })
    }, pane = pane)

    /** A value changed: the list that shows is made again, and the selected row stays. */
    private fun refresh() {
        if (!isUiActive || isActionScreen) return
        screen.update(pageSpec(page))
    }

    /** Opens the screen of a row. When it is the list under this one (a value was chosen), Back goes to it. */
    private fun openPage(id: String, arg: String = "") {
        val state = ScreenState.Settings(SettingsSubMode.Page(id, arg))
        val nav = NavigationManager.getInstance()
        if (nav.previousState() == state) nav.popBackStack() else mainActivity?.changeScreen(state)
    }

    override fun onExit() {
        // A picked-up row of Main Menu Items or Music Menu Items goes down, and the order is saved
        screen.drop()
        // The Settings layout is also the screen of Equalizer, FM Radio and Jellyfin: full width for them
        pane.hide()
        isUiActive = false
        actionPage = null
        containerSettingsItems.isFocusable = false
    }

    override fun onRefreshUI() {
        val shownAction = actionPage
        when {
            // The same action screen again (new info rows): buildActionUI keeps the selected row; onEnter would not
            shownAction is SettingsSubMode.Action -> buildActionUI(shownAction, ActionScreens.spec(shownAction.key))
            shownAction != null -> buildPowerUI()
            page is SettingsSubMode.Root || page is SettingsSubMode.Group -> refresh()
        }
    }

    /** All lists are made again from their route key; the theme change then selects the same row (applyThemeLive). */
    override fun onThemeChanged() {
        onEnter(ScreenState.Settings(page))
    }

    /** Back: the list of the top back-stack entry (NavigationManager builds it again and selects its row). */
    override fun onBackPressed(): Boolean {
        if (isActionScreen) {
            ActionScreens.cancel((actionPage as? SettingsSubMode.Action)?.let { ActionScreens.spec(it.key) }) { onNavigateBack() }
            return true
        }
        if (screen.drop()) return true
        onNavigateBack()
        return true
    }

    override fun onWheel(delta: Int, event: KeyEvent): Boolean {
        if (page == SettingsSubMode.Page(BATTERY_USAGE)) {
            // The wheel changes the range: down = Last 10 Days, up = Last 24 Hours
            if (batteryUsageView?.step(delta) == true) clickFeedback()
            return true
        }
        return screen.wheel(delta, event.eventTime)
    }

    // --- Values and effects of the rows ---

    private fun eqName(): String {
        val profile = Prefs.EQ_PROFILE.get(prefs)
        if (!profile.startsWith("preset_")) return profile.replace("custom_", "")
        val index = profile.replace("preset_", "").toIntOrNull() ?: 0
        return localize(eqPresetNames.getOrNull(index) ?: eqPresetNames[0])
    }

    /** Off, or the limit step and the highest step, for example "24 / 30". */
    private fun volumeLimitText(): String =
        Prefs.VOLUME_LIMIT.get(prefs).let { if (it < 0) localize("Off") else "$it / ${VolumeSteps.STEPS}" }

    /** The screen brightness in percent, as the Brightness screen shows it. */
    private fun brightnessText(): String =
        "${BrightnessController.percent(Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 255))}%"

    private fun speedIndex(): Int = SPEED_VALUES.indexOfLast { it == AudioPlayerManager.getInstance().getCurrentSpeed() }.coerceAtLeast(0)

    private fun setSpeed(index: Int) {
        AudioPlayerManager.getInstance().setPlaybackSpeed(SPEED_VALUES[index])
    }

    private fun scrobbler() = LastFmScrobbler.getInstance(activity)

    private fun lastFmAccountText(): String =
        if (scrobbler().isLoggedIn()) "@" + scrobbler().getUsername() else localize("Not Logged In")

    private fun openLastFmAccount() {
        val scrobbler = scrobbler()
        if (!scrobbler.isLoggedIn()) {
            onNavigateToScreen(MainActivity.STATE_WIFI_KEYBOARD)
            return
        }
        ActionScreens.open(confirmScreen(
            localize("Last.fm Account"),
            localize("Log out of ") + "@" + scrobbler.getUsername() + "?",
            localize("Log Out")
        ) {
            scrobbler.logout()
            refresh()
        })
    }

    private fun versionName(): String = try {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "1.0"
    } catch (_: Exception) {
        "1.0"
    }

    /**
     * The Power screen: Wi-Fi, Bluetooth, Brightness, Sleep Timer, Restart and Power Off. A switch or action row does its action at
     * once; Back closes the screen. A switch shows "Wait..." while its radio starts or stops, as in the Wi-Fi and
     * Bluetooth screens.
     */
    private fun buildPowerUI() {
        val radios = listOf(
            ActionScreens.Action(localize("Wi-Fi"), closes = false, value = RadioSwitch.valueText(RadioSwitch.wifiState(activity), localize)) {
                val on = RadioSwitch.wifiState(activity)
                radioRequested(if (on == null) RadioSwitch.Request.BUSY else RadioSwitch.setWifi(activity, !on))
            },
            ActionScreens.Action(localize("Bluetooth"), closes = false, value = RadioSwitch.valueText(RadioSwitch.bluetoothState(), localize)) {
                val on = RadioSwitch.bluetoothState()
                // enable() comes later: when it is refused, the switch shows what the radio is
                radioRequested(if (on == null) RadioSwitch.Request.BUSY else RadioSwitch.setBluetooth({ activity.runOnUiThread(it) }, !on) {
                    onRadioStateChanged()
                    Notice.error(activity, localize("Failed"))
                })
            }
        )
        val brightness = ActionScreens.Action(localize("Brightness"), opensList = true) {
            onNavigateToScreen(MainActivity.STATE_BRIGHTNESS)
        }
        val sleep = ActionScreens.Action(localize("Sleep Timer"), opensList = true, key = "sleep_timer", value = sleepTimerValue()) {
            showSleepTimerList()
        }
        val spec = ActionScreens.Spec(localize("Power"), actions = radios + brightness + sleep + PowerMenu.Action.values().map { action ->
            ActionScreens.Action(localize(action.label)) {
                PowerMenu.run(activity, action) {
                    Notice.error(
                        activity,
                        localize("Android does not let the app turn the player off.")
                    )
                }
            }
        })
        buildActionUI(SettingsSubMode.Power, spec)
    }

    /** The value of the Sleep Timer rows (Power screen, Settings → Playback): the time left, or Off. */
    private fun sleepTimerValue(): String =
        if (SleepTimer.isActive()) SleepTimerText.duration(SleepTimer.minutesLeft(), localize) else localize("Off")

    /** The key of the Sleep Timer list (ActionScreens), -1 = never opened. */
    private var sleepListKey = -1

    /**
     * The Sleep Timer list (Power → Sleep Timer, Settings → Playback → Sleep Timer): the last custom time (when it is not a preset), the presets, Custom…
     * (the wheel screen) and, while a timer runs, Stop Sleep Timer with the time left. Not an info row on top: with
     * List Edges = Fade the list keeps the selected first row clear of the fade and scrolls an info row out of view. A time row starts the timer and goes
     * back to the screen that opened the list; Custom… opens the wheel screen over this list (Back comes back here).
     */
    private fun sleepListSpec(): ActionScreens.Spec {
        val running = SleepTimer.isActive()
        val rows = ArrayList<ActionScreens.Action>()
        for (minutes in SleepTimerMath.listMinutes(Prefs.SLEEP_TIMER_CUSTOM.get(prefs))) {
            rows += ActionScreens.Action(SleepTimerText.duration(minutes, localize), key = "minutes$minutes") {
                SleepTimerText.start(activity, minutes, localize)
            }
        }
        rows += ActionScreens.Action(localize("Custom…"), opensList = true, key = "custom") {
            onNavigateToScreen(MainActivity.STATE_SLEEP_TIMER)
        }
        if (running) {
            val left = SleepTimerText.duration(SleepTimer.minutesLeft(), localize)
            rows += ActionScreens.Action(localize("Stop Sleep Timer"), value = left, key = "stop") {
                SleepTimer.cancel()
                Notice.show(activity, localize("Sleep timer cancelled"))
            }
        }
        return ActionScreens.Spec(localize("Sleep Timer"), actions = rows)
    }

    private fun showSleepTimerList() {
        sleepListKey = ActionScreens.open(sleepListSpec())
    }

    /** The custom screen started the timer and went back to this list: the list closes too, the screen under it shows. */
    fun closeSleepTimerList() {
        if (sleepListKey >= 0) ActionScreens.close(sleepListKey)
        sleepListKey = -1
    }

    /** The sleep timer started, ticked, stopped or ended (MainActivity): the Power screen, Playback and the open list show it. */
    fun onSleepTimerChanged() {
        if (actionPage == SettingsSubMode.Power) buildPowerUI()
        else if (page == SettingsSubMode.Group("Playback")) refresh()
        if (sleepListKey >= 0 && ActionScreens.spec(sleepListKey) != null) ActionScreens.replace(sleepListKey, sleepListSpec())
    }

    /**
     * A radio starts, stops or fails to (MainActivity: the Wi-Fi and Bluetooth state broadcasts): an open Power screen
     * or Connectivity page shows it.
     */
    fun onRadioStateChanged() {
        if (actionPage == SettingsSubMode.Power) buildPowerUI()
        else if (page == SettingsSubMode.Group("Connectivity")) refresh()
    }

    private fun radioRequested(request: RadioSwitch.Request) {
        if (RadioSwitch.tell(activity, request, localize)) onRadioStateChanged()
    }

    /**
     * An action screen (ActionScreen.kt): the title in the status bar, grey info rows, one row for each action.
     * A row closes the screen (Back), then does its action. A screen whose content is gone (an old entry) closes.
     */
    private fun buildActionUI(page: SettingsSubMode, spec: ActionScreens.Spec?) {
        // The same screen again (new info rows of a progress screen, a theme change): the selected row stays
        val again = actionPage == page
        actionPage = page
        if (spec == null) {
            screen.clear()
            containerSettingsItems.post { if (actionPage == page) onNavigateBack() }
            return
        }
        val list = ActionScreens.list(spec) { onNavigateBack() }
        if (again) screen.update(list) else screen.show(list)
    }

    // --- The screens that the rows open ---

    private fun languageList(): ListSpec {
        val langMgr = LanguageManager.getInstance(activity)
        langMgr.loadAvailableLanguages()
        val files = LanguageNames.rows(langMgr.builtInLanguages() + langMgr.availableLangFiles.map { it.name })
        return rows.valueList(localize("Language"), files.map { name ->
            SettingValue(LanguageNames.of(name), LanguageNames.isCurrent(name, langMgr.currentLangFileName)) {
                Prefs.LANGUAGE.set(prefs, name)
                langMgr.applyLanguage(name, reload = true)
                activity.recreate()
            }
        }, focus = Focus.FIRST)
    }

    /** Auto, then the themes. A theme applies live: the list is made again in the new theme, with the same row. */
    private fun themeList(): ListSpec {
        val auto = AutoThemeManager.isEnabled(prefs)
        val current = ThemeManager.getCurrentTheme()
        val values = listOf(SettingValue(localize("Auto"), auto) { mainActivity?.let { AutoThemeManager.select(it) } }) +
            ThemeManager.themes.map { theme ->
                SettingValue(localize(theme.name), theme === current && !auto) {
                    AutoThemeManager.turnOff(activity, prefs)
                    mainActivity?.changeTheme(theme.name)
                }
            }
        return rows.valueList(localize("Theme"), values)
    }

    /** Volume Limit: the loudest volume step (1..30, see VolumeSteps), or Off. */
    private fun volumeLimitList(): ListSpec {
        val limit = Prefs.VOLUME_LIMIT.get(prefs)
        val values = listOf(-1) + (1..VolumeSteps.STEPS)
        return rows.valueList(localize("Volume Limit"), values.map { level ->
            SettingValue(if (level < 0) localize("Off") else level.toString(), level == limit) {
                mainActivity?.setVolumeLimit(level)
                onNavigateBack()
            }
        }, view = ::centredRow)
    }

    private fun centredRow(text: String): View = ListItemViewFactory.createListButtonSimple(activity, text).apply { gravity = Gravity.CENTER }

    private fun readClock() {
        val c = Calendar.getInstance()
        dtYear = c.get(Calendar.YEAR)
        dtMonth = c.get(Calendar.MONTH) + 1
        dtDay = c.get(Calendar.DAY_OF_MONTH)
        dtHour = c.get(Calendar.HOUR_OF_DAY)
        dtMinute = c.get(Calendar.MINUTE)
    }

    private fun dateTimeValue(type: String): Int = when (type) {
        "Year" -> dtYear
        "Month" -> dtMonth
        "Day" -> dtDay
        "Hour" -> dtHour
        else -> dtMinute
    }

    private fun twoDigits(value: Int): String = String.format(Locale.US, "%02d", value)

    /** The text of a Date & Time value. The hour follows Time Format (12 Hour: "1 PM"); the stored hour stays 0..23. */
    private fun dateTimeText(type: String, value: Int): String = when (type) {
        "Year" -> value.toString()
        "Hour" -> ClockSettings.hourLabel(value, Prefs.CLOCK_24_HOUR.get(prefs))
        else -> twoDigits(value)
    }

    /** Date & Time: Time Format, Time Zone, Year...Minute (a new value applies at once: no Apply row), Sync Time Now. */
    private fun dateTimeSpec(): ListSpec {
        val is24Hour = Prefs.CLOCK_24_HOUR.get(prefs)
        val list = ArrayList<RowSpec>()
        list += RowSpec(localize("Time Format"), RowLook.VALUE, value = localize(if (is24Hour) "24 Hour" else "12 Hour"), onClick = {
            Prefs.CLOCK_24_HOUR.toggle(prefs)
            mainActivity?.onClockSettingsChanged()
            refresh()
        })
        list += RowSpec(localize("Time Zone"), RowLook.VALUE, value = timeZoneCityName(TimeZone.getDefault().id), opens = true,
            onClick = { openPage("TimeZone") })
        for (type in listOf("Year", "Month", "Day", "Hour", "Minute")) {
            list += RowSpec(localize(type), RowLook.VALUE, value = dateTimeText(type, dateTimeValue(type)),
                opens = true, onClick = { openPage("DateTime", type) })
        }
        list += syncTimeRow()
        return ListSpec(localize("Date & Time"), list)
    }

    /** Year...Minute: the clock changes at once, the other values stay (DateTimeSync.withField); then Back to Date & Time. */
    private fun dateTimeValueList(type: String, range: IntRange): ListSpec {
        val current = dateTimeValue(type)
        return rows.valueList(localize(type), range.map { value ->
            SettingValue(dateTimeText(type, value), value == current) {
                when (type) {
                    "Year" -> dtYear = value
                    "Month" -> dtMonth = value
                    "Day" -> dtDay = value
                    "Hour" -> dtHour = value
                    "Minute" -> dtMinute = value
                }
                setClockField(type, value)
                onNavigateBack()
            }
        }, view = ::centredRow)
    }

    // Date & Time → Sync Time Now: the last result (shown as the row value for SYNC_RESULT_MS)
    private var syncResult: String? = null
    private var syncResultAt = 0L
    private var syncRunning = false
    private val SYNC_RESULT_MS = 120000L

    /** Date & Time → Sync Time Now: sets the clock from the internet now (DateTimeSync). Only with Wi-Fi, else grey. */
    private fun syncTimeRow(): RowSpec {
        val online = DateTimeSync.isWifiConnected(activity)
        val recent = syncResult?.takeIf { android.os.SystemClock.elapsedRealtime() - syncResultAt < SYNC_RESULT_MS }
        val value = when {
            !online -> localize("Requires Wi-Fi")
            syncRunning -> localize("Syncing…")
            else -> recent ?: ""
        }
        // While it runs, the row does nothing (no click)
        return RowSpec(localize("Sync Time Now"), RowLook.VALUE, value = value, enabled = online, onClick = if (syncRunning) null else ({
            syncRunning = true
            refresh()
            Thread {
                var error: String? = "No answer from the time server."
                for (host in DateTimeSync.servers(activity)) {
                    val time = DateTimeSync.query(host) ?: continue
                    error = DateTimeSync.setSystemTime(time.now(), manual = false)
                    break
                }
                activity.runOnUiThread { onSyncDone(error) }
            }.start()
        }))
    }

    private fun onSyncDone(error: String?) {
        syncRunning = false
        val is24Hour = Prefs.CLOCK_24_HOUR.get(prefs)
        val time = java.text.SimpleDateFormat(if (is24Hour) "HH:mm:ss" else "h:mm:ss a", Locale.US).format(java.util.Date())
        syncResult = if (error == null) localize("Set to") + " " + time else localize("Failed")
        syncResultAt = android.os.SystemClock.elapsedRealtime()
        val message = if (error == null) localize("Time set from the internet:") + " " + time else localize(error)
        Notice.show(activity, message)
        refreshDateTimeScreen()
    }

    /** A value from the Year...Minute list: the clock changes at once, the other values stay (DateTimeSync.withField). */
    private fun setClockField(field: String, value: Int) {
        val target = DateTimeSync.withField(System.currentTimeMillis(), TimeZone.getDefault(), field, value)
        Thread {
            val error = DateTimeSync.setSystemTime(target, manual = true)
            activity.runOnUiThread {
                if (error != null) Notice.error(activity, localize(error))
                refreshDateTimeScreen()
            }
        }.start()
    }

    /** Takes Year...Minute from the clock again, and shows them if the Date & Time list shows (the focus stays). */
    private fun refreshDateTimeScreen() {
        readClock()
        if (page == SettingsSubMode.Page("DateTime")) refresh()
    }

    // Time Zone list: su runs, so a second click waits
    private var timeZoneRunning = false

    /** Sets the zone through su on a background thread, then calls [onDone] on the main thread. */
    private fun applySystemTimeZone(zoneId: String, onDone: () -> Unit) {
        timeZoneRunning = true
        Thread {
            val ok = try {
                // AlarmManager.setTimeZone needs SET_TIME_ZONE (signature|system), so call it through su.
                // IAlarmManager.setTimeZone (3 on API 19, 5 on API 17): it saves persist.sys.timezone,
                // updates the kernel zone and broadcasts ACTION_TIMEZONE_CHANGED to refresh the clocks.
                val code = DateTimeSync.setTimeZoneTransaction()
                val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "service call alarm $code s16 $zoneId"))
                proc.waitFor()
                true
            } catch (_: Exception) {
                false
            }
            activity.runOnUiThread {
                timeZoneRunning = false
                TimeZone.setDefault(null)
                if (!ok || TimeZone.getDefault().id != zoneId) {
                    Notice.error(activity, localize("Failed: Root access required."))
                }
                onDone()
            }
        }.start()
    }

    private fun timeZoneList(): ListSpec {
        val currentId = TimeZone.getDefault().id
        val now = System.currentTimeMillis()
        val ids = if (currentId in TIME_ZONE_IDS) TIME_ZONE_IDS else arrayOf(currentId) + TIME_ZONE_IDS
        val timeZone = SettingsSubMode.Page("TimeZone")
        return rows.valueList(localize("Time Zone"), ids.sortedBy { TimeZone.getTimeZone(it).getOffset(now) }.map { id ->
            SettingValue(timeZoneLabel(id, now), id == currentId) {
                if (!timeZoneRunning) applySystemTimeZone(id) {
                    // The clock itself is unchanged, but its local time moved, so reload the picker values
                    readClock()
                    // Back to Date & Time, if the user did not leave this list meanwhile
                    if (isUiActive && page == timeZone) onNavigateBack()
                }
            }
        })
    }

    private fun legalSpec(): ListSpec {
        val tvLegal = ClassyTextView(activity).apply {
            text = "Classy\n\n" +
                "A classic click wheel launcher and media player for Innioasis Y1 and Y2 devices, " +
                "originally based on JJ Launcher (github.com/ismileblue/y1_launcher) and InniClassic (github.com/FabianZettl/inniclassic).\n\n" +
                localize("Classy is free software under the GNU General Public License, version 3 or later, and comes with no warranty.") + "\n\n" +
                "This software is an independent open-source project and is not affiliated with or endorsed by Apple Inc.\n\n" +
                "Open source components used:\n" +
                "- ExoPlayer (Apache License 2.0)\n" +
                "- FFmpeg (LGPL 2.1 or later), libFLAC and libopus (BSD 3-Clause)\n" +
                "- LibVLC (LGPL 2.1)\n" +
                "- fliwheel (GPL 3.0)\n" +
                "- sherpa-onnx (Apache License 2.0) and ONNX Runtime (MIT)\n" +
                "- Moonshine speech model, English (MIT; a separate download)\n" +
                "- OkHttp (Apache License 2.0)\n" +
                "- Conscrypt (Apache License 2.0)\n" +
                "- ZXing (Apache License 2.0)\n" +
                "- TagSoup (Apache License 2.0)\n" +
                "- juniversalchardet (MPL 1.1 / GPL 3.0 / LGPL 3.0)\n" +
                "- Kotlin and AndroidX (Apache License 2.0)\n" +
                "- Tabler Icons (MIT)\n" +
                "- Nimbus Sans (URW++, AGPL 3.0 with font exception)\n\n" +
                "See the project repository (github.com/ClassyPlayer/Classy) for the source code and the full license texts " +
                "(app/src/main/assets/licenses, also in the app package)."
            setTextColor(ThemeManager.getTextColorPrimary())
            textSize = 14f
            setLineSpacing(6f, 1.2f)
            val d = resources.displayMetrics.density
            setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
        }
        return ListSpec(localize("Legal"), listOf(RowSpec("legal", RowLook.CUSTOM, view = tvLegal)))
    }

    private val developerUnlock = DeveloperUnlock()

    /** General → Restart / Power Off: the question [question] (a language key), then the action of the Power screen. */
    private fun confirmPower(action: PowerMenu.Action, question: String) {
        ActionScreens.open(confirmScreen(localize(action.label), localize(question), localize(action.label)) {
            PowerMenu.run(activity, action) {
                Notice.error(activity, localize("Android does not let the app turn the player off."))
            }
        })
    }

    private fun wirelessAdbValue(): String = WirelessAdbManager.currentPort()
        ?.let { WirelessAdbManager.address(it, WirelessAdbManager.wifiIp(activity)) } ?: localize("Off")

    private fun toggleWirelessAdb() {
        val turnOn = WirelessAdbManager.currentPort() == null
        // With no Wi-Fi address adbd would listen where nothing can reach it, and USB adb would stop
        if (turnOn && WirelessAdbManager.wifiIp(activity) == null) {
            Notice.error(activity, localize("Connect to a Wi-Fi network first."))
            return
        }
        WirelessAdbManager.setOn(activity, turnOn) { port ->
            refresh()
            if ((port != null) != turnOn) Notice.error(activity, localize("Failed: Root access required."))
        }
    }

    /** A push on About → Software Version: the seventh quick push turns on the Developer options (Settings → Developer). */
    private fun versionPushed() {
        if (!developerUnlock.push(android.os.SystemClock.uptimeMillis())) return
        Prefs.DEVELOPER_OPTIONS.set(prefs, true)
        Notice.show(activity, localize("Developer options are on."))
    }

    private fun updateChannel(): String = UpdateChannel.current(prefs, versionName())

    /**
     * About → Update Channel: a push goes to the other channel. Beta asks first (Back keeps Stable); the choice holds
     * for this build (UpdateChannel).
     */
    private fun cycleUpdateChannel() {
        if (updateChannel() == UpdateChannel.BETA) {
            UpdateChannel.store(prefs, UpdateChannel.STABLE, versionName())
            refresh()
            return
        }
        ActionScreens.open(ActionScreens.Spec(
            localize("Beta"),
            listOf(
                localize("Beta versions get new features first and can have bugs."),
                localize("To leave, choose Stable: the player then waits for the next stable version.")
            ),
            listOf(ActionScreens.Action(localize("Use Beta")) {
                UpdateChannel.store(prefs, UpdateChannel.BETA, versionName())
                // The question closes before this runs, so the list under it was made with the old value
                refresh()
            }),
            selectAction = false
        ))
    }

    private var batteryUsageView: BatteryUsageView? = null

    /**
     * Settings → Battery: one view with the range and the two charts; the centre button also changes the range. The range
     * stays when the view is made again (a theme change, the next visit).
     */
    private fun batteryUsageSpec(): ListSpec {
        val tenDays = batteryUsageView?.tenDays == true
        val view = BatteryUsageView(activity, localize) { Prefs.CLOCK_24_HOUR.get(prefs) }.apply {
            this.tenDays = tenDays
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        batteryUsageView = view
        return ListSpec(localize("Battery"), listOf(RowSpec(BATTERY_USAGE, RowLook.CUSTOM, view = view, onClick = { view.toggle() })))
    }

    // --- Main Menu Items and Music Menu Items ---

    private fun mainMenuItemsSpec(): ListSpec = menuItemsSpec("Main Menu Items", MainMenuItems) { item, hidden ->
        FeatureVisibility.onMenuButtonToggled(activity, item.action, hidden)
    }

    private fun musicMenuItemsSpec(): ListSpec = menuItemsSpec("Music Menu Items", MusicMenuItems)

    /**
     * Main Menu Items or Music Menu Items: the items of [menu] in their order. A push shows or hides an item (an eye or a
     * cross on the right); a hold picks it up, the wheel moves it, and a push or Back puts it down ([ListSpec.reorder]).
     */
    private fun menuItemsSpec(title: String, menu: MenuItems, onHiddenChanged: (MenuItem, Boolean) -> Unit = { _, _ -> }): ListSpec =
        ListSpec(localize(title), menu.ordered(prefs).map { item ->
            val label = localize(item.label)
            RowSpec(label, RowLook.SHOWN, checked = !menu.isHidden(prefs, item.id), key = item.id, onClick = {
                val hidden = !menu.isHidden(prefs, item.id)
                menu.setHidden(prefs, item.id, hidden)
                onHiddenChanged(item, hidden)
                refresh()
            })
        }, reorder = { ids ->
            menu.saveOrder(prefs, ids)
            Notice.show(activity, localize("Menu order saved."))
        })

    /**
     * Settings → Menus → Cover Flow: the albums with the release type Single or EP show or not (ReleaseTypes). Untagged
     * Singles counts an album with no type and few tracks as a single; it is grey while the singles show.
     */
    private val coverFlowRows: List<SettingRow> by lazy { with(rows) { listOf(
        toggle("Show Singles", Prefs.COVER_FLOW_SINGLES) { mainActivity?.rebuildUniqueAlbumList() },
        // Under Show Singles, which makes it grey
        cycle("Untagged Singles", Prefs.COVER_FLOW_UNTAGGED_SINGLES, CoverFlowAlbums.UNTAGGED_SINGLE_LABELS, CoverFlowAlbums::validUntaggedStep,
            enabled = { !Prefs.COVER_FLOW_SINGLES.get(prefs) }) { mainActivity?.rebuildUniqueAlbumList() },
        toggle("Show EPs", Prefs.COVER_FLOW_EPS) { mainActivity?.rebuildUniqueAlbumList() },
        // "(12 / 584)" after the status bar title of Cover Flow (the iPod has no count)
        toggle("Album Count", Prefs.COVER_FLOW_COUNT),
    ) } }

    /** Playback → Sound Effects: the effects of the platform bundle and the Crossfeed of the app, each Off to Strong. */
    private val soundEffectRows: List<SettingRow> by lazy { with(rows) {
        // Separate keys: in some languages the words agree with the grammatical gender of each effect
        fun steps(effect: String) = arrayOf("Off", "Weak ($effect)", "Normal ($effect)", "Strong ($effect)")
        val apply: (Int) -> Unit = { AudioEffectManager.getInstance().applyAudioEffects() }
        listOf(
            cycle("Bass Boost", Prefs.BASS_BOOST, steps("Bass Boost"), onChange = apply),
            cycle("Virtualizer", Prefs.VIRTUALIZER, steps("Virtualizer"), onChange = apply),
            cycle("Crossfeed", Prefs.CROSSFEED, steps("Crossfeed"), onChange = apply),
        )
    } }

    private fun soundEffectsOn(): Boolean =
        Prefs.BASS_BOOST.get(prefs) > 0 || Prefs.VIRTUALIZER.get(prefs) > 0 || Prefs.CROSSFEED.get(prefs) > 0

    /** Reads Group Albums and rebuilds the album lists, so the next Albums or Cover Flow screen uses it. */
    private fun applyAlbumGrouping() {
        AlbumKey.byArtist = Prefs.GROUP_ALBUMS_BY_ARTIST.get(prefs)
        mainActivity?.rebuildUniqueAlbumList(libraryChanged = true)
    }

    private fun resetAllAppSettings() {
        AutoThemeManager.reset(activity, prefs)
        try {
            // The keys with resettable = true in Prefs
            Prefs.resetAll(prefs)
        } catch (_: Exception) {}

        AudioEffectManager.getInstance().applySoundCheck()
        ToggleStyle.reload(activity)
        AudioEffectManager.getInstance().applyEqProfile()
        applyAlbumTiltSetting()
        ListEdges.reload(activity)
        PowerBacklightManager.getInstance(activity).backlightTimerIndex = 3
        resetBacklightTimer()
        applyAlbumGrouping()

        // The player keeps its own repeat mode: set it back to Off too.
        AudioPlayerManager.getInstance().setRepeatMode(0)

        mainActivity?.onClockSettingsChanged()
        mainActivity?.batteryIconView?.setShowPercentage(Prefs.BATTERY_PERCENTAGE.get(prefs))
        mainActivity?.setVolumeLimit(-1)
        mainActivity?.let { StatusBarSettings.applyBattery(it) }

        Notice.show(activity, localize("All settings have been reset."))
        refresh()
    }
}
