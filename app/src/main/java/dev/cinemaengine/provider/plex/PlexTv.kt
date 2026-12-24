package dev.cinemaengine.provider.plex

import dev.cinemaengine.engine.diagnostics.DiagnosticsLog

/**
 * plex.tv: PIN sign-in, the account, and the account's servers. PIN sign-in is the method Plex
 * provides for TVs: the app shows a short code, the user enters it at plex.tv/link on another
 * device, and the app collects the token. No password is ever typed or seen by CinemaEngine.
 */
class PlexTv(private val identity: PlexClientIdentity, private val baseUrl: String = "https://plex.tv") {

    companion object {
        const val LINK_URL = "plex.tv/link"
    }

    /** A new 4-character PIN (non-"strong", the form plex.tv/link accepts). */
    fun createPin(): PlexPin {
        val body = PlexHttp.request("POST", "$baseUrl/api/v2/pins", identity.headers(null), form = mapOf("strong" to "false")).text
        val pin = PlexParser.pin(body)
        DiagnosticsLog.i("plex", "Sign-in code created", mapOf("pinId" to pin.id, "expiresInSec" to pin.expiresInSec))
        return pin
    }

    /** The PIN's current state; [PlexPin.authToken] is set once the user has entered the code. */
    fun checkPin(id: Long): PlexPin =
        PlexParser.pin(PlexHttp.get("$baseUrl/api/v2/pins/$id", identity.headers(null)))

    /** Validates a token; throws [PlexHttpException] 401 when plex.tv no longer accepts it. */
    fun user(token: String): PlexUser =
        PlexParser.user(PlexHttp.get("$baseUrl/api/v2/user", identity.headers(token)))

    /** The servers this account can use, with every address plex.tv knows for each. */
    fun servers(token: String): List<PlexServerRecord> {
        val url = PlexHttp.withQuery("$baseUrl/api/v2/resources", mapOf("includeHttps" to 1, "includeRelay" to 1, "includeIPv6" to 0))
        return PlexParser.resources(PlexHttp.get(url, identity.headers(token)))
    }
}

/**
 * Chooses how to reach a server. Order: local HTTPS (plex.direct), local HTTP, remote HTTPS,
 * and never unencrypted HTTP across the internet ([PlexNetwork]). Plex Relay is never used: it is
 * limited to about 2 Mb/s, far below an original file's bitrate, so it would only ever stall.
 */
object PlexConnections {

    data class Candidate(val connection: PlexConnection, val rejected: String?)

    fun rank(c: PlexConnection): Int = (if (c.local) 0 else 2) + (if (c.isHttps) 0 else 1)

    fun candidates(server: PlexServerRecord): List<Candidate> =
        server.connections.distinctBy { it.uri.lowercase() }.map { c ->
            val reason = when {
                c.relay -> "Plex Relay (about 2 Mb/s): too slow for original files"
                server.httpsRequired && !c.isHttps -> "Server requires secure connections"
                else -> null
            }
            Candidate(c, reason)
        }.sortedWith(compareBy<Candidate> { it.rejected != null }.thenBy { rank(it.connection) })

    /** Normalises a typed address: "192.168.1.10" -> "http://192.168.1.10:32400". */
    fun manualUri(input: String): String? {
        val t = input.trim().trimEnd('/')
        if (t.isEmpty()) return null
        val withScheme = if (t.startsWith("http://", true) || t.startsWith("https://", true)) t else "http://$t"
        val hostPart = withScheme.substringAfter("://")
        if (hostPart.isEmpty() || hostPart.contains(' ')) return null
        val hasPort = Regex(""":\d+$""").containsMatchIn(hostPart.substringBefore('/'))
        return if (hasPort || hostPart.contains('/')) withScheme else "$withScheme:32400"
    }
}
