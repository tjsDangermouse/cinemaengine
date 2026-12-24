@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.cinemaengine.ui.screens

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.cinemaengine.ui.Scrub
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.size
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.tv.material3.Text
import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.video.VideoConfig
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.CinemaIcons
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.LoadingRing
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.PillButton
import dev.cinemaengine.ui.PlexArtwork
import dev.cinemaengine.ui.WIDE
import dev.cinemaengine.ui.hdrDim
import dev.cinemaengine.provider.plex.PlexServer
import androidx.compose.ui.draw.clip
import dev.cinemaengine.ui.TechTags
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long the controls stay up after the last key. */
private const val OVERLAY_MS = 3000L
/** How long the player must have been waiting before the ring appears, so quick seeks show nothing. */
private const val RING_DELAY_MS = 600L

/** The panel open over the film, if any. */
private enum class PlayerPanel {
    INFO, AUDIO, SUBTITLES, VERSIONS;
    /** A list to choose from: the controls stay up beside it (Info is read over the film instead). */
    val choice: Boolean get() = this != INFO
}

/**
 * Full-screen playback. A key press shows a minimal overlay (title, progress, transport); Info
 * opens the full diagnostic panel, which stays until closed so it can be read while the film plays.
 */
@Composable
fun PlayerScreen(vm: AppViewModel) {
    // The status and video stats change every 250 ms. This screen reads only what changes rarely
    // (state, failure, first picture) through derivedStateOf, so it recomposes when those change;
    // the position is read only by the parts that show it (Timeline, TimeLabels, ChapterLabel).
    val statusState = vm.status.collectAsState()
    val videoState = vm.videoStats.collectAsState()
    val playState by remember { derivedStateOf { statusState.value.state } }
    val statusFailure by remember { derivedStateOf { statusState.value.failure?.toString() } }
    val videoFailure by remember { derivedStateOf { videoState.value?.failure?.toString() } }
    val framesShown by remember { derivedStateOf { (videoState.value?.framesRendered ?: 0) > 0 } }
    val pv by vm.playerVideo.collectAsState()
    val error by vm.playerError.collectAsState()
    val session by vm.session.collectAsState()
    val phase by vm.playerPhase.collectAsState()
    val playerFailure by vm.playerFailure.collectAsState()
    val stream by vm.selected.collectAsState()
    val upNext by vm.upNext.collectAsState()
    val server by vm.plex.server.collectAsState()
    var panel by remember { mutableStateOf<PlayerPanel?>(null) }

    var lastKeyMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // The controls hide OVERLAY_MS after the last key: a timer per key press, not a running clock.
    var keyTimeouts by remember { mutableIntStateOf(0) }
    LaunchedEffect(lastKeyMs) {
        val left = OVERLAY_MS - (System.currentTimeMillis() - lastKeyMs)
        if (left > 0) delay(left)
        keyTimeouts++
    }
    val recovering by vm.playerRecovering.collectAsState()
    val failure = error ?: playerFailure?.takeUnless { recovering }?.toString() ?: statusFailure?.takeUnless { recovering } ?: videoFailure
    val paused = playState == AudioEngine.State.PAUSED
    // Back hides the controls while playing (while paused it stops the film); any other key brings them back.
    var dismissed by remember { mutableStateOf(false) }
    // The start is covered (plain black: no ring, no text) until the first picture is up and the
    // sound has started, or something fails. Every wait in the engine is bounded and ends in a
    // failure, so the cover can't stay up for ever. No ring here: the TV blanks for a moment while
    // it switches to the film's mode, which made a ring look as if it came up twice. Seeks and
    // buffering later show the ring over the held frame. Only failures are shown as text.
    var started by remember { mutableStateOf(false) }
    val hasVideo = session?.info?.video?.isNotEmpty() == true
    val firstPicture = !hasVideo || framesShown
    val ready = failure != null ||
        (firstPicture && phase == null && (playState == AudioEngine.State.PLAYING || paused))
    LaunchedEffect(ready) {
        if (ready && !started) {
            started = true
            // The film comes up on its own; a key brings up the controls.
            if (failure == null) lastKeyMs = 0
        }
    }
    keyTimeouts  // read, so the screen recomposes when the timer ends
    val keyRecent = System.currentTimeMillis() - lastKeyMs < OVERLAY_MS
    val overlay = started && (failure != null || (!dismissed && (keyRecent || paused)))
    val playPause = remember { FocusRequester() }
    val audioButton = remember { FocusRequester() }
    val subtitleButton = remember { FocusRequester() }
    val infoButton = remember { FocusRequester() }
    val versionButton = remember { FocusRequester() }
    val timeline = remember { FocusRequester() }
    // Left/Right with the controls hidden open them on the timeline, already scrubbing (as Plex does); Up opens them on the timeline.
    var openOnTimeline by remember { mutableStateOf(false) }
    InitialFocus(if (openOnTimeline) timeline else playPause, overlay)

    // ---- timeline scrubbing (see Scrub): positions are relative to the film's start
    val startUs = session?.info?.startTimeUs ?: 0
    val durUs = session?.info?.durationUs ?: -1
    // Read where it is shown or used (a key press), so reading it doesn't recompose this screen.
    val posUs: () -> Long = { statusState.value.let { st -> ((st.positionUs.takeIf { it >= 0 } ?: st.lastWrittenPtsUs) - startUs).coerceAtLeast(0) } }
    var scrubUs by remember { mutableStateOf<Long?>(null) }
    var scrubRun by remember { mutableStateOf(0) }
    var scrubLastMs by remember { mutableLongStateOf(0L) }
    var scrubSerial by remember { mutableLongStateOf(0L) }
    // After a jump, the bar holds the target until the player has caught up (up to 4 s).
    var jumpedUs by remember { mutableStateOf<Long?>(null) }
    var jumpedAtMs by remember { mutableLongStateOf(0L) }
    fun scrubMove(forward: Boolean, held: Boolean) {
        val t = System.currentTimeMillis()
        scrubRun = if (scrubUs != null && (held || t - scrubLastMs < Scrub.RUN_GAP_MS)) scrubRun + 1 else 0
        scrubUs = Scrub.move(scrubUs ?: posUs(), forward, scrubRun, durUs)
        scrubLastMs = t
        scrubSerial++
    }
    fun scrubCommit() {
        val target = scrubUs ?: return
        vm.seekTo(startUs + target)
        jumpedUs = target
        jumpedAtMs = System.currentTimeMillis()
        scrubUs = null
        scrubRun = 0
    }
    fun scrubCancel() {
        scrubUs = null
        scrubRun = 0
    }
    LaunchedEffect(scrubSerial) {
        if (scrubUs == null) return@LaunchedEffect
        delay(Scrub.COMMIT_AFTER_MS)
        scrubCommit()
    }
    val shownUs: () -> Long = {
        val pos = posUs()
        scrubUs ?: jumpedUs?.takeIf { System.currentTimeMillis() - jumpedAtMs < 4_000 && kotlin.math.abs(pos - it) > 1_500_000 } ?: pos
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    fun closePanel() {
        val from = panel
        panel = null
        lastKeyMs = System.currentTimeMillis()
        // Focus goes back to the button that opened the panel, so the remote keeps working; a
        // frame later, once the panel (which keeps focus while open) has gone.
        scope.launch {
            androidx.compose.runtime.withFrameNanos { }
            runCatching {
                when (from) {
                    PlayerPanel.INFO -> infoButton
                    PlayerPanel.SUBTITLES -> subtitleButton
                    PlayerPanel.VERSIONS -> versionButton
                    else -> audioButton
                }.requestFocus()
            }
        }
    }
    // Back, in order: cancel a scrub, close a panel, cancel Up next, then hide the controls while
    // playing; otherwise (paused, an error showing, or nothing showing) stop the film and go back to where it was
    // started. Handled here on the key itself: with focus inside a panel, Compose swallows Back
    // before it reaches a BackHandler, and with a control focused an unhandled Back only clears the
    // focus, so stopping took a second press (both seen on the emulator). With nothing showing, the
    // app-wide BackHandler stops the film.
    val backIsOurs = scrubUs != null || panel != null || upNext != null || overlay
    fun onBack() {
        if (scrubUs != null) scrubCancel() else if (panel != null) closePanel() else if (upNext != null) vm.cancelUpNext()
        else if (paused || failure != null) vm.back()
        else {
            dismissed = true
            lastKeyMs = 0
        }
    }
    // The Up next card (the credits have started): the controls and any panel give way to it, and
    // its Play now button takes the focus, so OK starts the next episode and Back cancels.
    val upNextPlay = remember { FocusRequester() }
    val upNextShowing = upNext != null
    LaunchedEffect(upNextShowing) {
        if (upNextShowing) {
            scrubCancel()
            panel = null
            dismissed = true
            lastKeyMs = 0
        }
    }
    if (upNextShowing) InitialFocus(upNextPlay, Unit)
    // While the controls are hidden nothing else on screen can take focus, and without a focused
    // node the remote's keys reach nobody: the screen itself holds focus then.
    val root = remember { FocusRequester() }
    LaunchedEffect(overlay, panel, upNextShowing) {
        if (!overlay) openOnTimeline = false
        if (!overlay && panel?.choice != true && !upNextShowing) {
            androidx.compose.runtime.withFrameNanos { }
            runCatching { root.requestFocus() }
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            // A click or tap on the picture shows the controls too (the emulator's mouse).
            .pointerInput(Unit) {
                detectTapGestures {
                    dismissed = false
                    lastKeyMs = System.currentTimeMillis()
                }
            }
            .focusRequester(root)
            .focusable()
            .onPreviewKeyEvent { ev ->
            if (ev.key == Key.Back) {
                // Acted on at key up, like the system's Back; it never counts as "show the controls".
                if (!backIsOurs) return@onPreviewKeyEvent false
                if (ev.type == KeyEventType.KeyUp) onBack()
                return@onPreviewKeyEvent true
            }
            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            if (upNextShowing && !overlay && panel == null) {
                // The card's buttons have the D-pad; the media keys still work, and nothing brings the controls up.
                when (ev.key) {
                    Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause -> { vm.pauseResume(); return@onPreviewKeyEvent true }
                }
                return@onPreviewKeyEvent false
            }
            val hidden = !overlay
            dismissed = false
            lastKeyMs = System.currentTimeMillis()
            // The remote's media keys work whether or not the overlay is showing.
            when (ev.key) {
                Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause -> { vm.pauseResume(); return@onPreviewKeyEvent true }
                Key.MediaFastForward -> { vm.seekBy(30_000_000); return@onPreviewKeyEvent true }
                Key.MediaRewind -> { vm.seekBy(-10_000_000); return@onPreviewKeyEvent true }
            }
            if (hidden && panel == null) {
                // Controls hidden: Left and Right bring them up on the timeline, already moving; Up
                // brings them up on the timeline; any other key (but Back) shows them on Play/Pause.
                when (ev.key) {
                    Key.DirectionLeft, Key.DirectionRight -> {
                        openOnTimeline = true
                        scrubMove(ev.key == Key.DirectionRight, held = false)
                    }
                    Key.DirectionUp -> openOnTimeline = true
                }
                return@onPreviewKeyEvent true
            }
            false
        },
    ) {
        val cfg = pv?.first
        val aspect = if (cfg != null && cfg.width > 0 && cfg.height > 0) cfg.width.toFloat() / cfg.height else 16f / 9f
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) = vm.onVideoSurface(h.surface)
                        override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
                        override fun surfaceDestroyed(h: SurfaceHolder) = vm.onVideoSurface(null)
                    })
                }
            },
            // Sized to the film (e.g. 2.39:1 is letterboxed), not stretched to the screen.
            modifier = Modifier.align(Alignment.Center).aspectRatio(aspect),
        )

        // Everything over the picture (subtitles, controls, panels, Up next, the ring) is dimmed
        // together while the film is HDR, so it doesn't glare. The picture itself is untouched.
        val plan = pv?.second
        val hdr = cfg != null && plan != null && isHdrOutput(cfg, plan)
        Box(Modifier.fillMaxSize().hdrDim(hdr)) {
            SubtitleOverlay(
                vm, cfg?.width ?: 0, cfg?.height ?: 0, aspect,
                controlsShowing = overlay || panel?.choice == true,
            )

            // Once the film has started, while the player waits (seeking, buffering, restarting the
            // sound), the gold ring turns over the held frame once the wait has lasted RING_DELAY_MS. No text: only failures are
            // shown as text.
            val waiting = failure == null && (phase != null || playState == AudioEngine.State.BUFFERING ||
                playState == AudioEngine.State.STARTING || playState == AudioEngine.State.IDLE)
            var showRing by remember { mutableStateOf(false) }
            LaunchedEffect(waiting) {
                showRing = false
                if (waiting) {
                    delay(RING_DELAY_MS)
                    showRing = true
                }
            }
            if (!started) {
                Box(Modifier.fillMaxSize().background(Color.Black))
            } else if (waiting && showRing) {
                LoadingRing(Modifier.align(Alignment.Center))
            }

            // The Info panel stays up while the controls hide again, so it can be read over the film.
            if (overlay || panel?.choice == true) {
                TransportOverlay(
                    vm, failure, paused, playPause, audioButton, subtitleButton, infoButton, versionButton, showTitle = panel != PlayerPanel.INFO,
                    timeline = TimelineState(timeline, shownUs, posUs, durUs, scrubUs, ::scrubMove, ::scrubCommit),
                    onPanel = { if (panel == it) closePanel() else panel = it }, modifier = Modifier.align(Alignment.BottomStart),
                )
            }
            upNext?.let { u ->
                UpNextCard(server, u, upNextPlay, onPlay = { vm.playNextEpisode() }, onCancel = { vm.cancelUpNext() }, Modifier.align(Alignment.BottomEnd))
            }
            when (panel) {
                PlayerPanel.INFO -> InfoPanel(vm, Modifier.align(Alignment.TopEnd))
                PlayerPanel.AUDIO -> AudioPanel(vm, onDone = { closePanel() }, Modifier.align(Alignment.TopEnd))
                PlayerPanel.SUBTITLES -> SubtitlePanel(vm, onDone = { closePanel() }, Modifier.align(Alignment.TopEnd))
                PlayerPanel.VERSIONS -> VersionPanel(vm, onDone = { closePanel() }, Modifier.align(Alignment.TopEnd))
                null -> Unit
            }
        }
    }
}

