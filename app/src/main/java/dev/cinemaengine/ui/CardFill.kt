package dev.cinemaengine.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos

/**
 * Lets only [perFrame] cards fill in their content (poster, captions, marks) in any one frame.
 *
 * Building a card's content costs ~5 ms on the Fire TV the first time after a start, and flying
 * down the library brings ~30 new cards on screen within a few frames, which stalled the screen
 * for 150-250 ms at a time (23 Dec). Like Plex, a new card shows at once as a grey placeholder of
 * its final size and is filled in a few per frame; a card scrolled past before its turn is never
 * filled, so its poster isn't fetched either. Main thread only (composition and frame callbacks).
 */
class CardFillBudget(private val perFrame: Int = 3) {
    private var frameNanos = -1L
    private var used = 0

    /**
     * True until the grid's first frame has been drawn. A card built then whose poster is already in
     * memory (back on a grid just seen) fills in at once instead of showing grey for a few frames;
     * later cards, while scrolling, always wait their turn.
     */
    var opening = true
        private set

    /** Ends [opening] once the first frame is out. Called by [rememberCardFillBudget]. */
    suspend fun endOpeningAfterFirstFrame() {
        withFrameNanos { }
        opening = false
    }

    /** Suspends until a frame has room for one more card. */
    suspend fun awaitTurn() {
        while (true) {
            val t = withFrameNanos { it }
            if (t != frameNanos) {
                frameNanos = t
                used = 0
            }
            if (used < perFrame) {
                used++
                return
            }
        }
    }
}

/** The grid's budget; null (outside a grid) fills cards at once. */
val LocalCardFillBudget = compositionLocalOf<CardFillBudget?> { null }

/** A grid's budget, kept for [key] (the grid's page), which ends its opening frame by itself. */
@Composable
fun rememberCardFillBudget(key: Any): CardFillBudget {
    val budget = remember(key) { CardFillBudget() }
    LaunchedEffect(budget) { budget.endOpeningAfterFirstFrame() }
    return budget
}

/**
 * True once this card may show its content: at once without a budget, or in the grid's opening
 * frame when [cached] (its poster is in memory), else when its turn comes.
 */
@Composable
fun rememberCardFilled(cached: Boolean = false): Boolean {
    val budget = LocalCardFillBudget.current ?: return true
    var filled by remember { mutableStateOf(cached && budget.opening) }
    if (!filled) LaunchedEffect(budget) {
        budget.awaitTurn()
        filled = true
    }
    return filled
}
