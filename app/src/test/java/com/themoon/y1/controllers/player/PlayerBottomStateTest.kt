package com.themoon.y1.controllers.player

import com.themoon.y1.controllers.player.PlayerController.Companion.LYRICS_STATE
import com.themoon.y1.controllers.player.PlayerController.Companion.PROGRESS_STATE
import com.themoon.y1.controllers.player.PlayerController.Companion.REPEAT_STATE
import com.themoon.y1.controllers.player.PlayerController.Companion.SEEK_STATE
import com.themoon.y1.controllers.player.PlayerController.Companion.SHUFFLE_STATE
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerBottomStateTest {

    private fun cycle(hasLyrics: Boolean, canShuffle: Boolean = true): List<Int> {
        val states = ArrayList<Int>()
        var state = PROGRESS_STATE
        do {
            state = PlayerController.nextBottomState(state, hasLyrics, canShuffle)
            states.add(state)
        } while (state != PROGRESS_STATE && states.size < 10)
        return states
    }

    @Test
    fun cycleWithoutLyricsHasNoRating() {
        assertEquals(listOf(SEEK_STATE, SHUFFLE_STATE, REPEAT_STATE, PROGRESS_STATE), cycle(hasLyrics = false))
    }

    @Test
    fun cycleWithLyricsShowsLyricsAfterProgress() {
        assertEquals(listOf(LYRICS_STATE, SEEK_STATE, SHUFFLE_STATE, REPEAT_STATE, PROGRESS_STATE), cycle(hasLyrics = true))
    }

    @Test
    fun lyricsStateMovesOnWhenLyricsAreGone() {
        assertEquals(SEEK_STATE, PlayerController.nextBottomState(LYRICS_STATE, hasLyrics = false))
    }

    @Test
    fun anAudiobookHasNoShuffleState() {
        assertEquals(listOf(SEEK_STATE, REPEAT_STATE, PROGRESS_STATE), cycle(hasLyrics = false, canShuffle = false))
    }
}
