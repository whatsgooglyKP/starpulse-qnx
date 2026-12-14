package com.starpulse.qnx.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** The full-width record button: Start Live Streaming -> Stop And Generate Report. */
class RecordButtonLabelTest {

    @Test
    fun idle_readsStartLiveStreaming() {
        assertEquals("Start Live Streaming", recordButtonLabel(streaming = false, generating = false, step = null))
    }

    @Test
    fun recording_readsStopAndGenerateReport() {
        assertEquals("Stop And Generate Report", recordButtonLabel(streaming = true, generating = false, step = null))
    }

    @Test
    fun generating_showsProgressStep() {
        assertEquals(
            "Naming roads and scoring the drive…",
            recordButtonLabel(streaming = false, generating = true, step = "Naming roads and scoring the drive…"),
        )
        assertEquals("Generating report…", recordButtonLabel(streaming = false, generating = true, step = null))
    }
}