/**
 * Whether the TV is sent HDR for this film: Dolby Vision on a Dolby Vision decoder, or a PQ
 * (HDR10, and Dolby Vision played as its HDR10 base layer) or HLG picture.
 */
private fun isHdrOutput(c: VideoConfig, p: dev.cinemaengine.engine.video.VideoPlan): Boolean =
    (c.dvProfile != null && p.dvMode == null) || c.isPq || c.isHlg

/**
 * Up next, bottom right over the credits: the next episode's still, code and title, the seconds
 * left before it starts (the countdown waits while paused), Play now and Cancel.
 */
@Composable
private fun UpNextCard(
    server: PlexServer?,
    state: AppViewModel.UpNextState,
    playRequester: FocusRequester,
    onPlay: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier,
) {
    val item = state.item
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier.padding(end = 48.dp, bottom = 48.dp).width(460.dp)
            .background(Palette.Panel.copy(alpha = 0.94f), shape).padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(176.dp).aspectRatio(WIDE).clip(RoundedCornerShape(8.dp)).background(Color.Black)) {
                PlexArtwork(server, item.thumb.ifEmpty { item.backdropPath }, WIDE, Modifier.fillMaxSize())
            }
            Column(Modifier.padding(start = 14.dp)) {
                Text("Up next", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Palette.Accent)
                item.episodeCode?.let { Text(it, fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.padding(top = 2.dp)) }
                Text(item.episodeName, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("Starts in ${state.seconds} s", fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.padding(top = 4.dp))
            }
        }
        Row(Modifier.padding(top = 14.dp).focusGroup(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton("Play now", onPlay, Modifier.focusRequester(playRequester), icon = CinemaIcons.Play, primary = true)
            PillButton("Cancel", onCancel)
        }
    }
}

