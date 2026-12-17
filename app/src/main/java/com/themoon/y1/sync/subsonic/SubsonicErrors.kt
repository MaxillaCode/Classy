package com.themoon.y1.sync.subsonic

import com.themoon.y1.sync.webdav.errorText
import java.io.IOException

/** The server answered with a Subsonic error. It comes with HTTP 200, also for a download. */
class SubsonicException(val code: Int, message: String) : IOException(message.ifEmpty { "Subsonic error $code" })

/** The server answered with an HTTP error. */
class SubsonicHttpException(val code: Int) : IOException("HTTP $code")

/** The server sent the request to another address. It is not followed: the credentials would go with it. */
class SubsonicRedirect : IOException("Redirect")

/** The answer is not a Subsonic answer (a web page, for example a login page in front of the server). */
class NotSubsonic : IOException("Not a Subsonic answer")

/** The one-line message for [e]. [localize] translates the fixed texts; other errors are as for WebDAV sync. */
fun subsonicErrorText(e: Throwable, localize: (String) -> String = { it }): String = when (e) {
    is SubsonicException -> when (e.code) {
        // 10 = a parameter is missing: a server that does not know API keys asks for the user name
        10, 42 -> localize("This server does not accept API keys")
        40 -> localize("Check username/password")
        // The server cannot tell the two apart
        41 -> localize("Wrong password, or the server has no local password for this user")
        44 -> localize("API key refused")
        else -> e.message ?: "Subsonic error ${e.code}"
    }
    is SubsonicRedirect -> localize("The server sent another address. Check the URL.")
    is NotSubsonic -> localize("No Subsonic server at this address")
    is SubsonicHttpException ->
        if (e.code == 404) localize("No Subsonic server at this address") else "HTTP ${e.code}"
    else -> errorText(e, localize)
}
