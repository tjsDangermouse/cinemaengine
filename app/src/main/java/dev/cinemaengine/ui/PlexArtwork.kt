@file:OptIn(ExperimentalTvMaterial3Api::class)

package dev.cinemaengine.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.Redact
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Plex artwork. Images are fetched from their own URL (Plex's image resizer is deliberately not
 * used: CinemaEngine never calls a transcode endpoint) and decoded at reduced size, RGB 565, into
 * a 40 MB memory cache. At most four downloads run at once; failures are remembered so a broken
 * image is not fetched again on every recomposition.
 */
object PlexImages {
    private val cache = object : LruCache<String, ImageBitmap>(40 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = (value.width * value.height * 2) / 1024
    }
    private val failed = java.util.Collections.synchronizedSet(HashSet<String>())
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(4)

    fun cached(key: String): ImageBitmap? = cache.get(key)

    suspend fun load(server: PlexServer, path: String, targetWidthPx: Int): ImageBitmap? {
        val key = "${server.machineId}|$path|$targetWidthPx"
        cache.get(key)?.let { return it }
        if (key in failed) return null
        return withContext(io) {
            cache.get(key)?.let { return@withContext it }
            try {
                val bytes = server.imageBytes(path)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetWidthPx) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
                    ?: throw IllegalArgumentException("not a decodable image (${bytes.size} bytes)")
                cache.put(key, bmp)
                bmp
            } catch (e: Exception) {
                failed += key
                DiagnosticsLog.d("plex", "Artwork not loaded: ${Redact.text(e.message)}", mapOf("path" to path.substringBefore('?')))
                null
            }
        }
    }
}

/** Artwork from the server; a plain panel until (or unless) it loads. */
@Composable
fun PlexArtwork(
    server: PlexServer?,
    path: String?,
    targetWidthPx: Int,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alpha: Float = 1f,
) {
    val key = if (server != null && !path.isNullOrEmpty()) "${server.machineId}|$path|$targetWidthPx" else null
    val bitmap by produceState(key?.let { PlexImages.cached(it) }, key) {
        if (server != null && !path.isNullOrEmpty() && value == null) value = PlexImages.load(server, path, targetWidthPx)
    }
    Box(modifier) {
        bitmap?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = contentScale, alpha = alpha) }
    }
}

/**
 * A focusable poster (or a 16:9 still when [wide]) with title, subtitle, a progress bar for a
 * resume point and a mark for watched items.
 */
@Composable
fun PlexCard(
    server: PlexServer?,
    item: PlexItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
    width: Dp = if (wide) 250.dp else 150.dp,
    subtitle: String? = null,
    onFocused: () -> Unit = {},
) {
    val shape = RoundedCornerShape(8.dp)
    var focused by remember { mutableStateOf(false) }
    val imageHeight = if (wide) width * 9 / 16 else width * 3 / 2
    Surface(
        onClick = onClick,
        modifier = modifier.width(width).onFocusChanged {
            focused = it.hasFocus
            if (it.hasFocus) onFocused()
        },
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (focused) Palette.PanelFocused else Palette.Panel,
            contentColor = if (focused) Palette.Accent else Palette.Text,
            focusedContainerColor = Palette.PanelFocused,
            focusedContentColor = Palette.Accent,
            pressedContainerColor = Palette.PanelFocused,
            pressedContentColor = Palette.Accent,
        ),
        border = ClickableSurfaceDefaults.border(
            border = if (focused) Border(BorderStroke(3.dp, Palette.Accent), shape = shape) else Border.None,
            focusedBorder = Border(BorderStroke(3.dp, Palette.Accent), shape = shape),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
    ) {
        Column {
            Box(Modifier.fillMaxWidth().height(imageHeight).clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)).background(Palette.Selected)) {
                val path = if (wide) item.thumb.ifEmpty { item.backdropPath } else item.posterPath
                PlexArtwork(server, path, if (wide) 480 else 300, Modifier.fillMaxSize())
                if (path.isEmpty()) {
                    Text(item.title, fontSize = 14.sp, color = Palette.Muted, modifier = Modifier.align(Alignment.Center).padding(8.dp), maxLines = 4)
                }
                item.progress?.let { p ->
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Palette.Background.copy(alpha = 0.7f))) {
                        Box(Modifier.fillMaxWidth(p).height(4.dp).background(Palette.Accent))
                    }
                }
                if (item.watched && item.progress == null) {
                    Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp).clip(RoundedCornerShape(11.dp)).background(Palette.Accent)) {
                        Text("✓", fontSize = 13.sp, color = Palette.Background, modifier = Modifier.align(Alignment.Center))
                    }
                }
            }
            Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                Text(
                    if (wide && item.type == "episode") listOfNotNull(item.episodeCode, item.title).joinToString("  ·  ") else item.title,
                    fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val sub = subtitle ?: when (item.type) {
                    "episode" -> item.grandparentTitle
                    "season" -> item.leafCount?.let { "$it episodes" } ?: item.parentTitle
                    "show" -> item.childCount?.let { "$it seasons" } ?: item.year?.toString()
                    "collection" -> item.childCount?.let { "$it titles" } ?: "Collection"
                    else -> item.year?.toString()
                }
                Text(sub ?: " ", fontSize = 11.sp, color = Palette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
