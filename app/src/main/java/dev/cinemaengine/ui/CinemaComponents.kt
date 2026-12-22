@file:OptIn(ExperimentalTvMaterial3Api::class)

package dev.cinemaengine.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexMedia
import dev.cinemaengine.provider.plex.PlexServer

/*
 * Building blocks of the home cinema screens: the full-bleed backdrop, technical badges, artwork
 * cards and the pill-shaped action buttons. Debug and test screens keep using FocusButton.
 */

/**
 * A film's backdrop across the screen, cross-fading when [path] changes, darkened on the left and
 * at the bottom so text and rows on top stay readable.
 */
@Composable
fun HeroBackdrop(server: PlexServer?, path: String?, modifier: Modifier = Modifier, dim: Float = 1f) {
    Box(modifier) {
        Crossfade(path, animationSpec = tween(450), label = "backdrop") { p ->
            PlexArtwork(server, p, 1920, Modifier.fillMaxSize())
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(
                    0f to Palette.Background.copy(alpha = 0.97f * dim),
                    0.38f to Palette.Background.copy(alpha = 0.78f * dim),
                    0.75f to Palette.Background.copy(alpha = 0.12f * dim),
                    1f to Color.Transparent,
                ),
            ),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to Palette.Background.copy(alpha = 0.35f * dim),
                    0.25f to Color.Transparent,
                    0.6f to Palette.Background.copy(alpha = 0.55f),
                    1f to Palette.Background,
                ),
            ),
        )
    }
}

/** A small outlined label such as "4K", "Dolby Vision" or "TrueHD 7.1". [strong] fills it. */
@Composable
fun Badge(text: String, strong: Boolean = false) {
    val shape = RoundedCornerShape(4.dp)
    Text(
        text, fontSize = 11.sp, letterSpacing = 0.6.sp, fontWeight = FontWeight.Medium,
        color = if (strong) Palette.Background else Palette.Text.copy(alpha = 0.85f),
        maxLines = 1,
        modifier = Modifier
            .then(if (strong) Modifier.background(Palette.Accent.copy(alpha = 0.92f), shape) else Modifier.border(BorderStroke(1.dp, Palette.Text.copy(alpha = 0.35f)), shape))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

/** The film's picture and sound as outlined tags ("4K UHD", "Dolby Vision", "Dolby Atmos"), on the film page and the Player. */
@Composable
fun TechTags(tags: List<String>, modifier: Modifier = Modifier) {
    if (tags.isEmpty()) return
    val shape = RoundedCornerShape(6.dp)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        tags.forEach { t ->
            Text(
                t, fontSize = 13.sp, letterSpacing = 0.4.sp, fontWeight = FontWeight.Medium, color = Palette.TechLine, maxLines = 1,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.35f), shape)
                    .border(BorderStroke(1.dp, Palette.TechLine.copy(alpha = 0.7f)), shape)
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
fun BadgeRow(badges: List<Pair<String, Boolean>>, modifier: Modifier = Modifier) {
    if (badges.isEmpty()) return
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        badges.forEach { (t, strong) -> Badge(t, strong) }
    }
}

/** Badges from the summary Plex gives in lists (resolution, codecs, channels). */
fun mediaBadges(media: PlexMedia?): List<Pair<String, Boolean>> {
    val m = media ?: return emptyList()
    return listOfNotNull(
        when (m.videoResolution.lowercase()) {
            "" -> null
            "4k" -> "4K" to true
            "sd" -> "SD" to false
            else -> "${m.videoResolution}p" to false
        },
        m.videoCodec.uppercase().takeIf { it.isNotEmpty() }?.let { (if (it == "H265") "HEVC" else it) to false },
        listOfNotNull(
            when (m.audioCodec.lowercase()) {
                "" -> null
                "truehd" -> "TrueHD"
                "eac3" -> "E-AC3"
                "ac3" -> "Dolby Digital"
                "dca", "dts" -> "DTS"
                "pcm" -> "LPCM"
                else -> m.audioCodec.uppercase()
            },
            m.audioChannels?.let { PlexMedia.channelsLabel(it) },
        ).joinToString(" ").takeIf { it.isNotEmpty() }?.let { it to false },
    )
}

/** "2024  ·  2 h 46 min  ·  12A" for films; "S2E5  ·  45 min" for episodes. */
fun itemMetaLine(item: PlexItem): String = listOfNotNull(
    item.episodeCode,
    item.year?.toString().takeIf { item.type != "episode" },
    item.durationMs?.takeIf { it >= 60_000 }?.let {
        val m = it / 60_000
        if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
    },
    item.contentRating.takeIf { it.isNotEmpty() },
    item.genres.take(2).joinToString(", ").takeIf { it.isNotEmpty() && item.type != "episode" },
).joinToString("   ·   ")

/**
 * Artwork-only card for the home rows: a poster, or a 16:9 still when [wide]. The title is shown
 * by the screen (in the hero); a card without artwork shows its title instead.
 */
@Composable
fun ArtworkCard(
    server: PlexServer?,
    item: PlexItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
    width: Dp = if (wide) 232.dp else 128.dp,
    onFocused: () -> Unit = {},
) {
    val shape = RoundedCornerShape(6.dp)
    var focused by remember { mutableStateOf(false) }
    val focusedBorder = Border(BorderStroke(3.dp, Palette.Accent), shape = shape)
    Surface(
        onClick = onClick,
        modifier = modifier.width(width).height(if (wide) width * 9 / 16 else width * 3 / 2).onFocusChanged {
            focused = it.hasFocus
            if (it.hasFocus) onFocused()
        },
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Palette.Panel, focusedContainerColor = Palette.Panel, pressedContainerColor = Palette.Panel,
        ),
        border = ClickableSurfaceDefaults.border(border = if (focused) focusedBorder else Border.None, focusedBorder = focusedBorder),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
    ) {
        val path = if (wide) item.thumb.ifEmpty { item.backdropPath } else item.posterPath
        Text(
            if (wide && item.type == "episode") item.grandparentTitle.ifEmpty { item.title } else item.title,
            fontSize = 13.sp, color = Palette.Muted, textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.Center).padding(10.dp),
        )
        PlexArtwork(server, path, if (wide) 480 else 300, Modifier.fillMaxSize())
        CardMarks(item)
    }
}

