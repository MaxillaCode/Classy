package com.themoon.y1.navigation

import com.themoon.y1.controllers.playlists.PlaylistNames
import com.themoon.y1.sync.webdav.serverUri
import java.io.File

/**
 * What the on-screen keyboard is open for. Each opening gives one, in [ScreenState.WifiKeyboard],
 * so nothing from an earlier opening is used again. The title, the hint, the submit key label and
 * the submit action all come from it.
 *
 * Do not put secrets (passwords, tokens) here: screen states can show in logs.
 */
sealed interface KeyboardTarget {
    data class WifiPassword(val ssid: String, val isOpen: Boolean = false) : KeyboardTarget
    data object PodcastSearch : KeyboardTarget
    data object LibrarySearch : KeyboardTarget
    data object LastFmUsername : KeyboardTarget
    data class LastFmPassword(val username: String) : KeyboardTarget
    data object JellyfinServerUrl : KeyboardTarget
    data object JellyfinUsername : KeyboardTarget
    data class JellyfinPassword(val username: String) : KeyboardTarget
    data object JellyfinToken : KeyboardTarget
    data object WebDavUrl : KeyboardTarget
    data object WebDavUser : KeyboardTarget
    data class WebDavPassword(val username: String) : KeyboardTarget
    data object SubsonicUrl : KeyboardTarget
    data object SubsonicApiKey : KeyboardTarget
    data object SubsonicUser : KeyboardTarget
    data class SubsonicPassword(val username: String) : KeyboardTarget
    /** Rename Playlist: the new name of the playlist file [m3uFile]. */
    data class PlaylistName(val m3uFile: File) : KeyboardTarget
}

/** Result of the submit key for a [KeyboardTarget]. */
sealed interface KeyboardSubmit {
    /** Nothing to submit: show [message] (not localized yet) and stay on the keyboard. */
    data class Rejected(val message: String) : KeyboardSubmit

    /** Give [value] to the target. If [next] is not null, the keyboard stays open for that step. */
    data class Accepted(val value: String, val next: KeyboardTarget? = null) : KeyboardSubmit
}

/** Texts and submit rules for each [KeyboardTarget]. No Android code, so unit tests can check it. */
object KeyboardTargets {

    /** Line above the input field. */
    fun title(target: KeyboardTarget, localize: (String) -> String): String = when (target) {
        is KeyboardTarget.WifiPassword -> localize("Target") + ": " + target.ssid
        KeyboardTarget.PodcastSearch -> "🔍 " + localize("Search Podcast")
        KeyboardTarget.LibrarySearch -> "🔍 " + localize("Search")
        KeyboardTarget.LastFmUsername -> localize("Last.fm Username")
        is KeyboardTarget.LastFmPassword -> localize("Last.fm Password") + ": " + target.username
        KeyboardTarget.JellyfinServerUrl -> localize("Server URL")
        KeyboardTarget.JellyfinUsername -> localize("Username")
        is KeyboardTarget.JellyfinPassword -> localize("Password") + ": " + target.username
        KeyboardTarget.JellyfinToken -> localize("API Token")
        KeyboardTarget.WebDavUrl -> localize("WebDAV URL")
        KeyboardTarget.WebDavUser -> localize("Username")
        is KeyboardTarget.WebDavPassword -> localize("Password") + ": " + target.username
        KeyboardTarget.SubsonicUrl -> localize("Server URL")
        KeyboardTarget.SubsonicApiKey -> localize("API Key")
        KeyboardTarget.SubsonicUser -> localize("Username")
        is KeyboardTarget.SubsonicPassword -> localize("Password") + ": " + target.username
        is KeyboardTarget.PlaylistName -> localize("Rename Playlist")
    }

    /** Grey text in the empty input field. */
    fun hint(target: KeyboardTarget, localize: (String) -> String): String = when (target) {
        is KeyboardTarget.WifiPassword ->
            if (target.isOpen) localize("Open network (no password)") else localize("Enter Password...")
        KeyboardTarget.PodcastSearch -> localize("Enter keyword...")
        KeyboardTarget.LibrarySearch -> localize("Enter search term...")
        KeyboardTarget.LastFmUsername -> localize("Enter Last.fm username...")
        is KeyboardTarget.LastFmPassword -> localize("Enter Last.fm password...")
        KeyboardTarget.JellyfinServerUrl -> "http://..."
        KeyboardTarget.JellyfinUsername -> localize("Username")
        is KeyboardTarget.JellyfinPassword -> localize("Password")
        KeyboardTarget.JellyfinToken -> localize("API Token")
        KeyboardTarget.WebDavUrl -> "https://..."
        KeyboardTarget.WebDavUser -> localize("Username")
        is KeyboardTarget.WebDavPassword -> localize("Password")
        KeyboardTarget.SubsonicUrl -> "https://..."
        KeyboardTarget.SubsonicApiKey -> localize("API Key")
        KeyboardTarget.SubsonicUser -> localize("Username")
        is KeyboardTarget.SubsonicPassword -> localize("Password")
        is KeyboardTarget.PlaylistName -> localize("Enter playlist name...")
    }

