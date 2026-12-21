package dev.cinemaengine.validation

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import org.json.JSONArray

/**
 * Recently used network URLs. URLs can carry credentials (e.g. a Plex token), so they are stored
 * with EncryptedSharedPreferences (Android Keystore-backed) and only ever displayed redacted.
 */
class RecentSources(context: Context) {
    private val prefs: SharedPreferences? = runCatching {
        val alias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        EncryptedSharedPreferences.create(
            "secure_sources", alias, context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.onFailure {
        DiagnosticsLog.w("prefs", "Encrypted storage unavailable; network URLs will not be remembered: ${it.message}")
    }.getOrNull()

    fun urls(): List<String> = runCatching {
        val arr = JSONArray(prefs?.getString("urls", "[]") ?: "[]")
        (0 until arr.length()).map { arr.getString(it) }
    }.getOrDefault(emptyList())

    fun remember(url: String) {
        val p = prefs ?: return
        val list = (listOf(url) + urls().filterNot { it == url }).take(8)
        p.edit().putString("urls", JSONArray(list).toString()).apply()
    }

    fun forget(url: String) {
        val p = prefs ?: return
        p.edit().putString("urls", JSONArray(urls().filterNot { it == url }).toString()).apply()
    }
}
