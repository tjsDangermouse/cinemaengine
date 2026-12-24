package dev.cinemaengine.ui

import android.app.Application
import android.content.Context
import android.net.wifi.WifiManager
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.Redact
import dev.cinemaengine.provider.ResolvedMedia
import dev.cinemaengine.provider.Resolution
import dev.cinemaengine.provider.plex.PlexAccount
import dev.cinemaengine.provider.plex.PlexConnection
import dev.cinemaengine.provider.plex.PlexConnections
import dev.cinemaengine.provider.plex.PlexEpisodes
import dev.cinemaengine.provider.plex.PlexGdm
import dev.cinemaengine.provider.plex.PlexHttp
import dev.cinemaengine.provider.plex.PlexHttpException
import dev.cinemaengine.provider.plex.PlexHub
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexMedia
import dev.cinemaengine.provider.plex.PlexPart
import dev.cinemaengine.provider.plex.PlexSection
import dev.cinemaengine.provider.plex.PlexServer
import dev.cinemaengine.provider.plex.PlexNetwork
import dev.cinemaengine.provider.plex.PlexServerRecord
import dev.cinemaengine.provider.plex.PlexTrust
import dev.cinemaengine.provider.plex.PlexStream
import dev.cinemaengine.provider.plex.PlexVersions
import dev.cinemaengine.provider.plex.PlexTv
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Phase 4: the Plex side of the app. Holds sign-in, server discovery and connection, and the
 * state of each Plex screen, and turns "play this version" into a [ResolvedMedia] for the engine.
 * Playback itself stays in [AppViewModel]; this class never touches the engine.
 */
class PlexController(private val app: Application, private val scope: CoroutineScope, private val host: Host) {

    /** What the controller needs from the rest of the app. Called on the main thread. */
    interface Host {
        fun navigate(s: Screen)
        fun replace(s: Screen)
        fun back()
        fun goTo(s: Screen)
        fun currentScreen(): Screen
        /** The tab the current screen is shown under (a page below a tab keeps its tab), or null. */
        fun currentTab(): NavTab?
        fun play(request: PlayRequest)
    }

    /** One film or episode to open: [analyse] opens the audio test bench instead of playing. */
    data class PlayRequest(
        val server: PlexServer,
        val item: PlexItem,
        val media: PlexMedia,
        val part: PlexPart,
        val resolved: ResolvedMedia,
        val audio: PlexStream?,
        val startMs: Long,
        val analyse: Boolean,
        /** The subtitle chosen in Plex (null = off), and every subtitle Plex lists for the part. */
        val subtitle: PlexStream? = null,
    )

    val account = PlexAccount(app)
    private val tv = PlexTv(account.identity)

    private fun now() = System.currentTimeMillis()
    private fun message(e: Throwable): String = Redact.text(e.message)?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    private suspend fun onMain(block: () -> Unit) = withContext(Dispatchers.Main) { block() }

    // ------------------------------------------------------------------ account

    data class AccountState(val user: String?, val persistent: Boolean, val problem: String? = null) {
        val signedIn: Boolean get() = user != null
    }

    private val _account = MutableStateFlow(AccountState(account.token?.let { account.userName ?: "Plex account" }, account.persistent))
    val accountState: StateFlow<AccountState> = _account

    data class SignInState(
        val startedMs: Long,
        val code: String? = null,
        val expiresAtMs: Long = 0,
        val status: String = "",
        val error: String? = null,
        val checks: Int = 0,
    )

    private val _signIn = MutableStateFlow<SignInState?>(null)
    val signIn: StateFlow<SignInState?> = _signIn
    private var signInJob: Job? = null

    fun startSignIn() {
        signInJob?.cancel()
        _signIn.value = SignInState(now(), status = "Asking plex.tv for a sign-in code…")
        if (host.currentScreen() != Screen.PlexSignIn) host.navigate(Screen.PlexSignIn)
        signInJob = scope.launch(Dispatchers.IO) {
            val pin = try {
                tv.createPin()
            } catch (e: Exception) {
                DiagnosticsLog.e("plex", "Could not get a sign-in code: ${message(e)}")
                _signIn.update { it?.copy(error = "Could not reach plex.tv: ${message(e)}") }
                return@launch
            }
            val expires = now() + pin.expiresInSec * 1000L
            _signIn.update { it?.copy(code = pin.code, expiresAtMs = expires, status = "Waiting for the code to be entered") }
            while (isActive && now() < expires) {
                delay(2_000)
                val checked = try {
                    tv.checkPin(pin.id)
                } catch (e: Exception) {
                    _signIn.update { it?.copy(status = "plex.tv did not answer (${message(e)}); trying again") }
                    continue
                }
                _signIn.update { it?.copy(checks = it.checks + 1, status = "Waiting for the code to be entered") }
                val token = checked.authToken ?: continue
                _signIn.update { it?.copy(status = "Code accepted; checking the account") }
                val user = try {
                    tv.user(token)
                } catch (e: Exception) {
                    _signIn.update { it?.copy(error = "plex.tv accepted the code but the account check failed: ${message(e)}") }
                    return@launch
                }
                account.signIn(token, user.displayName)
                _account.value = AccountState(user.displayName, account.persistent)
                _signIn.value = null
                // A server found before signing in (at a first start) was connected without the
                // token, and its libraries refused it (HTTP 401). Forget it, so the search below
                // connects it again, signed in. The search starts before going back: Back from the
                // sign-in page cancels this job, which left the error on Home (23 Dec).
                _server.value = null
                refreshServers()
                onMain { if (host.currentScreen() == Screen.PlexSignIn) host.back() }
                return@launch
            }
            if (isActive) {
                DiagnosticsLog.w("plex", "Sign-in code expired unused")
                _signIn.update { it?.copy(error = "The code expired before it was entered. Choose New code to try again.") }
            }
        }
    }

