package dev.cinemaengine.system

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog

/**
 * "Close other apps when a film starts": frees the memory other apps hold in the background.
 *
 * The Fire TV Stick 4K Plus has 1.7 GB; during a film the last app used (Plex: 118 MB) and the
 * apps Android keeps cached stay in memory, and late in long films system_server stalled under
 * memory pressure (see KNOWN_LIMITATIONS). Android 11 doesn't tell an app what else is running,
 * so every app with a home-screen entry is asked to close its background processes; one that
 * isn't running is unaffected, and Android doesn't close an app in use (playing music, say).
 * Never closed: this app and the home screen. Amazon's system services have no home-screen entry.
 */
object BackgroundApps {
    /** How long after asking to measure free memory again (the system frees it asynchronously). */
    private const val SETTLE_MS = 1_500L

    data class Result(val packages: List<String>, val failures: List<String>, val availableBeforeMb: Long, val availableAfterMb: Long)

    /** Blocks for about [SETTLE_MS]; call off the main thread. */
    fun closeOthers(context: Context): Result {
        val am = context.getSystemService(ActivityManager::class.java)
        val pm = context.packageManager
        val before = availableMb(am)
        val home = pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
        val packages = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)
            .flatMap { cat -> pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), 0).map { it.activityInfo.packageName } }
            .toSortedSet()
            .filter { it != context.packageName && it != home }
        val failures = mutableListOf<String>()
        for (p in packages) {
            runCatching { am.killBackgroundProcesses(p) }.onFailure { failures += "$p: ${it.javaClass.simpleName}" }
        }
        Thread.sleep(SETTLE_MS)
        val r = Result(packages, failures, before, availableMb(am))
        DiagnosticsLog.i(
            "app", "Closed other apps' background processes",
            mapOf(
                "apps" to packages.size, "availableBeforeMB" to r.availableBeforeMb, "availableAfterMB" to r.availableAfterMb,
                "freedMB" to r.availableAfterMb - r.availableBeforeMb, "keptHome" to home, "failures" to failures.joinToString("; "),
                "packages" to packages.joinToString(", "),
            ),
        )
        return r
    }

    private fun availableMb(am: ActivityManager): Long =
        ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem / 1_048_576
}
