package com.example.aio_musica.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests Next and Previous song selection without Android dependencies.
 */
class QueueNavigationTest {

    /** Next moves forward one song. */
    @Test
    fun nextMovesForward() {
        assertEquals(1, nextIndex(0, 3))
    }

    /** Next wraps from the last song to the first. */
    @Test
    fun nextWrapsToStart() {
        assertEquals(0, nextIndex(2, 3))
    }

    /** Previous moves back one song. */
    @Test
    fun previousMovesBack() {
        assertEquals(0, previousIndex(1, 3))
    }

    /** Previous wraps from the first song to the last. */
    @Test
    fun previousWrapsToEnd() {
        assertEquals(2, previousIndex(0, 3))
    }

    /** An empty queue has no valid song. */
    @Test
    fun emptyQueueHasNoSong() {
        assertEquals(-1, nextIndex(0, 0))
        assertEquals(-1, previousIndex(0, 0))
    }
}
