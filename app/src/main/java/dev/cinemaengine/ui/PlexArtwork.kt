@file:OptIn(ExperimentalTvMaterial3Api::class)

package dev.cinemaengine.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.constrainHeight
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Plex artwork, looked for in three places in turn:
 *  1. a 40 MB memory cache of decoded pictures (RGB 565, card-sized);
 *  2. the storage cache ([ArtworkDiskCache], card-sized JPEGs, kept across restarts);
 *  3. the server: shrunk to card size by Plex's image shrinker ([PlexImageResize]), or, if the
 *     server can't shrink it, the full-size original, shrunk here.
 * Pictures with transparency (title logos, [keepAlpha]) skip the shrinker, whose answer is a JPEG,
 * and are decoded and stored with their alpha channel (ARGB 8888, PNG).
 * At most four downloads run at once; storage reads don't wait behind them. Failures are
 * remembered so a broken image is not fetched again on every recomposition.
 */
object PlexImages {
    private val cache = object : LruCache<String, ImageBitmap>(40 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            (value.width * value.height * (if (value.config == androidx.compose.ui.graphics.ImageBitmapConfig.Argb8888) 4 else 2)) / 1024
    }
    private val failed = java.util.Collections.synchronizedSet(HashSet<String>())
    /** Servers whose image shrinker failed while the original image loaded: originals only, until restart. */
    private val noShrinker = java.util.Collections.synchronizedSet(HashSet<String>())
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(4)
    @Volatile private var disk: ArtworkDiskCache? = null

    /** Keys whose stored file was marked as shown in this run (once each is enough). */
    private val touched = java.util.Collections.synchronizedSet(HashSet<String>())
    private val background = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "artwork-cache").apply { isDaemon = true } }
    @Volatile private var lastTrimMs = 0L

    /** Turns on the storage cache, in the app's cache folder. Called once at app start. */
    fun init(context: Context) {
        disk = ArtworkDiskCache(File(context.cacheDir, "artwork"))
        trimIfDue()
    }

    /**
     * Clears out stored pictures not shown for 30 days. Runs at app start and at most once a
     * day after that (the app can stay open for days on a TV), in the background.
     */
    private fun trimIfDue() {
        val d = disk ?: return
        val t = System.currentTimeMillis()
        if (t - lastTrimMs < 24L * 60 * 60 * 1000) return
        lastTrimMs = t
        touched.clear()
        background.execute {
            val n = d.trim()
            if (n > 0) DiagnosticsLog.d("plex", "Artwork cache: $n unused pictures deleted", mapOf("bytes" to d.sizeBytes()))
        }
    }

    fun cached(key: String): ImageBitmap? = cache.get(key)?.also { shown(key) }

    /** A picture drawn from memory still counts as shown, so its stored copy doesn't expire. */
    private fun shown(key: String) {
        val d = disk ?: return
        trimIfDue()
        if (touched.add(key)) background.execute { d.touch(key) }
    }

    fun key(server: PlexServer, path: String, targetWidthPx: Int, keepAlpha: Boolean = false): String =
        "${server.machineId}|$path|$targetWidthPx" + if (keepAlpha) "|alpha" else ""

    suspend fun load(server: PlexServer, path: String, targetWidthPx: Int, keepAlpha: Boolean = false): ImageBitmap? {
        val key = key(server, path, targetWidthPx, keepAlpha)
        cache.get(key)?.let { shown(key); return it }
        if (key in failed) return null
        val stored = disk?.let { d -> withContext(Dispatchers.IO) { d.get(key)?.let { decode(it, targetWidthPx, keepAlpha) } } }
        if (stored != null) return stored.also { cache.put(key, it) }
        return withContext(io) {
            cache.get(key)?.let { return@withContext it }
            try {
                val (bmp, shrunkBytes) = if (keepAlpha) decodeBitmap(server.imageBytes(path), targetWidthPx, true) to null
                    else download(server, path, targetWidthPx)
                val image = bmp.asImageBitmap()
                cache.put(key, image)
                disk?.put(key, shrunkBytes ?: if (keepAlpha) png(bmp) else jpeg(bmp))
                image
            } catch (e: Exception) {
                failed += key
                DiagnosticsLog.d("plex", "Artwork not loaded: ${Redact.text(e.message)}", mapOf("path" to path.substringBefore('?')))
                null
            }
        }
    }

    /** The picture, and the server's shrunk bytes when it came from the shrinker (stored as they are). */
    private fun download(server: PlexServer, path: String, targetWidthPx: Int): Pair<Bitmap, ByteArray?> {
        if (server.machineId !in noShrinker) {
            val shrunk = try {
                server.resizedImageBytes(path, targetWidthPx)?.let { bytes -> decodeBitmap(bytes, targetWidthPx) to bytes }
            } catch (e: Exception) {
                val original = decodeBitmap(server.imageBytes(path), targetWidthPx)
                // The original loaded, so the server is fine but its shrinker isn't: stop asking it.
                if (noShrinker.add(server.machineId)) {
                    DiagnosticsLog.w("plex", "Image shrinker not available on ${server.name}; downloading full-size artwork instead: ${Redact.text(e.message)}")
                }
                return original to null
            }
            if (shrunk != null) return shrunk
        }
        return decodeBitmap(server.imageBytes(path), targetWidthPx) to null
    }

    private fun decode(bytes: ByteArray, targetWidthPx: Int, keepAlpha: Boolean = false): ImageBitmap? =
        runCatching { decodeBitmap(bytes, targetWidthPx, keepAlpha).asImageBitmap() }.getOrNull()

    /** Decodes at [targetWidthPx] wide (never enlarged), RGB 565, or ARGB 8888 to [keepAlpha]. */
    private fun decodeBitmap(bytes: ByteArray, targetWidthPx: Int, keepAlpha: Boolean = false): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetWidthPx) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (keepAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: throw IllegalArgumentException("not a decodable image (${bytes.size} bytes)")
        if (bmp.width <= targetWidthPx * 11 / 10) return bmp
        val h = (bmp.height.toLong() * targetWidthPx / bmp.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, targetWidthPx, h, true).also { if (it !== bmp) bmp.recycle() }
    }

    private fun png(bmp: Bitmap): ByteArray =
        ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    private fun jpeg(bmp: Bitmap): ByteArray =
        ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray()
}

