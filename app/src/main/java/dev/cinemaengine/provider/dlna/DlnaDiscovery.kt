package dev.cinemaengine.provider.dlna

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.URL

/**
 * Finds DLNA media servers: SSDP discovery plus servers the user added by address.
 * Every step is bounded (SSDP window, description fetch timeout) and logged.
 */
class DlnaDiscovery(private val context: Context) {

    data class Result(
        val devices: List<DlnaDevice>,
        val ssdpResponses: Int,
        val durationMs: Long,
        val problems: List<String>,
        val network: String,
    )

    private val prefs = context.getSharedPreferences("dlna_servers", Context.MODE_PRIVATE)

    /** Description URLs of servers added manually. Not secret: no tokens are involved in DLNA. */
    fun manualLocations(): List<String> = runCatching {
        val a = JSONArray(prefs.getString("manual", "[]"))
        (0 until a.length()).map { a.getString(it) }
    }.getOrDefault(emptyList())

    fun addManual(location: String) {
        val list = (manualLocations() + location).distinct()
        prefs.edit().putString("manual", JSONArray(list).toString()).apply()
    }

    fun removeManual(location: String) {
        prefs.edit().putString("manual", JSONArray(manualLocations().filterNot { it == location }).toString()).apply()
    }

    private fun describeNetwork(): String = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "no active network"
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            else -> "other"
        }
    }.getOrDefault("unknown")

    /** SSDP search + manual servers. Blocks for roughly [ssdpMs] plus description fetches (<= 4 s each, in parallel). */
    suspend fun discover(ssdpMs: Long = 4_000, onDevice: (DlnaDevice) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val problems = mutableListOf<String>()
        val network = describeNetwork()
        DiagnosticsLog.i("ssdp", "Discovery started", mapOf("network" to network, "windowMs" to ssdpMs))
        if (network == "no active network") problems += "No active network connection."

        // Fire OS (like Android) drops inbound multicast on Wi-Fi unless a MulticastLock is held.
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager?
        val lock = runCatching { wifi?.createMulticastLock("cinemaengine-ssdp")?.apply { setReferenceCounted(false); acquire() } }
            .onFailure { problems += "Could not acquire multicast lock: ${it.message}" }
            .getOrNull()

        val responses = try {
            Ssdp.search(timeoutMs = ssdpMs) { r ->
                DiagnosticsLog.i("ssdp", "SSDP response", mapOf("from" to r.from, "location" to r.location, "st" to r.st, "server" to r.server))
            }
        } catch (e: Exception) {
            problems += "SSDP search failed: ${e.javaClass.simpleName}: ${e.message}"
            DiagnosticsLog.e("ssdp", "SSDP search failed: ${e.message}")
            emptyList()
        } finally {
            runCatching { lock?.release() }
        }

        val serverByLocation = responses.associate { it.location to it.server }
        val locations = (responses.map { it.location } + manualLocations()).distinct()
        val devices = coroutineScope {
            locations.map { loc ->
                async {
                    runCatching { DeviceDescription.fetch(loc) }
                        .map { d -> d.copy(server = d.server.ifEmpty { serverByLocation[loc] ?: "" }) }
                        .onSuccess { d ->
                            DiagnosticsLog.i(
                                "dlna", "Media server found",
                                mapOf(
                                    "name" to d.friendlyName, "ip" to d.host, "manufacturer" to d.manufacturer,
                                    "model" to "${d.modelName} ${d.modelNumber}".trim(), "udn" to d.udn,
                                    "contentDirectory" to d.contentDirectoryControlUrl, "manual" to (loc in manualLocations()),
                                ),
                            )
                            onDevice(d)
                        }
                        .onFailure { e ->
                            val msg = "Device at $loc: ${e.message}"
                            DiagnosticsLog.w("dlna", "Description fetch failed", mapOf("location" to loc, "error" to e.message))
                            synchronized(problems) { problems += msg }
                        }
                        .getOrNull()
                }
            }.awaitAll().filterNotNull()
        }.distinctBy { it.udn }

        val ms = System.currentTimeMillis() - t0
        DiagnosticsLog.i(
            "ssdp", "Discovery finished",
            mapOf("ssdpResponses" to responses.size, "mediaServers" to devices.size, "ms" to ms, "problems" to problems.joinToString("; ")),
        )
        Result(devices, responses.size, ms, problems, network)
    }

    /**
     * Resolves a user-typed address to a device. Accepts a full description URL, "host:port", or
     * a bare host (then Plex's DLNA port 32469 is tried). Common description paths are probed in order.
     */
    suspend fun resolveManual(input: String): Result = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val text = input.trim()
        val candidates = when {
            text.startsWith("http://", true) || text.startsWith("https://", true) -> listOf(text)
            else -> {
                val hostPort = if (text.contains(':')) text else "$text:32469"
                listOf("/DeviceDescription.xml", "/description.xml", "/rootDesc.xml", "/dms/description.xml")
                    .map { "http://$hostPort$it" }
            }
        }
        val problems = mutableListOf<String>()
        for (loc in candidates) {
            if (runCatching { URL(loc) }.isFailure) {
                problems += "Not a valid address: $loc"
                continue
            }
            val r = runCatching { DeviceDescription.fetch(loc) }
            r.onSuccess { d ->
                addManual(loc)
                DiagnosticsLog.i("dlna", "Manual server added", mapOf("location" to loc, "name" to d.friendlyName))
                return@withContext Result(listOf(d), 0, System.currentTimeMillis() - t0, problems, describeNetwork())
            }
            r.onFailure { problems += "$loc: ${it.message}" }
        }
        DiagnosticsLog.w("dlna", "Manual server not found", mapOf("input" to text, "tried" to problems.joinToString("; ")))
        Result(emptyList(), 0, System.currentTimeMillis() - t0, problems, describeNetwork())
    }
}
