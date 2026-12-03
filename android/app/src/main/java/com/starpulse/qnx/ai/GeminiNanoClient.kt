package com.starpulse.qnx.ai

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * On-device Gemini Nano via Android AICore, through the ML Kit GenAI Prompt API
 * (`com.google.mlkit:genai-prompt`, package `com.google.mlkit.genai.prompt`).
 *
 * Gemini Nano is provisioned by AICore, not bundled in the APK. If it isn't available yet
 * (not downloaded, unsupported device, AICore updating), [generate] returns null and the
 * caller uses its deterministic structured brief, so the app always works offline.
 */
class GeminiNanoClient(private val scope: CoroutineScope) {

    enum class Availability { UNKNOWN, AVAILABLE, DOWNLOADABLE, DOWNLOADING, UNAVAILABLE, ERROR }

    private val _availability = MutableStateFlow(Availability.UNKNOWN)
    val availability: StateFlow<Availability> = _availability.asStateFlow()

    private val _detail = MutableStateFlow("Gemini Nano status not checked yet")
    val detail: StateFlow<String> = _detail.asStateFlow()

    private val mutex = Mutex()
    private var model: GenerativeModel? = null
    @Volatile private var downloadStarted = false

    private fun client(): GenerativeModel = model ?: Generation.getClient().also { model = it }

    /** Queries AICore and, if the model is downloadable, starts the (network-only) download. */
    suspend fun refreshStatus(): Availability {
        val result = try {
            when (client().checkStatus()) {
                FeatureStatus.AVAILABLE -> Availability.AVAILABLE
                FeatureStatus.DOWNLOADABLE -> Availability.DOWNLOADABLE
                FeatureStatus.DOWNLOADING -> Availability.DOWNLOADING
                FeatureStatus.UNAVAILABLE -> Availability.UNAVAILABLE
                else -> Availability.UNAVAILABLE
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            _detail.value = "AICore check failed: ${t.javaClass.simpleName}: ${t.message ?: ""}"
            Availability.ERROR
        }
        _availability.value = result
        when (result) {
            Availability.AVAILABLE -> _detail.value = "Gemini Nano ready on-device (AICore)"
            Availability.DOWNLOADABLE -> {
                _detail.value = "Gemini Nano downloadable; starting AICore download"
                startDownload()
            }
            Availability.DOWNLOADING -> _detail.value = "Gemini Nano downloading via AICore"
            Availability.UNAVAILABLE -> _detail.value =
                "Gemini Nano unavailable on this device/config (check AICore + Private Compute Services updates)"
            else -> Unit
        }
        return result
    }

    private fun startDownload() {
        if (downloadStarted) return
        downloadStarted = true
        scope.launch(Dispatchers.IO) {
            try {
                client().download().collect { status ->
                    when (status) {
                        is DownloadStatus.DownloadStarted -> {
                            _availability.value = Availability.DOWNLOADING
                            _detail.value = "Gemini Nano download started"
                        }
                        is DownloadStatus.DownloadProgress ->
                            _detail.value = "Gemini Nano downloading: ${status.totalBytesDownloaded / 1_000_000} MB"
                        is DownloadStatus.DownloadCompleted -> {
                            _availability.value = Availability.AVAILABLE
                            _detail.value = "Gemini Nano download complete"
                        }
                        is DownloadStatus.DownloadFailed -> {
                            _availability.value = Availability.ERROR
                            _detail.value = "Gemini Nano download failed: ${status.e.message ?: ""}"
                            downloadStarted = false
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                downloadStarted = false
                _availability.value = Availability.ERROR
                _detail.value = "Gemini Nano download error: ${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    /** Runs real on-device inference. Returns null (with [detail] explaining why) if Nano can't answer. */
    suspend fun generate(prompt: String): String? = mutex.withLock {
        if (_availability.value != Availability.AVAILABLE) refreshStatus()
        if (_availability.value != Availability.AVAILABLE) return@withLock null
        try {
            val response = client().generateContent(prompt)
            response.candidates.firstOrNull()?.text?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            _detail.value = "Gemini Nano inference failed: ${t.javaClass.simpleName}: ${t.message ?: ""}"
            null
        }
    }

    fun close() {
        runCatching { model?.close() }
        model = null
    }
}
