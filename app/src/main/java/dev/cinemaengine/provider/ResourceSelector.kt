package dev.cinemaengine.provider

/**
 * Chooses the original, unmodified resource of an item.
 *
 * Rejected outright:
 *  - DLNA.ORG_CI=1 (the server says it converts the content),
 *  - URLs that point at a transcode endpoint,
 *  - non-HTTP protocols and non-audio/video resources (thumbnails, subtitles).
 * Among the rest, preference order: declared original (CI=0) > byte-seekable > largest size.
 * The largest file is the best guess when nothing is declared, because a server-side conversion
 * of a remux is almost always smaller; that case is reported as UNVERIFIED.
 */
object ResourceSelector {
    // Transcode endpoints and quality parameters only. Deliberately not matching generic words such as
    // "convert": DLNA servers can embed folder or file names in URLs.
    private val TRANSCODE_URL = Regex("""(?i)(/transcode(/|\b)|[?&]transcode=|[?&](quality|maxbitrate|videobitrate|videoresolution)=)""")

    fun evaluate(resources: List<MediaResource>): List<ResourceCandidate> {
        val maxSize = resources.mapNotNull { it.size }.maxOrNull() ?: 0L
        return resources.map { r ->
            val f = r.dlna
            val reject = when {
                !r.protocol.equals("http-get", ignoreCase = true) -> "Not an HTTP resource (${r.protocol.ifEmpty { "no protocolInfo" }})"
                !(r.mimeType.startsWith("video/") || r.mimeType.startsWith("audio/") || r.mimeType == "application/octet-stream" || r.mimeType == "*") ->
                    "Not an audio/video resource (${r.mimeType})"
                f.conversionIndicator == 1 -> "Server marks it converted (DLNA.ORG_CI=1): transcoded"
                TRANSCODE_URL.containsMatchIn(r.url) -> "URL points at a transcode endpoint"
                else -> null
            }
            if (reject != null) {
                ResourceCandidate(r, false, reject, Int.MIN_VALUE)
            } else {
                var score = 0
                val why = mutableListOf<String>()
                if (f.conversionIndicator == 0) { score += 1000; why += "declared original (CI=0)" } else why += "no conversion flag"
                if (f.byteSeek == true) { score += 100; why += "byte-seekable" }
                if (r.size != null && r.size > 0) {
                    score += 10
                    if (r.size == maxSize) { score += 50; why += "largest" }
                }
                ResourceCandidate(r, true, why.joinToString(", "), score)
            }
        }
    }

    /** Returns the chosen candidate, or null when nothing acceptable exists. */
    fun choose(candidates: List<ResourceCandidate>): ResourceCandidate? =
        candidates.filter { it.accepted }.maxWithOrNull(compareBy<ResourceCandidate> { it.score }.thenBy { it.resource.size ?: 0L })

    fun evidenceFor(chosen: ResourceCandidate): OriginalEvidence =
        if (chosen.resource.dlna.conversionIndicator == 0) OriginalEvidence.DECLARED_ORIGINAL else OriginalEvidence.UNVERIFIED
}
