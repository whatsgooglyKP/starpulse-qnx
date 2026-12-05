package com.starpulse.qnx

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.starpulse.qnx.ai.HybridOutageEngine
import com.starpulse.qnx.data.SettingsStore
import com.starpulse.qnx.data.StarPulseSettings
import com.starpulse.qnx.network.QnxStarlinkClient
import com.starpulse.qnx.report.BlackBoxParsers
import com.starpulse.qnx.report.BlackBoxReportBuilder
import com.starpulse.qnx.report.DriveAnalysis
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
import com.starpulse.qnx.report.SessionRecorder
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
    data object Generating : ReportUiState()
    data class Saved(val pdfName: String, val jsonName: String, val pdfUri: Uri, val bridgeNote: String? = null) : ReportUiState()
    data class Failed(val message: String) : ReportUiState()
}

/** One recording session: Start Streaming to Stop Streaming. */
data class RecordingSession(val startMs: Long, val stopMs: Long?)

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

    private val _streaming = MutableStateFlow(false)
    val streaming: StateFlow<Boolean> = _streaming.asStateFlow()

    private val _route = MutableStateFlow(RouteTrail())
    /** Live GPS breadcrumb trail: real Pixel 10 fixes only, deduped to >= 2 m steps. */
    val route: StateFlow<RouteTrail> = _route.asStateFlow()

    private val _reportState = MutableStateFlow<ReportUiState>(ReportUiState.Idle)
    val reportState: StateFlow<ReportUiState> = _reportState.asStateFlow()

    private val _session = MutableStateFlow<RecordingSession?>(null)
    /** The current or most recent recording session; the Drive Report covers exactly this window. */
    val session: StateFlow<RecordingSession?> = _session.asStateFlow()

    private val _signalDrops = MutableStateFlow<List<SignalDrop>>(emptyList())
    /** Signal drops detected from this session's real dish + GPS samples (refreshed every 2 s). */
    val signalDrops: StateFlow<List<SignalDrop>> = _signalDrops.asStateFlow()

    private val roadNamer by lazy { NominatimRoadNamer(File(app.filesDir, "geocode_cache.json")) }
    private val tileSource by lazy { OsmTileSource(File(app.cacheDir, "osm_tiles")) }

    private var recordJob: Job? = null
    private var dropsJob: Job? = null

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
                _route.update { it.withPoint(point) }
            }
        }
    }

    fun clearRoute() {
        _route.value = RouteTrail(startedAtMs = System.currentTimeMillis())
    }

    private fun hostOrNull(s: StarPulseSettings = settings.value): String? =
        if (s.hasUsableHost) s.qnxHost else null

    fun startStreaming() {
        if (_streaming.value) return
        val host = hostOrNull()
        vehicleStreamer.start(host)
        starlinkClient.start(host)
        engine.watch(starlinkClient.snapshot)
        _streaming.value = true
        _session.value = RecordingSession(startMs = System.currentTimeMillis(), stopMs = null)
        _signalDrops.value = emptyList()
        _reportState.value = ReportUiState.Idle
        recordJob?.cancel()
        recordJob = viewModelScope.launch {
            combine(starlinkClient.snapshot, vehicleStreamer.snapshot) { sl, v -> sl to v }
                .collect { (sl, v) -> sessionRecorder.record(sl, v) }
        }
        dropsJob?.cancel()
        dropsJob = viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                refreshSignalDrops()
                delay(2_000)
            }
        }
    }

    private fun refreshSignalDrops() {
        val s = _session.value ?: return
        val end = s.stopMs ?: Long.MAX_VALUE
        val samples = sessionRecorder.snapshot().filter { it.timestampMs >= s.startMs && it.timestampMs <= end }
        val drops = if (samples.isNotEmpty()) {
            DriveAnalysis.detectDrops(BlackBoxParsers.ticksFromPhone(samples))
        } else {
            DriveAnalysis.dropsFromIncidents(engine.incidents.value.filter { it.timestampUtcMs >= s.startMs && it.timestampUtcMs <= end })
        }
        _signalDrops.value = drops
    }

    fun stopStreaming() {
        if (!_streaming.value) return
        // Stop recording and the engine first so "stream stopped" is never logged as a Starlink outage.
        recordJob?.cancel()
        recordJob = null
        dropsJob?.cancel()
        dropsJob = null
        _session.update { it?.copy(stopMs = System.currentTimeMillis()) }
        viewModelScope.launch(Dispatchers.Default) { refreshSignalDrops() }
        engine.stopWatching()
        starlinkClient.stop()
        vehicleStreamer.stop()
        _streaming.value = false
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

    /** Builds the Drive Report for the last finished recording session (start to stop). */
    fun generateReport() {
        if (_reportState.value is ReportUiState.Generating) return
        val session = _session.value
        if (session?.stopMs == null) {
            _reportState.value = ReportUiState.Failed("Stop the recording to generate its report")
            return
        }
        val app = getApplication<Application>()
        val host = hostOrNull()
        val samples = sessionRecorder.snapshot()
        val trail = _route.value
        val incidents = engine.incidents.value
        if (!BlackBoxReportBuilder.hasReportableData(
                phoneSamples = samples.filter { it.timestampMs >= session.startMs && it.timestampMs <= session.stopMs },
                trail = trail.copy(points = trail.points.filter { it.timestampMs >= session.startMs }),
                phoneIncidents = incidents.filter { it.timestampUtcMs >= session.startMs },
            ) && host == null
        ) {
            _reportState.value = ReportUiState.Failed("No data was recorded in this session")
            return
        }
        _reportState.value = ReportUiState.Generating
        viewModelScope.launch {
            try {
                val remote = withContext(Dispatchers.IO) {
                    if (host != null) QnxCaptureClient.fetch(host) else RemoteCapture()
                }
                val report = withContext(Dispatchers.IO) {
                    roadNamer.resetBudget()
                    DriveReportBuilder.build(
                        generatedAtMs = System.currentTimeMillis(),
                        sessionStartMs = session.startMs,
                        sessionEndMs = session.stopMs,
                        remote = remote,
                        phoneSamples = samples,
                        trail = trail,
                        phoneIncidents = incidents,
                        roadNamer = roadNamer,
                    )
                }
                val saved = withContext(Dispatchers.IO) { DriveReportStore.save(app, report, tileSource) }
                // Show the saved PDF first; adding the Mission Control row never blocks or breaks it.
                _reportState.value = ReportUiState.Saved(saved.pdfDisplayName, saved.jsonDisplayName, saved.pdfUri)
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

    /** Road name for a drop pin in the live list (cached; null until looked up or offline). */
    suspend fun roadNameFor(lat: Double, lon: Double): String? =
        withContext(Dispatchers.IO) { roadNamer.roadName(lat, lon) }

    fun shareReport(uri: Uri) = DriveReportStore.shareIntent(uri)

    override fun onCleared() {
        stopStreaming()
        engine.close()
        super.onCleared()
    }

    private companion object {
        const val MAX_TRAIL_ACCURACY_M = 50f
    }
}
