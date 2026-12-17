package com.themoon.y1.sync.subsonic

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerLyricsTest {

    private fun lrc(structured: String) = ServerLyrics.toLrc(JSONObject("""{"lyricsList":{"structuredLyrics":$structured}}"""))

    @Test
    fun syncedLyrics_becomeLrcLines_andComeBeforePlainOnes() {
        assertEquals(
            "[00:01.500]One\n[01:02.003]\n[99:59.999]Late",
            lrc("""[{"lang":"en","synced":false,"line":[{"value":"plain"}]},
                {"lang":"und","synced":true,"line":[{"start":1500,"value":"One"},{"start":62003,"value":""},{"start":9000000,"value":"Late"}]}]""")
        )
    }

    @Test
    fun aPositiveOffset_movesTheLinesForward_butNotBeforeTheStart() {
        assertEquals("[00:00.000]A\n[00:04.500]B", lrc("""[{"synced":true,"offset":500,"line":[{"start":100,"value":"A"},{"start":5000,"value":"B"}]}]"""))
    }

    @Test
    fun plainLyrics_areText() {
        assertEquals("One\n\nTwo", lrc("""{"synced":false,"line":[{"value":"One"},{"value":""},{"value":"Two"}]}"""))
    }

    @Test
    fun noLyrics_areNull() {
        assertNull(lrc("[]"))
        assertNull(lrc("""[{"synced":true,"line":[]}]"""))
        assertNull(lrc("""[{"synced":false,"line":[{"value":" "}]}]"""))
        assertNull(ServerLyrics.toLrc(JSONObject("{}")))
    }
}