    fun cancelSignIn() {
        signInJob?.cancel()
        signInJob = null
        _signIn.value = null
    }

    fun signOut() {
        account.signOut()
        _account.value = AccountState(null, account.persistent)
        _server.value = null
        refreshServers()
    }

    // ------------------------------------------------------------------ start-up

    private val _startingUp = MutableStateFlow(false)
    /**
     * True from [startUp] until Home has something to show: the last server's rows loaded, the
     * connection failed, nothing to connect to, or [STARTUP_LIMIT_MS] passed. The splash shows meanwhile.
     */
    val startingUp: StateFlow<Boolean> = _startingUp
    private var startupStartedMs = 0L
    val startupStarted: Long get() = startupStartedMs

    /** At app start: find the servers and connect the last one, behind the splash. */
    fun startUp() {
        startupStartedMs = now()
        _startingUp.value = true
        refreshServers()
        scope.launch {
            delay(STARTUP_LIMIT_MS)
            endStartup("timed out after ${STARTUP_LIMIT_MS / 1000} s")
        }
    }

    /**
     * Ends the splash once. Not signed in and no usable server (none found, none answered, or it
     * needs a sign-in): the sign-in page opens, as long as Home is still the screen.
     */
    private fun endStartup(why: String) {
        if (!_startingUp.compareAndSet(true, false)) return
        DiagnosticsLog.i("plex", "Start-up finished", mapOf("result" to why, "ms" to now() - startupStartedMs))
        scope.launch(Dispatchers.Main) {
            val usable = _server.value != null && _home.value.error == null
            if (!usable && account.token == null && host.currentScreen() == Screen.Home) startSignIn()
        }
    }

    // ------------------------------------------------------------------ servers

    data class DiscoveryState(
        val running: Boolean = false,
        val startedMs: Long = 0,
        val windowMs: Long = GDM_WINDOW_MS,
        val summary: String? = null,
        val problems: List<String> = emptyList(),
    )

    private val _discovery = MutableStateFlow(DiscoveryState())
    val discovery: StateFlow<DiscoveryState> = _discovery
    private val _servers = MutableStateFlow<List<PlexServerRecord>>(emptyList())
    val servers: StateFlow<List<PlexServerRecord>> = _servers

    /** Servers from the account (plex.tv), the LAN (GDM) and addresses added by hand, merged by machine id. */
    fun refreshServers() {
        if (_discovery.value.running) return
        _discovery.value = DiscoveryState(running = true, startedMs = now())
        scope.launch(Dispatchers.IO) {
            val problems = mutableListOf<String>()
            val token = account.token
            val (fromTv, fromGdm, fromManual) = kotlinx.coroutines.coroutineScope {
                val tvJob = async {
                    if (token == null) emptyList() else try {
                        tv.servers(token).also { if (account.token == token) account.confirmedServers = it }
                    } catch (e: PlexHttpException) {
                        if (e.code == 401) {
                            account.signOut()
                            _account.value = AccountState(null, account.persistent, "plex.tv no longer accepts this sign-in (HTTP 401). Sign in again.")
                        }
                        synchronized(problems) { problems += "plex.tv server list: ${message(e)}" }
                        account.confirmedServers // none after a 401, which signed out
                    } catch (e: Exception) {
                        synchronized(problems) { problems += "plex.tv server list: ${message(e)}" }
                        account.confirmedServers
                    }
                }
                val gdmJob = async { gdmSearch(problems) }
                val manualJobs = account.manualServers().map { uri ->
                    async {
                        try {
                            val id = PlexServer.probe(uri, account.identity)
                            PlexServerRecord(id.machineId, id.name.ifEmpty { uri }, id.version, null, null, false, listOf(PlexConnection(uri, PlexNetwork.isHome(uri), false, "address")))
                        } catch (e: Exception) {
                            synchronized(problems) { problems += "Server at ${Redact.url(uri)}: ${message(e)}" }
                            null
                        }
                    }
                }
                Triple(tvJob.await(), gdmJob.await(), manualJobs.awaitAll().filterNotNull())
            }
            val merged = PlexTrust.merge(fromTv, fromGdm, fromManual, lastServer = account.lastServer)
            _servers.value = merged
            val summary = "${merged.size} server(s): ${fromTv.size} from your Plex account, ${fromGdm.size} answered on the local network (GDM), ${fromManual.size} added by address."
            DiagnosticsLog.i(
                "plex", "Server discovery finished",
                mapOf("servers" to merged.joinToString("; ") { it.toString() }, "problems" to problems.joinToString("; "), "ms" to now() - _discovery.value.startedMs),
            )
            _discovery.value = _discovery.value.copy(running = false, summary = summary, problems = problems.toList())
            onMain { autoConnect(merged) }
        }
    }

    /**
     * Opens the last-used server when nothing is connected yet (at start-up and after signing in),
     * or the account's only server if none was ever chosen ([PlexTrust.autoConnect]). Stays on the current screen: Home shows
     * the progress and the result.
     */
    private fun autoConnect(servers: List<PlexServerRecord>) {
        if (_server.value != null || _connect.value?.running == true) return
        val record = PlexTrust.autoConnect(servers, account.lastServer) ?: run {
            endStartup(if (servers.isEmpty()) "no server found" else "no server to open by itself among ${servers.size}")
            return
        }
        DiagnosticsLog.i("plex", "Connecting without being asked", mapOf("server" to record.name))
        openServer(record, fromUser = false)
    }