/** "1h 17m", "42m". */
fun shortDuration(ms: Long): String {
    if (ms in 0 until 60_000) return "${ms / 1000}s"
    val m = (ms / 60_000).coerceAtLeast(0)
    return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
}

/** The picture for a landscape card: an episode's own still, else the film's backdrop. */
private fun stillPath(item: PlexItem): String = when (item.type) {
    "episode" -> item.thumb.ifEmpty { item.backdropPath }
    else -> item.backdropPath.ifEmpty { item.thumb }
}

/** "4m remaining" from the resume point, or null without one. */
fun remainingLine(item: PlexItem): String? {
    val offset = item.viewOffsetMs?.takeIf { it > 0 } ?: return null
    val total = item.durationMs ?: return null
    return "${shortDuration((total - offset).coerceAtLeast(0))} remaining"
}

/**
 * The dark, rounded, clickable card of the Home rows. Focused, it gets a gold outline and grows a
 * little.
 */
@Composable
private fun HomeCard(
    onClick: () -> Unit,
    modifier: Modifier,
    onFocused: () -> Unit,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(9.dp)
    var focused by remember { mutableStateOf(false) }
    val focusedBorder = Border(BorderStroke(2.5.dp, Palette.Accent), shape = shape)
    Surface(
        onClick = onClick,
        modifier = modifier.onFocusChanged {
            focused = it.hasFocus
            if (it.hasFocus) onFocused()
        },
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Palette.Card, focusedContainerColor = Palette.CardFocused, pressedContainerColor = Palette.CardFocused,
            contentColor = Palette.Text, focusedContentColor = Palette.Text, pressedContentColor = Palette.Text,
        ),
        border = ClickableSurfaceDefaults.border(border = if (focused) focusedBorder else Border.None, focusedBorder = focusedBorder),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
    ) { content() }
}

/** A card's picture, or its title in grey until (or unless) the picture loads. */
@Composable
private fun CardPicture(server: PlexServer?, item: PlexItem, modifier: Modifier) {
    Box(modifier.background(Palette.Panel)) {
        Text(
            item.title, fontSize = 12.sp, color = Palette.Muted, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.Center).padding(10.dp),
        )
        PlexArtwork(server, stillPath(item), 640, Modifier.fillMaxSize())
        if (item.watched && item.progress == null) {
            Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp).clip(RoundedCornerShape(10.dp)).background(Palette.Accent)) {
                Text("✓", fontSize = 12.sp, color = Palette.Background, modifier = Modifier.align(Alignment.Center))
            }
        }
    }
}

