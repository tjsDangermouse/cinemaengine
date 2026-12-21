package dev.cinemaengine.engine.diagnostics

/** Removes credentials from anything that might reach the UI, logs or exported files. */
object Redact {
    private val tokenParam = Regex("""(?i)([?&](?:x-plex-token|token|access_token|api_key|apikey|auth)=)[^&#\s]*""")
    private val userInfo = Regex("""(?i)(\b[a-z][a-z0-9+.-]*://)[^/@\s]+@""")
    private val plexHeader = Regex("""(?i)(x-plex-token\s*[:=]\s*)[^\s,;&]+""")

    fun url(url: String): String = text(url) ?: ""

    fun text(input: String?): String? {
        if (input == null) return null
        var s = tokenParam.replace(input) { it.groupValues[1] + "REDACTED" }
        s = userInfo.replace(s) { it.groupValues[1] + "REDACTED@" }
        s = plexHeader.replace(s) { it.groupValues[1] + "REDACTED" }
        return s
    }
}
