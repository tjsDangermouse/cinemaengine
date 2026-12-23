package dev.cinemaengine.engine.video

import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android's announcement that a display changed ([DisplayManager.DisplayListener]), the standard way
 * to learn that the TV has switched mode, instead of reading the mode over and over. It only says
 * *when* to look again; the mode itself is read from the display. Close it when done.
 */
class DisplayChanges(private val displayManager: DisplayManager, private val displayId: Int) : AutoCloseable {
    private val changes = Channel<Unit>(Channel.CONFLATED)

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(id: Int) {
            if (id == displayId) changes.trySend(Unit)
        }
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
    }

    init {
        displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
    }

    /** Waits up to [timeoutMs] for the next change; true if one came. */
    suspend fun next(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs.coerceAtLeast(1)) { changes.receive() } != null

    override fun close() {
        displayManager.unregisterDisplayListener(listener)
        changes.close()
    }
}