    private fun gdmSearch(problems: MutableList<String>): List<PlexServerRecord> {
        val wifi = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager?
        val lock = runCatching { wifi?.createMulticastLock("cinemaengine-gdm")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        return try {
            PlexGdm.search(GDM_WINDOW_MS) { r -> DiagnosticsLog.i("plex", "GDM reply", mapOf("name" to r.name, "host" to r.host, "port" to r.port, "version" to r.version)) }
                .map { r -> PlexServerRecord(r.machineId, r.name, r.version, null, null, false, listOf(PlexConnection(r.uri, true, false, PlexConnection.GDM))) }
        } catch (e: Exception) {
            synchronized(problems) { problems += "Local discovery (GDM): ${message(e)}" }
            emptyList()
        } finally {
            runCatching { lock?.release() }
        }
    }

    data class ConnectAttempt(val connection: PlexConnection, val ok: Boolean, val result: String)

    data class ConnectState(
        val serverName: String,
        val running: Boolean,
        val startedMs: Long,
        val attempts: List<ConnectAttempt> = emptyList(),
        val error: String? = null,
    )

    private val _connect = MutableStateFlow<ConnectState?>(null)
    val connect: StateFlow<ConnectState?> = _connect
    private val _server = MutableStateFlow<PlexServer?>(null)
    val server: StateFlow<PlexServer?> = _server

    /**
     * Tries every usable address of the server at once (3 s each) and keeps the best that answers.
     * [fromUser]: chosen in Settings, so Home is shown once connected; otherwise (auto-connect)
     * the current screen stays.
     */
    fun openServer(record: PlexServerRecord, fromUser: Boolean = true) {
        if (_connect.value?.running == true) return
        _connect.value = ConnectState(record.name, running = true, startedMs = now())
        scope.launch(Dispatchers.IO) {
            val lastUri = account.lastConnection(record.machineId)
            val candidates = PlexConnections.candidates(record)
                .sortedWith(compareBy<PlexConnections.Candidate> { it.rejected != null }.thenBy { it.connection.uri != lastUri })
            val attempts = kotlinx.coroutines.coroutineScope {
                candidates.map { c ->
                    async {
                        if (c.rejected != null) return@async ConnectAttempt(c.connection, false, "not tried: ${c.rejected}")
                        PlexNetwork.problem(c.connection.uri)?.let { return@async ConnectAttempt(c.connection, false, "not tried: $it") }
                        val t0 = now()
                        try {
                            val id = PlexServer.probe(c.connection.uri, account.identity)
                            if (record.machineId.isNotEmpty() && id.machineId != record.machineId) {
                                ConnectAttempt(c.connection, false, "a different server answered (${id.name.ifEmpty { id.machineId }})")
                            } else ConnectAttempt(c.connection, true, "answered in ${now() - t0} ms")
                        } catch (e: Exception) {
                            ConnectAttempt(c.connection, false, message(e))
                        }
                    }
                }.awaitAll()
            }
            attempts.forEach { a ->
                DiagnosticsLog.log(
                    if (a.ok) DiagnosticsLog.Level.INFO else DiagnosticsLog.Level.WARN, "plex", "Connection attempt",
                    mapOf("server" to record.name, "address" to Redact.url(a.connection.uri), "kind" to a.connection.label, "result" to a.result),
                )
            }
            val chosen = attempts.firstOrNull { it.ok }
            if (chosen == null) {
                _connect.value = ConnectState(
                    record.name, running = false, startedMs = _connect.value?.startedMs ?: now(), attempts = attempts,
                    error = when {
                        candidates.isEmpty() -> "Plex lists no address for this server."
                        attempts.any { PlexNetwork.REFUSED in it.result } ->
                            "It could not be reached safely. An unencrypted internet address was not used, to protect your Plex sign-in."
                        else -> "None of the server's addresses answered."
                    },
                )
                endStartup("could not connect to ${record.name}")
                return@launch
            }
            val token = PlexTrust.tokenFor(record, account.token)
            val server = PlexServer(
                machineId = record.machineId, name = record.name, version = record.version,
                baseUrl = chosen.connection.uri.trimEnd('/'), token = token, identity = account.identity, connection = chosen.connection,
            )
            account.lastServer = record.machineId
            account.setLastConnection(record.machineId, chosen.connection.uri)
            DiagnosticsLog.i("plex", "Connected", mapOf("server" to record.name, "via" to chosen.connection.label, "signedIn" to server.signedIn))
            _server.value = server
            _browse.value = emptyMap()
            _details.value = emptyMap()
            _search.value = SearchState()
            _home.value = HomeState(loading = true, loadingSinceMs = now())
            _connect.value = null
            if (fromUser) onMain { host.goTo(Screen.Home) }
            loadHome()
        }
    }

    data class AddServerState(val running: Boolean = false, val problem: String? = null)

    private val _addServer = MutableStateFlow(AddServerState())
    val addServer: StateFlow<AddServerState> = _addServer

    /** A server typed by address: checked with `/identity`, remembered, then opened. */
    fun addServer(input: String) {
        val uri = PlexConnections.manualUri(input) ?: run {
            _addServer.value = AddServerState(problem = "Not an address: $input")
            return
        }
        if (_addServer.value.running) return
        _addServer.value = AddServerState(running = true)
        scope.launch(Dispatchers.IO) {
            try {
                PlexNetwork.problem(uri)?.let { problem ->
                    val hint = if (problem == PlexNetwork.REFUSED) ". Type the address with https:// in front, or use the server's home address" else ""
                    throw IOException(problem + hint)
                }
                val id = PlexServer.probe(uri, account.identity)
                account.addManualServer(uri)
                DiagnosticsLog.i("plex", "Server added by address", mapOf("address" to Redact.url(uri), "name" to id.name, "version" to id.version))
                val known = (_servers.value + account.confirmedServers).filter { it.machineId == id.machineId }.maxByOrNull { it.inAccount }
                val record = known?.copy(connections = (listOf(PlexConnection(uri, PlexNetwork.isHome(uri), false, "address")) + known.connections).distinctBy { it.uri.lowercase() })
                    ?: PlexServerRecord(id.machineId, id.name.ifEmpty { uri }, id.version, null, null, false, listOf(PlexConnection(uri, PlexNetwork.isHome(uri), false, "address")))
                _servers.value = PlexTrust.merge(listOf(record), _servers.value, lastServer = account.lastServer)
                _addServer.value = AddServerState()
                onMain { host.back() }
                openServer(record)
            } catch (e: Exception) {
                DiagnosticsLog.w("plex", "Server by address not reachable", mapOf("address" to Redact.url(uri), "error" to message(e)))
                _addServer.value = AddServerState(problem = "${Redact.url(uri)}: ${message(e)}")
            }
        }
    }

    fun forgetManualServers() {
        account.clearManualServers()
        refreshServers()
    }

    // ------------------------------------------------------------------ server home

    data class HomeState(
        val sections: List<PlexSection> = emptyList(),
        val continueWatching: List<PlexItem> = emptyList(),
        val recentlyAdded: List<PlexItem> = emptyList(),
        val loading: Boolean = false,
        val loadingSinceMs: Long = 0,
        val error: String? = null,
        val rowProblems: List<String> = emptyList(),
    )

    private val _home = MutableStateFlow(HomeState())
    val home: StateFlow<HomeState> = _home

    fun loadHome() {
        val server = _server.value ?: return
        _home.update { it.copy(loading = true, loadingSinceMs = now(), error = null) }
        scope.launch(Dispatchers.IO) {
            val sections = try {
                server.sections()
            } catch (e: Exception) {
                val hint = if (e is PlexHttpException && e.code == 401) {
                    when {
                        server.signedIn -> " The server refused this account's token."
                        account.token == null -> " This server needs a Plex sign-in."
                        else -> " This server isn't confirmed as one of your Plex account's, so your sign-in was not sent to it. " +
                            "If it is yours, check the internet connection and search for servers again."
                    }
                } else ""
                _home.update { it.copy(loading = false, error = "Could not list the libraries: ${message(e)}.$hint") }
                endStartup("could not list the libraries")
                return@launch
            }
            val problems = mutableListOf<String>()
            val cw = runCatching { server.continueWatching() }.onFailure { problems += "Continue watching: ${message(it)}" }.getOrDefault(emptyList())
            val ra = runCatching { server.recentlyAdded() }.onFailure { problems += "Recently added: ${message(it)}" }.getOrDefault(emptyList())
            _home.value = HomeState(sections, cw, ra, loading = false, rowProblems = problems)
            endStartup("home loaded")
        }
    }

    // ------------------------------------------------------------------ browse (grids)

    data class BrowseState(
        val path: String,
        val title: String,
        val items: List<PlexItem> = emptyList(),
        val total: Int? = null,
        val nextStart: Int = 0,
        val hasMore: Boolean = true,
        val loading: Boolean = false,
        val loadingSinceMs: Long = 0,
        val error: String? = null,
    ) {
        /** Grid position to return to (not part of equality: written on every focus move). */
        @Volatile var focusIndex: Int = 0
        /**
         * Where the grid was scrolled when the page was left (first visible item and its offset), or
         * -1 before that. Only the focused card was kept until 24 Dec, so coming back put its row at
         * the top and the TV's focus scrolling then slid the grid to bring it a third of the way down.
         */
        @Volatile var scrollIndex: Int = -1
        @Volatile var scrollOffset: Int = 0

        /** This copy, with [from]'s place in the grid (focus and scroll), which [copy] doesn't carry. */
        fun keepingSpotOf(from: BrowseState): BrowseState = also {
            focusIndex = from.focusIndex
            scrollIndex = from.scrollIndex
            scrollOffset = from.scrollOffset
        }
    }

    private val _browse = MutableStateFlow<Map<String, BrowseState>>(emptyMap())
    val browse: StateFlow<Map<String, BrowseState>> = _browse

    /**
     * [sectionKey] adds the All / Collections switch for a library section. The page is shown
     * under the tab of the screen it is opened from.
     */
    fun openBrowse(path: String, title: String, sectionKey: String? = null, replace: Boolean = false) {
        if (_browse.value[path] == null || _browse.value[path]?.error != null) {
            _browse.update { it + (path to BrowseState(path, title)) }
            loadMore(path)
        }
        val screen = Screen.PlexBrowse(path, title, sectionKey, tab = host.currentTab())
        if (replace) host.replace(screen) else host.navigate(screen)
    }

    /**
     * A library's titles ([collections] false) or its collections, as a top-level destination
     * (the Library and Collections tabs: the back stack resets to Home).
     */
    fun openLibrary(section: PlexSection, collections: Boolean = false) {
        val path = "/library/sections/${section.key}/" + if (collections) "collections" else "all"
        if (_browse.value[path] == null || _browse.value[path]?.error != null) {
            _browse.update { it + (path to BrowseState(path, section.title)) }
            loadMore(path)
        }
        host.goTo(Screen.PlexBrowse(path, section.title, section.key))
    }

    fun loadMore(path: String) {
        val server = _server.value ?: return
        val st = _browse.value[path] ?: return
        if (st.loading || (!st.hasMore && st.error == null)) return
        _browse.update { it + (path to st.copy(loading = true, loadingSinceMs = now(), error = null).keepingSpotOf(st)) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { server.page(path, st.nextStart) }
            _browse.update { map ->
                val cur = map[path] ?: return@update map
                val next = result.fold(
                    { p -> cur.copy(items = cur.items + p.items, total = p.total, nextStart = p.start + p.returned, hasMore = p.hasMore && p.returned > 0, loading = false) },
                    { e -> cur.copy(loading = false, error = message(e)) },
                )
                // A season or episode grid starts on the one to watch next; the first page decides.
                next.keepingSpotOf(cur)
                if (cur.items.isEmpty() && next.items.isNotEmpty()) next.focusIndex = PlexEpisodes.focusIndex(next.items)
                map + (path to next)
            }
            result.onFailure { DiagnosticsLog.e("plex", "Browse failed: ${message(it)}", mapOf("path" to path)) }
        }
    }

    /**
     * Loads a grid again from the start if it is open or cached (a season's episodes after one was
     * watched), so its watched marks and its starting card are current.
     */
    private fun refreshBrowse(path: String) {
        val st = _browse.value[path] ?: return
        _browse.update { it + (path to BrowseState(path, st.title)) }
        loadMore(path)
    }

    /**
     * Reads [ratingKeys] again (a film or episode just watched or marked, and its season and show)
     * and puts their watched state and resume point into every grid and search result already
     * loaded. Grids are kept for the whole run, so without this a film watched from the Library
     * still showed as not watched there. Items are changed in place, so a grid keeps its position.
     */
    private suspend fun refreshWatchState(server: PlexServer, ratingKeys: List<String>) {
        val fresh = withContext(Dispatchers.IO) {
            ratingKeys.filter { it.isNotEmpty() }.distinct().mapNotNull { rk ->
                runCatching { server.metadata(rk) }
                    .onFailure { DiagnosticsLog.w("plex", "Watched state not refreshed: ${message(it)}", mapOf("ratingKey" to rk)) }
                    .getOrNull()
            }.associateBy { it.ratingKey }
        }
        if (fresh.isEmpty() || _server.value?.machineId != server.machineId) return
        fun patch(items: List<PlexItem>): List<PlexItem> =
            if (items.none { it.ratingKey in fresh }) items
            else items.map { old ->
                fresh[old.ratingKey]?.let { f ->
                    old.copy(
                        viewCount = f.viewCount, viewOffsetMs = f.viewOffsetMs,
                        leafCount = f.leafCount ?: old.leafCount, viewedLeafCount = f.viewedLeafCount ?: old.viewedLeafCount,
                    )
                } ?: old
            }
        _browse.update { map ->
            map.mapValues { (_, st) ->
                val items = patch(st.items)
                if (items === st.items) st else st.copy(items = items).keepingSpotOf(st)
            }
        }
        _search.update { s -> s.copy(hubs = s.hubs?.map { h -> h.copy(items = patch(h.items)) }) }
    }

    /** A film or episode opens its detail page; shows, seasons and collections open their children. */
    fun openItem(item: PlexItem) {
        if (item.isPlayable) openDetail(item.ratingKey, item)
        else openBrowse(item.key.ifEmpty { "/library/metadata/${item.ratingKey}/children" }, item.fullTitle)
    }

    // ------------------------------------------------------------------ detail

    data class DetailState(
        val ratingKey: String,
        val item: PlexItem? = null,
        val loading: Boolean = false,
        val loadingSinceMs: Long = 0,
        val error: String? = null,
        val mediaIndex: Int = 0,
        val partIndex: Int = 0,
        /** Busy saving a choice to the server, or the result of the last action. */
        val notice: String? = null,
        /** Full metadata (streams included) has been loaded; list entries alone don't carry streams. */
        val full: Boolean = false,
        /** The user picked [mediaIndex] by hand; otherwise it follows [PlexVersions.best]. */
        val versionChosen: Boolean = false,
        /** "More like this" on the film page: null until asked for (only the film page asks). */
        val related: List<PlexItem>? = null,
    ) {
        /** Index of the best-quality version (see [PlexVersions]). */
        val bestMediaIndex: Int get() = PlexVersions.best(item?.media.orEmpty())
        val media: PlexMedia? get() = item?.media?.getOrNull(mediaIndex)
        val part: PlexPart? get() = media?.parts?.getOrNull(partIndex)
        val audio: PlexStream? get() = part?.audio?.let { a -> a.firstOrNull { it.selected } ?: a.firstOrNull { it.default } ?: a.firstOrNull() }
        val subtitle: PlexStream? get() = part?.subtitles?.firstOrNull { it.selected }
    }

    private val _details = MutableStateFlow<Map<String, DetailState>>(emptyMap())
    val details: StateFlow<Map<String, DetailState>> = _details

    private fun updateDetail(rk: String, f: (DetailState) -> DetailState) = _details.update { m -> m[rk]?.let { m + (rk to f(it)) } ?: m }

    /** [replace]: the page takes the current screen's place (the next episode's page replaces this one's). */
    fun openDetail(ratingKey: String, preview: PlexItem? = null, replace: Boolean = false) {
        if (_details.value[ratingKey] == null) _details.update { it + (ratingKey to DetailState(ratingKey, item = preview)) }
        val screen = Screen.PlexDetail(ratingKey)
        if (replace) host.replace(screen) else host.navigate(screen)
        reloadDetail(ratingKey)
        loadRelated(ratingKey)
    }

    /** The film page's More like this row. A failure only leaves the row out: it is logged, not shown. */
    private fun loadRelated(ratingKey: String) {
        val server = _server.value ?: return
        if (_details.value[ratingKey]?.related != null) return
        scope.launch(Dispatchers.IO) {
            val films = try {
                server.related(ratingKey)
            } catch (e: Exception) {
                DiagnosticsLog.w("plex", "Related films not loaded: ${message(e)}", mapOf("ratingKey" to ratingKey))
                emptyList()
            }
            updateDetail(ratingKey) { it.copy(related = films) }
        }
    }

    fun reloadDetail(ratingKey: String) {
        val server = _server.value ?: return
        updateDetail(ratingKey) { it.copy(loading = true, loadingSinceMs = now(), error = null) }
        scope.launch(Dispatchers.IO) {
            try {
                val item = server.metadata(ratingKey)
                updateDetail(ratingKey) { withFull(it, item) }
            } catch (e: Exception) {
                DiagnosticsLog.e("plex", "Metadata failed: ${message(e)}", mapOf("ratingKey" to ratingKey))
                updateDetail(ratingKey) { it.copy(loading = false, error = message(e)) }
            }
        }
    }

    /** Loads an item's full metadata into the cache without opening its page (Home's hero badges). */
    fun prefetchDetail(item: PlexItem) {
        if (!item.isPlayable) return
        val st = _details.value[item.ratingKey]
        if (st != null && (st.loading || st.full)) return
        if (st == null) _details.update { it + (item.ratingKey to DetailState(item.ratingKey, item = item)) }
        reloadDetail(item.ratingKey)
    }

    private var warmJob: Job? = null

    /**
     * A card has the focus: once it has kept it for a moment, fetch what its film page shows first
     * (the title logo, the full-screen backdrop and the full metadata), so the page opens with them
     * in place instead of filling in a moment later. One film at a time; moving on cancels the
     * wait, so flying along a row fetches nothing. Plex's own apps open their pages the same way.
     */
    fun warmFilmPage(item: PlexItem) {
        warmJob?.cancel()
        if (!item.isPlayable) return
        val server = _server.value ?: return
        warmJob = scope.launch {
            delay(WARM_DWELL_MS)
            // The backdrop's key must match the film page's own ask: the whole screen, as HeroBackdrop.
            val screen = app.resources.displayMetrics
            val backdropWidth = artworkWidthPx(screen.widthPixels, screen.heightPixels, WIDE)
            if (item.logo.isNotEmpty()) launch { PlexImages.load(server, item.logo, TITLE_LOGO_WIDTH_PX, keepAlpha = true) }
            if (item.backdropPath.isNotEmpty()) launch { PlexImages.load(server, item.backdropPath, backdropWidth) }
            prefetchDetail(item)
        }
    }

    /**
     * Home's Watch button: plays the item from its resume point, loading its full metadata first
     * if needed (gives up after the usual request limit). Shows and collections open instead.
     */
    fun playFromHome(item: PlexItem, fromStart: Boolean = false) {
        if (!item.isPlayable) { openItem(item); return }
        val server = _server.value ?: return
        val rk = item.ratingKey
        if (_details.value[rk]?.full == true) { play(rk, fromStart = fromStart); return }
        if (_details.value[rk] == null) _details.update { it + (rk to DetailState(rk, item = item)) }
        updateDetail(rk) { it.copy(loading = true, loadingSinceMs = now(), error = null, notice = "Loading the file details…") }
        scope.launch(Dispatchers.IO) {
            try {
                val full = server.metadata(rk)
                updateDetail(rk) { withFull(it, full).copy(notice = null) }
                onMain { play(rk, fromStart = fromStart) }
            } catch (e: Exception) {
                DiagnosticsLog.e("plex", "Metadata failed: ${message(e)}", mapOf("ratingKey" to rk))
                updateDetail(rk) { it.copy(loading = false, error = message(e), notice = "Could not load the file details: ${message(e)}") }
            }
        }
    }

    fun chooseVersion(rk: String, index: Int) = updateDetail(rk) { it.copy(mediaIndex = index, partIndex = 0, notice = null, versionChosen = true) }

    /**
     * [st] with the item's full metadata: a version picked by hand stays (if it still exists),
     * otherwise the best-quality one is chosen. The part goes back to the first only when the version changes.
     */
    private fun withFull(st: DetailState, item: PlexItem): DetailState {
        val keep = st.versionChosen && st.mediaIndex in item.media.indices
        val index = if (keep) st.mediaIndex else PlexVersions.best(item.media)
        if (item.media.size > 1 && !keep && (!st.full || index != st.mediaIndex)) {
            DiagnosticsLog.i(
                "plex", "Best version chosen", mapOf(
                    "ratingKey" to item.ratingKey, "versions" to item.media.size, "chosen" to index + 1,
                    "label" to item.media[index].label,
                ),
            )
        }
        return st.copy(
            item = item, loading = false, full = true, mediaIndex = index,
            partIndex = if (index == st.mediaIndex) st.partIndex.coerceIn(0, (item.media[index].parts.size - 1).coerceAtLeast(0)) else 0,
            versionChosen = keep,
        )
    }
    fun choosePart(rk: String, index: Int) = updateDetail(rk) { it.copy(partIndex = index, notice = null) }

    /** Saves the audio track on the server (so other Plex apps use it too) and uses it here. */
    fun chooseAudio(rk: String, stream: PlexStream) = saveStreamChoice(rk, stream.id, null, "Audio: ${stream.menuName}")

    /** Saves the subtitle choice on the server; null = off. CinemaEngine does not draw subtitles yet. */
    fun chooseSubtitle(rk: String, stream: PlexStream?) = saveStreamChoice(rk, null, stream?.id ?: 0L, "Subtitles: ${stream?.label ?: "off"}")

    private fun saveStreamChoice(rk: String, audioId: Long?, subtitleId: Long?, what: String) {
        val server = _server.value ?: return
        val st = _details.value[rk] ?: return
        val part = st.part ?: return
        // Show the choice at once; the server copy follows.
        updateDetail(rk) { d ->
            d.copy(
                item = d.item?.let { item -> withSelection(item, part.id, audioId, subtitleId) },
                notice = "$what · saving to Plex…",
            )
        }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { server.selectStreams(part.id, audioId, subtitleId) }
            result.onFailure { DiagnosticsLog.w("plex", "Saving the track choice failed: ${message(it)}") }
            updateDetail(rk) { it.copy(notice = result.fold({ "$what · saved to Plex" }, { e -> "$what · used here, but not saved to Plex: ${message(e)}" })) }
        }
    }

