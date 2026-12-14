package com.starpulse.qnx

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.starpulse.qnx.ai.HybridOutageEngine
import com.starpulse.qnx.data.SettingsStore
import com.starpulse.qnx.data.StarPulseSettings
import com.starpulse.qnx.network.BridgeDiscovery
import com.starpulse.qnx.network.QnxStarlinkClient
import com.starpulse.qnx.report.BlackBoxParsers
import com.starpulse.qnx.report.BlackBoxReportBuilder
import com.starpulse.qnx.report.DriveAnalysis
import com.starpulse.qnx.report.DriveIncidents
import com.starpulse.qnx.report.DriveReportBuilder
import com.starpulse.qnx.report.DriveReportStore
import com.starpulse.qnx.report.NominatimRoadNamer
import com.starpulse.qnx.report.DriveReportSummary
import com.starpulse.qnx.report.OsmTileSource
import com.starpulse.qnx.report.PostResult
import com.starpulse.qnx.report.ReportPoster
import com.starpulse.qnx.report.QnxCaptureClient
import com.starpulse.qnx.report.SignalDrop
import com.starpulse.qnx.report.RemoteCapture
import com.starpulse.qnx.report.RoadNamer
import com.starpulse.qnx.report.SessionInfo
import com.starpulse.qnx.report.SessionLog
import com.starpulse.qnx.report.SessionRecorder
import com.starpulse.qnx.report.SessionSample
import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.route.RoutePoint
import com.starpulse.qnx.route.RouteTrail
import com.starpulse.qnx.sensors.VehicleTelemetryStreamer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlinx.coroutines.withContext

sealed class ReportUiState {
    data object Idle : ReportUiState()
    data class Generating(val step: String = DEFAULT_STEP) : ReportUiState() {
        companion object {
            const val DEFAULT_STEP = "Reading the QNX capture if reachable, naming roads and drawing the map…"
        }
    }
    data class Saved(
        val pdfName: String,
        val jsonName: String,
        val pdfUri: Uri,
        val bridgeNote: String? = null,
        /** Set when the report was built without network (no map tiles / road names) or without the bridge. */
        val sourceNote: String? = null,
    ) : ReportUiState()
    data class Failed(val message: String) : ReportUiState()
}

/**
 * One recording session: Start Streaming to Stop Streaming.
 * [id] names its file in `filesDir/sessions`; [recovered] means the app closed before Stop
 * and [stopMs] is the time of the last reading saved on the phone.
 */
data class RecordingSession(
    val startMs: Long,
    val stopMs: Long?,
    val id: String? = null,
    val recovered: Boolean = false,
)

/** Phone-side data for one session, read back from disk (or memory if disk failed). */
internal data class SessionData(
    val samples: List<SessionSample>,
    val trail: RouteTrail,
    val incidents: List<OutageIncident>,
)

/** Wires the real-hardware streamers, the QNX poller and the hybrid AI engine together. */
class StarPulseViewModel(app: Application) : AndroidViewModel(app) {

    private val settingsStore = SettingsStore(app)
    val settings: StateFlow<StarPulseSettings> = settingsStore.settings

    val vehicleStreamer = VehicleTelemetryStreamer(app, viewModelScope)
    val starlinkClient = QnxStarlinkClient(viewModelScope)
    val engine = HybridOutageEngine(
        context = app,
        scope = viewModelScope,
        vehicle = vehicleStreamer.snapshot,
        cloudApiKey = { settingsStore.settings.value.cloudApiKey },
    )
    val sessionRecorder = SessionRecorder()

    /** Every recording is also appended to app-private storage so it survives no network / app death. */
    private val sessionLog = SessionLog(File(app.filesDir, "sessions"))

    private val _streaming = MutableStateFlow(false)
    val streaming: StateFlow<Boolean> = _streaming.asStateFlow()

    private val _route = MutableStateFlow(RouteTrail())
    /** Live GPS breadcrumb trail: real Pixel 10 fixes only, deduped to >= 2 m steps. */
    val route: StateFlow<RouteTrail> = _route.asStateFlow()

