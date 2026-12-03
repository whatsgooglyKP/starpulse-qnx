package com.starpulse.qnx

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.starpulse.qnx.ai.HybridOutageEngine
import com.starpulse.qnx.data.SettingsStore
import com.starpulse.qnx.data.StarPulseSettings
import com.starpulse.qnx.network.QnxStarlinkClient
import com.starpulse.qnx.sensors.VehicleTelemetryStreamer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

    private val _streaming = MutableStateFlow(false)
    val streaming: StateFlow<Boolean> = _streaming.asStateFlow()

    private fun hostOrNull(s: StarPulseSettings = settings.value): String? =
        if (s.hasUsableHost) s.qnxHost else null

    fun startStreaming() {
        if (_streaming.value) return
        val host = hostOrNull()
        vehicleStreamer.start(host)
        starlinkClient.start(host)
        engine.watch(starlinkClient.snapshot)
        _streaming.value = true
    }

    fun stopStreaming() {
        if (!_streaming.value) return
        // Stop the engine first so "stream stopped" is never logged as a Starlink outage.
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

    override fun onCleared() {
        stopStreaming()
        engine.close()
        super.onCleared()
    }
}