@Composable
private fun TransportOverlay(
    vm: AppViewModel,
    failure: String?,
    paused: Boolean,
    playPause: FocusRequester,
    audioButton: FocusRequester,
    subtitleButton: FocusRequester,
    infoButton: FocusRequester,
    versionButton: FocusRequester,
    showTitle: Boolean,
    timeline: TimelineState,
    onPanel: (PlayerPanel) -> Unit,
    modifier: Modifier,
) {
    val session by vm.session.collectAsState()
    val startUs = session?.info?.startTimeUs ?: 0
    val durUs = timeline.durationUs
    val chapters = session?.info?.chapters.orEmpty()

    Column(
        modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xD9000000), Color(0xF2000000))))
            .padding(start = 64.dp, end = 64.dp, top = 72.dp, bottom = 36.dp),
    ) {
        // A Plex film shows its title logo (if Plex has one) and its picture and sound tags, as on its page.
        val plexKey by vm.plexPlayingKey.collectAsState()
        val details by vm.plex.details.collectAsState()
        val server by vm.plex.server.collectAsState()
        val selectedAudio by vm.selected.collectAsState()
        val playerVideo by vm.playerVideo.collectAsState()
        val film = plexKey?.let { details[it] }?.takeIf { it.full }
        if (showTitle) Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                TitleLogo(server, film?.item?.logo.orEmpty(), vm.sourceName, Modifier.padding(bottom = 4.dp).height(64.dp).fillMaxWidth(0.4f)) {
                    Text(vm.sourceName, fontSize = 24.sp, fontWeight = FontWeight.Light, color = Palette.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (film != null) {
                    // The sound tag follows the track playing, which the Audio panel can change without telling Plex.
                    val playing = selectedAudio?.let { a -> film.part?.audio?.firstOrNull { it.index == a.index } } ?: film.audio
                    // The resolution is the size of the picture the engine found in the file, once it has opened.
                    val size = playerVideo?.first?.takeIf { it.width > 0 && it.height > 0 }?.let { it.width to it.height }
                    TechTags(techTags(film, null, playing, size), Modifier.padding(top = 6.dp))
                }
            }
            if (chapters.isNotEmpty()) ChapterLabel(vm, Modifier.padding(start = 16.dp))
        }
        Spacer(Modifier.height(10.dp))
        Timeline(
            timeline,
            marks = if (durUs > 0) chapters.map { ((it.startUs - startUs).toFloat() / durUs) }.filter { it > 0.002f && it < 0.998f } else emptyList(),
        )
        TimeLabels(timeline)
        failure?.let {
            // Retry sits with the message, so the row of controls below keeps its width.
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(it, fontSize = 15.sp, color = Palette.Bad, maxLines = 3, modifier = Modifier.weight(1f))
                PillButton("Retry from here", { vm.retryPlayer() }, primary = true)
            }
        }
        Row(Modifier.padding(top = 16.dp).focusGroup(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (chapters.isNotEmpty()) PillButton("", { vm.previousChapter() }, icon = CinemaIcons.SkipPrevious)
            PillButton(
                "", { vm.pauseResume() }, Modifier.focusRequester(playPause),
                icon = if (paused) CinemaIcons.Play else CinemaIcons.Pause, primary = true,
            )
            if (chapters.isNotEmpty()) PillButton("", { vm.nextChapter() }, icon = CinemaIcons.SkipNext)
            Spacer(Modifier.width(24.dp))
            Spacer(Modifier.weight(1f))
            // The same small icons as the film page. Version only for a Plex film with several files.
            if ((plexKey?.let { details[it] }?.item?.media?.size ?: 0) > 1) {
                PillButton("", { onPanel(PlayerPanel.VERSIONS) }, Modifier.focusRequester(versionButton), icon = CinemaIcons.Versions, compact = true, description = "Version")
            }
            PillButton("", { onPanel(PlayerPanel.AUDIO) }, Modifier.focusRequester(audioButton), icon = CinemaIcons.Audio, compact = true, description = "Audio")
            PillButton("", { onPanel(PlayerPanel.SUBTITLES) }, Modifier.focusRequester(subtitleButton), icon = CinemaIcons.Subtitles, compact = true, description = "Subtitles")
            PillButton("", { onPanel(PlayerPanel.INFO) }, Modifier.focusRequester(infoButton), icon = CinemaIcons.Info, compact = true, description = "Info")
        }
    }
}