    private val _reportState = MutableStateFlow<ReportUiState>(ReportUiState.Idle)
    val reportState: StateFlow<ReportUiState> = _reportState.asStateFlow()

    private val _session = MutableStateFlow<RecordingSession?>(null)
    /** The current or selected recording session; the Drive Report covers exactly this window. */
    val session: StateFlow<RecordingSession?> = _session.asStateFlow()

    private val _savedSessions = MutableStateFlow<List<SessionInfo>>(emptyList())
    /** Sessions saved on this phone (newest first, last [SessionLog.KEEP_SESSIONS]). */
    val savedSessions: StateFlow<List<SessionInfo>> = _savedSessions.asStateFlow()

    private val _signalDrops = MutableStateFlow<List<SignalDrop>>(emptyList())
    /** Signal drops detected from this session's real dish + GPS samples (refreshed every 2 s). */
    val signalDrops: StateFlow<List<SignalDrop>> = _signalDrops.asStateFlow()

    private val _discoveredHost = MutableStateFlow<String?>(null)
    /** Laptop relay found on this Wi-Fi by UDP broadcast (port 9203), if any. */
    val discoveredHost: StateFlow<String?> = _discoveredHost.asStateFlow()

    private val _discoveryNote = MutableStateFlow<String?>(null)
    val discoveryNote: StateFlow<String?> = _discoveryNote.asStateFlow()

    private val _findingBridge = MutableStateFlow(false)
    /** True while a manual "Find laptop" probe is in flight. */
    val findingBridge: StateFlow<Boolean> = _findingBridge.asStateFlow()

    private val roadNamer by lazy { NominatimRoadNamer(File(app.filesDir, "geocode_cache.json")) }
    private val tileCacheDir by lazy { File(app.cacheDir, "osm_tiles") }

    private var recordJob: Job? = null
    private var dropsJob: Job? = null
    private var discoveryJob: Job? = null
    private var resetWork: Job? = null

    /** Thread that ran the last reset's session I/O; test hook only. */
    @Volatile
    internal var resetWorkThreadForTest: Thread? = null

    /** Bumps when [resetForNewDrive] runs so the host field follows the cleared IP. */
    private val _liveResetGeneration = MutableStateFlow(0)
    val liveResetGeneration: StateFlow<Int> = _liveResetGeneration.asStateFlow()