    private fun withSelection(item: PlexItem, partId: Long, audioId: Long?, subtitleId: Long?): PlexItem = item.copy(
        media = item.media.map { m ->
            m.copy(parts = m.parts.map { p ->
                if (p.id != partId) p else p.copy(streams = p.streams.map { s ->
                    when {
                        audioId != null && s.isAudio -> s.copy(selected = s.id == audioId)
                        subtitleId != null && s.isSubtitle -> s.copy(selected = s.id == subtitleId)
                        else -> s
                    }
                })
            })
        },
    )

    fun setWatched(rk: String, watched: Boolean) {
        val server = _server.value ?: return
        updateDetail(rk) { it.copy(notice = if (watched) "Marking as watched…" else "Marking as unwatched…") }
        scope.launch(Dispatchers.IO) {
            val r = runCatching { server.setWatched(rk, watched) }
            updateDetail(rk) { it.copy(notice = r.fold({ if (watched) "Marked as watched" else "Marked as unwatched" }, { e -> "Could not change the watched state: ${message(e)}" })) }
            reloadDetail(rk)
            loadHome()
            val item = _details.value[rk]?.item
            if (r.isSuccess) refreshWatchState(server, listOfNotNull(rk, item?.parentRatingKey, item?.grandparentRatingKey))
        }
    }

