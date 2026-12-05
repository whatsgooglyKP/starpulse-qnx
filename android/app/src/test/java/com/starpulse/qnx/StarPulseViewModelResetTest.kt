package com.starpulse.qnx

import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import com.starpulse.qnx.data.SettingsStore
import com.starpulse.qnx.network.StarlinkSnapshot
import com.starpulse.qnx.report.SessionLog
import com.starpulse.qnx.report.SessionSample
import com.starpulse.qnx.route.RoutePoint
import com.starpulse.qnx.route.RouteTrail
import com.starpulse.qnx.sensors.VehicleSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * ViewModel-level coverage of "Reset for New Drive": the saved laptop IP is
 * cleared and persisted, and session files / reports on disk are never deleted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StarPulseViewModelResetTest {

    private val t0 = 1_764_950_000_000L

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private fun sessionsDir(app: Application) = File(app.filesDir, "sessions")

    private fun sample(startMs: Long, i: Int) = SessionSample(
        timestampMs = startMs + i * 500L,
        connected = true,
        pingMs = 30f,
        dropRate = 0f,
        fractionObstructed = 0.01f,
        currentlyObstructed = false,
        pollLatencyUs = 1200L,
        bridgeRttMs = 40L,
        speedMph = 45f,
        latitude = 28.5 + i * 0.0002,
        longitude = -81.3 - i * 0.0002,
        hasFix = true,
    )

    private fun point(startMs: Long, i: Int) = RoutePoint(
        lat = 28.5 + i * 0.0002,
        lon = -81.3 - i * 0.0002,
        speedMph = 45f,
        obstructed = false,
        timestampMs = startMs + i * 500L,
    )

    private fun writeFinishedSession(dir: File, startMs: Long, n: Int = 8): String {
        val log = SessionLog(dir)
        val id = log.begin(startMs)
        repeat(n) { i ->
            log.appendSample(sample(startMs, i))
            log.appendPoint(point(startMs, i))
        }
        log.end(startMs + n * 500L)
        return id
    }

    private fun StarPulseViewModel.resetAndAwait(): Boolean {
        val ok = resetForNewDrive()
        if (ok) runBlocking { awaitResetWorkForTest() }
        return ok
    }

    @Before
    fun setUp() {
        val app = app()
        app.getSharedPreferences("starpulse_settings", Context.MODE_PRIVATE).edit().clear().commit()
        sessionsDir(app).mkdirs()
        sessionsDir(app).listFiles()?.forEach { it.delete() }
        File(app.filesDir, "starpulse_incidents.jsonl").delete()
    }

    @Test
    fun resetClearsPersistedHostAndLeavesSavedSessionsUntouched() {
        val app = app()
        val dir = sessionsDir(app)
        val idA = writeFinishedSession(dir, t0)
        val idB = writeFinishedSession(dir, t0 + 60_000L, n = 5)
        val fileA = File(dir, "$idA.jsonl")
        val fileB = File(dir, "$idB.jsonl")
        val bytesA = fileA.readBytes()
        val bytesB = fileB.readBytes()
        // A stand-in for a saved report: reset must not delete files outside the live UI.
        val report = File(app.filesDir, "StarPulse_DriveReport_keep-me.json")
        val reportBody = """{"kept":true,"session":"$idA"}"""
        report.writeText(reportBody)

        val vm = StarPulseViewModel(app)
        vm.seedLiveStateForTest(
            host = "192.168.1.50",
            trail = RouteTrail(
                points = listOf(point(t0, 0), point(t0, 4)),
                distanceMiles = 0.1,
                startedAtMs = t0,
            ),
            apiKey = "sk-test-key",
        )
        assertEquals("192.168.1.50", vm.settings.value.qnxHost)
        assertEquals("192.168.1.50", vm.discoveredHost.value)
        assertTrue(vm.route.value.points.isNotEmpty())

        assertTrue(vm.resetAndAwait())

        assertEquals("", vm.settings.value.qnxHost)
        assertFalse(vm.settings.value.hasUsableHost)
        assertEquals("sk-test-key", vm.settings.value.cloudApiKey)
        // Persisted: a fresh store reads the empty host, not the old IP.
        val reloaded = SettingsStore(app).settings.value
        assertEquals("", reloaded.qnxHost)
        assertEquals("sk-test-key", reloaded.cloudApiKey)
        assertNull(vm.discoveredHost.value)
        assertTrue(vm.route.value.points.isEmpty())
        assertNull(vm.session.value)
        assertEquals(ReportUiState.Idle, vm.reportState.value)
        assertTrue(vm.signalDrops.value.isEmpty())

        assertTrue(fileA.exists())
        assertTrue(fileB.exists())
        assertTrue(bytesA.contentEquals(fileA.readBytes()))
        assertTrue(bytesB.contentEquals(fileB.readBytes()))
        assertTrue(report.exists())
        assertEquals(reportBody, report.readText())

        val listed = SessionLog(dir).list().map { it.id }.toSet()
        assertEquals(setOf(idA, idB), listed)
        val loadedA = SessionLog(dir).load(idA)!!
        assertEquals(8, loadedA.samples.size)
        assertEquals(t0 + 8 * 500L, loadedA.info.stopMs)
        assertFalse(loadedA.info.recovered)
    }

    @Test
    fun resetFinalizesUnfinishedSessionWithoutDeletingIt() {
        val app = app()
        val dir = sessionsDir(app)
        val finishedId = writeFinishedSession(dir, t0)
        val finishedBytes = File(dir, "$finishedId.jsonl").readBytes()

        val vm = StarPulseViewModel(app)

        // Written after VM init so recoverUnfinished in init does not already close it.
        val openStart = t0 + 120_000L
        val openLog = SessionLog(dir)
        val openId = openLog.begin(openStart)
        repeat(6) { openLog.appendSample(sample(openStart, it)) }
        openLog.flush()
        // Leave the file on disk without a stop record. Do not call end().
        val openFile = File(dir, "$openId.jsonl")
        assertTrue(openFile.exists())
        assertFalse(openFile.readText().contains("\"t\":\"stop\""))

        assertTrue(vm.resetAndAwait())

        assertTrue(openFile.exists())
        assertTrue(File(dir, "$finishedId.jsonl").exists())
        assertTrue(finishedBytes.contentEquals(File(dir, "$finishedId.jsonl").readBytes()))

        val loaded = SessionLog(dir).load(openId)!!
        assertNotNull(loaded.info.stopMs)
        assertTrue(loaded.info.recovered)
        assertEquals(6, loaded.samples.size)
        assertEquals("", vm.settings.value.qnxHost)
    }

    @Test
    fun resetIsNoOpWhileStreaming() {
        val app = app()
        val dir = sessionsDir(app)
        val id = writeFinishedSession(dir, t0)
        val before = File(dir, "$id.jsonl").readBytes()

        val vm = StarPulseViewModel(app)
        vm.saveSettings("10.0.0.8", "")
        // startStreaming would also start sensors; flip the flag via the public API
        // only if we can. Guard is _streaming: call startStreaming (UI-only host path)
        // then reset must refuse and leave the host + files alone.
        vm.startStreaming()
        try {
            assertTrue(vm.streaming.value)
            assertFalse(vm.resetForNewDrive())
            assertEquals("10.0.0.8", vm.settings.value.qnxHost)
            assertEquals("10.0.0.8", SettingsStore(app).settings.value.qnxHost)
            assertTrue(before.contentEquals(File(dir, "$id.jsonl").readBytes()))
        } finally {
            vm.stopStreaming()
        }
    }

    @Test
    fun resetClearsLiveTelemetryAndIgnoresStaleWrites() {
        val app = app()
        val dir = sessionsDir(app)
        val savedId = writeFinishedSession(dir, t0)

        val vm = StarPulseViewModel(app)
        vm.starlinkClient.replaceSnapshotForTest(
            StarlinkSnapshot(
                connected = true,
                status = "live",
                bridgeReachable = true,
                downlinkMbps = 95f,
                uplinkMbps = 12f,
                popPingLatencyMs = 31f,
                popPingDropRate = 0.01f,
                fractionObstructed = 0.02f,
                currentlyObstructed = false,
                uptimeS = 3_600L,
                softwareVersion = "2026.1",
                deviceId = "ut-dish",
            ),
        )
        vm.vehicleStreamer.replaceSnapshotForTest(
            VehicleSnapshot(
                streaming = false,
                hasFix = true,
                locationProvider = LocationManager.GPS_PROVIDER,
                latitude = 28.51,
                longitude = -81.32,
                speedMps = 20f,
                bearingDeg = 45f,
                gForce = 0.12f,
                pitchDeg = 1f,
                rollDeg = 2f,
                yawDeg = 90f,
                yawRateDps = 3f,
                imuAvailable = true,
                packetsSent = 42,
            ),
        )
        val staleEpoch = vm.starlinkClient.epochForTest()

        assertTrue(vm.resetAndAwait())

        val sl = vm.starlinkClient.snapshot.value
        assertFalse(sl.connected)
        assertFalse(sl.bridgeReachable)
        assertEquals(StarlinkSnapshot.STATUS_AWAITING, sl.status)
        assertNull(sl.downlinkMbps)
        assertNull(sl.uplinkMbps)
        assertNull(sl.popPingLatencyMs)
        assertNull(sl.popPingDropRate)
        assertNull(sl.fractionObstructed)
        assertNull(sl.softwareVersion)
        assertNull(sl.deviceId)

        val v = vm.vehicleStreamer.snapshot.value
        assertFalse(v.streaming)
        assertFalse(v.hasFix)
        assertNull(v.latitude)
        assertNull(v.longitude)
        assertNull(v.speedMps)
        assertNull(v.gForce)
        assertNull(v.yawDeg)
        assertEquals(0L, v.packetsSent)

        assertNull(vm.session.value)
        assertEquals(ReportUiState.Idle, vm.reportState.value)
        assertTrue(vm.signalDrops.value.isEmpty())
        assertTrue(vm.route.value.points.isEmpty())
        assertTrue(vm.engine.incidents.value.isEmpty())
        assertEquals("No incidents routed yet", vm.engine.lastRouteLog.value)
        assertTrue(vm.savedSessions.value.any { it.id == savedId })

        // A /starlink HTTP poll that finished after reset must not bring the last dish numbers back.
        vm.starlinkClient.publishIfCurrentForTest(
            staleEpoch,
            StarlinkSnapshot(connected = true, status = "live", downlinkMbps = 80f),
        )
        assertFalse(vm.starlinkClient.snapshot.value.connected)
        assertNull(vm.starlinkClient.snapshot.value.downlinkMbps)
        assertEquals(StarlinkSnapshot.STATUS_AWAITING, vm.starlinkClient.snapshot.value.status)

        // A GPS callback already queued on the main looper must not stick a fix either.
        val loc = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 28.6
            longitude = -81.4
            speed = 15f
            bearing = 10f
            accuracy = 3f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        vm.vehicleStreamer.applyLocationForTest(loc)
        assertFalse(vm.vehicleStreamer.snapshot.value.hasFix)
        assertNull(vm.vehicleStreamer.snapshot.value.latitude)
        assertNull(vm.vehicleStreamer.snapshot.value.speedMps)
    }

    @Test
    fun resetDoesNotScanSessionFilesOnTheCallingThread() {
        val app = app()
        val dir = sessionsDir(app)
        val finishedId = writeFinishedSession(dir, t0, n = 40)
        val openStart = t0 + 120_000L
        val openLog = SessionLog(dir)
        val openId = openLog.begin(openStart)
        repeat(30) { openLog.appendSample(sample(openStart, it)) }
        openLog.flush()

        val vm = StarPulseViewModel(app)
        val caller = Thread.currentThread()
        assertTrue(vm.resetForNewDrive())
        // The UI clear must have already happened; session I/O is on a background job.
        assertNull(vm.session.value)
        assertEquals("", vm.settings.value.qnxHost)
        assertTrue(vm.route.value.points.isEmpty())

        runBlocking { vm.awaitResetWorkForTest() }

        val ioThread = vm.resetWorkThreadForTest
        assertNotNull(ioThread)
        assertNotEquals("session finalize/list must not run on the caller/main thread", caller, ioThread)

        val loaded = SessionLog(dir).load(openId)!!
        assertNotNull(loaded.info.stopMs)
        assertTrue(loaded.info.recovered)
        assertTrue(SessionLog(dir).list().any { it.id == finishedId })
    }
}
