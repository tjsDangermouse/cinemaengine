package dev.cinemaengine

import dev.cinemaengine.ui.loadingDotsLit
import org.junit.Assert.assertEquals
import org.junit.Test

class LoadingDotsTest {
    @Test
    fun firstDotStaysAndTheOthersAlternate() {
        // The first dot stays lit; the second and third take turns beside it (1, 2, 3, 2, 3...).
        assertEquals(
            listOf(listOf(0), listOf(0, 1), listOf(0, 2), listOf(0, 1), listOf(0, 2), listOf(0, 1)),
            (0..5).map { loadingDotsLit(it) },
        )
    }
}
