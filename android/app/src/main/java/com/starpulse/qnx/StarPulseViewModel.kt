package com.starpulse.qnx

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.starpulse.qnx.ai.HybridOutageEngine
import com.starpulse.qnx.data.SettingsStore
import com.starpulse.qnx.data.StarPulseSettings
import com.starpulse.qnx.network.QnxStarlinkClient
import com.starpulse.qnx.report.BlackBoxReportBuilder
import com.starpulse.qnx.report.BlackBoxReportStore
import com.starpulse.qnx.report.QnxCaptureClient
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class ReportUiState {
    data object Idle : ReportUiState()
    data object Generating : ReportUiState()
    data class Saved(val pdfName: String, val jsonName: String, val pdfUri: Uri) : ReportUiState()
    data class Failed(val message: String) : ReportUiState()
}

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

    private var recordJob: Job? = null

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
        recordJob?.cancel()
        recordJob = viewModelScope.launch {
            combine(starlinkClient.snapshot, vehicleStreamer.snapshot) { sl, v -> sl to v }
                .collect { (sl, v) -> sessionRecorder.record(sl, v) }
        }
    }

    fun stopStreaming() {
        if (!_streaming.value) return
        // Stop recording and the engine first so "stream stopped" is never logged as a Starlink outage.
        recordJob?.cancel()
        recordJob = null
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

    fun generateBlackBoxReport() {
        if (_reportState.value is ReportUiState.Generating) return
        val app = getApplication<Application>()
        val host = hostOrNull()
        val samples = sessionRecorder.snapshot()
        val trail = _route.value
        val incidents = engine.incidents.value
        if (!BlackBoxReportBuilder.hasReportableData(
                phoneSamples = samples,
                trail = trail,
                phoneIncidents = incidents,
            )
        ) {
            _reportState.value = ReportUiState.Failed("Start a drive to generate a report")
            return
        }
        _reportState.value = ReportUiState.Generating
        viewModelScope.launch {
            try {
                val remote = withContext(Dispatchers.IO) {
                    if (host != null) QnxCaptureClient.fetch(host) else RemoteCapture()
                }
                val report = withContext(Dispatchers.Default) {
                    BlackBoxReportBuilder.build(
                        generatedAtMs = System.currentTimeMillis(),
                        remote = remote,
                        phoneSamples = samples,
                        trail = trail,
                        phoneIncidents = incidents,
                    )
                }
                val saved = withContext(Dispatchers.IO) { BlackBoxReportStore.save(app, report) }
                _reportState.value = ReportUiState.Saved(saved.pdfDisplayName, saved.jsonDisplayName, saved.pdfUri)
            } catch (t: Throwable) {
                _reportState.value = ReportUiState.Failed(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    fun shareReport(uri: Uri) = BlackBoxReportStore.shareIntent(uri)

    override fun onCleared() {
        stopStreaming()
        engine.close()
        super.onCleared()
    }

    private companion object {
        const val MAX_TRAIL_ACCURACY_M = 50f
    }
}
