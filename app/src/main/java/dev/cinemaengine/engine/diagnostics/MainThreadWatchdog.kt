package dev.cinemaengine.engine.diagnostics

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Notes in the log when the app's main (screen) thread stops answering, with what it is doing,
 * so a frozen screen can be explained afterwards. The system's own report comes only after 5 s
 * of an unanswered key, often after the user has already left the app, and shows the thread in
 * whatever it does by then. Checks every second; reports a stall once, then when it ends.
 */
object MainThreadWatchdog {
    private const val CHECK_MS = 1_000L
    private const val STALL_MS = 2_500L

    @Volatile private var lastAnsweredMs = SystemClock.uptimeMillis()
    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        val main = Handler(Looper.getMainLooper())
        val ping = Runnable { lastAnsweredMs = SystemClock.uptimeMillis() }
        Thread({
            var reportedAtMs = 0L
            while (true) {
                main.post(ping)
                try { Thread.sleep(CHECK_MS) } catch (e: InterruptedException) { return@Thread }
                val silentMs = SystemClock.uptimeMillis() - lastAnsweredMs
                if (silentMs >= STALL_MS && reportedAtMs == 0L) {
                    reportedAtMs = lastAnsweredMs
                    val stack = Looper.getMainLooper().thread.stackTrace
                        .take(40).joinToString("\n") { "  at $it" }
                    DiagnosticsLog.w("app", "The screen thread has not answered for $silentMs ms; it is at:\n$stack")
                } else if (silentMs < STALL_MS && reportedAtMs != 0L) {
                    DiagnosticsLog.w("app", "The screen thread answered again", mapOf("stalledMs" to lastAnsweredMs - reportedAtMs))
                    reportedAtMs = 0L
                }
            }
        }, "CinemaEngine-main-watchdog").apply { isDaemon = true; start() }
    }
}