/** The time played and left, under the timeline. Reads the position, so it recomposes with it. */
@Composable
private fun TimeLabels(t: TimelineState) {
    val shown = t.shownUs()
    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text(formatClock(shown), fontSize = 13.sp, color = Palette.Text.copy(alpha = 0.8f))
        Spacer(Modifier.weight(1f))
        Text(
            if (t.durationUs > 0) "−" + formatClock((t.durationUs - shown).coerceAtLeast(0)) else "",
            fontSize = 13.sp, color = Palette.Text.copy(alpha = 0.8f),
        )
    }
}

/** The chapter playing, beside the title. Changes only when the chapter does. */
@Composable
private fun ChapterLabel(vm: AppViewModel, modifier: Modifier) {
    val statusState = vm.status.collectAsState()
    val chapter by remember {
        derivedStateOf {
            val st = statusState.value
            val pts = st.positionUs.takeIf { it >= 0 } ?: st.lastWrittenPtsUs
            if (pts >= 0) vm.chapterLabel(pts) else null
        }
    }
    chapter?.let { Text(it, fontSize = 14.sp, color = Palette.Muted, maxLines = 1, modifier = modifier) }
}

/**
 * What the timeline shows and does; positions are relative to the film's start. The positions
 * are read when called, by the composables that show them.
 */
