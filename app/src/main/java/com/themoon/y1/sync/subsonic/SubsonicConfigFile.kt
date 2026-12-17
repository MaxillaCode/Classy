package com.themoon.y1.sync.subsonic

import com.themoon.y1.sync.webdav.ConfigFileStays
import com.themoon.y1.sync.webdav.serverUri
import org.json.JSONObject
import java.io.File

/** [apiKey], or [user] and [password]. */
data class SubsonicConfig(val url: String, val apiKey: String, val user: String, val password: String)

/**
 * One-time import of the server settings from a JSON file that the user puts on the storage, because an API key is long
 * to type with the wheel: `{"url": "https://...", "apiKey": "..."}`, or `user` and `password` in place of `apiKey`.
 * The file is deleted before the import: one that cannot be deleted is not imported, so no secret stays on the card.
 */
object SubsonicConfigFile {
    const val FILE_NAME = "classy_subsonic.json"

    fun importFrom(file: File): Result<SubsonicConfig> = runCatching {
        val o = JSONObject(file.readText())
        val config = SubsonicConfig(
            o.optString("url").trim(), o.optString("apiKey").trim(), o.optString("user").trim(), o.optString("password")
        )
        require(serverUri(config.url) != null) { "url must be http:// or https:// with a host" }
        require(config.apiKey.isNotEmpty() || (config.user.isNotEmpty() && config.password.isNotEmpty())) {
            "apiKey, or user and password, are required"
        }
        if (!file.delete() && file.exists()) throw ConfigFileStays()
        config
    }
}
