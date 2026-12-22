package dev.cinemaengine.ui

import java.io.File
import java.security.MessageDigest

/**
 * Card-sized artwork kept on the device's storage, so a poster seen once appears at once next
 * time, even after a restart. One small JPEG per (server, image path, width); Plex's image paths
 * carry the artwork's update time, so new artwork gets a new entry and the old one ages out.
 *
 * Nothing unused is kept: a picture not shown for [maxAgeMs] (30 days) is deleted, which clears
 * the artwork of films deleted from Plex, artwork replaced in Plex, removed servers and sign-outs.
 * Showing a picture (from storage or memory, see [touch]) restarts its 30 days. As a size cap,
 * the least recently shown are also deleted once the folder passes [maxBytes] (down to 80% of it).
 * Android may also clear the app's cache folder when storage runs low; that only costs downloads.
 * Safe to call from several threads: files are written under a temporary name, then renamed.
 */
class ArtworkDiskCache(
    private val dir: File,
    private val maxBytes: Long = 256L * 1024 * 1024,
    private val maxAgeMs: Long = 30L * 24 * 60 * 60 * 1000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var writesSinceTrim = 0

    fun get(key: String): ByteArray? {
        val f = file(key)
        if (!f.isFile) return null
        return try {
            f.readBytes().also { f.setLastModified(now()) }
        } catch (_: Exception) {
            null
        }
    }

    fun put(key: String, bytes: ByteArray) {
        try {
            dir.mkdirs()
            val f = file(key)
            val tmp = File(dir, "${f.name}.${Thread.currentThread().id}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) tmp.delete()
        } catch (_: Exception) {
            return
        }
        val trimNow = synchronized(lock) { (++writesSinceTrim >= TRIM_EVERY).also { if (it) writesSinceTrim = 0 } }
        if (trimNow) trim()
    }

    /** Marks a picture as shown (it was drawn from the memory cache), restarting its 30 days. */
    fun touch(key: String) {
        val f = file(key)
        if (f.isFile) f.setLastModified(now())
    }

    /**
     * Deletes pictures not shown for [maxAgeMs], leftover temporary files, then the least
     * recently shown until the folder is under 80% of [maxBytes]. Returns the number deleted.
     */
    fun trim(): Int = synchronized(lock) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return@synchronized 0
        val t = now()
        var deleted = 0
        for (f in files) {
            val age = t - f.lastModified()
            val stale = if (f.name.endsWith(".jpg")) age > maxAgeMs else age > 60_000
            if (stale && f.delete()) deleted++
        }
        val entries = files.filter { it.name.endsWith(".jpg") && it.exists() }.map { Triple(it, it.length(), it.lastModified()) }
        var total = entries.sumOf { it.second }
        if (total > maxBytes) {
            val target = maxBytes * 8 / 10
            for ((f, size, _) in entries.sortedBy { it.third }) {
                if (total <= target) break
                if (f.delete()) { total -= size; deleted++ }
            }
        }
        deleted
    }

    fun sizeBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    private fun file(key: String): File = File(dir, sha1(key) + ".jpg")

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val TRIM_EVERY = 100
    }
}
