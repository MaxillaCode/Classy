package com.themoon.y1.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyboardTargetsTest {

    private val localize: (String) -> String = { it }

    private val all = listOf(
        KeyboardTarget.WifiPassword("Home"),
        KeyboardTarget.PodcastSearch,
        KeyboardTarget.LibrarySearch,
        KeyboardTarget.LastFmUsername,
        KeyboardTarget.LastFmPassword("ann"),
        KeyboardTarget.JellyfinServerUrl,
        KeyboardTarget.JellyfinUsername,
        KeyboardTarget.JellyfinPassword("bob"),
        KeyboardTarget.JellyfinToken,
        KeyboardTarget.WebDavUrl,
        KeyboardTarget.WebDavUser,
        KeyboardTarget.WebDavPassword("eve"),
        KeyboardTarget.SubsonicUrl,
        KeyboardTarget.SubsonicApiKey,
        KeyboardTarget.SubsonicUser,
        KeyboardTarget.SubsonicPassword("kim"),
        KeyboardTarget.PlaylistName(java.io.File("/storage/sdcard1/Playlists/Rock.m3u8"))
    )

    @Test
    fun webDav_urlMustBeHttp_userLeadsToPassword() {
        assertEquals("WebDAV URL", KeyboardTargets.title(KeyboardTarget.WebDavUrl, localize))
        assertEquals("https://...", KeyboardTargets.hint(KeyboardTarget.WebDavUrl, localize))
        assertEquals("Save", KeyboardTargets.actionLabel(KeyboardTarget.WebDavUrl, localize))
        assertEquals(KeyboardSubmit.Accepted("https://nas:5006/music"), KeyboardTargets.submit(KeyboardTarget.WebDavUrl, " https://nas:5006/music "))
        assertEquals(KeyboardSubmit.Rejected("URL must start with http:// or https://"), KeyboardTargets.submit(KeyboardTarget.WebDavUrl, "nas:5006"))
        assertEquals(KeyboardSubmit.Rejected("Not a valid URL"), KeyboardTargets.submit(KeyboardTarget.WebDavUrl, "https://"))
        assertEquals(KeyboardSubmit.Rejected("Not a valid URL"), KeyboardTargets.submit(KeyboardTarget.WebDavUrl, "https://nas/100%"))
        assertEquals(KeyboardSubmit.Accepted("eve", KeyboardTarget.WebDavPassword("eve")), KeyboardTargets.submit(KeyboardTarget.WebDavUser, " eve "))
        assertEquals(KeyboardSubmit.Accepted(" p w "), KeyboardTargets.submit(KeyboardTarget.WebDavPassword("eve"), " p w "))
        assertEquals("Login", KeyboardTargets.actionLabel(KeyboardTarget.WebDavPassword("eve"), localize))
    }

    @Test
    fun subsonic_urlMustBeHttp_keyIsTrimmed_userLeadsToPassword() {
        assertEquals(KeyboardSubmit.Accepted("https://music.example"), KeyboardTargets.submit(KeyboardTarget.SubsonicUrl, " https://music.example "))
        assertEquals(KeyboardSubmit.Rejected("URL must start with http:// or https://"), KeyboardTargets.submit(KeyboardTarget.SubsonicUrl, "music.example"))
        assertEquals(KeyboardSubmit.Accepted("k1"), KeyboardTargets.submit(KeyboardTarget.SubsonicApiKey, " k1 "))
        assertEquals(KeyboardSubmit.Rejected("Please enter the API key."), KeyboardTargets.submit(KeyboardTarget.SubsonicApiKey, " "))
        assertEquals(KeyboardSubmit.Accepted("kim", KeyboardTarget.SubsonicPassword("kim")), KeyboardTargets.submit(KeyboardTarget.SubsonicUser, " kim "))
        assertEquals(KeyboardSubmit.Accepted(" p w "), KeyboardTargets.submit(KeyboardTarget.SubsonicPassword("kim"), " p w "))
    }

    @Test
    fun playlistName_isTrimmed_andMustBeAFileName() {
        val t = KeyboardTarget.PlaylistName(java.io.File("/storage/sdcard1/Playlists/Rock.m3u8"))
        assertEquals("Rename Playlist", KeyboardTargets.title(t, localize))
        assertEquals("Enter playlist name...", KeyboardTargets.hint(t, localize))
        assertEquals(KeyboardSubmit.Accepted("Road Trip"), KeyboardTargets.submit(t, " Road Trip "))
        assertEquals(KeyboardSubmit.Rejected("Please enter a name."), KeyboardTargets.submit(t, "  "))
        assertEquals(KeyboardSubmit.Rejected("A playlist name cannot start with a dot."), KeyboardTargets.submit(t, ".Rock"))
        assertEquals(KeyboardSubmit.Rejected("A name cannot have these characters: / \\ : * ? \" < > |"), KeyboardTargets.submit(t, "AC/DC"))
    }

    @Test
    fun librarySearch_showsSearch_andRunsTheSearch() {
        val t = KeyboardTarget.LibrarySearch
        assertEquals("🔍 Search", KeyboardTargets.title(t, localize))
        assertEquals("Enter search term...", KeyboardTargets.hint(t, localize))
        assertEquals("Search", KeyboardTargets.actionLabel(t, localize))
        assertEquals(KeyboardSubmit.Accepted("abba"), KeyboardTargets.submit(t, "  abba "))
        assertEquals(KeyboardSubmit.Rejected("Type a word to search for."), KeyboardTargets.submit(t, "   "))
    }

    @Test
    fun onlyLastFmTargets_mentionLastFm() {
        for (t in all) {
            val lastFm = t is KeyboardTarget.LastFmUsername || t is KeyboardTarget.LastFmPassword
            val texts = KeyboardTargets.title(t, localize) + KeyboardTargets.hint(t, localize)
            assertEquals(t.toString(), lastFm, texts.contains("Last.fm"))
        }
    }

    @Test
    fun titles() {
        assertEquals("Target: Home", KeyboardTargets.title(KeyboardTarget.WifiPassword("Home"), localize))
        assertEquals("🔍 Search Podcast", KeyboardTargets.title(KeyboardTarget.PodcastSearch, localize))
        assertEquals("Last.fm Username", KeyboardTargets.title(KeyboardTarget.LastFmUsername, localize))
        assertEquals("Last.fm Password: ann", KeyboardTargets.title(KeyboardTarget.LastFmPassword("ann"), localize))
        assertEquals("Server URL", KeyboardTargets.title(KeyboardTarget.JellyfinServerUrl, localize))
        assertEquals("Username", KeyboardTargets.title(KeyboardTarget.JellyfinUsername, localize))
        assertEquals("Password: bob", KeyboardTargets.title(KeyboardTarget.JellyfinPassword("bob"), localize))
        assertEquals("API Token", KeyboardTargets.title(KeyboardTarget.JellyfinToken, localize))
    }

    @Test
    fun hints() {
        assertEquals("Enter Password...", KeyboardTargets.hint(KeyboardTarget.WifiPassword("Home"), localize))
        assertEquals("Open network (no password)", KeyboardTargets.hint(KeyboardTarget.WifiPassword("Cafe", isOpen = true), localize))
        assertEquals("Enter keyword...", KeyboardTargets.hint(KeyboardTarget.PodcastSearch, localize))
        assertEquals("Enter Last.fm username...", KeyboardTargets.hint(KeyboardTarget.LastFmUsername, localize))
        assertEquals("Enter Last.fm password...", KeyboardTargets.hint(KeyboardTarget.LastFmPassword("ann"), localize))
        assertEquals("http://...", KeyboardTargets.hint(KeyboardTarget.JellyfinServerUrl, localize))
    }

    @Test
    fun actionLabels() {
        val expected = listOf("Connect", "Search", "Search", "Next", "Login", "Save", "Next", "Login", "Login", "Save", "Next", "Login",
            "Save", "Save", "Next", "Login", "Save")
        assertEquals(expected, all.map { KeyboardTargets.actionLabel(it, localize) })
    }

    @Test
    fun usernames_leadToThePasswordStep() {
        assertEquals(
            KeyboardSubmit.Accepted("ann", KeyboardTarget.LastFmPassword("ann")),
            KeyboardTargets.submit(KeyboardTarget.LastFmUsername, " ann ")
        )
        assertEquals(
            KeyboardSubmit.Accepted("bob", KeyboardTarget.JellyfinPassword("bob")),
            KeyboardTargets.submit(KeyboardTarget.JellyfinUsername, "bob")
        )
        assertEquals(KeyboardSubmit.Rejected("Please enter a username."), KeyboardTargets.submit(KeyboardTarget.LastFmUsername, " "))
    }

    @Test
    fun passwords_areNotTrimmed_andMustNotBeEmpty() {
        assertEquals(KeyboardSubmit.Accepted(" pw "), KeyboardTargets.submit(KeyboardTarget.LastFmPassword("ann"), " pw "))
        assertEquals(KeyboardSubmit.Accepted(" pw "), KeyboardTargets.submit(KeyboardTarget.JellyfinPassword("bob"), " pw "))
        assertEquals(KeyboardSubmit.Rejected("Please enter a password."), KeyboardTargets.submit(KeyboardTarget.LastFmPassword("ann"), ""))
        assertEquals(KeyboardSubmit.Accepted(" pw "), KeyboardTargets.submit(KeyboardTarget.WifiPassword("Home"), " pw "))
        assertEquals(KeyboardSubmit.Accepted(""), KeyboardTargets.submit(KeyboardTarget.WifiPassword("Cafe", isOpen = true), ""))
    }

    @Test
    fun onlyUsernames_haveANextStep() {
        for (t in all) {
            val r = KeyboardTargets.submit(t, "x")
            val hasNext = r is KeyboardSubmit.Accepted && r.next != null
            val isUsername = t is KeyboardTarget.LastFmUsername || t is KeyboardTarget.JellyfinUsername || t is KeyboardTarget.WebDavUser ||
                t is KeyboardTarget.SubsonicUser
            assertEquals(t.toString(), isUsername, hasNext)
        }
    }
}
