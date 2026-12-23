package dev.cinemaengine.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.foundation.lazy.grid.LazyGridPrefetchScope
import androidx.compose.foundation.lazy.grid.LazyGridPrefetchStrategy
import androidx.compose.foundation.lazy.layout.LazyLayoutPrefetchState
import androidx.compose.foundation.lazy.layout.NestedPrefetchScope

/**
 * Keeps the next [linesAhead] rows of a grid built ahead of the scroll, in its direction, instead
 * of Compose's default one. Building a row of posters costs about 50 ms on the Fire TV the first
 * time, so when the remote moved down faster than one row was built ahead, each new row was built
 * in the frame that scrolled to it: the first-pass stutter of 23 Dec, seen only when scrolling
 * quickly. Rows are built in the frames' spare time, and building one also starts its posters
 * loading. Rows behind the scroll are left to the grid, which drops them as usual.
 */
@OptIn(ExperimentalFoundationApi::class)
class LinesAheadPrefetchStrategy(private val linesAhead: Int = 3) : LazyGridPrefetchStrategy {
    private val handles = HashMap<Int, List<LazyLayoutPrefetchState.PrefetchHandle>>()
    private var forward = true

    override fun LazyGridPrefetchScope.onScroll(delta: Float, layoutInfo: LazyGridLayoutInfo) {
        // As in Compose's own strategy: a negative delta moves the content up, towards later rows.
        if (delta != 0f) forward = delta < 0
        schedule(this, layoutInfo)
    }

    override fun LazyGridPrefetchScope.onVisibleItemsUpdated(layoutInfo: LazyGridLayoutInfo) = schedule(this, layoutInfo)

    override fun NestedPrefetchScope.onNestedPrefetch(firstVisibleItemIndex: Int) = Unit

    private fun schedule(scope: LazyGridPrefetchScope, info: LazyGridLayoutInfo) {
        val visible = info.visibleItemsInfo
        if (visible.isEmpty()) return
        val firstLine = visible.minOf { it.row }
        val lastLine = visible.maxOf { it.row }
        val columns = visible.maxOf { it.column } + 1
        val lastLineOfGrid = (info.totalItemsCount - 1) / columns
        val wanted = if (forward) (lastLine + 1)..minOf(lastLine + linesAhead, lastLineOfGrid)
            else maxOf(firstLine - linesAhead, 0) until firstLine
        // Rows now on screen are in use: forget their handles without cancelling them. Rows no
        // longer wanted ahead (the direction changed) are cancelled, so they aren't kept built.
        val it = handles.entries.iterator()
        while (it.hasNext()) {
            val (line, list) = it.next()
            when {
                line in firstLine..lastLine -> it.remove()
                line !in wanted -> { list.forEach { h -> h.cancel() }; it.remove() }
            }
        }
        for (line in wanted) if (line !in handles) handles[line] = scope.scheduleLinePrefetch(line)
    }
}
