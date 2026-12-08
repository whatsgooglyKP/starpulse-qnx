package com.starpulse.qnx

import android.app.Application
import android.content.Context
import com.starpulse.qnx.ai.HybridOutageEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Modifier

/** While recording, the only way to end it is Stop & Generate Report. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StopAndGenerateTest {

    private fun app(): Application = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        val app = app()
        app.getSharedPreferences("starpulse_settings", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "sessions").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        File(app.filesDir, HybridOutageEngine.INCIDENTS_FILE).delete()
        File(app.filesDir, HybridOutageEngine.METRICS_FILE).delete()
    }

    @Test
    fun noPublicStopOnlyPath() {
        val publicStops = StarPulseViewModel::class.java.methods
            .filter { Modifier.isPublic(it.modifiers) }
            .map { it.name }
            .filter { it.contains("stop", ignoreCase = true) }
        assertEquals(listOf("stopAndGenerateReport"), publicStops)
    }

    @Test
    fun stopAndGenerate_stopsRecording_savesSession_andStartsReport_once() {
        val vm = StarPulseViewModel(app())
        vm.startStreaming()
        assertTrue(vm.streaming.value)
        val startMs = vm.session.value!!.startMs

        vm.stopAndGenerateReport()
        assertFalse(vm.streaming.value)
        val stopped = vm.session.value!!
        assertEquals(startMs, stopped.startMs)
        assertNotNull(stopped.stopMs)
        val stopMs = stopped.stopMs!!
        assertTrue(vm.reportState.value is ReportUiState.Generating)

        // Second tap (debounce): no restart, no new stop time, still one report run.
        vm.stopAndGenerateReport()
        assertFalse(vm.streaming.value)
        assertEquals(stopMs, vm.session.value!!.stopMs)
        assertTrue(vm.reportState.value is ReportUiState.Generating)

        // The drive is on disk as a finished session, whatever happens to the POST.
        val files = File(app().filesDir, "sessions").listFiles().orEmpty()
        assertTrue(files.any { it.name.startsWith(stopped.id ?: "missing") })
    }
}
