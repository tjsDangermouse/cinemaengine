package dev.cinemaengine.ui

import android.app.Application
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.cinemaengine.engine.audio.AudioCapabilityProbe
import dev.cinemaengine.engine.audio.AudioEncodings
import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.audio.ConcreteMode
import dev.cinemaengine.engine.audio.OutputMode
import dev.cinemaengine.engine.audio.OutputOptions
import dev.cinemaengine.engine.audio.OutputPlanner
import dev.cinemaengine.engine.audio.ReceiverFormat
import dev.cinemaengine.engine.demux.AudioStreamInfo
import dev.cinemaengine.engine.demux.DemuxEngine
import dev.cinemaengine.engine.demux.EngineSession
import dev.cinemaengine.engine.demux.FfmpegDemuxEngine
import dev.cinemaengine.engine.audio.Verdict
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.video.VideoCapabilityProbe
import dev.cinemaengine.engine.video.DisplayModeInfo
import dev.cinemaengine.engine.video.DisplayModeMatcher
import dev.cinemaengine.engine.video.VideoConfig
import dev.cinemaengine.engine.video.VideoDecoders
import dev.cinemaengine.engine.video.DisplayChanges
import dev.cinemaengine.engine.audio.AudioOutputChanges
import dev.cinemaengine.engine.video.VideoStats
import dev.cinemaengine.engine.video.VideoPacketDrain
import dev.cinemaengine.engine.video.VideoPlan
import dev.cinemaengine.engine.video.VideoPlanner
import dev.cinemaengine.engine.diagnostics.FailureCategory
import dev.cinemaengine.engine.diagnostics.PlaybackFailure
import dev.cinemaengine.engine.diagnostics.Redact
import dev.cinemaengine.engine.diagnostics.StoragePaths
import dev.cinemaengine.engine.nativebridge.NativeBridge
import dev.cinemaengine.engine.player.ChapterNav
import dev.cinemaengine.engine.player.ExoFilmPlayer
import dev.cinemaengine.engine.player.FilmPlayer
import dev.cinemaengine.engine.source.HttpMediaSource
import dev.cinemaengine.engine.source.MediaSource
import dev.cinemaengine.engine.source.SourceStats
import dev.cinemaengine.provider.BrowsePage
import dev.cinemaengine.provider.DeliveryCheck
import dev.cinemaengine.provider.MediaEntry
import dev.cinemaengine.provider.MediaProvider
import dev.cinemaengine.provider.OriginalEvidence
import dev.cinemaengine.provider.ResolvedMedia
import dev.cinemaengine.provider.Resolution
import dev.cinemaengine.provider.dlna.DlnaDevice
import dev.cinemaengine.provider.dlna.DlnaDiscovery
import dev.cinemaengine.provider.dlna.DlnaProvider
import dev.cinemaengine.BuildConfig
import dev.cinemaengine.provider.plex.PlexEpisodes
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexServer
import dev.cinemaengine.provider.plex.PlexStream
import dev.cinemaengine.provider.plex.PlexStreamMap
import dev.cinemaengine.engine.subtitle.SubtitleCue
import dev.cinemaengine.engine.subtitle.SubtitleFile
import dev.cinemaengine.validation.RecentSources
import dev.cinemaengine.validation.ValidationRecord
import dev.cinemaengine.validation.ValidationStore
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface Screen {
    /** The connected Plex server's home, or the way to connect one. The app's root. */
    data object Home : Screen
    /** Plex account and servers, DLNA, and the diagnostic and test tools. */
    data object Settings : Screen
    data object AddServer : Screen
    data object Library : Screen
    data object UrlEntry : Screen
    data object Tracks : Screen
    data object Dashboard : Screen
    data object Player : Screen
    data object Capabilities : Screen
    data object Results : Screen
    data object Log : Screen

    // Phase 4: Plex
    data object PlexSignIn : Screen
    data object PlexAddServer : Screen
    data object PlexSearch : Screen
    /** A grid of items at [path]; [sectionKey] adds the All / Collections switch of a library. */
    /**
     * A grid of Plex items. [sectionKey] marks a library's own page (a Library or Collections tab);
     * [tab] is the tab a page below them (a collection, show or season) is shown under.
     */
    data class PlexBrowse(val path: String, val title: String, val sectionKey: String? = null, val tab: NavTab? = null) : Screen
    /** A film or episode: shown as Home featuring it (there is no separate film page). */
    data class PlexDetail(val ratingKey: String) : Screen
}

class AppViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        const val OPEN_TIMEOUT_MS = 30_000
        const val DISPLAY_SWITCH_TIMEOUT_MS = 8_000L
        const val DISPLAY_AUDIO_RELOCK_MS = 1_500L
        const val AUDIO_PASSTHROUGH_TIMEOUT_MS = 10_000L
        /** Waiting for HDMI audio or a display mode: look again at least this often if Android announces nothing. */
        const val AUDIO_RECHECK_MS = 1_000L
        const val DISPLAY_RECHECK_MS = 500L
        const val PLEX_PROGRESS_INTERVAL_MS = 10_000L
        /** A media-session pause this close before onStop is Fire OS's own on Home (2 s seen), not the user's. */
        const val SYSTEM_PAUSE_WINDOW_MS = 5_000L
        /** The Up next card counts down this long (while playing) before the next episode starts. */
        const val UP_NEXT_COUNTDOWN_MS = 15_000L
        /** After the end of the stream, the position standing still this long means the last sound has played. */
        const val END_STILL_MS = 1_500L
    }

    val store = ValidationStore(app)
    val recentSources = RecentSources(app)

    private val backStack = ArrayDeque<Screen>()

    /**
     * Where Home was when a card on it opened a film's page: Back puts the focus on that card
     * again, with the page and the row scrolled as they were. Read (and cleared) by Home.
     */
    data class HomeSpot(
        val rowTitle: String, val ratingKey: String, val index: Int,
        val listIndex: Int, val listOffset: Int, val rowIndex: Int, val rowOffset: Int,
    )
    var homeSpot: HomeSpot? = null
    private val _screen = MutableStateFlow<Screen>(Screen.Home)
    val screen: StateFlow<Screen> = _screen

    data class OpenProgress(val sourceName: String, val startedMs: Long, val timeoutMs: Int)

    private val _opening = MutableStateFlow<OpenProgress?>(null)
    val opening: StateFlow<OpenProgress?> = _opening
    private val _openFailure = MutableStateFlow<PlaybackFailure?>(null)
    val openFailure: StateFlow<PlaybackFailure?> = _openFailure

    private val _session = MutableStateFlow<EngineSession?>(null)
    val session: StateFlow<EngineSession?> = _session
    var sourceName: String = ""
        private set

    private val _selected = MutableStateFlow<AudioStreamInfo?>(null)
    val selected: StateFlow<AudioStreamInfo?> = _selected
    private val _mode = MutableStateFlow(OutputMode.A_RAW)
    val mode: StateFlow<OutputMode> = _mode
    private val _options = MutableStateFlow(OutputOptions())
    val options: StateFlow<OutputOptions> = _options
    private val _receiver = MutableStateFlow<ReceiverFormat?>(null)
    val receiver: StateFlow<ReceiverFormat?> = _receiver

    private var engine: AudioEngine? = null
    private val _videoStats = MutableStateFlow<VideoStats?>(null)
    val videoStats: StateFlow<VideoStats?> = _videoStats
    /** The video being played on the Player screen: native config + decoder plan. */
    private val _playerVideo = MutableStateFlow<Pair<VideoConfig, VideoPlan>?>(null)
    val playerVideo: StateFlow<Pair<VideoConfig, VideoPlan>?> = _playerVideo
    private val _playerError = MutableStateFlow<String?>(null)
    val playerError: StateFlow<String?> = _playerError
    private var videoDrain: VideoPacketDrain? = null
    private val _videoDrainStats = MutableStateFlow<VideoPacketDrain.Stats?>(null)
    /** Phase 2 step 2: video packets demuxed alongside audio (not yet decoded). Null = no video stream. */
    val videoDrainStats: StateFlow<VideoPacketDrain.Stats?> = _videoDrainStats
    private val _status = MutableStateFlow(AudioEngine.Status())
    val status: StateFlow<AudioEngine.Status> = _status

    private val _capabilities = MutableStateFlow<AudioCapabilityProbe.Report?>(null)
    val capabilities: StateFlow<AudioCapabilityProbe.Report?> = _capabilities
    private val _videoCapabilities = MutableStateFlow<VideoCapabilityProbe.Report?>(null)
    val videoCapabilities: StateFlow<VideoCapabilityProbe.Report?> = _videoCapabilities

    /** Optional automation from the launch intent: select stream, mode, and start once opened. */
    data class AutoStart(val streamIndex: Int?, val mode: OutputMode?, val start: Boolean, val dump: Boolean = false, val play: Boolean = false, val startUs: Long = 0)
    private var pendingAuto: AutoStart? = null
    fun setAutoStart(a: AutoStart?) {
        pendingAuto = a
    }

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    // ------------------------------------------------------------------ network sources state

    val discovery = DlnaDiscovery(app)

    data class DiscoveryState(
        val running: Boolean = false,
        val startedMs: Long = 0,
        val windowMs: Long = 4_000,
        val result: DlnaDiscovery.Result? = null,
    )
    private val _discoveryState = MutableStateFlow(DiscoveryState())
    val discoveryState: StateFlow<DiscoveryState> = _discoveryState
    private val _servers = MutableStateFlow<List<DlnaDevice>>(emptyList())
    val servers: StateFlow<List<DlnaDevice>> = _servers

    data class AddServerState(val running: Boolean = false, val problems: List<String> = emptyList())
    private val _addServer = MutableStateFlow(AddServerState())
    val addServer: StateFlow<AddServerState> = _addServer

    /** One level of the library hierarchy. */
    data class LibraryLevel(
        val containerId: String,
        val title: String,
        val entries: List<MediaEntry> = emptyList(),
        val total: Int = 0,
        val nextStart: Int = 0,
        val hasMore: Boolean = true,
        val loading: Boolean = false,
        val loadingSinceMs: Long = 0,
        val error: String? = null,
    )
    data class LibraryState(val provider: MediaProvider, val stack: List<LibraryLevel>) {
        val current: LibraryLevel get() = stack.last()
        val path: String get() = stack.joinToString(" / ") { it.title }
    }
    private val _library = MutableStateFlow<LibraryState?>(null)
    val library: StateFlow<LibraryState?> = _library
    private val _rejection = MutableStateFlow<Resolution.Rejected?>(null)
    val rejection: StateFlow<Resolution.Rejected?> = _rejection

    /** The stream that is open, how it was chosen, and what arrived. */
    private val _resolved = MutableStateFlow<ResolvedMedia?>(null)
    val resolved: StateFlow<ResolvedMedia?> = _resolved
    private val _delivery = MutableStateFlow<DeliveryCheck.Report?>(null)
    val delivery: StateFlow<DeliveryCheck.Report?> = _delivery

    data class NetworkStatus(
        val stats: SourceStats = SourceStats(),
        /** Bytes per second over the last polling window. */
        val recentBps: Double = 0.0,
        val averageBps: Double = 0.0,
        /** Whole-file bitrate: in Phase 1 the demuxer still reads every byte, video included. */
        val requiredBps: Long = 0,
    )
    private val _network = MutableStateFlow(NetworkStatus())
    val network: StateFlow<NetworkStatus> = _network
    private var lastNetSample: Pair<Long, Long>? = null // (timeMs, bytes)

    val ffmpegInfo: String = runCatching { NativeBridge.nativeVersionInfo() }.getOrElse { "native library failed to load: ${it.message}" }

    // ------------------------------------------------------------------ Plex (Phase 4)

    val plex = PlexController(app, viewModelScope, object : PlexController.Host {
        override fun navigate(s: Screen) = this@AppViewModel.navigate(s)
        override fun replace(s: Screen) {
            _screen.value = s
        }
        override fun back() {
            this@AppViewModel.back()
        }
        override fun goTo(s: Screen) = this@AppViewModel.goTo(s)
        override fun currentScreen(): Screen = _screen.value
        override fun currentTab(): NavTab? = _screen.value.let { navTab(it) ?: (it as? Screen.PlexBrowse)?.tab }
        override fun play(request: PlexController.PlayRequest) = playPlex(request)
    })

    /** The Plex item on the Player, for progress reports; null when playing anything else. */
    @Volatile private var plexNowPlaying: PlexController.NowPlaying? = null

    init {
        DiagnosticsLog.i("app", "CinemaEngine started", mapOf("ffmpeg" to ffmpegInfo, "deviceUptimeMin" to deviceUptimeMin()))
        dev.cinemaengine.engine.diagnostics.MainThreadWatchdog.start()
        refreshCapabilities()
        plex.startUp()
        discoverServers()
        viewModelScope.launch {
            var tick = 0
            while (true) {
                videoDrain?.let { _videoDrainStats.value = it.stats.value }
                player?.let { p ->
                    _videoStats.value = p.videoStats()
                    _playerPhase.value = p.phase.value
                    _playerWarning.value = p.warning.value
                    _clockDriftPpm.value = p.clockDriftPpm.value
                    _playerFailure.value = p.failure.value
                    _playerRecovering.value = p.recoveringAudio
                }
                engine?.let { e ->
                    e.poll()
                    _status.value = e.status.value
                }
                runCatching { DiagnosticsLog.ingestNative(NativeBridge.drainLogs()) }
                plexNowPlaying?.let { reportPlexProgress(it) }
                plexNowPlaying?.let { updateUpNext(it) }
                if (++tick % 4 == 0) pollNetwork()
                delay(250)
            }
        }
    }

    private fun pollNetwork() {
        val s = _session.value ?: run {
            lastNetSample = null
            return
        }
        val stats = s.source.stats()
        val now = System.currentTimeMillis()
        val prev = lastNetSample
        val recent = if (prev != null && now > prev.first) (stats.bytesRead - prev.second) * 1000.0 / (now - prev.first) else 0.0
        lastNetSample = now to stats.bytesRead
        val avg = if (now > stats.openedAtMs) stats.bytesRead * 1000.0 / (now - stats.openedAtMs) else 0.0
        _network.value = NetworkStatus(stats, recent, avg, s.info.bitRate / 8)
    }

    // ------------------------------------------------------------------ navigation

    fun navigate(s: Screen) {
        backStack.addLast(_screen.value)
        _screen.value = s
    }

    /**
     * A tab of the top navigation. Library and Collections open the film library first (or the
     * first supported one); the library screen switches between libraries.
     */
    fun openTab(tab: NavTab) {
        val sections = plex.home.value.sections.filter { it.supported }
        val first = sections.firstOrNull { it.type == "movie" } ?: sections.firstOrNull()
        when (tab) {
            NavTab.HOME -> goTo(Screen.Home)
            NavTab.SETTINGS -> goTo(Screen.Settings)
            NavTab.LIBRARY -> if (navTab(_screen.value) != NavTab.LIBRARY) first?.let { plex.openLibrary(it) }
            NavTab.COLLECTIONS -> if (navTab(_screen.value) != NavTab.COLLECTIONS) first?.let { plex.openLibrary(it, collections = true) }
        }
    }

    /** The tab a top-level screen belongs to; null for the screens below them. */
    fun navTab(s: Screen): NavTab? = when (s) {
        Screen.Home, is Screen.PlexDetail -> NavTab.HOME
        Screen.Settings -> NavTab.SETTINGS
        is Screen.PlexBrowse -> when {
            s.sectionKey == null -> null
            s.path.endsWith("/collections") -> NavTab.COLLECTIONS
            else -> NavTab.LIBRARY
        }
        else -> null
    }

    /**
     * A top-level destination (a tab): the back stack is reset so Back from any of
     * them returns to Home, and Back on Home leaves the app.
     */
    fun goTo(s: Screen) {
        if (_screen.value == Screen.Player) {
            stopPlayer()
            endPlexPlayback()
        }
        if (_screen.value == Screen.Dashboard) stop()
        backStack.clear()
        homeSpot = null // a tab starts Home afresh
        if (s != Screen.Home) backStack.addLast(Screen.Home)
        _screen.value = s
    }

    /** Returns false when already at the root (let the system handle Back). */
    fun back(): Boolean {
        val lib = _library.value
        if (_screen.value == Screen.Library && lib != null && lib.stack.size > 1) {
            _rejection.value = null
            _library.value = lib.copy(stack = lib.stack.dropLast(1))
            return true
        }
        val prev = backStack.removeLastOrNull() ?: return false
        if (_screen.value == Screen.Dashboard) stop()
        // The display keeps the film's rate after Stop (less distracting while testing); the next
        // film switches it if it needs another rate, and Fire OS restores its own mode when the app closes.
        if (_screen.value == Screen.Player) {
            stopPlayer()
            endPlexPlayback()
        }
        if (_screen.value == Screen.PlexSignIn) plex.cancelSignIn()
        _screen.value = prev
        return true
    }

    fun clearMessage() {
        _message.value = null
    }

    // ------------------------------------------------------------------ servers & library

    fun discoverServers() {
        if (_discoveryState.value.running) return
        _discoveryState.value = DiscoveryState(running = true, startedMs = System.currentTimeMillis(), result = _discoveryState.value.result)
        viewModelScope.launch {
            val found = mutableListOf<DlnaDevice>()
            val result = discovery.discover { d ->
                synchronized(found) { found += d }
                _servers.value = mergeServers(_servers.value, listOf(d))
            }
            // Keep only servers seen in this round (plus the one being browsed, if any).
            val browsing = (_library.value?.provider as? DlnaProvider)?.device
            _servers.value = mergeServers(result.devices, listOfNotNull(browsing))
            _discoveryState.value = _discoveryState.value.copy(running = false, result = result)
        }
    }

    private fun mergeServers(a: List<DlnaDevice>, b: List<DlnaDevice>): List<DlnaDevice> =
        (a + b).distinctBy { it.udn }.sortedWith(compareByDescending<DlnaDevice> { it.isPlex }.thenBy { it.friendlyName.lowercase() })

    fun addServer(address: String) {
        if (address.isBlank() || _addServer.value.running) return
        _addServer.value = AddServerState(running = true)
        viewModelScope.launch {
            val r = discovery.resolveManual(address)
            _addServer.value = AddServerState(running = false, problems = if (r.devices.isEmpty()) r.problems else emptyList())
            r.devices.firstOrNull()?.let { d ->
                _servers.value = mergeServers(_servers.value, listOf(d))
                openServer(d, replaceScreen = true)
            }
        }
    }

    fun forgetManualServers() {
        discovery.manualLocations().forEach { discovery.removeManual(it) }
        _message.value = "Manual servers removed."
        discoverServers()
    }

    fun openServer(d: DlnaDevice, replaceScreen: Boolean = false) {
        val provider = DlnaProvider(d)
        _rejection.value = null
        _library.value = LibraryState(provider, listOf(LibraryLevel(provider.rootId, d.friendlyName)))
        if (replaceScreen) _screen.value = Screen.Library else navigate(Screen.Library)
        loadMore()
    }

    fun openContainer(c: MediaEntry.Container) {
        val lib = _library.value ?: return
        _rejection.value = null
        _library.value = lib.copy(stack = lib.stack + LibraryLevel(c.id, c.title))
        loadMore()
    }

    /** Loads the next page of the current container. Also used for retry after an error. */
    fun loadMore() {
        val lib = _library.value ?: return
        val level = lib.current
        if (level.loading || (!level.hasMore && level.error == null)) return
        val started = level.copy(loading = true, loadingSinceMs = System.currentTimeMillis(), error = null)
        replaceLevel(level.containerId, started)
        viewModelScope.launch {
            val page: Result<BrowsePage> = withContext(Dispatchers.IO) {
                runCatching { lib.provider.browse(level.containerId, level.nextStart, BrowsePage.REQUEST_PAGE_SIZE) }
            }
            val cur = _library.value?.stack?.firstOrNull { it.containerId == level.containerId } ?: return@launch
            page.onSuccess { p ->
                replaceLevel(
                    level.containerId,
                    cur.copy(
                        entries = cur.entries + p.entries, total = p.total, nextStart = p.start + p.returned,
                        hasMore = p.hasMore && p.returned > 0, loading = false,
                    ),
                )
            }.onFailure { e ->
                val msg = "${e.javaClass.simpleName}: ${Redact.text(e.message)}"
                DiagnosticsLog.e("dlna", "Browse failed: $msg", mapOf("container" to level.title))
                replaceLevel(level.containerId, cur.copy(loading = false, error = msg))
            }
        }
    }

    private fun replaceLevel(containerId: String, level: LibraryLevel) {
        val lib = _library.value ?: return
        _library.value = lib.copy(stack = lib.stack.map { if (it.containerId == containerId) level else it })
    }

    fun openItem(item: MediaEntry.Item) {
        val lib = _library.value ?: return
        _rejection.value = null
        when (val r = lib.provider.resolve(item)) {
            is Resolution.Rejected -> {
                DiagnosticsLog.e("dlna", "Item rejected: ${r.reason}", mapOf("item" to r.title))
                _rejection.value = r
            }
            is Resolution.Ok -> {
                // Progress and failures are shown on the library screen itself.
                openSource(item.title, r.media) { lib.provider.openSource(r.media) }
            }
        }
    }

    // ------------------------------------------------------------------ sources

    /** Direct HTTP(S) URL: secondary diagnostic path that bypasses DLNA. */
    fun openUrl(url: String) {
        recentSources.remember(url)
        val name = Redact.url(url).substringAfterLast('/').substringBefore('?').ifEmpty { Redact.url(url) }
        val direct = ResolvedMedia(
            title = name, url = url, requestHeaders = emptyMap(), providerName = "Direct URL",
            resource = null, evidence = OriginalEvidence.DIRECT_URL, candidates = emptyList(),
        )
        openSource(name, direct) { HttpMediaSource(url) }
    }

    /**
     * Opens a stream and probes it. [onOpened] decides what follows (default: the track screen,
     * plus any launch-intent automation).
     */
    private fun openSource(name: String, resolved: ResolvedMedia, onOpened: ((EngineSession) -> Unit)? = null, factory: () -> MediaSource) {
        closeSession()
        _openFailure.value = null
        _opening.value = OpenProgress(name, System.currentTimeMillis(), OPEN_TIMEOUT_MS)
        sourceName = name
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    FfmpegDemuxEngine.open(factory(), OPEN_TIMEOUT_MS)
                } catch (e: Exception) {
                    val failure = PlaybackFailure(FailureCategory.NETWORK, Redact.text(e.message) ?: e.javaClass.simpleName)
                    DiagnosticsLog.e("source", "Could not open source: $failure")
                    DemuxEngine.OpenResult.Failed(failure)
                }
            }
            _opening.value = null
            when (result) {
                is DemuxEngine.OpenResult.Ok -> {
                    val report = DeliveryCheck.evaluate(resolved, result.session.source.stats(), result.session.info)
                    DiagnosticsLog.log(
                        if (report.status == DeliveryCheck.Status.ORIGINAL_DECLARED || report.status == DeliveryCheck.Status.ORIGINAL_MATCHED) DiagnosticsLog.Level.INFO else DiagnosticsLog.Level.WARN,
                        "delivery", "Delivery check: ${report.status.label}",
                        mapOf(
                            "evidence" to resolved.evidence.name, "findings" to report.findings.joinToString(" | "),
                            "advertised" to report.advertised.joinToString(", "), "delivered" to report.delivered.joinToString(", "),
                        ),
                    )
                    if (report.blocksPlayback) {
                        result.session.close()
                        _openFailure.value = PlaybackFailure(FailureCategory.TRANSCODED_SOURCE, report.findings.joinToString(" "))
                        return@launch
                    }
                    _resolved.value = resolved
                    _delivery.value = report
                    _session.value = result.session
                    lastNetSample = null
                    if (onOpened != null) onOpened(result.session) else {
                        navigate(Screen.Tracks)
                        applyAutoStart(result.session)
                    }
                }
                is DemuxEngine.OpenResult.Failed -> _openFailure.value = result.failure
            }
        }
    }

    private fun applyAutoStart(s: EngineSession) {
        val a = pendingAuto ?: return
        pendingAuto = null
        val stream = s.info.audio.firstOrNull { it.index == a.streamIndex } ?: s.info.audio.firstOrNull { it.isDefault } ?: s.info.audio.firstOrNull() ?: return
        DiagnosticsLog.i("app", "Auto-select from launch intent", mapOf("stream" to stream.index, "mode" to a.mode?.name, "start" to a.start, "play" to a.play))
        if (a.play) {
            playFilm(stream.takeIf { a.streamIndex != null }, startUs = a.startUs)
            return
        }
        selectTrack(stream)
        a.mode?.let { _mode.value = it }
        if (a.dump) dumpOutput() else if (a.start) start()
    }

    /**
     * Opens a Plex film or episode and plays it from [PlexController.PlayRequest.startMs] with the
     * audio track chosen in Plex (mapped to FFmpeg's stream), or opens the audio test bench.
     */
    fun playPlex(req: PlexController.PlayRequest) {
        val name = req.item.fullTitle
        openSource(name, req.resolved, onOpened = { s ->
            if (req.analyse) {
                navigate(Screen.Tracks)
                return@openSource
            }
            val m = PlexStreamMap.audioIndex(req.audio, req.part.audio, s.info.audio.map { Triple(it.index, it.codec, it.language) })
            val stream = m.index?.let { i -> s.info.audio.firstOrNull { it.index == i } }
            DiagnosticsLog.i(
                "plex", "Playing from Plex",
                mapOf(
                    "item" to name, "audioChosenInPlex" to req.audio?.label, "audioStream" to m.how,
                    "startMs" to req.startMs, "version" to req.media.label,
                ),
            )
            val np = PlexController.NowPlaying(
                req.server, req.item.ratingKey, req.part.durationMs ?: req.item.durationMs, name,
                parentRatingKey = req.item.parentRatingKey, grandparentRatingKey = req.item.grandparentRatingKey,
            )
            plexNowPlaying = np
            _plexPlayingKey.value = req.item.ratingKey
            prepareUpNext(req.item, np, s)
            setPlexSubtitles(s, req)
            playFilm(stream, startUs = req.startMs * 1000)
        }) { HttpMediaSource(req.resolved.url, req.resolved.requestHeaders) }
    }

    private val _plexPlayingKey = MutableStateFlow<String?>(null)
    /** The rating key of the Plex film or episode on the Player (null for anything else): its versions show there. */
    val plexPlayingKey: StateFlow<String?> = _plexPlayingKey

    /**
     * Switches the Plex film on the Player to another version (another file) and carries on from
     * the same time, in the same audio and subtitle languages where the new file has them. The
     * film stops (Plex gets the position), and the new file opens behind the loading cover.
     */
    fun switchPlexVersion(index: Int) {
        val rk = _plexPlayingKey.value ?: return
        if (plex.details.value[rk]?.mediaIndex == index) return
        val s = _session.value
        val st = _status.value
        val pos = st.positionUs.takeIf { it >= 0 } ?: st.lastWrittenPtsUs
        val posMs = if (s != null && pos >= 0) ((pos - s.info.startTimeUs) / 1000).coerceAtLeast(0) else plexNowPlaying?.positionMs ?: 0
        val choice = _subtitleChoice.value
        val keep = PlexController.KeepTracks(
            audioLanguage = _selected.value?.language.orEmpty(),
            subtitlesOn = choice != null,
            subtitleLanguage = choice?.plex?.languageCode.orEmpty(),
        )
        DiagnosticsLog.i("plex", "Switching version", mapOf("ratingKey" to rk, "version" to index + 1, "positionMs" to posMs, "keep" to keep))
        plex.chooseVersion(rk, index)
        if (_screen.value == Screen.Player) back()
        plex.play(rk, fromStart = false, startMs = posMs, keep = keep)
    }

    /** Called every 250 ms: reports the Plex item's progress on a state change and every 10 s. */
    private fun reportPlexProgress(np: PlexController.NowPlaying) {
        if (_screen.value != Screen.Player) return
        val s = _session.value ?: return
        val st = _status.value
        val state = when (st.state) {
            AudioEngine.State.PLAYING -> "playing"
            AudioEngine.State.PAUSED -> "paused"
            AudioEngine.State.BUFFERING, AudioEngine.State.STARTING -> "buffering"
            AudioEngine.State.ENDED -> "stopped"
            else -> return
        }
        if (st.positionUs >= 0) np.positionMs = ((st.positionUs - s.info.startTimeUs) / 1000).coerceAtLeast(0)
        if (state == "stopped" && np.lastState == "stopped") return
        val now = System.currentTimeMillis()
        if (state != np.lastState || now - np.lastReportMs >= PLEX_PROGRESS_INTERVAL_MS) {
            np.lastState = state
            np.lastReportMs = now
            plex.reportTimeline(np, state, np.positionMs)
        }
    }

    /** Leaving a Plex film: a final "stopped" report with the last position, then the resume point is refreshed. */
    private fun endPlexPlayback() {
        val np = plexNowPlaying ?: return
        plexNowPlaying = null
        _plexPlayingKey.value = null
        val job = if (np.lastState != "stopped" && np.lastState != null) plex.reportTimeline(np, "stopped", np.positionMs) else null
        np.lastState = "stopped"
        DiagnosticsLog.i("plex", "Plex playback ended", mapOf("item" to np.title, "positionMs" to np.positionMs, "reports" to np.reports, "failedReports" to np.failures))
        val markWatched = markWatchedOnLeave
        markWatchedOnLeave = false
        _upNext.value = null
        upNextAt = null
        plex.onPlaybackEnded(np, job, markWatched)
    }

    // ------------------------------------------------------------------ next episode (Up next)

    /** The Up next card on the Player: the next episode and the whole seconds left before it starts. */
    data class UpNextState(val item: PlexItem, val seconds: Int)

    private val _upNext = MutableStateFlow<UpNextState?>(null)
    val upNext: StateFlow<UpNextState?> = _upNext
    // Written and read on the main thread only (the poll loop and the Player's buttons).
    /** When this episode's credits start (see [PlexEpisodes.creditsStart]); null for a film or when unknown. */
    private var upNextAt: PlexEpisodes.CreditsStart? = null
    private var upNextCancelled = false
    private var upNextRemainingMs = UP_NEXT_COUNTDOWN_MS
    private var upNextTickMs = 0L
    private var endHandled = false
    private var endStillSinceMs = 0L
    private var endLastPosUs = -1L
    /** Set just before leaving the Player for the next episode or at the end: the episode is marked watched. */
    private var markWatchedOnLeave = false

    /** A Plex film or episode has opened: looks up the next episode and when the credits start. */
    private fun prepareUpNext(item: PlexItem, np: PlexController.NowPlaying, s: EngineSession) {
        _upNext.value = null
        upNextCancelled = false
        upNextRemainingMs = UP_NEXT_COUNTDOWN_MS
        endHandled = false
        endLastPosUs = -1
        endStillSinceMs = System.currentTimeMillis()
        markWatchedOnLeave = false
        upNextAt = null
        if (item.type != "episode") {
            plex.loadNextEpisode(item) // clears it
            return
        }
        val chapters = s.info.chapters.map { ((it.startUs - s.info.startTimeUs) / 1000).coerceAtLeast(0) to it.title }
        upNextAt = PlexEpisodes.creditsStart(item, np.durationMs, chapters)
        DiagnosticsLog.i(
            "plex", "Up next timing",
            mapOf("item" to np.title, "creditsAtMs" to upNextAt?.ms, "from" to (upNextAt?.source ?: "nothing known: offered only at the end"), "markers" to item.markers.size),
        )
        plex.loadNextEpisode(item)
    }

    /**
     * Every 250 ms on the Player: shows the Up next card once the credits start (and the next
     * episode is known), counts it down while playing, starts the next episode at zero, and acts
     * when the episode has played to the very end.
     */
    private fun updateUpNext(np: PlexController.NowPlaying) {
        if (_screen.value != Screen.Player) return
        val st = _status.value
        val now = System.currentTimeMillis()
        val next = plex.nextEpisode.value?.takeIf { it.forKey == np.ratingKey }?.item
        if (st.state == AudioEngine.State.ENDED) {
            // The whole file has been read; the buffered sound plays out, then the position stops.
            if (st.positionUs != endLastPosUs) {
                endLastPosUs = st.positionUs
                endStillSinceMs = now
            }
            val atEnd = np.durationMs?.let { np.positionMs >= it - 500 } == true
            if (!endHandled && (atEnd || now - endStillSinceMs >= END_STILL_MS)) {
                endHandled = true
                onPlexPlayedToEnd(np, next)
            }
            return
        }
        endLastPosUs = -1
        endStillSinceMs = now
        val at = upNextAt ?: return
        if (next == null || upNextCancelled) return
        if (np.positionMs < at.ms) {
            // Before the credits, or moved back before them: no card, and a fresh countdown next time.
            _upNext.value = null
            upNextRemainingMs = UP_NEXT_COUNTDOWN_MS
            return
        }
        if (_upNext.value == null) {
            upNextTickMs = now
            DiagnosticsLog.i("plex", "Up next offered", mapOf("item" to np.title, "next" to next.fullTitle, "positionMs" to np.positionMs, "from" to at.source))
        }
        // Paused or buffering, the countdown waits.
        if (st.state == AudioEngine.State.PLAYING) upNextRemainingMs -= now - upNextTickMs
        upNextTickMs = now
        if (upNextRemainingMs <= 0) {
            playNextEpisode("countdown ended")
            return
        }
        val seconds = ((upNextRemainingMs + 999) / 1000).toInt()
        val cur = _upNext.value
        if (cur == null || cur.seconds != seconds || cur.item.ratingKey != next.ratingKey) _upNext.value = UpNextState(next, seconds)
    }

    /**
     * The film or episode played to the very end. With the Up next countdown running, the next
     * episode starts; otherwise the Player closes onto the next episode's page (its Watch button
     * focused), or for a film or the last episode, onto the screen it was started from.
     */
    private fun onPlexPlayedToEnd(np: PlexController.NowPlaying, next: PlexItem?) {
        DiagnosticsLog.i("plex", "Played to the end", mapOf("item" to np.title, "next" to next?.fullTitle, "countdown" to (_upNext.value != null)))
        when {
            next != null && _upNext.value != null -> playNextEpisode("end of the episode during the countdown")
            next != null -> leaveForNext(np, next)
            else -> {
                markWatchedOnLeave = true
                back()
            }
        }
    }

    /** Up next's Play now, or the countdown reaching zero: the next episode starts. */
    fun playNextEpisode(why: String = "Play now") {
        val np = plexNowPlaying ?: return
        val next = plex.nextEpisode.value?.takeIf { it.forKey == np.ratingKey }?.item ?: return
        DiagnosticsLog.i("plex", "Playing the next episode", mapOf("from" to np.title, "next" to next.fullTitle, "why" to why))
        leaveForNext(np, next)
        plex.playFromHome(next)
    }

    /** Up next's Cancel (or Back): the episode plays on to the end; the card doesn't come back for it. */
    fun cancelUpNext() {
        if (_upNext.value == null) return
        upNextCancelled = true
        _upNext.value = null
        DiagnosticsLog.i("plex", "Up next cancelled", mapOf("item" to plexNowPlaying?.title))
    }

    /**
     * Closes the Player (the episode is marked watched) and puts the next episode's page in place
     * of this episode's, so Back from it goes where this one's page went.
     */
    private fun leaveForNext(np: PlexController.NowPlaying, next: PlexItem) {
        markWatchedOnLeave = true
        if (_screen.value == Screen.Player) back()
        plex.openDetail(next.ratingKey, next, replace = _screen.value == Screen.PlexDetail(np.ratingKey))
    }

    /** Remembers where the Player is, so a restart (the surface coming back) continues from there. */
    private fun notePlayerPosition() {
        val s = _session.value ?: return
        val p = player ?: return
        // The player's own position, kept through a pause, a seek and a failure: by the time the
        // surface goes, Fire OS has usually taken the HDMI audio away and the audio status reads 0.
        val pos = p.positionUs.takeIf { it >= 0 } ?: _status.value.positionUs
        if (pos >= 0) playerStartUs = (pos - s.info.startTimeUs).coerceAtLeast(0)
        // Fire OS sends the media session a pause when Home is pressed, about 2 s before onStop
        // (seen 23 Dec). That isn't the user pausing: the film comes back playing, as before.
        val systemPause = SystemClock.elapsedRealtime() - sessionPausedAtMs < SYSTEM_PAUSE_WINDOW_MS
        playerStartPaused = p.wantsPaused && !systemPause
        if (systemPause) DiagnosticsLog.i("player", "Paused by the system on the way to the background: will continue playing on return")
    }

    fun closeSession() {
        endPlexPlayback()
        subtitlesFor = 0L
        _subtitleOptions.value = emptyList()
        _subtitleChoice.value = null
        _subtitleNotice.value = null
        externalCues.clear()
        subtitleServer = null
        stopPlayer()
        videoDrain?.stop()
        videoDrain = null
        _videoDrainStats.value = null
        engine?.release()
        engine = null
        _status.value = AudioEngine.Status()
        _session.value?.close()
        _session.value = null
        _selected.value = null
        _resolved.value = null
        _delivery.value = null
        _network.value = NetworkStatus()
    }

    // ------------------------------------------------------------------ track & mode

    fun selectTrack(stream: AudioStreamInfo) {
        stop()
        _selected.value = stream
        _receiver.value = null
        _options.value = OutputOptions()
        _mode.value = OutputMode.D_AUTO
        _status.value = AudioEngine.Status()
        navigate(Screen.Dashboard)
    }

    fun setMode(m: OutputMode) {
        stop()
        _mode.value = m
        _receiver.value = null
    }

    fun updateOptions(f: (OutputOptions) -> OutputOptions) {
        stop()
        _options.value = f(_options.value)
        _receiver.value = null
    }

    fun setReceiver(r: ReceiverFormat) {
        _receiver.value = r
    }

    // ------------------------------------------------------------------ transport

    fun start() {
        val s = _session.value ?: return
        val stream = _selected.value ?: return
        stop()
        _receiver.value = null
        if (_mode.value == OutputMode.D_AUTO && stream.codecKey.bitstream) {
            val reading = store.modeBReading(stream.codecKey)
            if (reading?.verdict != Verdict.PASS) {
                DiagnosticsLog.w(
                    "audio",
                    "Mode D sends ${stream.codecKey.label} as IEC 61937, not yet confirmed on the Denon" +
                        (reading?.let { " (last reading: ${it.receiverFormat.label}, ${it.verdict.name})" } ?: ""),
                )
            }
        }
        when (val r = OutputPlanner.plan(stream, _mode.value, _options.value)) {
            is OutputPlanner.Result.Error -> {
                DiagnosticsLog.e("audio", "Cannot start: ${r.failure}")
                _status.value = AudioEngine.Status(state = AudioEngine.State.FAILED, failure = r.failure)
            }
            is OutputPlanner.Result.Ok -> viewModelScope.launch {
                val e = engine ?: AudioEngine(s).also { engine = it }.also { it.cleanBitstreamEdges = _cleanBitstreamEdges.value }
                withContext(Dispatchers.IO) { selectVideoStream(s) }
                val ok = withContext(Dispatchers.IO) { e.prepare(r.plan, stream.index) }
                if (ok) {
                    e.start()
                    videoDrain?.start()
                }
                _status.value = e.status.value
            }
        }
    }

    /**
     * Demuxes the film's main video stream alongside the audio (Phase 2 step 2). Packets are taken
     * in time with the audio clock by [VideoPacketDrain] and not yet decoded.
     */
    private fun selectVideoStream(s: EngineSession) {
        val v = s.info.video.firstOrNull() ?: return
        val res = JSONObject(NativeBridge.selectVideo(s.handle, v.index))
        if (!res.optBoolean("ok")) {
            DiagnosticsLog.e("video", "Could not select video stream ${v.index}: ${res.optString("error")}")
            return
        }
        if (videoDrain == null) {
            val e = engine
            videoDrain = VideoPacketDrain(s) { e?.clockUs() ?: -1 }
            DiagnosticsLog.i(
                "video", "Video stream ${v.index} demuxed alongside audio (not decoded yet)",
                mapOf("codec" to v.codec, "size" to "${v.width}x${v.height}", "fps" to v.frameRate, "hdr" to v.hdrLabel),
            )
        }
    }

    private fun deselectVideoStream(s: EngineSession) {
        videoDrain?.stop()
        videoDrain = null
        _videoDrainStats.value = null
        NativeBridge.selectVideo(s.handle, -1)
    }

    /**
     * Writes exactly what the selected output mode would send to AudioTrack into a file, without
     * playing it. Used to verify the packetizers offline, e.g. by comparing Mode B output
     * byte-for-byte with `ffmpeg -i in.mkv -map 0:a -c copy -f spdif ref.spdif`.
     */
    fun dumpOutput() {
        val s = _session.value ?: return
        val stream = _selected.value ?: return
        stop()
        val plan = when (val r = OutputPlanner.plan(stream, _mode.value, _options.value)) {
            is OutputPlanner.Result.Ok -> r.plan
            is OutputPlanner.Result.Error -> {
                _message.value = "Cannot dump: ${r.failure}"
                return
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            deselectVideoStream(s)  // a dump reads audio only, as fast as the network allows
            val cfg = JSONObject(NativeBridge.configure(s.handle, stream.index, plan.mode.nativeMode, plan.options.truehdChunk, plan.options.dtsCoreOnly, plan.dtshdRate, plan.channelCount, plan.options.pcmFloat))
            if (!cfg.optBoolean("ok")) {
                _message.value = "Dump configure failed: ${cfg.optString("error")}"
                return@launch
            }
            NativeBridge.seek(s.handle, 0, false)
            val out = File(StoragePaths.dir(getApplication(), "dumps"), "${sourceName.substringBeforeLast('.')}-s${stream.index}-${plan.mode.name}.bin")
            val buf = java.nio.ByteBuffer.allocateDirect(2 * 1024 * 1024)
            val bytes = ByteArray(buf.capacity())
            var units = 0L
            var total = 0L
            var result = 0
            var stalls = 0
            try {
                out.outputStream().buffered().use { os ->
                    while (true) {
                        buf.clear()
                        result = NativeBridge.readChunk(s.handle, buf)
                        if (result == NativeBridge.READ_WOULD_BLOCK) {
                            if (++stalls > 240) break  // 60 s without data
                            continue
                        }
                        stalls = 0
                        if (result <= 0) break
                        buf.get(bytes, 0, result)
                        os.write(bytes, 0, result)
                        units++
                        total += result
                    }
                }
            } catch (e: java.io.IOException) {
                val msg = "Dump failed writing ${out.absolutePath}: ${e.message}"
                DiagnosticsLog.e("dump", msg)
                _message.value = msg
                return@launch
            }
            val outcome = if (result == NativeBridge.READ_EOF) "complete" else "stopped with code $result: ${NativeBridge.lastError(s.handle)}"
            val msg = "Dumped ${plan.mode.label} (${plan.encodingName} @ ${plan.sampleRate} Hz): $units units, $total bytes, $outcome -> ${out.absolutePath}"
            DiagnosticsLog.i("dump", msg, mapOf("native" to cfg.optString("description"), "stats" to NativeBridge.stats(s.handle)))
            _message.value = msg
        }
    }

    fun stop() {
        engine?.stop()
        engine?.let { _status.value = it.status.value }
    }

    fun pauseResume() {
        player?.let { it.pauseResume(); return }
        val e = engine ?: return
        if (e.status.value.state == AudioEngine.State.PAUSED) e.resume() else e.pause()
    }

    /** Seeks the Player to [ptsUs] in the stream's clock (the timeline's scrub target). */
    fun seekTo(ptsUs: Long) {
        player?.let { it.seekTo(ptsUs); updateFilmSession(); return }
        engine?.let { dashboardSeek(it, ptsUs) }
    }

    fun seekBy(deltaUs: Long) {
        player?.let { it.seekBy(deltaUs); updateFilmSession(); return }
        val e = engine ?: return
        val pos = e.status.value.positionUs.takeIf { it >= 0 } ?: e.status.value.lastWrittenPtsUs.coerceAtLeast(0)
        dashboardSeek(e, pos + deltaUs)
    }

    fun restartFromBeginning() {
        val e = engine ?: return
        dashboardSeek(e, _session.value?.info?.startTimeUs ?: 0)
    }

    /** Audio test bench seek (no video). [ptsUs] is on the stream clock, like the audio clock. */
    private fun dashboardSeek(e: AudioEngine, ptsUs: Long) {
        val start = _session.value?.info?.startTimeUs ?: 0
        viewModelScope.launch(Dispatchers.IO) { e.seekTo((ptsUs - start).coerceAtLeast(0)) }
    }

    // ------------------------------------------------------------------ player (Phase 2 step 3)

    /** Plays the film full screen: the given (or default) audio track in Mode D, and the main video stream. */
    /** Where the next Player start begins (tests: --ei startsec N), 0 = the beginning. */
    @Volatile private var playerStartUs = 0L
    /** Start the Player paused (the film was paused when the app went to the background). */
    @Volatile private var playerStartPaused = false

    /** Test: play a Dolby Vision film as its HDR10 base layer (VideoPlanner.plan hdr10Only). */
    @Volatile private var playerHdr10Only = false

    fun playFilm(audio: AudioStreamInfo? = null, audioMode: OutputMode = OutputMode.D_AUTO, startUs: Long = 0, hdr10Only: Boolean = false) {
        playerStartUs = startUs
        playerStartPaused = false
        playerHdr10Only = hdr10Only
        val s = _session.value ?: return
        val a = audio ?: s.info.audio.firstOrNull { it.isDefault } ?: s.info.audio.firstOrNull() ?: return
        stop()
        videoDrain?.stop()
        videoDrain = null
        _videoDrainStats.value = null
        _selected.value = a
        _mode.value = if (a.codecKey.bitstream) audioMode else OutputMode.D_AUTO
        _options.value = OutputOptions()
        _receiver.value = null
        _playerError.value = null
        _playerVideo.value = null
        displayReady = false
        resumeAfterBackground = false
        pendingSurface = null
        navigate(Screen.Player)
        // Playback starts once the display runs at the film's rate (the HDMI re-sync would
        // otherwise interrupt the audio) and the Player screen's surface exists.
        viewModelScope.launch(Dispatchers.IO) {
            val switched = matchDisplayMode(s)
            if (switched) waitForAudioPassthrough(a)
            displayReady = true
            tryStartPlayer()
        }
    }

    // ------------------------------------------------------------------ app lifecycle

    /** When the media session last paused the film (elapsedRealtime); 0 = never. */
    @Volatile private var sessionPausedAtMs = 0L

    /** Whether the app is on screen (between MainActivity's onStart and onStop). */
    @Volatile private var appVisible = true

    /** MainActivity.onStart: the app is on screen again. A film stopped by onStop restarts once its surface is back too. */
    fun onAppStarted() {
        appVisible = true
        DiagnosticsLog.i("app", "App in the foreground", mapOf("filmToResume" to resumeAfterBackground))
        if (resumeAfterBackground && pendingSurface != null) resumeFromBackground()
        updateFilmSession()
    }

    /** MainActivity.onStop: the app has gone to the background (Home, another app, the screensaver). */
    fun onAppStopped() {
        appVisible = false
        DiagnosticsLog.i("app", "App in the background", mapOf("screen" to _screen.value.toString()))
        filmToBackground()
        updateFilmSession()
    }

    /**
     * Stops the film and remembers where it was, to continue from there on return. From onStop, or
     * from the surface going (whichever comes first; the second does nothing more): the decoder
     * must let go of the surface before it is destroyed.
     */
    private fun filmToBackground() {
        notePlayerPosition()
        stopPlayer()
        if (_screen.value == Screen.Player && displayReady) {
            // Fire OS puts the launcher's display mode back meanwhile; on return it switches to the
            // film's mode again, which turns HDMI audio off for a moment. Wait for that first.
            displayReady = false
            resumeAfterBackground = true
        }
        plexNowPlaying?.let { np ->
            if (np.lastState != null && np.lastState != "stopped") {
                np.lastState = "stopped"
                plex.reportTimeline(np, "stopped", np.positionMs)
            }
        }
    }

    private fun resumeFromBackground() {
        resumeAfterBackground = false
        val s = _session.value ?: return
        val a = _selected.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            DiagnosticsLog.i("player", "Back from the background: waiting for the display mode and HDMI audio before restarting")
            val switched = matchDisplayMode(s)
            if (switched) waitForAudioPassthrough(a)
            displayReady = true
            tryStartPlayer()
        }
    }

    /** Called by the Player screen's SurfaceView: a surface to start on, or null when it's gone. */
    fun onVideoSurface(surface: Surface?) {
        pendingSurface = surface
        if (surface == null) {
            if (player != null || playerRunning) filmToBackground()
            return
        }
        if (resumeAfterBackground) {
            if (appVisible) resumeFromBackground()
            return
        }
        tryStartPlayer()
    }

    // ------------------------------------------------------------------ media session and audio focus

    private val filmSystemSessionLazy = lazy {
        FilmSystemSession(
            getApplication(),
            object : FilmSystemSession.Controls {
                override fun play() { player?.let { if (it.wantsPaused) it.pauseResume() } }
                override fun pause() {
                    player?.let {
                        if (it.wantsPaused) return
                        it.pauseResume()
                        sessionPausedAtMs = SystemClock.elapsedRealtime()
                    }
                }
                // seekTo and seekBy update the session themselves.
                override fun seekToFilmUs(us: Long) = seekTo((_session.value?.info?.startTimeUs ?: 0) + us)
                override fun seekBy(deltaUs: Long) = this@AppViewModel.seekBy(deltaUs)
                override fun nextChapter() { this@AppViewModel.nextChapter(); updateFilmSession() }
                override fun previousChapter() { this@AppViewModel.previousChapter(); updateFilmSession() }
                override fun stop() { if (_screen.value == Screen.Player) back() }
            },
        )
    }
    private val filmSystemSession by filmSystemSessionLazy

    // After the session's fields (init blocks run in the order they appear). The media session
    // follows the play state and the screen, not each 250 ms status update.
    init {
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(_status, _screen) { st, sc -> st.state to sc }
                .distinctUntilChanged()
                .collect { updateFilmSession() }
        }
    }

    /**
     * Tells the media session what the film is doing. Called when the play state or the screen
     * changes, on seeks and on lifecycle changes, not with every status update. Main thread only.
     */
    private fun updateFilmSession() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            viewModelScope.launch(Dispatchers.Main) { updateFilmSession() }
            return
        }
        val p = player
        val info = _session.value?.info
        val start = info?.startTimeUs ?: 0
        val pos = p?.positionUs?.takeIf { it >= 0 } ?: _status.value.positionUs
        filmSystemSession.update(
            on = appVisible && p != null && _screen.value == Screen.Player,
            state = _status.value.state,
            filmPositionUs = if (pos >= 0) pos - start else 0,
            durationUs = info?.durationUs ?: -1,
            title = sourceName,
        )
    }

    /** The Player's surface went with the app to the background; set up the display again when it returns. */
    @Volatile private var resumeAfterBackground = false

    @Volatile private var displayReady = false
    @Volatile private var pendingSurface: Surface? = null
    @Volatile private var playerRunning = false

    private fun tryStartPlayer() {
        if (_screen.value != Screen.Player || !displayReady || playerRunning) return
        val surface = pendingSurface ?: return
        val s = _session.value ?: return
        val stream = _selected.value ?: return
        playerRunning = true
        viewModelScope.launch(Dispatchers.IO) { startPlayer(s, stream, surface) }
    }

    // ------------------------------------------------------------------ display mode (frame-rate matching)

    private val prefs = app.getSharedPreferences("player", android.content.Context.MODE_PRIVATE).also {
        // Settings that no longer exist (the keep-alive redraw, "Close other apps", the video renderer): drop their saved values.
        val gone = listOf("windowKeepAlive", "closeOtherApps", "videoRenderer").filter { k -> it.contains(k) }
        if (gone.isNotEmpty()) it.edit().apply { gone.forEach { k -> remove(k) } }.apply()
    }
    private val _matchFrameRate = MutableStateFlow(prefs.getBoolean("matchFrameRate", true))
    val matchFrameRate: StateFlow<Boolean> = _matchFrameRate
    fun setMatchFrameRate(on: Boolean) {
        _matchFrameRate.value = on
        prefs.edit().putBoolean("matchFrameRate", on).apply()
    }

    /** Switch the HDMI output to the film's resolution (1080p for a 1080p film) so the TV upscales, not the Fire TV. */
    private val _matchResolution = MutableStateFlow(prefs.getBoolean("matchResolution", true))
    val matchResolution: StateFlow<Boolean> = _matchResolution
    fun setMatchResolution(on: Boolean) {
        _matchResolution.value = on
        prefs.edit().putBoolean("matchResolution", on).apply()
    }

    /** The clock in the top bar: 24-hour ("14:35") when on, 12-hour ("2:35 PM") when off. */
    private val _clock24h = MutableStateFlow(prefs.getBoolean("clock24h", false))
    val clock24h: StateFlow<Boolean> = _clock24h
    fun setClock24h(on: Boolean) {
        _clock24h.value = on
        prefs.edit().putBoolean("clock24h", on).apply()
    }


    /** Minutes since the Fire TV last booted (sleep included), logged so a run can be tied to a boot. */
    private fun deviceUptimeMin(): Long = android.os.SystemClock.elapsedRealtime() / 60_000

    /** Applied by MainActivity to window.attributes.preferredDisplayModeId (0 = system default). */
    private val _preferredDisplayModeId = MutableStateFlow(0)
    val preferredDisplayModeId: StateFlow<Int> = _preferredDisplayModeId

    /** Shown on the Player overlay, e.g. "3840x2160 @ 23.976 Hz (matched)" or "Switching the TV to 23.976 Hz…". */
    private val _displayStatus = MutableStateFlow<String?>(null)
    val displayStatus: StateFlow<String?> = _displayStatus

    private fun Display.Mode.info() = DisplayModeInfo(modeId, physicalWidth, physicalHeight, refreshRate)

    /**
     * After an HDMI mode change Fire OS re-reads the receiver's capabilities, and until then it
     * refuses bitstream AudioTracks (isDirectPlaybackSupported = false). Waits until the format the
     * audio plan needs is accepted again, looking again when Android announces an audio output
     * change ([AudioOutputChanges]), and at least every [AUDIO_RECHECK_MS] in case Fire OS changes it
     * without a word. Bounded; on timeout playback starts and reports any failure. The log says what
     * ended the wait, so the Fire TV shows whether its announcements come.
     */
    private suspend fun waitForAudioPassthrough(stream: AudioStreamInfo) {
        val plan = (OutputPlanner.plan(stream, _mode.value, _options.value) as? OutputPlanner.Result.Ok)?.plan ?: return
        if (plan.mode == ConcreteMode.PCM) return
        fun accepted() = AudioCapabilityProbe.isDirectSupported(plan.encoding, plan.sampleRate, plan.channelMask) == true
        val started = System.currentTimeMillis()
        _displayStatus.value = (_displayStatus.value ?: "") + "  ·  waiting for HDMI audio to return"
        val announcements = mutableListOf<String>()
        var endedBy = "accepted at once"
        AudioOutputChanges(getApplication()).use { changes ->
            while (!accepted()) {
                val left = AUDIO_PASSTHROUGH_TIMEOUT_MS - (System.currentTimeMillis() - started)
                if (left <= 0) { endedBy = "timeout"; break }
                val what = changes.next(minOf(left, AUDIO_RECHECK_MS))
                if (what != null) announcements += "${System.currentTimeMillis() - started} ms: $what"
                endedBy = what ?: "recheck"
            }
        }
        val ms = System.currentTimeMillis() - started
        val ok = accepted()
        _displayStatus.value = _displayStatus.value?.substringBefore("  ·  waiting")
        val fields = mapOf("ms" to ms, "endedBy" to endedBy, "announcements" to announcements.joinToString("; ").ifEmpty { "none" })
        if (ok) DiagnosticsLog.i("display", "HDMI audio accepts ${plan.encodingName} again", fields)
        else DiagnosticsLog.w("display", "HDMI audio still refuses ${plan.encodingName} after $ms ms; starting anyway", fields)
    }

    /** Requests the film's frame rate and resolution (see [DisplayModeMatcher]) and waits until the TV has switched. Returns true if it switched. Bounded. */
    private suspend fun matchDisplayMode(s: EngineSession): Boolean {
        val displayManager = getApplication<Application>().getSystemService(DisplayManager::class.java)
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val v = s.info.video.firstOrNull()
        if (display == null || v == null) return false
        val current = display.mode.info()
        val modes = display.supportedModes.map { it.info() }
        val r = DisplayModeMatcher.choose(
            current, modes, v.frameRate, v.width, v.height,
            matchRate = _matchFrameRate.value, matchResolution = _matchResolution.value,
        )
        DiagnosticsLog.i("display", "Choosing the display mode", mapOf(
            "film" to "${v.width}x${v.height} @ ${"%.3f".format(v.frameRate)} fps", "current" to current.toString(),
            "matchRate" to _matchFrameRate.value, "matchResolution" to _matchResolution.value, "modes" to modes.joinToString("; "),
        ))
        when (r) {
            is DisplayModeMatcher.Result.Keep -> {
                _displayStatus.value = "$current (${r.reason})"
                DiagnosticsLog.i("display", "Display mode kept", mapOf("mode" to current.toString(), "reason" to r.reason))
                return false
            }
            is DisplayModeMatcher.Result.Switch -> {
                val target = r.mode
                _displayStatus.value = "Switching the TV to $target…"
                DiagnosticsLog.i("display", "Requesting display mode", mapOf("from" to current.toString(), "to" to target.toString(), "reason" to r.reason))
                // Listening from before the request, so the change can't be missed. Android announces
                // the switch (DisplayListener); the mode is also read every DISPLAY_RECHECK_MS in case it doesn't.
                val started = System.currentTimeMillis()
                var reached = false
                var announced = 0
                DisplayChanges(displayManager, Display.DEFAULT_DISPLAY).use { changes ->
                    _preferredDisplayModeId.value = target.id
                    while (true) {
                        if (display.mode.modeId == target.id) { reached = true; break }
                        val left = DISPLAY_SWITCH_TIMEOUT_MS - (System.currentTimeMillis() - started)
                        if (left <= 0) break
                        if (changes.next(minOf(left, DISPLAY_RECHECK_MS))) announced++
                    }
                }
                val tookMs = System.currentTimeMillis() - started
                val now = display.mode.info()
                if (reached) {
                    // HDMI renegotiation also resets the audio link; give the receiver time to re-lock.
                    delay(DISPLAY_AUDIO_RELOCK_MS)
                    _displayStatus.value = "$now (matched)"
                    DiagnosticsLog.i("display", "Display mode switched", mapOf("mode" to now.toString(), "ms" to tookMs, "announcements" to announced))
                } else {
                    _displayStatus.value = "$now (TV did not switch to $target)"
                    DiagnosticsLog.w("display", "Display mode switch timed out", mapOf("requested" to target.toString(), "current" to now.toString(), "ms" to tookMs, "announcements" to announced))
                }
                return true
            }
        }
    }

    private fun restoreDisplayMode() {
        if (_preferredDisplayModeId.value != 0) {
            DiagnosticsLog.i("display", "Restoring the default display mode")
            _preferredDisplayModeId.value = 0
        }
        _displayStatus.value = null
    }

    /** The Player's engines (Phase 3): null when the Player isn't running. */
    @Volatile private var player: FilmPlayer? = null

    private val _playerPhase = MutableStateFlow<String?>(null)
    /** What the Player is waiting for right now (seek, decoder, display), null when nothing. */
    val playerPhase: StateFlow<String?> = _playerPhase
    /** The Player is reconnecting after the HDMI audio output went away (its audio failure is not shown meanwhile). */
    private val _playerRecovering = MutableStateFlow(false)
    val playerRecovering: StateFlow<Boolean> = _playerRecovering

    private val _playerFailure = MutableStateFlow<PlaybackFailure?>(null)
    /** A failure the player itself detected (seek, sync, a step of a restart). */
    val playerFailure: StateFlow<PlaybackFailure?> = _playerFailure
    private val _playerWarning = MutableStateFlow<String?>(null)
    val playerWarning: StateFlow<String?> = _playerWarning
    private val _clockDriftPpm = MutableStateFlow<Double?>(null)
    val clockDriftPpm: StateFlow<Double?> = _clockDriftPpm

    /** Audio delay (lip-sync adjustment), ms; positive = sound later. Kept between films. */
    private val _audioDelayMs = MutableStateFlow(prefs.getInt("audioDelayMs", 0))
    val audioDelayMs: StateFlow<Int> = _audioDelayMs

    fun adjustAudioDelay(stepMs: Int) {
        val v = (_audioDelayMs.value + stepMs).coerceIn(-FilmPlayer.MAX_AUDIO_DELAY_MS, FilmPlayer.MAX_AUDIO_DELAY_MS)
        _audioDelayMs.value = v
        prefs.edit().putInt("audioDelayMs", v).apply()
        player?.audioDelayUs = v * 1000L
        DiagnosticsLog.i("player", "Audio delay", mapOf("ms" to v))
    }

    /**
     * Clean bitstream start and stop (Mode B): bitstream silence before the film's sound and after
     * it when a film stops, so the receiver doesn't click ([AudioEngine.cleanBitstreamEdges]).
     */
    private val _cleanBitstreamEdges = MutableStateFlow(prefs.getBoolean("cleanBitstreamEdges", true))
    val cleanBitstreamEdges: StateFlow<Boolean> = _cleanBitstreamEdges

    fun setCleanBitstreamEdges(on: Boolean) {
        _cleanBitstreamEdges.value = on
        prefs.edit().putBoolean("cleanBitstreamEdges", on).apply()
        engine?.cleanBitstreamEdges = on
        DiagnosticsLog.i("player", "Clean bitstream start and stop", mapOf("on" to on))
    }

    fun nextChapter() = player?.nextChapter()
    fun previousChapter() = player?.previousChapter()

    /** The chapter playing now, e.g. "Chapter 4 (4/28)", or null. */
    fun chapterLabel(posUs: Long): String? = _session.value?.info?.chapters?.let { ChapterNav.label(it, posUs) }

    // ------------------------------------------------------------------ subtitles

    /**
     * A subtitle the Player can show: an embedded stream ([streamIndex], FFmpeg's) or, from Plex,
     * a file beside the film ([plex] with a key). [plex] is also how a choice is saved to Plex.
     */
    data class SubtitleOption(val id: String, val label: String, val detail: String, val streamIndex: Int? = null, val plex: PlexStream? = null)

    private val _subtitleOptions = MutableStateFlow<List<SubtitleOption>>(emptyList())
    val subtitleOptions: StateFlow<List<SubtitleOption>> = _subtitleOptions
    private val _subtitleChoice = MutableStateFlow<SubtitleOption?>(null)
    /** The subtitle showing; null = off. */
    val subtitleChoice: StateFlow<SubtitleOption?> = _subtitleChoice
    private val _subtitleNotice = MutableStateFlow<String?>(null)
    /** Loading or a problem with the chosen subtitle, for the Subtitles panel. */
    val subtitleNotice: StateFlow<String?> = _subtitleNotice
    /** The session the options were built for (0 = none). */
    @Volatile private var subtitlesFor = 0L
    @Volatile private var subtitleServer: PlexServer? = null
    /** External files already fetched and parsed, by option id (a restart of the Player reuses them). */
    private val externalCues = java.util.concurrent.ConcurrentHashMap<String, List<SubtitleCue>>()

    /** What to draw now, at the picture's clock. Called by the Player screen every frame or so. */
    fun visibleSubtitles(): List<SubtitleCue> {
        val p = player ?: return emptyList()
        return p.subtitles.at(p.subtitleClockUs())
    }

    /** Plex's subtitles for the part, matched to the file's streams; Plex's own choice is shown. */
    private fun setPlexSubtitles(s: EngineSession, req: PlexController.PlayRequest) {
        val ff = s.info.subtitles
        val plexSubs = req.part.subtitles
        val embedded = plexSubs.filter { !it.isExternal }
        val options = ArrayList<SubtitleOption>()
        val used = HashSet<Int>()
        plexSubs.forEach { ps ->
            if (ps.isExternal) {
                options += SubtitleOption("plex:${ps.id}", ps.label, "${ps.codec.uppercase()} file beside the film", plex = ps)
                return@forEach
            }
            // Plex's index is the container's stream index, as FFmpeg numbers them; else by position.
            val match = ff.firstOrNull { it.index == ps.index } ?: ff.getOrNull(embedded.indexOf(ps))
            if (match == null || !used.add(match.index)) {
                DiagnosticsLog.w("subtitles", "Plex's subtitle ${ps.label} has no matching stream in the file", mapOf("plexIndex" to ps.index))
                return@forEach
            }
            options += SubtitleOption("ff:${match.index}", ps.label, "${match.formatName} in the file", streamIndex = match.index, plex = ps)
        }
        ff.filter { it.index !in used }.forEach { options += SubtitleOption("ff:${it.index}", it.label, "${it.formatName} in the file", streamIndex = it.index) }
        subtitleServer = req.server
        externalCues.clear()
        _subtitleOptions.value = options
        _subtitleChoice.value = req.subtitle?.let { chosen -> options.firstOrNull { it.plex?.id == chosen.id } }
        _subtitleNotice.value = null
        subtitlesFor = s.handle
        DiagnosticsLog.i("subtitles", "Subtitles from Plex", mapOf("tracks" to options.size, "chosen" to _subtitleChoice.value?.label))
    }

    /** Any other source: the file's own subtitle streams, off to begin with. */
    private fun ensureSubtitleOptions(s: EngineSession) {
        if (subtitlesFor == s.handle) return
        subtitlesFor = s.handle
        subtitleServer = null
        externalCues.clear()
        _subtitleOptions.value = s.info.subtitles.map { SubtitleOption("ff:${it.index}", it.label, "${it.formatName} in the file", streamIndex = it.index) }
        _subtitleChoice.value = null
        _subtitleNotice.value = null
    }

    /** Shows [option] (null = off) on the Player; from Plex, the choice is saved there too. */
    fun chooseSubtitle(option: SubtitleOption?) {
        if (option?.id == _subtitleChoice.value?.id) return
        _subtitleChoice.value = option
        val s = _session.value
        val p = player
        if (s != null && p != null) applySubtitle(p, s, option)
        plexNowPlaying?.let { np -> if (option == null || option.plex != null) plex.chooseSubtitle(np.ratingKey, option?.plex) }
    }

    private val subtitleLock = kotlinx.coroutines.sync.Mutex()

    private fun applySubtitle(p: FilmPlayer, s: EngineSession, option: SubtitleOption?) {
        viewModelScope.launch(Dispatchers.IO) { subtitleLock.lock(); try { applySubtitleLocked(p, s, option) } finally { subtitleLock.unlock() } }
    }

    /** One change at a time, in order; a choice already replaced by a newer one is skipped. */
    private fun applySubtitleLocked(p: FilmPlayer, s: EngineSession, option: SubtitleOption?) {
        if (_subtitleChoice.value?.id != option?.id || player !== p) return
        if (option == null) {
            p.subtitles.off()
            _subtitleNotice.value = null
            return
        }
        val idx = option.streamIndex
        if (idx != null) {
            val err = p.subtitles.selectEmbedded(idx)
            if (_subtitleChoice.value?.id == option.id) _subtitleNotice.value = err?.let { "Could not show these subtitles: ${Redact.text(it)}" }
            return
        }
        val ps = option.plex ?: return
        val server = subtitleServer ?: return
        try {
            val cues = externalCues[option.id] ?: run {
                _subtitleNotice.value = "Loading the subtitle file…"
                val bytes = server.subtitleFile(ps)
                SubtitleFile.parse(bytes, ps.codec, s.info.startTimeUs).also { externalCues[option.id] = it }
            }
            if (_subtitleChoice.value?.id != option.id || player !== p) return
            p.subtitles.selectExternal(cues, option.label)
            _subtitleNotice.value = if (cues.isEmpty()) "The subtitle file has no lines CinemaEngine could read." else null
        } catch (e: Exception) {
            val msg = Redact.text(e.message)?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            DiagnosticsLog.e("subtitles", "Could not load the subtitle file: $msg", mapOf("track" to option.label))
            if (_subtitleChoice.value?.id == option.id) _subtitleNotice.value = "Could not load the subtitle file: $msg"
        }
    }

    /** Switches the Player to another audio track at the current position. */
    fun switchAudioTrack(stream: AudioStreamInfo) {
        val p = player ?: return
        if (stream.index == _selected.value?.index) return
        val mode = if (stream.codecKey.bitstream) _mode.value.takeIf { it != OutputMode.C_PCM } ?: OutputMode.D_AUTO else OutputMode.D_AUTO
        val plan = when (val r = OutputPlanner.plan(stream, mode, OutputOptions())) {
            is OutputPlanner.Result.Ok -> r.plan
            is OutputPlanner.Result.Error -> {
                _playerError.value = "Audio: ${r.failure}"
                return
            }
        }
        _selected.value = stream
        _mode.value = mode
        _options.value = OutputOptions()
        _playerError.value = null
        p.switchAudio(plan, stream.index)
    }

    /** After a failure: continue from the last position with fresh engines. */
    fun retryPlayer() {
        _playerError.value = null
        player?.retry()
    }

    @Synchronized
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun startPlayer(s: EngineSession, stream: AudioStreamInfo, surface: Surface) {
        stopPlayer()
        playerRunning = true
        _playerError.value = null
        fun error(msg: String) {
            DiagnosticsLog.e("player", msg)
            _playerError.value = msg
        }
        val audioPlan = when (val r = OutputPlanner.plan(stream, _mode.value, _options.value)) {
            is OutputPlanner.Result.Ok -> r.plan
            is OutputPlanner.Result.Error -> {
                playerRunning = false
                return error("Audio: ${r.failure}")
            }
        }
        // The Player plays films. A file with no picture (a sound-only test file) plays on the
        // audio test bench instead; its own player was removed with CinemaEngine's video renderer.
        val v = s.info.video.firstOrNull() ?: run {
            playerRunning = false
            return error("This file has no picture. The Player plays films; play a sound-only file on the audio test bench (choose a track and a mode).")
        }
        // Selects the video stream natively and plans its decoding (Dolby Vision mode set); null = failed.
        fun prepareVideo(): Pair<VideoConfig, VideoPlan>? {
            val json = NativeBridge.selectVideo(s.handle, v.index)
            if (!JSONObject(json).optBoolean("ok")) {
                error("Video: ${JSONObject(json).optString("error")}"); return null
            }
            val config = VideoConfig.parse(json)
            return when (val r = VideoPlanner.plan(
                config, VideoDecoders.candidates(), hdr10Only = playerHdr10Only,
                allowSoftware = BuildConfig.DEBUG && VideoDecoders.isEmulator(),
            )) {
                is VideoPlanner.Result.Error -> { error("Video: ${r.message}"); null }
                is VideoPlanner.Result.Ok -> {
                    val plan = r.plan
                    if (plan.dvMode != null && !NativeBridge.setVideoDolbyVisionMode(s.handle, plan.dvMode)) {
                        error("Video: ${NativeBridge.lastError(s.handle)}"); null
                    } else {
                        _playerVideo.value = config to plan
                        config to plan
                    }
                }
            }
        }
        val e = engine ?: AudioEngine(s).also { engine = it }.also { it.cleanBitstreamEdges = _cleanBitstreamEdges.value }
        val p: FilmPlayer = ExoFilmPlayer(getApplication(), s, e, viewModelScope, ::prepareVideo, surface)
        p.audioDelayUs = _audioDelayMs.value * 1000L
        player = p
        ensureSubtitleOptions(s)
        applySubtitle(p, s, _subtitleChoice.value)
        val startPts = s.info.startTimeUs + playerStartUs
        val startPaused = playerStartPaused
        playerStartUs = 0
        playerStartPaused = false
        p.start(audioPlan, stream.index, startPts, paused = startPaused)
        DiagnosticsLog.i(
            "player", "Playing",
            mapOf(
                "audio" to "${stream.codecKey.label} via ${audioPlan.mode.label}",
                "video" to "${v.codec} ${v.width}x${v.height}",
                "display" to (_displayStatus.value ?: "-"),
                "renderer" to "ExoPlayer",
                "startUs" to startPts, "paused" to startPaused, "audioDelayMs" to _audioDelayMs.value, "cleanBitstreamEdges" to _cleanBitstreamEdges.value, "chapters" to s.info.chapters.size,
                "deviceUptimeMin" to deviceUptimeMin(),
            ),
        )
    }

    @Synchronized
    fun stopPlayer() {
        playerRunning = false
        player?.release()
        player = null
        _videoStats.value = null
        _playerPhase.value = null
        _playerFailure.value = null
        _playerRecovering.value = false
        _playerWarning.value = null
        _clockDriftPpm.value = null
        engine?.videoStarved = { false }
        engine?.let { _status.value = it.status.value }
    }

    // ------------------------------------------------------------------ results

    fun saveResult(): Boolean {
        val stream = _selected.value ?: return false
        val st = _status.value
        val plan = st.plan
        val received = _receiver.value
        if (plan == null || received == null) {
            _message.value = "Start playback and choose what the Denon shows before saving."
            return false
        }
        val caps = _capabilities.value
        val record = ValidationRecord(
            id = ValidationRecord.newId(),
            timeMs = System.currentTimeMillis(),
            codecKey = stream.codecKey,
            sourceName = sourceName,
            streamDescription = stream.label,
            mode = plan.mode,
            options = plan.options,
            encodingName = plan.encodingName,
            sampleRate = plan.sampleRate,
            channelMaskName = AudioEncodings.channelMaskName(plan.channelMask),
            appDirectSupported = st.directSupported,
            appTrackInit = st.trackInit,
            appBytesWritten = st.bytesWritten,
            appUnderruns = st.underruns,
            appError = st.failure?.toString(),
            appRoutedDevice = st.routedDevice,
            receiverFormat = received,
            surroundSetting = caps?.globalSettings?.entries?.joinToString { "${it.key}=${it.value}" } ?: "",
            deviceModel = ValidationRecord.deviceModel(),
            deviceBuild = ValidationRecord.deviceBuild(),
            notes = plan.notes.joinToString("; "),
            sourceDelivery = listOfNotNull(
                _resolved.value?.providerName,
                _delivery.value?.status?.name,
                _resolved.value?.evidence?.name,
            ).joinToString(" / "),
        )
        store.add(record)
        DiagnosticsLog.i("validation", "Result saved", mapOf("record" to record.toJson().toString()))
        _message.value = "Saved: ${record.codecKey.label} via ${record.mode.label} = ${received.label} (${record.verdict.name})"
        return true
    }

    fun deleteResult(id: String) = store.delete(id)

    // ------------------------------------------------------------------ diagnostics

    fun refreshCapabilities() {
        viewModelScope.launch(Dispatchers.IO) {
            val report = runCatching { AudioCapabilityProbe.probe(getApplication()) }.getOrNull()
            _capabilities.value = report
            if (report != null) {
                DiagnosticsLog.i("capabilities", "Probed audio capabilities", mapOf("report" to capabilitiesJson(report).toString()))
            }
            val video = runCatching { VideoCapabilityProbe.probe(getApplication()) }
                .onFailure { DiagnosticsLog.e("capabilities", "Video capability probe failed: ${it.message}") }
                .getOrNull()
            _videoCapabilities.value = video
            if (video != null) {
                DiagnosticsLog.i("capabilities", "Probed video capabilities", mapOf("report" to VideoCapabilityProbe.toJson(video).toString()))
            }
        }
    }

    fun exportDiagnostics() {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val dir = StoragePaths.dir(app, "exports")
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val validations = store.export()
            val caps = _capabilities.value?.let { File(dir, "capabilities-$stamp.json").apply { writeText(capabilitiesJson(it).toString(2)) } }
            val ffmpeg = File(dir, "engine-$stamp.json").apply { writeText(JSONObject(ffmpegInfo).toString(2)) }
            val msg = "Exported to ${dir.absolutePath}: ${validations.name}, ${caps?.name ?: "(no capabilities)"}, ${ffmpeg.name}. " +
                "Logs: ${DiagnosticsLog.logDirectory?.absolutePath}"
            DiagnosticsLog.i("export", msg)
            _message.value = msg
        }
    }

    fun capabilitiesJson(r: AudioCapabilityProbe.Report): JSONObject {
        val o = JSONObject()
        o.put("device", JSONObject(r.device as Map<*, *>))
        o.put("outputs", JSONArray().apply {
            r.outputs.forEach { d ->
                put(JSONObject().put("id", d.id).put("type", d.type).put("name", d.name)
                    .put("encodings", JSONArray(d.encodings)).put("channelCounts", JSONArray(d.channelCounts))
                    .put("sampleRates", JSONArray(d.sampleRates)))
            }
        })
        o.put("hdmiPlugEncodings", r.hdmiPlugEncodings?.let { JSONArray(it) } ?: JSONObject.NULL)
        o.put("hdmiPlugMaxChannels", r.hdmiPlugMaxChannels ?: JSONObject.NULL)
        o.put("globalSettings", JSONObject(r.globalSettings.mapValues { it.value ?: JSONObject.NULL }))
        o.put("audioManager", JSONObject(r.audioManagerProps.mapValues { it.value ?: JSONObject.NULL }))
        o.put("directPlayback", JSONArray().apply {
            r.direct.forEach { d ->
                put(JSONObject().put("label", d.label).put("encoding", AudioEncodings.name(d.encoding))
                    .put("sampleRate", d.sampleRate).put("channelMask", AudioEncodings.channelMaskName(d.channelMask))
                    .put("isDirectPlaybackSupported", d.directSupported ?: JSONObject.NULL)
                    .put("minBufferSize", d.minBufferSize))
            }
        })
        o.put("audioDecoders", JSONArray(r.audioDecoders))
        o.put("video", _videoCapabilities.value?.let { VideoCapabilityProbe.toJson(it) } ?: JSONObject.NULL)
        return o
    }

    override fun onCleared() {
        if (filmSystemSessionLazy.isInitialized()) filmSystemSession.release()
        closeSession()
        restoreDisplayMode()
        super.onCleared()
    }
}