    init {
        viewModelScope.launch {
            vehicleStreamer.snapshot.collect { v ->
                val lat = v.latitude
                val lon = v.longitude
                // Real, live GNSS fix only. Coarse network fixes (> 50 m) would draw false jumps.
                if (!v.streaming || !v.hasFix || lat == null || lon == null) return@collect
                if ((v.accuracyM ?: 0f) > MAX_TRAIL_ACCURACY_M) return@collect
                val point = RoutePoint(
                    lat = lat,
                    lon = lon,
                    speedMph = v.speedMph,
                    obstructed = starlinkClient.snapshot.value.currentlyObstructed == true,
                    timestampMs = v.fixUtcMs ?: System.currentTimeMillis(),
                )
                val before = _route.value
                _route.update { it.withPoint(point) }
                if (_streaming.value && _route.value !== before) sessionLog.appendPoint(point)
            }
        }
        // Restore the last drive from disk. A session the app never stopped (killed, phone
        // restarted, laptop closed mid-drive) is closed at its last saved reading so
        // Generate Report works right away, with or without network.
        val restoreGen = _liveResetGeneration.value
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { sessionLog.recoverUnfinished() }
            val list = runCatching { sessionLog.list() }.getOrDefault(emptyList())
            _savedSessions.value = list
            val latest = list.firstOrNull { it.stopMs != null }
            // Skip auto-select if Reset for New Drive already ran while this was loading.
            if (latest != null && _session.value == null && !_streaming.value &&
                _liveResetGeneration.value == restoreGen
            ) {
                _session.value = RecordingSession(latest.startMs, latest.stopMs, latest.id, latest.recovered)
                refreshDropsFromDisk(latest.id)
            }
        }
    }

    fun clearRoute() {
        _route.value = RouteTrail(startedAtMs = System.currentTimeMillis())
    }

    /**
     * Prepares the live UI for another drive: clears the saved laptop IP (so the next
     * start rediscovers the relay), the map trail / outage pins, live dish and
     * GPS/IMU readouts, the selected session, the per-session signal-drop list, and
     * the report summary.
     * Saved session files, reports, and the all-drives incident log / usage totals
     * ([HybridOutageEngine] jsonl and metrics) are never deleted or wiped.
     * An unfinished session is finalized through [SessionLog] (same path as crash
     * recovery), not discarded. No-op while live streaming; the button is disabled then.
     *
     * @return true if the reset ran, false if it was ignored because streaming is on.
     */
    fun resetForNewDrive(): Boolean {
        if (_streaming.value) return false
        // Bump first so in-flight session restore / a late poll cannot undo the clear.
        _liveResetGeneration.update { it + 1 }
        val gen = _liveResetGeneration.value
        // Instant UI clear on this thread. Session-file scans (recoverUnfinished / list)
        // and fsync stay off the main thread so a long drive log cannot ANR the HUD.
        // Keep the saved-session list as-is until the IO refresh; deselect so the HUD
        // looks like a fresh ride. Saved session files and reports are never deleted.
        _session.value = null
        settingsStore.update("", settings.value.cloudApiKey)
        _discoveredHost.value = null
        _discoveryNote.value = null
        _findingBridge.value = false
        clearRoute()
        sessionRecorder.clear()
        // Keep the all-drives incident list, usage metrics, and starpulse_incidents.jsonl.
        // Only drop the live "SIGNAL DROP" pill so the last outage does not stick.
        engine.resetLinkState()
        vehicleStreamer.clearLiveReadings()
        starlinkClient.clearLiveReadings()
        _signalDrops.value = emptyList()
        _reportState.value = ReportUiState.Idle
        dropsJob?.cancel()
        dropsJob = null
        resetWork?.cancel()
        resetWork = viewModelScope.launch(Dispatchers.IO) {
            resetWorkThreadForTest = Thread.currentThread()
            runCatching {
                if (sessionLog.activeId != null) {
                    sessionLog.end(System.currentTimeMillis())
                } else {
                    sessionLog.recoverUnfinished()
                }
            }
            val list = runCatching { sessionLog.list() }.getOrDefault(emptyList())
            if (_liveResetGeneration.value == gen) {
                _savedSessions.value = list
            }
        }
        return true
    }

    /** Test hook: wait until the background session finalize / list from [resetForNewDrive] finishes. */
    internal suspend fun awaitResetWorkForTest() {
        resetWork?.join()
    }

    /** Test hook: seed a saved host, a discovered host and a trail without starting sensors. */
    internal fun seedLiveStateForTest(host: String, trail: RouteTrail, apiKey: String = "") {
        settingsStore.update(host, apiKey)
        _discoveredHost.value = host
        _route.value = trail
    }

    /** Manual host wins when set; otherwise the relay found by broadcast discovery. */
    private fun hostOrNull(s: StarPulseSettings = settings.value): String? =
        if (s.hasUsableHost) s.qnxHost else _discoveredHost.value

    fun startStreaming() {
        if (_streaming.value) return
        val host = hostOrNull()
        vehicleStreamer.start(host)
        starlinkClient.start(host)
        engine.watch(starlinkClient.snapshot)
        _streaming.value = true
        val startMs = System.currentTimeMillis()
        val id = runCatching { sessionLog.begin(startMs) }.getOrNull()
        _session.value = RecordingSession(startMs = startMs, stopMs = null, id = id)
        _signalDrops.value = emptyList()
        _reportState.value = ReportUiState.Idle
        recordJob?.cancel()
        recordJob = viewModelScope.launch(Dispatchers.Default) {
            launch {
                combine(starlinkClient.snapshot, vehicleStreamer.snapshot) { sl, v -> sl to v }
                    .collect { (sl, v) -> sessionRecorder.record(sl, v)?.let(sessionLog::appendSample) }
            }
            launch {
                val seen = HashSet<String>()
                engine.incidents.collect { list ->
                    list.filter { it.timestampUtcMs >= startMs && seen.add(it.id) }
                        .sortedBy { it.timestampUtcMs }
                        .forEach(sessionLog::appendIncident)
                }
            }
        }
        dropsJob?.cancel()
        // 2 s loop refreshes the Signal drops UI. flushIfDue() is a cheap elapsed-time
        // check; the session is written to disk about every 30 s, on stop, and when
        // the app leaves the screen (onAppBackgrounded -> flush()).
        dropsJob = viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                refreshSignalDrops()
                sessionLog.flushIfDue()
                delay(2_000)
            }
        }
        refreshSavedSessions()
        startDiscoveryLoop()
    }

    /**
     * While streaming: if no host is set, or the current host stops answering, broadcast for
     * the laptop relay and switch to it. The manual field stays an override (and is auto-filled).
     */
    private fun startDiscoveryLoop() {
        discoveryJob?.cancel()
        discoveryJob = viewModelScope.launch(Dispatchers.IO) {
            if (hostOrNull() != null) delay(6_000) // give a typed host a chance first
            var misses = 0
            while (isActive) {
                val needed = hostOrNull() == null || !starlinkClient.snapshot.value.bridgeReachable
                if (needed) {
                    val found = BridgeDiscovery.discover(getApplication())
                    if (found != null) {
                        misses = 0
                        applyDiscovered(found.host)
                    } else if (hostOrNull() == null && ++misses == 2) {
                        _discoveryNote.value = "No laptop relay answered on this Wi-Fi yet (UDP ${BridgeDiscovery.DISCOVERY_PORT}). " +
                            "Is StartStarPulse running and the phone on the same Wi-Fi?"
                    }
                }
                delay(if (hostOrNull() == null) 3_000 else 10_000)
            }
        }
    }

    private fun applyDiscovered(host: String) {
        _discoveredHost.value = host
        val s = settings.value
        if (s.qnxHost != host) {
            // Blank or stale (unreachable) saved host: auto-fill the found one; the field stays editable.
            settingsStore.update(host, s.cloudApiKey)
            _discoveryNote.value = "Found the laptop relay at $host on this Wi-Fi."
            if (_streaming.value) {
                engine.resetLinkState()
                vehicleStreamer.updateTarget(host)
                starlinkClient.updateHost(host)
            }
        }
    }

    /** "Find laptop" button: one broadcast probe right now. */
    fun findBridgeNow() {
        if (_findingBridge.value) return
        _findingBridge.value = true
        _discoveryNote.value = "Searching this Wi-Fi for the laptop relay…"
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val found = BridgeDiscovery.discover(getApplication(), timeoutMs = 3_000)
                if (found != null) {
                    applyDiscovered(found.host)
                    _discoveryNote.value = "Found the laptop relay at ${found.host} on this Wi-Fi."
                } else {
                    _discoveryNote.value = "No laptop relay answered. Start it with StartStarPulse.bat and keep the phone " +
                        "on the same Wi-Fi as the laptop. You can still type the IP."
                }
            } finally {
                _findingBridge.value = false
            }
        }
    }

    private fun refreshSignalDrops() {
        val generation = _liveResetGeneration.value
        val s = _session.value ?: return
        val sessionId = s.id
        val end = s.stopMs ?: Long.MAX_VALUE
        val samples = sessionRecorder.snapshot().filter { it.timestampMs >= s.startMs && it.timestampMs <= end }
        val drops = if (samples.isNotEmpty()) {
            DriveAnalysis.detectDrops(BlackBoxParsers.ticksFromPhone(samples))
        } else {
            DriveAnalysis.dropsFromIncidents(engine.incidents.value.filter { it.timestampUtcMs >= s.startMs && it.timestampUtcMs <= end })
        }
        // Re-check after detectDrops: a Reset for New Drive (or a cancelled drops job)
        // must not write the last session's rows back onto the empty card.
        publishDropsIfCurrent(drops, sessionId, generation)
    }

    private fun refreshDropsFromDisk(id: String) {
        val generation = _liveResetGeneration.value
        val p = runCatching { sessionLog.load(id) }.getOrNull() ?: return
        val drops = if (p.samples.isNotEmpty()) DriveAnalysis.detectDrops(BlackBoxParsers.ticksFromPhone(p.samples))
        else DriveAnalysis.dropsFromIncidents(p.incidents)
        publishDropsIfCurrent(drops, id, generation)
    }

    private fun publishDropsIfCurrent(drops: List<SignalDrop>, sessionId: String?, generation: Int) {
        if (_liveResetGeneration.value != generation) return
        if (_session.value?.id != sessionId) return
        _signalDrops.value = drops
    }

    internal fun refreshSignalDropsForTest() = refreshSignalDrops()

    internal fun refreshDropsFromDiskForTest(id: String) = refreshDropsFromDisk(id)

    internal fun replaceSignalDropsForTest(drops: List<SignalDrop>) {
        _signalDrops.value = drops
    }

    internal fun replaceSessionForTest(session: RecordingSession) {
        _session.value = session
    }

    private fun refreshSavedSessions() {
        viewModelScope.launch(Dispatchers.IO) {
            _savedSessions.value = runCatching { sessionLog.list() }.getOrDefault(emptyList())
        }
    }

    /** Picks a saved session (not while recording) as the one Generate Report covers. */
    fun selectSession(id: String) {
        if (_streaming.value || _reportState.value is ReportUiState.Generating) return
        val info = _savedSessions.value.firstOrNull { it.id == id } ?: return
        if (info.stopMs == null) return
        _session.value = RecordingSession(info.startMs, info.stopMs, info.id, info.recovered)
        _reportState.value = ReportUiState.Idle
        viewModelScope.launch(Dispatchers.IO) { refreshDropsFromDisk(id) }
    }

    /**
     * Ends a recording. Private on purpose: while recording, the only way to stop is
     * [stopAndGenerateReport] (one bottom button), so a drive always ends with its report.
     * The ViewModel's own teardown ([onCleared]) also uses this.
     */
    private fun stopStreaming() {
        if (!_streaming.value) return
        // Stop recording and the engine first so "stream stopped" is never logged as a Starlink outage.
        recordJob?.cancel()
        recordJob = null
        dropsJob?.cancel()
        dropsJob = null
        discoveryJob?.cancel()
        discoveryJob = null
        val stopMs = System.currentTimeMillis()
        _session.update { it?.copy(stopMs = stopMs) }
        runCatching { sessionLog.end(stopMs) }
        viewModelScope.launch(Dispatchers.Default) { refreshSignalDrops() }
        refreshSavedSessions()
        engine.stopWatching()
        starlinkClient.stop()
        vehicleStreamer.stop()
        _streaming.value = false
    }

    /** Called when the activity leaves the screen: put buffered readings on disk now. */
    fun onAppBackgrounded() {
        viewModelScope.launch(Dispatchers.IO) { runCatching { sessionLog.flush() } }
    }

    fun saveSettings(qnxHost: String, cloudApiKey: String) {
        val hostChanged = qnxHost.trim() != settings.value.qnxHost
        settingsStore.update(qnxHost, cloudApiKey)
        if (_streaming.value && hostChanged) {
            val host = hostOrNull()
            engine.resetLinkState()
            vehicleStreamer.updateTarget(host)
            starlinkClient.updateHost(host)
        }
    }

    private fun hasValidatedInternet(): Boolean = runCatching {
        val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    /** Phone data for [s]: the on-disk log (complete, survives restarts), else what is in memory. */
    private fun loadSessionData(s: RecordingSession): SessionData {
        val end = s.stopMs ?: Long.MAX_VALUE
        val persisted = s.id?.let { runCatching { sessionLog.load(it) }.getOrNull() }
        val memSamples = sessionRecorder.snapshot().filter { it.timestampMs >= s.startMs && it.timestampMs <= end }
        val memPoints = _route.value.points.filter { it.timestampMs >= s.startMs && it.timestampMs <= end }
        val memIncidents = engine.incidents.value.filter { it.timestampUtcMs >= s.startMs && it.timestampUtcMs <= end }
        return mergeSessionData(persisted?.samples, persisted?.points, persisted?.incidents, memSamples, memPoints, memIncidents, s.startMs)
    }

    /**
     * Builds the Drive Report for the selected session (start to stop). Tapping it while
     * recording stops the recording first. Works with no network: the bridge gets a short
     * probe, then the phone's saved log is used; the map degrades to a lat/lon grid.
     * Each network step has a short timeout and a wall-clock budget so a slow or
     * unreachable QNX capture, road-name lookup, or map tile cannot hang the button.
     */
    /**
     * The single "Stop And Generate Report" action (the full-width record button while recording). Stops the recording (the session is
     * saved on the phone first) and runs [generateReport], including the POST to QNX. A
     * second tap while it runs is ignored. If the POST fails the drive and its report stay
     * saved on the phone with the bridge status shown, as before.
     */
    fun stopAndGenerateReport() {
        if (_reportState.value is ReportUiState.Generating) return
        generateReport()
    }

    fun generateReport() {
        if (_reportState.value is ReportUiState.Generating) return
        if (_streaming.value) stopStreaming()
        val session = _session.value
        val stopMs = session?.stopMs
        if (session == null || stopMs == null) {
            _reportState.value = ReportUiState.Failed("Start and stop a recording to generate its report")
            return
        }
        val app = getApplication<Application>()
        _reportState.value = ReportUiState.Generating("Loading this drive's saved log…")
        viewModelScope.launch {
            try {
                val data = withContext(Dispatchers.IO) { loadSessionData(session) }
                val online = hasValidatedInternet()
                _reportState.value = ReportUiState.Generating("Checking the QNX bridge…")
                val host = hostOrNull() ?: withContext(Dispatchers.IO) {
                    BridgeDiscovery.discover(app, timeoutMs = 1_500)?.host?.also { _discoveredHost.value = it }
                }
                val remote = withContext(Dispatchers.IO) {
                    if (host != null) {
                        QnxCaptureClient.fetch(host, sessionStartMs = session.startMs, sessionEndMs = stopMs)
                    } else {
                        RemoteCapture(captureError = "no bridge host set")
                    }
                }
                if (!BlackBoxReportBuilder.hasReportableData(
                        remote = remote,
                        phoneSamples = data.samples,
                        trail = data.trail,
                        phoneIncidents = data.incidents,
                    )
                ) {
                    _reportState.value = ReportUiState.Failed("No data was recorded in this session")
                    return@launch
                }
                // Fresh tile source per report so an earlier offline failure is retried; offline = cache only.
                val tiles = OsmTileSource(tileCacheDir, maxDownloads = if (online) OsmTileSource.DEFAULT_MAX_DOWNLOADS else 0)
                val namer: RoadNamer = if (online) roadNamer.also { it.resetBudget() }
                else RoadNamer { lat, lon -> roadNamer.cached(lat, lon) }
                _reportState.value = ReportUiState.Generating("Naming roads and scoring the drive…")
                val report = withContext(Dispatchers.IO) {
                    DriveReportBuilder.build(
                        generatedAtMs = System.currentTimeMillis(),
                        sessionStartMs = session.startMs,
                        sessionEndMs = stopMs,
                        remote = remote,
                        phoneSamples = data.samples,
                        trail = data.trail,
                        phoneIncidents = data.incidents,
                        roadNamer = namer,
                        pastDrives = loadPastDrives(session.id),
                        countyOf = { lat, lon -> roadNamer.cachedCounty(lat, lon) },
                        driveId = session.id,
                    )
                }
                _reportState.value = ReportUiState.Generating("Drawing the map…")
                val saved = withContext(Dispatchers.IO) { DriveReportStore.save(app, report, tiles) }
                val sourceNote = reportSourceNote(
                    online = online && !tiles.wentOffline,
                    bridgeReached = remote.captureJsonl != null || remote.eventsJson != null,
                    recovered = session.recovered,
                )
                // Show the saved PDF first; adding the Mission Control row never blocks or breaks it.
                _reportState.value = ReportUiState.Saved(saved.pdfDisplayName, saved.jsonDisplayName, saved.pdfUri, sourceNote = sourceNote)
                val note = if (host == null) {
                    PostResult.Failed("no bridge host set").note()
                } else {
                    withContext(Dispatchers.IO) {
                        runCatching { ReportPoster.post(host, DriveReportSummary.payload(report)) }
                            .getOrElse { PostResult.Failed("could not send") }
                    }.note()
                }
                _reportState.update { cur ->
                    if (cur is ReportUiState.Saved && cur.pdfUri == saved.pdfUri) cur.copy(bridgeNote = note) else cur
                }
            } catch (t: Throwable) {
                _reportState.value = ReportUiState.Failed(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    /**
     * Every other saved, finished session on this phone (the last [SessionLog.KEEP_SESSIONS]),
     * run through the same incident pipeline, so the report clusters incidents across drives.
     */
    private fun loadPastDrives(excludeId: String?): List<DriveIncidents> =
        runCatching { sessionLog.list() }.getOrDefault(emptyList())
            .filter { it.id != excludeId && it.stopMs != null }
            .mapNotNull { info ->
                runCatching {
                    sessionLog.load(info.id)?.let { p -> DriveReportBuilder.pastDrive(info.id, info.startMs, p.samples, p.points) }
                }.getOrNull()
            }

    /** Road name for a drop pin in the live list (cached; null until looked up or offline). */
    suspend fun roadNameFor(lat: Double, lon: Double): String? =
        withContext(Dispatchers.IO) { roadNamer.roadName(lat, lon) }

    fun shareReport(uri: Uri) = DriveReportStore.shareIntent(uri)

    override fun onCleared() {
        stopStreaming()
        engine.close()
        super.onCleared()
    }

    internal companion object {
        const val MAX_TRAIL_ACCURACY_M = 50f

        /**
         * Prefers the on-disk log (complete across restarts); falls back to memory when the
         * disk copy is missing or shorter (e.g. storage full). Incidents are unioned by id.
         */
        fun mergeSessionData(
            diskSamples: List<SessionSample>?,
            diskPoints: List<RoutePoint>?,
            diskIncidents: List<OutageIncident>?,
            memSamples: List<SessionSample>,
            memPoints: List<RoutePoint>,
            memIncidents: List<OutageIncident>,
            startMs: Long,
        ): SessionData {
            val samples = if (diskSamples != null && diskSamples.size >= memSamples.size) diskSamples else memSamples
            val points = if (diskPoints != null && diskPoints.size >= memPoints.size) diskPoints else memPoints
            val incidents = ((diskIncidents ?: emptyList()) + memIncidents).distinctBy { it.id }
            return SessionData(samples, RouteTrail(points = points, startedAtMs = startMs), incidents)
        }

        /** One honest line about what the report could and could not use; null when everything was available. */
        fun reportSourceNote(online: Boolean, bridgeReached: Boolean, recovered: Boolean): String? {
            val parts = ArrayList<String>()
            if (!bridgeReached) parts += "QNX bridge not reachable: built from this phone's saved log."
            if (!online) parts += "No internet: map tiles unavailable offline (lat/lon grid), coordinates instead of road names."
            if (recovered) parts += "Recovered after app closed: this report ends at the last saved reading."
            return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }
    }
}