    /**
     * The tracks playing when the Player switches version, so the new file carries on in the same
     * languages: [audioLanguage] and [subtitleLanguage] are ISO codes as the file or Plex give them
     * (empty = unknown); [subtitlesOn] false keeps the subtitles off.
     */
    data class KeepTracks(val audioLanguage: String, val subtitlesOn: Boolean, val subtitleLanguage: String)

    /**
     * Opens the chosen version for playback ([fromStart] ignores the resume point; [startMs], when
     * given, is where to start instead) or analysis. [keep] carries the languages over (see [KeepTracks]).
     */
    fun play(rk: String, fromStart: Boolean, analyse: Boolean = false, startMs: Long? = null, keep: KeepTracks? = null) {
        val server = _server.value ?: return
        val st = _details.value[rk] ?: return
        val item = st.item ?: return
        val media = st.media
        val part = st.part
        if (media == null || part == null) {
            updateDetail(rk) { it.copy(notice = "Plex lists no playable file for this item.") }
            return
        }
        when (val r = server.resolve(item, media, part)) {
            is Resolution.Rejected -> updateDetail(rk) { it.copy(notice = "Not playable: ${r.reason}") }
            is Resolution.Ok -> {
                val start = if (fromStart || analyse || st.media?.parts?.size?.let { it > 1 } == true) 0L else startMs ?: item.viewOffsetMs ?: 0L
                updateDetail(rk) { it.copy(notice = null) }
                val audio = keep?.let { k -> sameLanguage(part.audio, k.audioLanguage)?.let { a -> a.firstOrNull { it.selected } ?: a.first() } } ?: st.audio
                val subtitle = when {
                    keep == null -> st.subtitle
                    !keep.subtitlesOn -> null
                    else -> sameLanguage(part.subtitles, keep.subtitleLanguage)?.let { t -> t.firstOrNull { !it.forced } ?: t.first() } ?: st.subtitle
                }
                host.play(PlayRequest(server, item, media, part, r.media, audio, start, analyse, subtitle))
            }
        }
    }

