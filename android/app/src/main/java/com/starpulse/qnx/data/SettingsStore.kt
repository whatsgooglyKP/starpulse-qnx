package com.starpulse.qnx.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** User-editable settings, persisted in SharedPreferences. */
data class StarPulseSettings(
    /** LAN host that runs the QNX bridge (UDP :9201 for /dev/vehicle, HTTP :9202 for /dev/starlink). */
    val qnxHost: String = "",
    /** Optional OpenAI (sk-...) or Gemini (AIza...) key. Blank = always route on-device. */
    val cloudApiKey: String = "",
) {
    /** True when the host looks like something we can actually send packets to. */
    val hasUsableHost: Boolean
        get() = qnxHost.isNotBlank() && !qnxHost.contains('x', ignoreCase = true) &&
            qnxHost.none { it.isWhitespace() }
}

class SettingsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(
        StarPulseSettings(
            qnxHost = prefs.getString(KEY_HOST, "") ?: "",
            cloudApiKey = prefs.getString(KEY_API_KEY, "") ?: "",
        )
    )
    val settings: StateFlow<StarPulseSettings> = _settings.asStateFlow()

    fun update(qnxHost: String, cloudApiKey: String) {
        val next = StarPulseSettings(qnxHost.trim(), cloudApiKey.trim())
        prefs.edit()
            .putString(KEY_HOST, next.qnxHost)
            .putString(KEY_API_KEY, next.cloudApiKey)
            .apply()
        _settings.value = next
    }

    companion object {
        const val DEFAULT_HOST_HINT = "192.168.1.x"
        private const val PREFS_NAME = "starpulse_settings"
        private const val KEY_HOST = "qnx_host"
        private const val KEY_API_KEY = "cloud_api_key"
    }
}
