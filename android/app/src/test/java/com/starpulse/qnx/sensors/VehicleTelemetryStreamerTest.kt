package com.starpulse.qnx.sensors

import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VehicleTelemetryStreamerTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var streamer: VehicleTelemetryStreamer

    private fun gpsFix(): Location = Location(LocationManager.GPS_PROVIDER).apply {
        latitude = 28.5
        longitude = -81.3
        speed = 20f
        bearing = 90f
        accuracy = 4f
        time = System.currentTimeMillis()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    @Before
    fun setUp() {
        streamer = VehicleTelemetryStreamer(RuntimeEnvironment.getApplication(), scope)
    }

    @After
    fun tearDown() {
        streamer.stop()
        scope.cancel()
    }

    @Test
    fun lateLocationAfterStopAndClearIsIgnored() {
        streamer.start(null)
        streamer.applyLocationForTest(gpsFix())
        assertTrue(streamer.snapshot.value.streaming)
        assertTrue(streamer.snapshot.value.hasFix)
        assertEquals(28.5, streamer.snapshot.value.latitude!!, 0.0001)
        assertNotNull(streamer.snapshot.value.speedMps)

        streamer.stop()
        streamer.clearLiveReadings()
        assertFalse(streamer.snapshot.value.streaming)
        assertFalse(streamer.snapshot.value.hasFix)
        assertNull(streamer.snapshot.value.latitude)
        assertNull(streamer.snapshot.value.longitude)
        assertNull(streamer.snapshot.value.speedMps)
        assertNull(streamer.snapshot.value.bearingDeg)
        assertNull(streamer.snapshot.value.gForce)

        streamer.applyLocationForTest(gpsFix())
        assertFalse(streamer.snapshot.value.hasFix)
        assertNull(streamer.snapshot.value.latitude)
        assertNull(streamer.snapshot.value.speedMps)
    }
}