    /** The streams in [language] (ISO 639-2 as Plex gives it), or null when there are none or it is unknown. */
    private fun sameLanguage(streams: List<PlexStream>, language: String): List<PlexStream>? {
        val l = language.lowercase().takeIf { it.isNotEmpty() && it != "und" } ?: return null
        return streams.filter { it.languageCode.lowercase() == l }.takeIf { it.isNotEmpty() }
    }

    // ------------------------------------------------------------------ search

    data class SearchState(
        val query: String = "",
        val running: Boolean = false,
        val startedMs: Long = 0,
        val hubs: List<PlexHub>? = null,
        val error: String? = null,
    )

    private val _search = MutableStateFlow(SearchState())
    val search: StateFlow<SearchState> = _search

    fun search(query: String) {
        val server = _server.value ?: return
        val q = query.trim()
        if (q.isEmpty()) return
        _search.value = SearchState(q, running = true, startedMs = now())
        scope.launch(Dispatchers.IO) {
            val r = runCatching { server.search(q) }
            if (_search.value.query != q) return@launch
            _search.value = r.fold({ SearchState(q, hubs = it) }, { SearchState(q, error = message(it)) })
        }
    }

    // ------------------------------------------------------------------ playback progress (timeline)

    /** The Plex item being played, for progress reports. Written by [AppViewModel]'s poll loop only. */
    class NowPlaying(
        val server: PlexServer, val ratingKey: String, val durationMs: Long?, val title: String,
        /** An episode's season and show, whose grids are refreshed afterwards; empty for a film. */
        val parentRatingKey: String = "", val grandparentRatingKey: String = "",
    ) {
        var lastState: String? = null
        var lastReportMs: Long = 0
        var positionMs: Long = 0
        var reports: Int = 0
        var failures: Int = 0
    }

