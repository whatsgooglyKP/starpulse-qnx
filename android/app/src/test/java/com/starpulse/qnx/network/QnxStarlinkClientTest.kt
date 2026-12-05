package com.starpulse.qnx.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QnxStarlinkClientTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var client: QnxStarlinkClient

    private fun liveDish() = StarlinkSnapshot(
        connected = true,
        status = "live",
        bridgeReachable = true,
        downlinkMbps = 120f,
        popPingLatencyMs = 28f,
        currentlyObstructed = false,
    )

    @Before
    fun setUp() {
        client = QnxStarlinkClient(scope)
    }

    @After
    fun tearDown() {
        client.stop()
        scope.cancel()
    }

    @Test
    fun clearResetsToAwaitingAndDropsStalePublish() {
        client.replaceSnapshotForTest(liveDish())
        val staleEpoch = client.epochForTest()
        client.clearLiveReadings()

        val cleared = client.snapshot.value
        assertFalse(cleared.connected)
        assertEquals(StarlinkSnapshot.STATUS_AWAITING, cleared.status)
        assertNull(cleared.downlinkMbps)
        assertNull(cleared.popPingLatencyMs)

        client.publishIfCurrentForTest(staleEpoch, liveDish())
        assertFalse(client.snapshot.value.connected)
        assertEquals(StarlinkSnapshot.STATUS_AWAITING, client.snapshot.value.status)
        assertNull(client.snapshot.value.downlinkMbps)
    }

    @Test
    fun stopThenClearShowsAwaitingNotLastDishNumbers() {
        client.replaceSnapshotForTest(liveDish())
        client.stop()
        assertEquals("Streaming stopped", client.snapshot.value.status)
        assertFalse(client.snapshot.value.connected)

        client.clearLiveReadings()
        assertEquals(StarlinkSnapshot.STATUS_AWAITING, client.snapshot.value.status)
        assertNull(client.snapshot.value.downlinkMbps)
        assertNull(client.snapshot.value.popPingLatencyMs)
        assertFalse(client.snapshot.value.bridgeReachable)
    }
}
