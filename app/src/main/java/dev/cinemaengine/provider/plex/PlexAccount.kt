package dev.cinemaengine.provider.plex

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import dev.cinemaengine.BuildConfig
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import org.json.JSONArray
import java.util.UUID

/**
 * Plex sign-in state on this device.
 *
 * The token and account name live in EncryptedSharedPreferences (Android Keystore-backed).
 * If the Keystore is unavailable the token is kept in memory only, so a sign-in lasts until the
 * app closes; it is never written in the clear. Non-secret settings (the client id, servers
 * added by address, the last server used) are ordinary preferences.
 */
class PlexAccount(context: Context) {
    private val plain: SharedPreferences = context.getSharedPreferences("plex", Context.MODE_PRIVATE)
    private val secure: SharedPreferences? = runCatching {
        val alias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        EncryptedSharedPreferences.create(
            "secure_plex", alias, context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.onFailure {
        DiagnosticsLog.w("plex", "Encrypted storage unavailable; a Plex sign-in will last only until the app closes: ${it.message}")
    }.getOrNull()

    @Volatile private var memoryToken: String? = null
    @Volatile private var memoryUser: String? = null
    @Volatile private var memoryServers: List<PlexServerRecord> = emptyList()

    val persistent: Boolean get() = secure != null

    val identity: PlexClientIdentity = PlexClientIdentity(
        clientId = plain.getString("clientId", null) ?: UUID.randomUUID().toString().also { plain.edit().putString("clientId", it).apply() },
        version = BuildConfig.VERSION_NAME,
        platformVersion = Build.VERSION.RELEASE ?: "11",
        device = Build.MODEL ?: "Fire TV",
        deviceName = "CinemaEngine (${Build.MODEL ?: "Fire TV"})",
    )

    val token: String? get() = secure?.getString("token", null) ?: memoryToken
    val userName: String? get() = secure?.getString("user", null) ?: memoryUser

    /**
     * The servers plex.tv last listed for this account, with their tokens, so films still play when
     * plex.tv can't be reached. Kept like the account token: encrypted, or in memory only.
     */
    var confirmedServers: List<PlexServerRecord>
        get() = secure?.getString("servers", null)?.let { json -> runCatching { PlexTrust.fromJson(json) }.getOrNull() } ?: memoryServers
        set(v) {
            val s = secure
            if (s != null) s.edit().putString("servers", PlexTrust.toJson(v)).apply() else memoryServers = v
        }

    fun signIn(token: String, user: String) {
        // Another account's servers are not this one's.
        forgetConfirmedServers()
        val s = secure
        if (s != null) s.edit().putString("token", token).putString("user", user).apply()
        else {
            memoryToken = token
            memoryUser = user
        }
        DiagnosticsLog.i("plex", "Signed in", mapOf("stored" to if (s != null) "encrypted" else "memory only"))
    }

    private fun forgetConfirmedServers() {
        secure?.edit()?.remove("servers")?.apply()
        memoryServers = emptyList()
    }

    fun signOut() {
        forgetConfirmedServers()
        secure?.edit()?.remove("token")?.remove("user")?.apply()
        memoryToken = null
        memoryUser = null
        DiagnosticsLog.i("plex", "Signed out; the token was deleted from this device")
    }

    /** Server addresses typed by the user (normalised URIs). */
    fun manualServers(): List<String> = runCatching {
        val a = JSONArray(plain.getString("manual", "[]"))
        (0 until a.length()).map { a.getString(it) }
    }.getOrDefault(emptyList())

    fun addManualServer(uri: String) {
        plain.edit().putString("manual", JSONArray((manualServers() + uri).distinct()).toString()).apply()
    }

    fun clearManualServers() {
        plain.edit().remove("manual").apply()
    }

    var lastServer: String?
        get() = plain.getString("lastServer", null)
        set(v) = plain.edit().putString("lastServer", v).apply()

    /** The address that worked last time, per server: tried first on the next connection. */
    fun lastConnection(machineId: String): String? = plain.getString("conn.$machineId", null)
    fun setLastConnection(machineId: String, uri: String) = plain.edit().putString("conn.$machineId", uri).apply()
}
