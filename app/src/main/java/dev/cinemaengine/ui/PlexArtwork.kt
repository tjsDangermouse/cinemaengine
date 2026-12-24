@file:OptIn(ExperimentalTvMaterial3Api::class)

package dev.cinemaengine.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.Redact
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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

        override fun entryRemoved(evicted: Boolean, key: String, oldValue: ImageBitmap, newValue: ImageBitmap?) {
            if (newValue == null) inMemory.remove(picture(key), key)
        }
    }

    /** "server|path" of each picture in memory (not keepAlpha), with the cache key of its latest copy. */
    private val inMemory = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun picture(key: String): String = key.substringBeforeLast('|')
    private fun keep(key: String, image: ImageBitmap) {
        cache.put(key, image)
        if (!key.endsWith("|alpha")) inMemory[picture(key)] = key
    }

    /** True if this picture is in memory at some width (a card can then fill in at once, see CardFillBudget). */
    fun inMemory(server: PlexServer, path: String): Boolean = inMemory.containsKey("${server.machineId}|$path")

    /**
     * This picture at whatever width is in memory, or null. For a box's first frame, before it
     * knows its size: without it, a poster in memory still showed grey for that frame.
     */
    fun cachedAnyWidth(server: PlexServer, path: String): ImageBitmap? = inMemory["${server.machineId}|$path"]?.let { cache.get(it) }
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

    /** A picture being fetched, and how many are waiting for it. */
    private class Pending { lateinit var job: kotlinx.coroutines.Deferred<ImageBitmap?>; val waiters = java.util.concurrent.atomic.AtomicInteger() }

    /** Pictures being fetched, so a second ask (the film page after its warm-up) waits for the first instead of downloading again. */
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, Pending>()
    private val loads = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)

    /**
     * The picture, from memory, storage or the server, or null if it can't be had. One fetch per
     * picture however many ask; it is called off only when every caller has stopped waiting (cards
     * scrolled away), so a fast scroll doesn't leave a queue of pictures nobody will see.
     */
    suspend fun load(server: PlexServer, path: String, targetWidthPx: Int, keepAlpha: Boolean = false): ImageBitmap? {
        val key = key(server, path, targetWidthPx, keepAlpha)
        while (true) {
            cache.get(key)?.let { shown(key); return it }
            if (key in failed) return null
            val pending = inFlight[key] ?: Pending().let { fresh ->
                fresh.job = loads.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    try { fetch(server, path, targetWidthPx, keepAlpha, key) } finally { inFlight.remove(key, fresh) }
                }
                // A lazy job that lost the race never starts, so it never runs its body.
                inFlight.putIfAbsent(key, fresh)?.also { fresh.job.cancel() } ?: fresh.also { it.job.start() }
            }
            pending.waiters.incrementAndGet()
            try {
                return pending.job.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                val left = pending.waiters.decrementAndGet()
                if (kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.isActive == false) {
                    // This caller stopped waiting; the last one out calls the fetch off.
                    if (left == 0 && !pending.job.isCompleted) { pending.job.cancel(); inFlight.remove(key, pending) }
                    throw e
                }
                // The fetch was called off just as this caller came to it: start another.
                continue
            }
        }
    }

    /** True once [load] has given up on this picture (until restart). */
    fun failed(key: String): Boolean = key in failed

    private suspend fun fetch(server: PlexServer, path: String, targetWidthPx: Int, keepAlpha: Boolean, key: String): ImageBitmap? {
        val stored = disk?.let { d -> withContext(Dispatchers.IO) { d.get(key)?.let { decode(it, targetWidthPx, keepAlpha) } } }
        if (stored != null) return stored.also { keep(key, it) }
        return withContext(io) {
            cache.get(key)?.let { return@withContext it }
            try {
                val (bmp, shrunkBytes) = if (keepAlpha) decodeBitmap(server.imageBytes(path), targetWidthPx, true) to null
                    else download(server, path, targetWidthPx)
                val image = bmp.asImageBitmap()
                keep(key, image)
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

/** The width the title logo is loaded at (the original file, for its transparency), on the film page and the Player. */
const val TITLE_LOGO_WIDTH_PX = 800

/** How long a film page's backdrop and title logo take to fade in when they arrive after the page. */
const val ARTWORK_FADE_MS = 400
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
    fadeIn: Boolean = false,
) {
    // The box's size, noted from layout by a plain Box: BoxWithConstraints builds a separate
    // composition for every picture, ~2 ms a card on the Fire TV with its measuring (23 Dec). The
    // first frame has no size yet; the picture is asked for once it has one.
    var size by remember { mutableStateOf(IntSize.Zero) }
    Box(modifier.onSizeChanged { if (it != size) size = it }) {
        val targetWidthPx = artworkWidthPx(size.width, size.height, imageAspect)
        val key = if (server != null && !path.isNullOrEmpty() && targetWidthPx > 0) PlexImages.key(server, path, targetWidthPx) else null
        // Keyed, so a new picture in the same place never starts from the previous one.
        androidx.compose.runtime.key(key) {
            val first = key?.let { PlexImages.cached(it) }
                ?: if (server != null && !path.isNullOrEmpty()) PlexImages.cachedAnyWidth(server, path) else null
            val bitmap by produceState(first, key) {
                // A copy at another width stands in until the right one is here.
                if (key != null && PlexImages.cached(key) == null) PlexImages.load(server!!, path!!, targetWidthPx)?.let { value = it }
            }
            // [fadeIn]: a picture that arrives after the first frame fades up from nothing; one already
            // in memory is drawn at once. The fade is read in the draw phase, so nothing recomposes.
            val fade = if (fadeIn) remember { androidx.compose.animation.core.Animatable(if (bitmap != null) 1f else 0f) } else null
            if (fade != null) androidx.compose.runtime.LaunchedEffect(bitmap != null) {
                if (bitmap != null) fade.animateTo(1f, androidx.compose.animation.core.tween(ARTWORK_FADE_MS))
            }
            bitmap?.let {
                Image(
                    it, contentDescription = null, contentScale = contentScale, alpha = alpha,
                    modifier = Modifier.fillMaxSize().then(if (fade != null) Modifier.graphicsLayer { this.alpha = fade.value } else Modifier),
                )
            }
        }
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

// The card's caption styles, made once: plain BasicText with a fixed style, not tv-material Text,
// which merges the theme's style for every line. Measuring the two lines cost ~2.8 ms a card (23 Dec).
// Each line as tall as its text needs (Poppins is about 1.45 times its size): until 24 Dec both
// lines were 24 sp, the theme's body text, which left an empty line's worth below the year.
private val CardTitle = TextStyle(fontFamily = Poppins, fontSize = 13.sp, lineHeight = 19.sp, letterSpacing = 0.5.sp, color = Palette.Text)
private val CardTitleFocused = CardTitle.copy(color = Palette.Accent)
private val CardSubtitle = CardTitle.copy(fontSize = 11.sp, lineHeight = 16.sp, color = Palette.Muted)
/** The caption's padding above and below its two lines. */
private val CardCaptionTop = 6.dp
private val CardCaptionBottom = 7.dp
/** The two caption lines plus their padding; sp is dp at the TV's font scale of 1. */
private val CardCaptionHeight = 19.dp + 16.dp + CardCaptionTop + CardCaptionBottom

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
    // Focus scrolls the card into view by itself. On a TV, Compose puts the focused card at a fixed
    // point (30% in) of the list, clear of its edges, and the room for the zoom is inside the card
    // (roomToGrow), so the first and last rows aren't cut either. A second request here for the card
    // with its room (23 Dec) gave the list two different targets: the scroll stopped, then crept on
    // by the room, which showed as a jiggle after each move.
    // A light card of our own, not tv-material's Surface: building that cost ~1.9 ms a card on the
    // Fire TV (its interaction, colour, border, glow and scale animations, set up for every card),
    // so flying down the library built rows slower than it scrolled (23 Dec). Same look: grows by
    // CARD_FOCUS_SCALE, darker panel and a gold outline when focused, OK or Enter to open.
    val zoom by animateFloatAsState(if (focused) CARD_FOCUS_SCALE else 1f, label = "card zoom")
    // In a grid, a new card is a grey placeholder until its turn to fill in (see CardFillBudget).
    val filled = rememberCardFilled(cached = server != null && PlexImages.inMemory(server, if (wide) item.thumb.ifEmpty { item.backdropPath } else item.posterPath))
    // The focus target comes before the zoom layer, so its bounds are the card's unscaled ones.
    // Inside the layer (as before, 23 Dec) the list scrolled to the card's zoomed bounds, which
    // change as the zoom animates: each move sideways along a row aimed at the new card at 1.0,
    // then followed it as it grew, so the grid bobbed up and down.
    Box(
        modifier.roomToGrow(CARD_FOCUS_SCALE).width(width)
            .onFocusChanged {
                focused = it.hasFocus
                if (it.hasFocus) onFocused()
            }
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .graphicsLayer {
                scaleX = zoom
                scaleY = zoom
                this.shape = shape
                clip = true
            }
            .background(if (focused) Palette.PanelFocused else Palette.Panel)
            .then(if (focused) Modifier.border(3.dp, Palette.Accent, shape) else Modifier),
    ) {
        Column {
            // No clip of its own: the card's shape rounds the corners already, and a top-corners-only
            // clip can't use Android 11's fast clipping, so it slowed every frame of the grid (23 Dec).
            // The picture's height follows the card's laid-out width, not [width]: a grid cell
            // stretches the card wider than [width], and a fixed height then made the 2:3 poster
            // box too short, so Crop cut off its top and bottom (where the title usually is).
            Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 9f else 2f / 3f).background(Palette.Selected)) {
                val path = if (wide) item.thumb.ifEmpty { item.backdropPath } else item.posterPath
                if (filled) PlexArtwork(server, path, if (wide) WIDE else TALL, Modifier.fillMaxSize())
                if (filled && path.isEmpty()) {
                    Text(item.title, fontSize = 14.sp, color = Palette.Muted, modifier = Modifier.align(Alignment.Center).padding(8.dp), maxLines = 4)
                }
                if (filled) CardMarks(item)
            }
            // A fixed height, the two lines' own, so a card keeps its size when it fills in.
            Column(Modifier.fillMaxWidth().height(CardCaptionHeight).padding(start = 8.dp, end = 8.dp, top = CardCaptionTop, bottom = CardCaptionBottom)) {
                if (filled) {
                BasicText(
                    if (wide && item.type == "episode") listOfNotNull(item.episodeCode, item.title).joinToString("  ·  ") else item.title,
                    style = if (focused) CardTitleFocused else CardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val sub = subtitle ?: when (item.type) {
                    "episode" -> item.grandparentTitle
                    "season" -> item.leafCount?.let { "$it episodes" } ?: item.parentTitle
                    "show" -> item.childCount?.let { "$it seasons" } ?: item.year?.toString()
                    "collection" -> item.childCount?.let { "$it titles" } ?: "Collection"
                    else -> item.year?.toString()
                }
                BasicText(sub ?: " ", style = CardSubtitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