/** The title a card shows: the show's name for an episode. */
private fun cardTitle(item: PlexItem): String =
    if (item.type == "episode") item.grandparentTitle.ifEmpty { item.title } else item.title

/**
 * A Continue watching card: the still on the left, then the title, the time left
 * ("4m remaining") and a gold progress bar.
 */
@Composable
fun ContinueCard(
    server: PlexServer?,
    item: PlexItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 600.dp,
    onFocused: () -> Unit = {},
) {
    HomeCard(onClick, modifier.width(width).height(112.dp), onFocused) {
        Row(Modifier.fillMaxSize()) {
            CardPicture(
                server, item,
                Modifier.padding(4.dp).fillMaxHeight().weight(0.49f).clip(RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp)),
            )
            androidx.compose.foundation.layout.Column(
                Modifier.weight(0.51f).fillMaxHeight().padding(start = 18.dp, end = 20.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    cardTitle(item), fontSize = 19.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val sub = listOfNotNull(item.episodeCode, remainingLine(item)).joinToString("  ·  ").ifEmpty { null }
                    ?: item.durationMs?.takeIf { it >= 60_000 }?.let { shortDuration(it) }
                if (sub != null) Text(sub, fontSize = 14.sp, color = Palette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
                item.progress?.let { p ->
                    Box(Modifier.padding(top = 14.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Palette.Text.copy(alpha = 0.16f))) {
                        Box(Modifier.fillMaxWidth(p).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Palette.Accent))
                    }
                }
            }
        }
    }
}

/**
 * A Recently added card: a wide still with the title and the year (an episode's code) on the
 * card below it.
 */
@Composable
fun StillCard(
    server: PlexServer?,
    item: PlexItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 293.dp,
    onFocused: () -> Unit = {},
) {
    HomeCard(onClick, modifier.width(width), onFocused) {
        androidx.compose.foundation.layout.Column {
            CardPicture(server, item, Modifier.fillMaxWidth().height(width * 0.37f).clip(RoundedCornerShape(topStart = 9.dp, topEnd = 9.dp)))
            androidx.compose.foundation.layout.Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp)) {
                Text(
                    cardTitle(item), fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val sub = if (item.type == "episode") listOfNotNull(item.episodeCode, item.title.takeIf { it.isNotEmpty() }).joinToString("  ·  ") else item.year?.toString()
                Text(sub ?: " ", fontSize = 12.sp, color = Palette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * A cast member on the film page: a round headshot (their initials until, or unless, it loads),
 * the name and the character. Focusable so the D-pad can scroll the row; choosing it does nothing yet.
 */
@Composable
fun PersonCard(server: PlexServer?, person: dev.cinemaengine.provider.plex.PlexPerson, modifier: Modifier = Modifier, width: Dp = 128.dp) {
    HomeCard({}, modifier.width(width), {}) {
        androidx.compose.foundation.layout.Column(
            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 10.dp, start = 8.dp, end = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(width * 0.66f).clip(androidx.compose.foundation.shape.CircleShape).background(Palette.Panel)) {
                val initials = person.name.split(' ').filter { it.isNotEmpty() }.let { w -> listOfNotNull(w.firstOrNull(), w.drop(1).lastOrNull()) }
                    .joinToString("") { it.take(1).uppercase() }
                Text(initials, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Palette.Muted, modifier = Modifier.align(Alignment.Center))
                PlexArtwork(server, person.thumb.ifEmpty { null }, 200, Modifier.fillMaxSize())
            }
            Text(
                person.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center, lineHeight = 16.sp, modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                person.role.ifEmpty { " " }, fontSize = 11.sp, color = Palette.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center, lineHeight = 14.sp,
            )
        }
    }
}

/** Resume progress along the bottom, and a tick for watched items. */
@Composable
fun BoxScope.CardMarks(item: PlexItem) {
    item.progress?.let { p ->
        Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color.Black.copy(alpha = 0.6f))) {
            Box(Modifier.fillMaxWidth(p).height(4.dp).background(Palette.Accent))
        }
    }
    if (item.watched && item.progress == null) {
        Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp).clip(RoundedCornerShape(10.dp)).background(Palette.Accent)) {
            Text("✓", fontSize = 12.sp, color = Palette.Background, modifier = Modifier.align(Alignment.Center))
        }
    }
}

