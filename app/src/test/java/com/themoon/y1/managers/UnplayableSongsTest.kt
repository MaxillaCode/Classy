package com.themoon.y1.managers

import org.junit.Assert.*
import org.junit.Test

class UnplayableSongsTest {

    private var text = ""

    private fun marks() = UnplayableSongs({ text }, { text = it })

    @Test
    fun aSongThatTheDecoderRefuses_isMarkedAtOnce_andAfterARestart() {
        marks().failed("/a\tb.mp3", certain = true)
        assertTrue(marks().isMarked("/a\tb.mp3"))
        assertFalse(marks().isMarked("/c.mp3"))
    }

    @Test
    fun anotherFailure_marksTheSecondTime() {
        marks().failed("a", certain = false)
        assertFalse(marks().isMarked("a"))
        marks().failed("a", certain = false)
        assertTrue(marks().isMarked("a"))
    }

    @Test
    fun aSongThatPlaysAfterAll_losesTheMark() {
        val m = marks()
        m.failed("a", certain = true)
        m.played("a")
        assertTrue(m.isEmpty)
        assertFalse(marks().isMarked("a"))
    }

    @Test
    fun aQueue_leavesOutTheBadSongs_butNotTheChosenOne() {
        val bad = setOf(1, 3, 4)
        assertEquals(listOf(0, 2, 5) to 1, UnplayableSongs.playable(listOf(0, 1, 2, 3, 4, 5), 2) { it in bad })
        assertEquals(listOf(0, 2, 3, 5) to 2, UnplayableSongs.playable(listOf(0, 1, 2, 3, 4, 5), 3) { it in bad })
    }
}