private class TimelineState(
    val requester: FocusRequester,
    val shownUs: () -> Long,
    val positionUs: () -> Long,
    val durationUs: Long,
    val targetUs: Long?,
    val move: (forward: Boolean, held: Boolean) -> Unit,
    val commit: () -> Unit,
)

/**
 * The progress bar, focusable as in Plex: focused it thickens and shows its marker; Left/Right
 * move the target (a time bubble shows where, and how far from now), OK jumps there.
 */
@Composable
private fun Timeline(t: TimelineState, marks: List<Float>) {
    var focused by remember { mutableStateOf(false) }
    val shownUs = t.shownUs()
    val positionUs = t.positionUs()
    val fraction = if (t.durationUs > 0) (shownUs.toFloat() / t.durationUs).coerceIn(0f, 1f) else 0f
    val played = if (t.durationUs > 0) (positionUs.toFloat() / t.durationUs).coerceIn(0f, 1f) else 0f
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(56.dp)
            .focusRequester(t.requester)
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent { ev ->
                when (ev.key) {
                    Key.DirectionLeft, Key.DirectionRight -> {
                        if (ev.type == KeyEventType.KeyDown) t.move(ev.key == Key.DirectionRight, ev.nativeKeyEvent.repeatCount > 0)
                        true
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (ev.type == KeyEventType.KeyDown && t.targetUs != null) t.commit()
                        true
                    }
                    else -> false
                }
            }
            .focusable(),
    ) {
        val w = maxWidth
        val barH = if (focused) 8.dp else 5.dp
        // Bubble with the target time, above the marker, while scrubbing.
        if (t.targetUs != null) {
            val bubbleW = 132.dp
            val x = (w * fraction - bubbleW / 2).coerceIn(0.dp, w - bubbleW)
            Column(
                Modifier.offset(x = x).width(bubbleW).align(Alignment.TopStart)
                    .background(Palette.Accent, RoundedCornerShape(8.dp)).padding(vertical = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(formatClock(t.targetUs), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Palette.Background)
                Text(Scrub.delta(t.targetUs, positionUs), fontSize = 11.sp, color = Palette.Background.copy(alpha = 0.8f))
            }
        }
        Box(Modifier.align(Alignment.BottomStart).padding(bottom = 6.dp).fillMaxWidth().height(barH)) {
            Box(Modifier.fillMaxSize().background(Palette.Text.copy(alpha = if (focused) 0.28f else 0.18f), RoundedCornerShape(4.dp)))
            // While scrubbing the played part stays where the film is; the target is a lighter run.
            if (t.targetUs != null && fraction > played) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(Palette.Accent.copy(alpha = 0.45f), RoundedCornerShape(4.dp)))
            }
            Box(Modifier.fillMaxHeight().fillMaxWidth(if (t.targetUs != null) minOf(played, fraction) else fraction).background(Palette.Accent, RoundedCornerShape(4.dp)))
            marks.forEach { m -> Box(Modifier.offset(x = w * m).width(2.dp).fillMaxHeight().background(Color.Black.copy(alpha = 0.7f))) }
        }
        if (focused) {
            val dot = 20.dp
            Box(
                Modifier.align(Alignment.BottomStart).offset(x = (w * fraction - dot / 2).coerceIn(0.dp, w - dot), y = (-6).dp + (dot - barH) / 2)
                    .size(dot).background(Palette.Accent, androidx.compose.foundation.shape.CircleShape)
                    .border(2.dp, Palette.Background, androidx.compose.foundation.shape.CircleShape),
            )
        }
    }
}

