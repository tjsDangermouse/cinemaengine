package dev.cinemaengine.engine.diagnostics

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * Where diagnostics are written.
 *
 * On Android 11, `adb` cannot read an app's /sdcard/Android/data folder (verified on the API 30
 * emulator), so logs, exports and output dumps go to a shared folder the user can pull:
 *   /sdcard/Download/CinemaEngine/{logs,exports,dumps}
 * Apps may create their own files in Download/ without any permission on Android 11.
 * If that fails, the app-specific external folder is used instead.
 * Credentials are redacted before anything is written (see [Redact]).
 */
object StoragePaths {
    @Volatile private var root: File? = null

    fun root(context: Context): File {
        root?.let { return it }
        val shared = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CinemaEngine")
        val chosen = if (isWritable(shared)) shared else (context.getExternalFilesDir(null) ?: context.filesDir)
        root = chosen
        return chosen
    }

    fun dir(context: Context, name: String): File = File(root(context), name).apply { mkdirs() }

    private fun isWritable(dir: File): Boolean = runCatching {
        dir.mkdirs()
        val probe = File(dir, ".write-test")
        probe.writeText("ok")
        probe.delete()
        true
    }.getOrDefault(false)
}
