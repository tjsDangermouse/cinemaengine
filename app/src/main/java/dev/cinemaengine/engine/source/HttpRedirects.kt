package dev.cinemaengine.engine.source

import java.io.IOException
import java.net.URL

/**
 * Redirects of requests that carry the user's Plex token. The platform follows a redirect to any
 * host and sends our headers along, so a server could pass the token on to someone else. Requests
 * with a token therefore follow redirects themselves, and only on the server they were sent to.
 */
object HttpRedirects {
    const val MAX_HOPS = 5
    private const val TOKEN_HEADER = "X-Plex-Token"

    fun carriesToken(headers: Map<String, String>): Boolean = headers.keys.any { it.equals(TOKEN_HEADER, ignoreCase = true) }

    fun isRedirect(code: Int): Boolean = code in 301..303 || code == 307 || code == 308

    /** Same scheme, host and port. */
    fun sameServer(a: URL, b: URL): Boolean =
        a.protocol.equals(b.protocol, ignoreCase = true) && a.host.equals(b.host, ignoreCase = true) && port(a) == port(b)

    /**
     * Where a redirect from [url] to [location] leads. Throws when that is another server. The
     * result is [url]'s own scheme, host and port with the new path, so an address that two URL
     * parsers read differently still can't lead anywhere else.
     */
    fun next(url: String, location: String?): String {
        val from = URL(url)
        if (location.isNullOrBlank()) throw IOException("The server sent a redirect without an address")
        val to = try {
            URL(from, location)
        } catch (e: IOException) {
            throw IOException("The server sent a redirect to an address that can't be read")
        }
        if (!sameServer(from, to)) {
            throw IOException(
                "The server redirected to another server (${to.protocol}://${to.host}:${port(to)}). Not followed, to protect your Plex sign-in",
            )
        }
        return URL(from.protocol, from.host, from.port, to.file.let { if (it.startsWith("/")) it else "/$it" }).toString()
    }

    private fun port(u: URL): Int = if (u.port > 0) u.port else u.defaultPort
}