private fun formatClock(us: Long): String {
    val s = us / 1_000_000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private fun signed(v: Long): String = if (v > 0) "+$v" else v.toString()

/** Side panel over the top-right of the film. */
@Composable
private fun SidePanel(title: String, modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.padding(top = 36.dp, end = 40.dp).width(470.dp)
            .background(Color(0xE60A0908), RoundedCornerShape(12.dp))
            .padding(horizontal = 22.dp, vertical = 18.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.Light, color = Palette.Text, modifier = Modifier.padding(bottom = 8.dp))
        content()
    }
}

@Composable
private fun InfoHeading(text: String) {
    Text(text.uppercase(), fontSize = 11.sp, letterSpacing = 1.4.sp, color = Palette.Accent, modifier = Modifier.padding(top = 10.dp, bottom = 3.dp))
}

@Composable
private fun InfoRow(label: String, value: String, color: Color = Palette.Text) {
    Row(Modifier.padding(vertical = 1.dp)) {
        Text(label, fontSize = 12.sp, color = Palette.Muted, modifier = Modifier.width(118.dp))
        Text(value, fontSize = 12.sp, lineHeight = 16.sp, color = color)
    }
}

@Composable
private fun InfoNote(text: String, color: Color = Palette.Warn) {
    Text(text, fontSize = 11.sp, lineHeight = 15.sp, color = color, modifier = Modifier.padding(top = 2.dp))
}

/**
 * Everything the brief asks the overlay to show, split into what the app requested and measured,
 * and the HDMI output, which only the TV's and the Denon's own displays can confirm.
 */