    /** Label of the QWERTY submit key. */
    fun actionLabel(target: KeyboardTarget, localize: (String) -> String): String = when (target) {
        is KeyboardTarget.WifiPassword -> localize("Connect")
        KeyboardTarget.PodcastSearch, KeyboardTarget.LibrarySearch -> localize("Search")
        KeyboardTarget.LastFmUsername, KeyboardTarget.JellyfinUsername, KeyboardTarget.WebDavUser,
        KeyboardTarget.SubsonicUser -> localize("Next")
        is KeyboardTarget.LastFmPassword, is KeyboardTarget.JellyfinPassword, KeyboardTarget.JellyfinToken,
        is KeyboardTarget.WebDavPassword, is KeyboardTarget.SubsonicPassword -> localize("Login")
        KeyboardTarget.JellyfinServerUrl, KeyboardTarget.WebDavUrl, KeyboardTarget.SubsonicUrl, KeyboardTarget.SubsonicApiKey,
        is KeyboardTarget.PlaylistName -> localize("Save")
    }

    /** What the submit key does with [text]. Passwords are not trimmed. */
    fun submit(target: KeyboardTarget, text: String): KeyboardSubmit = when (target) {
        is KeyboardTarget.WifiPassword -> KeyboardSubmit.Accepted(text)
        KeyboardTarget.PodcastSearch, KeyboardTarget.LibrarySearch,
        KeyboardTarget.JellyfinServerUrl, KeyboardTarget.JellyfinToken ->
            required(text.trim(), "Type a word to search for.") { KeyboardSubmit.Accepted(it) }
        KeyboardTarget.LastFmUsername ->
            required(text.trim(), "Please enter a username.") { KeyboardSubmit.Accepted(it, KeyboardTarget.LastFmPassword(it)) }
        KeyboardTarget.JellyfinUsername ->
            required(text.trim(), "Please enter a username.") { KeyboardSubmit.Accepted(it, KeyboardTarget.JellyfinPassword(it)) }
        is KeyboardTarget.LastFmPassword, is KeyboardTarget.JellyfinPassword, is KeyboardTarget.WebDavPassword,
        is KeyboardTarget.SubsonicPassword ->
            required(text, "Please enter a password.") { KeyboardSubmit.Accepted(it) }
        KeyboardTarget.SubsonicApiKey -> required(text.trim(), "Please enter the API key.") { KeyboardSubmit.Accepted(it) }
        KeyboardTarget.WebDavUrl, KeyboardTarget.SubsonicUrl -> text.trim().let {
            when {
                !it.startsWith("https://") && !it.startsWith("http://") -> KeyboardSubmit.Rejected("URL must start with http:// or https://")
                serverUri(it) == null -> KeyboardSubmit.Rejected("Not a valid URL") // no host, or a character a URL cannot have
                else -> KeyboardSubmit.Accepted(it)
            }
        }
        KeyboardTarget.WebDavUser ->
            required(text.trim(), "Please enter a username.") { KeyboardSubmit.Accepted(it, KeyboardTarget.WebDavPassword(it)) }
        KeyboardTarget.SubsonicUser ->
            required(text.trim(), "Please enter a username.") { KeyboardSubmit.Accepted(it, KeyboardTarget.SubsonicPassword(it)) }
        // The names of the other playlists are checked when the playlist is renamed (PlaylistController.renamePlaylist)
        is KeyboardTarget.PlaylistName -> text.trim().let { name ->
            PlaylistNames.problem(name)?.let { KeyboardSubmit.Rejected(it) } ?: KeyboardSubmit.Accepted(name)
        }
    }

    private inline fun required(value: String, message: String, accept: (String) -> KeyboardSubmit): KeyboardSubmit =
        if (value.isEmpty()) KeyboardSubmit.Rejected(message) else accept(value)
}
