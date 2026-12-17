package com.themoon.y1.controllers.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsSpecTest {

    private fun source(name: String, pkg: String = "settings"): String {
        val dir = "src/main/java/com/themoon/y1/controllers/$pkg"
        return listOf(File("$dir/$name"), File("app/$dir/$name")).first { it.exists() }.readText()
    }

    /** The groups of the spec in SettingsController ([SettingsController.groups]) and their row labels, in order. */
    private fun specGroups(): List<Pair<String, List<String>>> {
        val code = source("SettingsController.kt")
        val start = code.indexOf("private val groups: List<SettingsGroup>")
        assertTrue("the groups spec is not found", start >= 0)
        val end = code.indexOf("\n    ) } }", start)
        val re = Regex("""SettingsGroup\("([^"]+)"|\b(?:toggle|cycle|choice|action|SettingRow)\("([^"]+)"""")
        val out = ArrayList<Pair<String, MutableList<String>>>()
        for (m in re.findAll(code.substring(start, end))) {
            val group = m.groupValues[1]
            if (group.isNotEmpty()) out += group to ArrayList() else out.last().second += m.groupValues[2]
        }
        // Settings → Photos shows the slideshow rows (the same list as Photos → Slideshow Settings)
        out.firstOrNull { it.first == "Photos" }?.let { photos ->
            val code2 = source("PhotoSettings.kt", "photos")
            val from = code2.indexOf("fun rows(")
            val to = code2.indexOf("\n    )\n", from)
            for (m in re.findAll(code2.substring(from, to))) photos.second += m.groupValues[2]
        }
        // Settings → Books shows the rows of the reader (the same list as Reader Settings in a book)
        out.firstOrNull { it.first == "Books" }?.let { books ->
            val reader = source("ReaderSettings.kt", "books")
            val from = reader.indexOf("fun rows(")
            val to = reader.indexOf("\n    )\n", from)
            for (m in re.findAll(reader.substring(from, to))) books.second += m.groupValues[2]
        }
        return out
    }

    /** The groups, the rows, their order and labels. */
    @Test
    fun theGroupsAndTheirRowsAreInTheirOrder() {
        assertEquals(
            listOf(
                "Playback" to listOf("Shuffle", "Repeat", "Previous Restarts Song", "EQ", "Sound Effects", "Sound Check", "Mono Audio", "Volume Limit", "Playback Speed", "Sleep Timer", "After Sleep Timer"),
                "Now Playing" to listOf("Spectrum", "Total Time", "Lyrics Script", "Lyrics Keep Screen On", "Cover Tilt"),
                "Photos" to listOf("Time Per Slide", "Repeat Slideshow", "Shuffle Photos", "Transitions"),
                "Books" to listOf("Page Colors", "Font Size", "Line Spacing", "Font", "Wheel Scrolls", "Wheel Clicks per Page", "Keep Screen On"),
                "Status Bar" to listOf("Clock", "Battery Icon", "Battery Percentage"),
                "Display" to listOf("Brightness", "Backlight", "Theme", "Toggle Style", "List Edges", "Menu Cover Motion", "Fill Video Screen"),
                "Menus" to listOf("Main Menu Items", "Music Menu Items", "Group Albums", "Cover Flow", "Series Cover Flow"),
                "Click Wheel" to listOf("Wheel Mode", "Wheel Loop Scroll", "List Glide", "Letter Jump", "Letter Jump Speed"),
                "Buttons" to listOf(
                    "Button Sound", "Click Volume", "Button Vibration", "Vibration Strength", "Screen-Off Control", "Double-Click to Favorite",
                    "Hold Back for Now Playing"
                ),
                "Voice" to listOf("Voice Search", "Speech Model"),
                "Connectivity" to listOf("Bluetooth", "Wi-Fi", "Web Server", "Auto USB Drive", "Use as USB Drive"),
                "Battery" to listOf("Battery"),
                "Library" to listOf("Jellyfin Sync", "WebDAV Sync", "Subsonic Sync", "No Playlist Duplicates", "Last.fm Account", "Scrobble to Last.fm", "Clear Album Art & Info"),
                "Date & Time" to listOf("Date & Time"),
                "General" to listOf(
                    "Language", "Export Settings", "Import Settings", "Reset Settings", "Restart", "Power Off"
                ),
                "About" to listOf("Software Version", "Update Channel", "Check for Updates", "Library & Storage", "Legal"),
                "Developer" to listOf("Developer Options", "Wireless ADB", "Wheel Test"),
            ),
            specGroups()
        )
    }

    @Test
    fun theTopLevelHasAtMostSixteenGroupsAndEachRowIsInOneGroup() {
        val groups = specGroups()
        // 13 with Battery (2026-10-31): the top level as Settings of iOS and macOS; 15 with Photos (the slideshow)
        // and Books (the ebook reader)
        // 16 with About and Developer: Developer shows only after 7 pushes on Software Version
        // Controls is now Click Wheel and Buttons, and Display has the rows of Appearance: still 15
        // 16 with Voice (the Voice Search switch and its speech model)
        assertTrue(groups.count { it.first != "Developer" } in 6..16)
        // The hidden Developer group is last
        assertEquals("Developer", groups.last().first)
        for ((title, rows) in groups) {
            assertTrue("$title: label too long", title.length <= 12)
            assertTrue("$title: no rows", rows.isNotEmpty())
        }
        val all = groups.flatMap { it.second }
        assertEquals(all.size, all.toSet().size)
        assertTrue("Auto Fetch Album Art" !in all)
        assertTrue("the Vibration sub-screen is back", "Vibration" !in all)
    }
}
