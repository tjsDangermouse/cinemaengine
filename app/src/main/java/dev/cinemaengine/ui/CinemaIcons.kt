package dev.cinemaengine.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * The app's icons: Material icons from material-icons-core where it has them, and the few it
 * lacks drawn from Material Design path data (Apache 2.0) on a 24-unit grid.
 */
object CinemaIcons {
    val Home: ImageVector get() = Icons.Filled.Home
    val Search: ImageVector get() = Icons.Filled.Search
    val Settings: ImageVector get() = Icons.Filled.Settings
    val More: ImageVector get() = Icons.Filled.MoreVert
    val Play: ImageVector get() = Icons.Filled.PlayArrow

    val Film: ImageVector by lazy {
        icon("Film", "M18 4l2 4h-3l-2-4h-2l2 4h-3l-2-4H8l2 4H7L5 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V4h-4z")
    }
    val Tv: ImageVector by lazy {
        icon("Tv", "M21 3H3c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h5v2h8v-2h5c1.1 0 1.99-.9 1.99-2L23 5c0-1.1-.9-2-2-2zm0 14H3V5h18v12z")
    }
    val Pause: ImageVector by lazy { icon("Pause", "M6 19h4V5H6v14zm8-14v14h4V5h-4z") }
    val Rewind: ImageVector by lazy { icon("Rewind", "M11 18V6l-8.5 6 8.5 6zm.5-6l8.5 6V6l-8.5 6z") }
    val Forward: ImageVector by lazy { icon("Forward", "M4 18l8.5-6L4 6v12zm9-12v12l8.5-6L13 6z") }
    val SkipNext: ImageVector by lazy { icon("SkipNext", "M6 18l8.5-6L6 6v12zM16 6v12h2V6h-2z") }
    val SkipPrevious: ImageVector by lazy { icon("SkipPrevious", "M6 6h2v12H6zM9.5 12l8.5 6V6z") }
    val Audio: ImageVector by lazy {
        icon("Audio", "M7 18h2V6H7v12zm4 4h2V2h-2v20zm-8-8h2v-4H3v4zm12 4h2V6h-2v12zm4-8v4h2v-4h-2z")
    }
    val Subtitles: ImageVector by lazy {
        icon("Subtitles", "M20 4H4c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V6c0-1.1-.9-2-2-2zM4 12h4v2H4v-2zm10 6H4v-2h10v2zm6 0h-4v-2h4v2zm0-4H10v-2h10v2z")
    }
    val Restart: ImageVector by lazy {
        icon("Restart", "M12 5V1L7 6l5 5V7c3.31 0 6 2.69 6 6s-2.69 6-6 6-6-2.69-6-6H4c0 4.42 3.58 8 8 8s8-3.58 8-8-3.58-8-8-8z")
    }

    /**
     * A bare "i" (dot and stem). Material's Info is a filled circle with the i cut out, which
     * shows as a dark disc inside the round button once the focused button turns solid gold.
     */
    val Info: ImageVector by lazy {
        icon("Info", "M12 3.6a1.9 1.9 0 1 1 0 3.8a1.9 1.9 0 1 1 0-3.8zM10.35 9.4h3.3V20.4h-3.3z")
    }

    /** Stacked layers: the film's versions (several files for the same title). */
    val Versions: ImageVector by lazy {
        icon("Versions", "M11.99 18.54l-7.37-5.73L3 14.07l9 7 9-7-1.63-1.27-7.38 5.74zM12 16l7.36-5.73L21 9l-9-7-9 7 1.63 1.27L12 16z")
    }

    private fun icon(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
            .build()
}
