package dev.cinemaengine.engine.diagnostics

/** Every playback failure is reported in exactly one of these categories. */
enum class FailureCategory(val label: String) {
    NETWORK("Network or HTTP error"),
    TRANSCODED_SOURCE("Transcoded source rejected"),
    CONTAINER("Container parsing error"),
    TIMEOUT("Timed out"),
    VIDEO_DECODER("Video decoder error"),
    AUDIO_INIT("Audio initialisation error"),
    AUDIO_WRITE("Audio write error"),
    UNSUPPORTED_MEDIA("Unsupported media format"),
    NO_VALIDATED_METHOD("No validated bitstream method"),
    BUFFER_STARVATION("Buffer starvation"),
    SYNC("Synchronisation error"),
    ROUTING("HDMI/audio routing limitation"),
    INTERNAL("Internal engine error"),
}

data class PlaybackFailure(val category: FailureCategory, val message: String) {
    override fun toString(): String = "${category.label}: $message"
}