    private val timelineLock = Mutex()

    /** Sends one progress report in the background, in order. Failures are logged, never shown as playback errors. */
    fun reportTimeline(np: NowPlaying, state: String, positionMs: Long): Job =
        scope.launch(Dispatchers.IO) {
            timelineLock.withLock {
                try {
                    np.server.timeline(np.ratingKey, state, positionMs, np.durationMs)
                    np.reports++
                    if (state != "playing" || np.reports == 1) {
                        DiagnosticsLog.i("plex", "Progress reported", mapOf("item" to np.title, "state" to state, "positionMs" to positionMs))
                    }
                } catch (e: Exception) {
                    np.failures++
                    DiagnosticsLog.w("plex", "Progress report failed: ${message(e)}", mapOf("item" to np.title, "state" to state))
                }
            }
        }

    /**
     * After playback: refresh the resume point, the home rows and the episode's season and show
     * grids once [finalReport] has reached the server. [markWatched]: the episode was left for the
     * next one during its credits (or ran to the end), so it is marked watched, as Plex's own apps do.
     */
    fun onPlaybackEnded(np: NowPlaying, finalReport: Job?, markWatched: Boolean = false) {
        scope.launch {
            finalReport?.join()
            if (markWatched) {
                val r = withContext(Dispatchers.IO) { runCatching { np.server.setWatched(np.ratingKey, true) } }
                r.onSuccess { DiagnosticsLog.i("plex", "Marked as watched", mapOf("item" to np.title)) }
                r.onFailure { DiagnosticsLog.w("plex", "Could not mark as watched: ${message(it)}", mapOf("item" to np.title)) }
            }
            if (_server.value?.machineId == np.server.machineId) {
                if (_details.value.containsKey(np.ratingKey)) reloadDetail(np.ratingKey)
                loadHome()
                if (np.parentRatingKey.isNotEmpty()) refreshBrowse("/library/metadata/${np.parentRatingKey}/children")
                if (np.grandparentRatingKey.isNotEmpty()) refreshBrowse("/library/metadata/${np.grandparentRatingKey}/children")
                refreshWatchState(np.server, listOf(np.ratingKey, np.parentRatingKey, np.grandparentRatingKey))
            }
        }
    }

