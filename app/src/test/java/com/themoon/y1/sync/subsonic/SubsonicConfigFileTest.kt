package com.themoon.y1.sync.subsonic

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SubsonicConfigFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(text: String) = tmp.newFile().apply { writeText(text) }

    @Test
    fun apiKey_isImported_andTheFileDeleted() {
        val f = file("""{"url":" https://music.example ","apiKey":" k1 "}""")
        assertEquals(SubsonicConfig("https://music.example", "k1", "", ""), SubsonicConfigFile.importFrom(f).getOrThrow())
        assertFalse(f.exists())
    }

    @Test
    fun userAndPassword_areImported() {
        val f = file("""{"url":"http://10.0.0.2:3001","user":"ann","password":" p w "}""")
        assertEquals(SubsonicConfig("http://10.0.0.2:3001", "", "ann", " p w "), SubsonicConfigFile.importFrom(f).getOrThrow())
    }

    @Test
    fun anInvalidFile_stays() {
        for (text in listOf("not json", """{"url":"https://m.example"}""", """{"url":"https://m.example","user":"ann"}""", """{"url":"ftp://m","apiKey":"k"}""")) {
            val f = file(text)
            assertTrue(text, SubsonicConfigFile.importFrom(f).isFailure)
            assertTrue(text, f.exists())
        }
    }
}