@Composable
private fun InfoPanel(vm: AppViewModel, modifier: Modifier) {
    val status by vm.status.collectAsState()
    val video by vm.videoStats.collectAsState()
    val pv by vm.playerVideo.collectAsState()
    val stream by vm.selected.collectAsState()
    val display by vm.displayStatus.collectAsState()
    val warning by vm.playerWarning.collectAsState()
    val driftPpm by vm.clockDriftPpm.collectAsState()
    val delayMs by vm.audioDelayMs.collectAsState()
    val net by vm.network.collectAsState()
    val records by vm.store.records.collectAsState()

    // Two columns across the top, clear of the transport controls below.
    Column(
        modifier.padding(top = 24.dp, start = 48.dp, end = 48.dp).fillMaxWidth()
            .background(Color(0xE60A0908), RoundedCornerShape(12.dp))
            .padding(horizontal = 22.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text("Playback information", fontSize = 18.sp, fontWeight = FontWeight.Light, color = Palette.Text)
            Text("   requested and measured by the app", fontSize = 12.sp, color = Palette.Muted)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            Column(Modifier.weight(1f)) {
                InfoHeading("Video")
                pv?.let { (c, p) ->
                    InfoRow("Source", "${c.codec.uppercase()}  ${c.width}×${c.height}  @ ${"%.3f".format(c.frameRate)} fps")
                    InfoRow("Source HDR", c.dvProfile?.let { "Dolby Vision P$it" + (if (it == 7) " (${c.dvP7El ?: "EL unknown"})" else "") } ?: when (c.colorTransfer) {
                        VideoConfig.AVCOL_TRC_SMPTE2084 -> "HDR10 (PQ)"
                        VideoConfig.AVCOL_TRC_ARIB_STD_B67 -> "HLG"
                        else -> "SDR"
                    })
                    InfoRow("Requested output", p.outputLabel)
                    InfoRow("Decoder", p.decoderName)
                    p.notes.forEach { InfoNote(it) }
                } ?: InfoRow("Video", "none")
                video?.let { v ->
                    InfoRow("Decoder output", v.outputFormat.ifEmpty { "–" })
                    InfoRow("Frames", "${v.framesRendered} shown, ${v.framesDropped} dropped", if (v.framesDropped > 0) Palette.Warn else Palette.Text)
                }
                display?.let { InfoRow("Display mode", it) }
                InfoHeading("Sync")
                driftPpm?.let { InfoRow("Audio clock", "${signed(it.toLong())} ppm vs system") }
                InfoRow("Audio delay", "${signed(delayMs.toLong())} ms (positive = sound later)")
                warning?.let { InfoNote(it) }
            }
            Column(Modifier.weight(1f)) {
                InfoHeading("Audio")
                stream?.let { a -> InfoRow("Source", a.label) }
                status.plan?.let { plan ->
                    InfoRow("Output method", plan.mode.label)
                    InfoRow("Requested format", "${plan.encodingName}  ·  ${plan.sampleRate} Hz  ·  ${plan.channelCount} ch")
                    plan.notes.forEach { InfoNote(it) }
                }
                InfoHeading("Buffer")
                val reader = status.nativeStats?.optJSONObject("reader")
                reader?.let { rd ->
                    val v = if (rd.optInt("videoStream", -1) >= 0) ",  video %.1f s".format(rd.optDouble("videoQueuedSec")) else ""
                    InfoRow("Read ahead", "audio %.1f s".format(rd.optDouble("audioQueuedSec")) + v)
                }
                val needed = net.requiredBps.toDouble()
                if (net.stats.httpStatus != 0) {
                    val keepingUp = needed <= 0 || net.recentBps >= needed * 1.1 || status.state != AudioEngine.State.PLAYING
                    InfoRow(
                        "Network", "%.1f Mb/s now".format(net.recentBps * 8 / 1e6) + if (needed > 0) ", file needs %.1f".format(needed * 8 / 1e6) else "",
                        if (keepingUp) Palette.Text else Palette.Warn,
                    )
                    if (net.stats.stalls > 0) InfoRow("Read stalls", "${net.stats.stalls}, longest ${net.stats.longestReadMs} ms", Palette.Warn)
                }
                InfoRow(
                    "Rebuffers", "${status.rebuffers}" + if (status.underruns > 0) ",  audio underruns ${status.underruns}" else "",
                    if (status.rebuffers > 0 || status.underruns > 0) Palette.Warn else Palette.Text,
                )
                InfoHeading("HDMI output (check it on your TV and receiver)")
                // Readings are saved on the test bench, which only the debug build has.
                if (dev.cinemaengine.BuildConfig.DEBUG) stream?.let { a ->
                    val reading = remember(records, a.codecKey) { vm.store.modeBReading(a.codecKey) }
                    if (reading != null) {
                        val date = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.UK).format(java.util.Date(reading.timeMs))
                        InfoRow("Denon, earlier", "${reading.receiverFormat.label} for ${a.codecKey.label} ($date, test bench)")
                    } else {
                        InfoRow("Denon, earlier", "no reading saved for ${a.codecKey.label}")
                    }
                }
                InfoNote("The app can't see what leaves the HDMI port: your TV's info display shows the picture format, your receiver's the audio.", Palette.Muted)
            }
        }
    }
}