/** The shape of a poster or headshot (width ÷ height). */
const val TALL = 2f / 3f
/** The shape of a backdrop or episode still (width ÷ height). */
const val WIDE = 16f / 9f

/**
 * Artwork from the server, asked for at the size it is drawn; a plain panel until (or unless) it
 * loads. [imageAspect] is the picture's own shape ([TALL] or [WIDE]): with [ContentScale.Crop] it
 * must cover the box, so a box taller than the picture's shape needs a wider picture.
 */
@Composable
fun PlexArtwork(
    server: PlexServer?,
    path: String?,
    imageAspect: Float,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alpha: Float = 1f,
) {
    BoxWithConstraints(modifier) {
        val boxW = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
        val boxH = if (constraints.hasBoundedHeight) constraints.maxHeight else 0
        val targetWidthPx = artworkWidthPx(boxW, boxH, imageAspect)
        val key = if (server != null && !path.isNullOrEmpty() && targetWidthPx > 0) PlexImages.key(server, path, targetWidthPx) else null
        // Keyed, so a new picture in the same place never starts from the previous one.
        val bitmap by androidx.compose.runtime.key(key) {
            produceState(key?.let { PlexImages.cached(it) }, key) {
                if (key != null && value == null) value = PlexImages.load(server!!, path!!, targetWidthPx)
            }
        }
        bitmap?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = contentScale, alpha = alpha) }
    }
}

/**
 * The width to ask for: enough to cover a [boxW] x [boxH] pixel box with a picture of
 * [imageAspect], rounded up to 64 px (near-equal cards share one copy), at most 1920; 0 before
 * the box has a size.
 */
fun artworkWidthPx(boxW: Int, boxH: Int, imageAspect: Float): Int {
    val need = maxOf(boxW, kotlin.math.ceil(boxH * imageAspect).toInt())
    if (need <= 0) return 0
    return ((need + 63) / 64 * 64).coerceAtMost(1920)
}

/** How much a [PlexCard] grows when focused. */
const val CARD_FOCUS_SCALE = 1.06f

/**
 * The room (px) above and below a card [heightPx] tall that grows by [scale] about its centre when
 * focused, plus [extraPx] for the edge of the outline.
 */
fun focusRoomPx(heightPx: Int, scale: Float, extraPx: Int): Int =
    if (heightPx <= 0 || scale <= 1f) extraPx.coerceAtLeast(0)
    else kotlin.math.ceil(heightPx * (scale - 1f) / 2f).toInt() + extraPx.coerceAtLeast(0)

/**
 * Leaves room above and below a card for its focus zoom, in the card's own bounds. A scrolling
 * list clips to its edges, so without it the top of a tall focused card (a full-width 2:3 poster
 * in a grid) was cut off. The room follows the card's measured height.
 */
fun Modifier.roomToGrow(scale: Float, extra: Dp = 2.dp): Modifier = layout { measurable, constraints ->
    val card = measurable.measure(constraints.copy(minHeight = 0))
    val room = focusRoomPx(card.height, scale, extra.roundToPx())
    val height = constraints.constrainHeight(card.height + 2 * room)
    layout(card.width, height) { card.place(0, (height - card.height) / 2) }
}

/**
 * A focusable poster (or a 16:9 still when [wide]) with title, subtitle, a progress bar for a
 * resume point and a mark for watched items.
 */
@OptIn(ExperimentalFoundationApi::class)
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
    // Focus scrolls only the card itself into view; this asks the list to show the room around it
    // as well, so the grown card is never left against (and cut by) the list's edge.
    val wholeCard = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    Surface(
        onClick = onClick,
        modifier = modifier.bringIntoViewRequester(wholeCard).roomToGrow(CARD_FOCUS_SCALE).width(width).onFocusChanged {
            focused = it.hasFocus
            if (it.hasFocus) {
                onFocused()
                scope.launch { wholeCard.bringIntoView() }
            }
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
        scale = ClickableSurfaceDefaults.scale(focusedScale = CARD_FOCUS_SCALE),
    ) {
        Column {
            // The picture's height follows the card's laid-out width, not [width]: a grid cell
            // stretches the card wider than [width], and a fixed height then made the 2:3 poster
            // box too short, so Crop cut off its top and bottom (where the title usually is).
            Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 9f else 2f / 3f).clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)).background(Palette.Selected)) {
                val path = if (wide) item.thumb.ifEmpty { item.backdropPath } else item.posterPath
                PlexArtwork(server, path, if (wide) WIDE else TALL, Modifier.fillMaxSize())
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