/**
 * The home cinema screens' action button. Unfocused it is a quiet dark-grey key; focused it is
 * solid gold with dark text, like the current tab in the top bar, readable from across the room.
 * Icon-only buttons are round.
 */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    primary: Boolean = false,
    enabled: Boolean = true,
    /** The current choice of a group (e.g. the library shown): tinted with the accent. */
    selected: Boolean = false,
    /** A secondary action beside the main ones (e.g. Restart): shorter, with smaller text. */
    compact: Boolean = false,
    /** Read out for an icon-only button (empty [text]). */
    description: String? = null,
) {
    val shape = if (text.isEmpty()) RoundedCornerShape(50) else RoundedCornerShape(9.dp)
    var focused by remember { mutableStateOf(false) }
    Surface(
        onClick = onClick,
        enabled = enabled,
        // Disabled controls are skipped by D-pad navigation instead of trapping focus.
        modifier = modifier.height(if (compact) 34.dp else if (primary) 44.dp else 42.dp).focusProperties { canFocus = enabled }.onFocusChanged { focused = it.hasFocus },
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            // Follows the real focus state too (Surface's own can be missed when focus is requested
            // as a screen appears), so a focused button is never drawn unfocused.
            containerColor = if (focused) Palette.Accent else if (selected) Palette.Accent.copy(alpha = 0.2f) else Palette.Key,
            contentColor = if (focused) Palette.Background else if (selected) Palette.Accent else Palette.Text,
            focusedContainerColor = Palette.Accent,
            focusedContentColor = Palette.Background,
            pressedContainerColor = Palette.Accent,
            pressedContentColor = Palette.Background,
            disabledContainerColor = Palette.Key.copy(alpha = 0.5f),
            disabledContentColor = Palette.Muted.copy(alpha = 0.6f),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
    ) {
        Row(
            Modifier.fillMaxHeight().padding(horizontal = if (text.isEmpty()) (if (compact) 8.dp else 11.dp) else if (compact) 14.dp else if (primary) 28.dp else 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) Icon(icon, contentDescription = text.ifEmpty { description }, modifier = Modifier.size(if (compact) 18.dp else if (text.isEmpty()) 22.dp else 20.dp))
            if (text.isNotEmpty()) {
                Text(
                    text, fontSize = if (compact) 14.sp else 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    modifier = Modifier.padding(start = if (icon != null) (if (compact) 8.dp else 12.dp) else 0.dp),
                )
            }
        }
    }
}

/**
 * One choice in a side panel (audio track, subtitles, version, an action): a dark key with a title
 * and an optional detail line. The current choice has gold text and a tick; the focused row is
 * solid gold with dark text.
 */
@Composable
fun OptionRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    selected: Boolean = false,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(10.dp)
    var focused by remember { mutableStateOf(false) }
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().focusProperties { canFocus = enabled }.onFocusChanged { focused = it.hasFocus },
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (focused) Palette.Accent else Palette.Key,
            contentColor = if (focused) Palette.Background else if (selected) Palette.Accent else Palette.Text,
            focusedContainerColor = Palette.Accent, focusedContentColor = Palette.Background,
            pressedContainerColor = Palette.Accent, pressedContentColor = Palette.Background,
            disabledContainerColor = Palette.Key.copy(alpha = 0.5f), disabledContentColor = Palette.Muted.copy(alpha = 0.6f),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
    ) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!subtitle.isNullOrEmpty()) {
                    Text(subtitle, fontSize = 12.sp, lineHeight = 16.sp, color = if (focused) Palette.Background.copy(alpha = 0.72f) else Palette.Muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
            if (selected) Text("✓", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = if (focused) Palette.Background else Palette.Accent, modifier = Modifier.padding(start = 12.dp))
        }
    }
}

/** A technical fact on a film's page: small muted label over a cream value. [warn] marks a limitation. */
@Composable
fun TechTile(label: String, value: String, modifier: Modifier = Modifier, warn: Boolean = false) {
    androidx.compose.foundation.layout.Column(
        modifier.background(Palette.Key.copy(alpha = 0.72f), RoundedCornerShape(10.dp)).padding(horizontal = 14.dp, vertical = 9.dp),
    ) {
        Text(label.uppercase(), fontSize = 10.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.Medium, color = Palette.Muted, maxLines = 1)
        Text(
            value, fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = if (warn) Palette.Warn else Palette.Text, modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/** Row heading on the home screens. */
@Composable
fun RowHeading(text: String, modifier: Modifier = Modifier) {
    Text(text, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = Palette.Text.copy(alpha = 0.88f), modifier = modifier.padding(bottom = 10.dp))
}
