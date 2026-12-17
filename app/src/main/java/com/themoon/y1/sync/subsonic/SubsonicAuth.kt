package com.themoon.y1.sync.subsonic

import java.security.MessageDigest
import java.security.SecureRandom

/** How a request signs in. [params] go in the body of the request, never in the URL (proxies write URLs to their logs). */
sealed interface SubsonicAuth {
    val params: List<Pair<String, String>>

    /** OpenSubsonic `apiKeyAuthentication`: the key alone. The server refuses a key together with a user name. */
    class ApiKey(key: String) : SubsonicAuth {
        override val params = listOf("apiKey" to key)
    }

    /** The classic sign-in: [token] = MD5(password + [salt]). The password itself is not needed after [of]. */
    class Token(val user: String, val salt: String, val token: String) : SubsonicAuth {
        override val params = listOf("u" to user, "t" to token, "s" to salt)

        companion object {
            fun of(user: String, password: String, salt: String = newSalt()) = Token(user, salt, md5Hex(password + salt))
        }
    }
}

/** MD5 of the UTF-8 bytes of [text] as 32 lower-case hex digits (the Subsonic protocol asks for MD5). */
internal fun md5Hex(text: String): String = hex(MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8)))

/** 32 random hex digits. */
internal fun newSalt(): String = hex(ByteArray(16).also { SecureRandom().nextBytes(it) })

private fun hex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    val out = StringBuilder(bytes.size * 2)
    for (b in bytes) out.append(digits[(b.toInt() shr 4) and 0xF]).append(digits[b.toInt() and 0xF])
    return out.toString()
}