/** Audio track and lip-sync delay. */
@Composable
private fun AudioPanel(vm: AppViewModel, onDone: () -> Unit, modifier: Modifier) {
    val session by vm.session.collectAsState()
    val stream by vm.selected.collectAsState()
    val delayMs by vm.audioDelayMs.collectAsState()
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)
    SidePanel("Audio", modifier.focusProperties { exit = { FocusRequester.Cancel } }.focusGroup()) {
        val tracks = session?.info?.audio.orEmpty()
        var taken = false
        tracks.forEach { a ->
            val sel = a.index == stream?.index
            FocusButton(
                a.menuName, { if (!sel) vm.switchAudioTrack(a); onDone() },
                Modifier.fillMaxWidth().padding(vertical = 3.dp).then(if (sel && !taken) { taken = true; Modifier.focusRequester(first) } else Modifier),
                selected = sel,
                // The file's own name for the track tells apart two of the same format (a commentary).
                subtitle = dev.cinemaengine.engine.audio.AudioTrackName.extraTitle(a.title, a.menuName),
            )
        }
        InfoHeading("Lip sync")
        Text("Audio delay ${signed(delayMs.toLong())} ms (positive = sound later)", fontSize = 14.sp, color = Palette.Text)
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FocusButton("−10 ms", { vm.adjustAudioDelay(-10) }, if (!taken) Modifier.focusRequester(first).also { taken = true } else Modifier)
            FocusButton("+10 ms", { vm.adjustAudioDelay(10) })
            if (delayMs != 0) FocusButton("Reset", { vm.adjustAudioDelay(-delayMs) })
        }
    }
}

/**
 * The film's versions (several files for the same Plex title): the one playing is ticked, the best
 * quality labelled. Another one opens at the same time in the film, in the same languages.
 */
@Composable
private fun VersionPanel(vm: AppViewModel, onDone: () -> Unit, modifier: Modifier) {
    val key by vm.plexPlayingKey.collectAsState()
    val details by vm.plex.details.collectAsState()
    val st = key?.let { details[it] }?.takeIf { it.full }
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)
    SidePanel("Version", modifier.focusProperties { exit = { FocusRequester.Cancel } }.focusGroup()) {
        val media = st?.item?.media.orEmpty()
        if (st == null || media.size < 2) {
            FocusButton("Only one version", onDone, Modifier.fillMaxWidth().focusRequester(first))
            return@SidePanel
        }
        InfoNote("Another version carries on from the same time.", Palette.Muted)
        val best = st.bestMediaIndex
        media.forEachIndexed { i, m ->
            val sel = i == st.mediaIndex
            FocusButton(
                techLine(st.copy(mediaIndex = i, partIndex = 0), m).ifEmpty { m.label },
                { if (sel) onDone() else vm.switchPlexVersion(i) },
                Modifier.fillMaxWidth().padding(vertical = 3.dp).then(if (sel) Modifier.focusRequester(first) else Modifier),
                selected = sel,
                subtitle = listOfNotNull(
                    "Best quality".takeIf { i == best },
                    m.editionTitle.takeIf { it.isNotEmpty() },
                    m.container.uppercase().takeIf { it.isNotEmpty() },
                    m.totalSize?.let { dev.cinemaengine.provider.plex.formatBytes(it) },
                    m.bitrateKbps?.let { "%.1f Mb/s".format(it / 1000.0) },
                ).joinToString("  ·  "),
            )
        }
    }
}

/** Subtitles: off or one of the film's tracks (from Plex, the choice is saved there too). */
@Composable
private fun SubtitlePanel(vm: AppViewModel, onDone: () -> Unit, modifier: Modifier) {
    val options by vm.subtitleOptions.collectAsState()
    val choice by vm.subtitleChoice.collectAsState()
    val notice by vm.subtitleNotice.collectAsState()
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)
    SidePanel("Subtitles", modifier.focusProperties { exit = { FocusRequester.Cancel } }.focusGroup()) {
        var taken = false
        fun mod(sel: Boolean): Modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
            .then(if (sel && !taken) { taken = true; Modifier.focusRequester(first) } else Modifier)
        FocusButton("Off", { vm.chooseSubtitle(null); onDone() }, mod(choice == null), selected = choice == null)
        options.forEach { o ->
            val sel = o.id == choice?.id
            FocusButton("${o.label}  ·  ${o.detail}", { vm.chooseSubtitle(o); onDone() }, mod(sel), selected = sel)
        }
        if (options.isEmpty()) InfoNote("This file has no subtitles.", Palette.Muted)
        notice?.let { InfoNote(it, if (it.startsWith("Loading")) Palette.Muted else Palette.Warn) }
    }
}