    // ------------------------------------------------------------------ next episode

    /** The episode after [forKey] (the one playing), with its full metadata loaded for an instant start. */
    data class NextEpisode(val forKey: String, val item: PlexItem)

    private val _nextEpisode = MutableStateFlow<NextEpisode?>(null)
    val nextEpisode: StateFlow<NextEpisode?> = _nextEpisode
    private var nextJob: Job? = null

    /**
     * When an episode starts playing: finds the episode after it (the show's episode list) and
     * loads that one's full metadata, so the Player can offer it and start it at once. A film, the
     * last episode or a failure leaves [nextEpisode] empty (a failure is logged, not shown).
     */
    fun loadNextEpisode(item: PlexItem) {
        nextJob?.cancel()
        _nextEpisode.value = null
        if (item.type != "episode") return
        val server = _server.value ?: return
        val show = item.grandparentRatingKey.ifEmpty {
            DiagnosticsLog.w("plex", "No next episode: Plex gave no show for this episode", mapOf("item" to item.fullTitle))
            return
        }
        nextJob = scope.launch(Dispatchers.IO) {
            try {
                val next = PlexEpisodes.next(server.episodes(show), item)
                if (next == null) {
                    DiagnosticsLog.i("plex", "No next episode (end of the show)", mapOf("item" to item.fullTitle))
                    return@launch
                }
                val full = runCatching { server.metadata(next.ratingKey) }.getOrNull()
                if (full != null) _details.update { m -> m + (next.ratingKey to withFull(m[next.ratingKey] ?: DetailState(next.ratingKey), full)) }
                _nextEpisode.value = NextEpisode(item.ratingKey, full ?: next)
                DiagnosticsLog.i("plex", "Next episode found", mapOf("item" to item.fullTitle, "next" to next.fullTitle, "metadata" to (full != null)))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                DiagnosticsLog.w("plex", "Next episode not loaded: ${message(e)}", mapOf("item" to item.fullTitle))
            }
        }
    }

    companion object {
        const val GDM_WINDOW_MS = 3_000L
        /** The longest the start-up splash waits for the last server's home before giving up. */
        const val STARTUP_LIMIT_MS = 30_000L
        /** How long a card keeps the focus before its film page is fetched ahead ([warmFilmPage]). */
        const val WARM_DWELL_MS = 350L
        /** For loading notes: the longest a single Plex request can take. */
        const val REQUEST_LIMIT_S = (PlexHttp.CONNECT_TIMEOUT_MS + PlexHttp.READ_TIMEOUT_MS) / 1000
    }
}
