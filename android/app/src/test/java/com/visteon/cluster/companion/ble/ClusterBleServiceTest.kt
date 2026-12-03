package com.visteon.cluster.companion.ble

import com.visteon.cluster.companion.nav.NavSourceMode
import com.visteon.cluster.companion.nav.OsmAndLinkStatus
import com.visteon.cluster.companion.nav.OsmAndNavSample
import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterBleServiceTest {

    @Test
    fun `pausing demo updates UI snapshot without triggering a BLE write`() {
        val sentFrames = mutableListOf<NavFrame>()
        val publisher = NavStatePublisher { frame -> sentFrames += frame; true }

        val started = publisher.startOrResumeDemo()
        assertTrue(started.isSimRunning)
        assertTrue(started.statusMessage.startsWith("Demo running"))
        assertEquals(1, sentFrames.size)
        assertEquals(1, sentFrames.single().seq)

        val ticked = publisher.tickDemo()
        assertEquals(2, ticked.frame.seq)
        assertEquals(2, sentFrames.size)

        val paused = publisher.pauseDemo()
        assertFalse(paused.isSimRunning)
        assertEquals(paused, publisher.navState.value)
        assertTrue(paused.statusMessage.startsWith("Demo ready"))
        assertEquals(2, paused.frame.seq)
        assertEquals(2, sentFrames.size)

        // Resuming the paused leg updates running state without re-emitting an identical BLE frame.
        val resumed = publisher.startOrResumeDemo()
        assertTrue(resumed.isSimRunning)
        assertEquals(resumed, publisher.navState.value)
        assertEquals(2, sentFrames.size)
    }

    @Test
    fun `identical OsmAnd sample updates nothing on BLE while preserving latest UI state`() {
        val sentFrames = mutableListOf<NavFrame>()
        val publisher = NavStatePublisher { frame -> sentFrames += frame; true }

        publisher.selectSource(NavSourceMode.OSMAND)
        assertTrue(sentFrames.isEmpty())

        val sample = OsmAndNavSample(
            routeActive = true,
            directionDistanceM = 200,
            directionTurnType = 5,
            nextTurnTypeCode = "TR",
            nextTurnName = "Church St",
            leftTimeSec = 180,
            leftDistanceM = 1_500
        )

        val firstSnap = publisher.onOsmAndSample(sample)
        assertEquals(OsmAndLinkStatus.NAVIGATING, firstSnap.osmAndStatus)
        assertEquals(NavManeuver.RIGHT, firstSnap.frame.maneuver)
        assertEquals(1, sentFrames.size)
        assertEquals(1, sentFrames[0].seq)

        val duplicateSnap = publisher.onOsmAndSample(sample.copy())
        assertEquals(firstSnap, duplicateSnap)
        assertEquals(firstSnap, publisher.navState.value)
        assertEquals(1, sentFrames.size)

        val updatedSnap = publisher.onOsmAndSample(sample.copy(directionDistanceM = 150))
        assertEquals(150L, updatedSnap.frame.distToTurnM)
        assertEquals(2, sentFrames.size)
        assertEquals(2, sentFrames[1].seq)
    }

    @Test
    fun `entering READY replays active non-IDLE frame once with original seq and sends nothing when IDLE`() {
        val sentFrames = mutableListOf<NavFrame>()
        val publisher = NavStatePublisher { frame -> sentFrames += frame; true }

        // While IDLE, transitioning all the way into READY sends nothing.
        publisher.onConnectionStateChanged(ConnectionState.SCANNING)
        publisher.onConnectionStateChanged(ConnectionState.CONNECTING)
        publisher.onConnectionStateChanged(ConnectionState.DISCOVERING)
        publisher.onConnectionStateChanged(ConnectionState.READY)
        assertTrue(sentFrames.isEmpty())

        // Start a route (seq = 1) while already READY, then disconnect and reconnect.
        publisher.startOrResumeDemo()
        assertEquals(1, sentFrames.size)
        assertEquals(1, sentFrames[0].seq)
        sentFrames.clear()

        publisher.onConnectionStateChanged(ConnectionState.DISCONNECTED)
        publisher.onConnectionStateChanged(ConnectionState.SCANNING)
        publisher.onConnectionStateChanged(ConnectionState.CONNECTING)
        publisher.onConnectionStateChanged(ConnectionState.DISCOVERING)
        assertTrue(sentFrames.isEmpty())

        // Entering READY replays active non-IDLE frame exactly once without incrementing seq.
        publisher.onConnectionStateChanged(ConnectionState.READY)
        assertEquals(1, sentFrames.size)
        assertEquals(NavStatus.NAVIGATING, sentFrames[0].status)
        assertEquals(1, sentFrames[0].seq)
        assertEquals(1, publisher.snapshot().frame.seq)

        // Repeated READY emissions while already READY must not replay again.
        publisher.onConnectionStateChanged(ConnectionState.READY)
        assertEquals(1, sentFrames.size)

        // Resetting to IDLE advances seq to 2 and sends the IDLE clear frame.
        publisher.resetDemoToIdle()
        assertEquals(2, sentFrames.size)
        assertEquals(NavStatus.IDLE, sentFrames[1].status)
        assertEquals(2, sentFrames[1].seq)
        sentFrames.clear()

        // Disconnecting and re-entering READY while IDLE sends nothing.
        publisher.onConnectionStateChanged(ConnectionState.DISCONNECTED)
        publisher.onConnectionStateChanged(ConnectionState.READY)
        assertTrue(sentFrames.isEmpty())
    }

    @Test
    fun `restoring OSMAND source without BLE send updates UI state cleanly`() {
        val sentFrames = mutableListOf<NavFrame>()
        val publisher = NavStatePublisher { frame -> sentFrames += frame; true }

        val restored = publisher.selectSource(NavSourceMode.OSMAND, sendToBle = false)
        assertEquals(NavSourceMode.OSMAND, restored.sourceMode)
        assertEquals(restored, publisher.navState.value)
        assertTrue(sentFrames.isEmpty())
    }

    @Test
    fun `failed sendNavFrame retries identical active frame on subsequent poll`() {
        val sentFrames = mutableListOf<NavFrame>()
        var acceptSend = false
        val publisher = NavStatePublisher { frame ->
            if (acceptSend) {
                sentFrames += frame
                true
            } else {
                false
            }
        }

        publisher.selectSource(NavSourceMode.OSMAND)
        val sample = OsmAndNavSample(
            routeActive = true,
            directionDistanceM = 120,
            directionTurnType = 2,
            nextTurnTypeCode = "TL",
            nextTurnName = "MG Road",
            leftTimeSec = 60,
            leftDistanceM = 400
        )

        // First send fails -> activeFrame updated in UI, not dropped permanently.
        val snap1 = publisher.onOsmAndSample(sample)
        assertEquals(1, snap1.frame.seq)
        assertTrue(sentFrames.isEmpty())

        // Identical sample while send succeeds -> retries seq=1 without advancing seq.
        acceptSend = true
        val snap2 = publisher.onOsmAndSample(sample.copy())
        assertEquals(1, snap2.frame.seq)
        assertEquals(1, sentFrames.size)
        assertEquals(1, sentFrames.single().seq)
    }

    @Test
    fun `onNavWriteFailed marks current frame for retry while ignoring stale sequences`() {
        val sentFrames = mutableListOf<NavFrame>()
        val publisher = NavStatePublisher { frame -> sentFrames += frame; true }
        publisher.selectSource(NavSourceMode.OSMAND)

        val sample = OsmAndNavSample(
            routeActive = true,
            directionDistanceM = 120,
            directionTurnType = 2,
            nextTurnTypeCode = "TL",
            nextTurnName = "MG Road",
            leftTimeSec = 60,
            leftDistanceM = 400
        )
        val snap1 = publisher.onOsmAndSample(sample)
        assertEquals(1, sentFrames.size)

        // Stale seq failure is ignored.
        publisher.onNavWriteFailed(snap1.frame.copy(seq = 99))
        assertEquals(1, sentFrames.size)
        assertEquals(null, publisher.onOsmAndSample(sample.copy()).let { if (sentFrames.size == 1) null else sentFrames.last() })

        // Current seq failure marks pendingUnsentFrame = true -> retried on next identical poll.
        publisher.onNavWriteFailed(snap1.frame)
        publisher.onOsmAndSample(sample.copy())
        assertEquals(2, sentFrames.size)
        assertEquals(1, sentFrames.last().seq)
    }

    @Test
    fun `scan command skips foreground promotion when preconditions fail and stops safely`() {
        var promotedCalls = 0
        var scanCalls = 0
        var cleanupCalls = 0

        handleScanAndConnectStart(
            hasPermissions = false,
            isLocationEnabled = true,
            isBluetoothEnabled = true,
            promoteToForeground = {
                promotedCalls++
                true
            },
            startScanAndConnect = { scanCalls++ },
            isDisconnected = { true },
            onInactiveCleanup = { cleanupCalls++ }
        )

        assertEquals(0, promotedCalls)
        assertEquals(0, scanCalls)
        assertEquals(1, cleanupCalls)
    }

    @Test
    fun `scan command stops safely without scanning when foreground promotion fails`() {
        var promotedCalls = 0
        var scanCalls = 0
        var cleanupCalls = 0

        handleScanAndConnectStart(
            hasPermissions = true,
            isLocationEnabled = true,
            isBluetoothEnabled = true,
            promoteToForeground = {
                promotedCalls++
                false
            },
            startScanAndConnect = { scanCalls++ },
            isDisconnected = { true },
            onInactiveCleanup = { cleanupCalls++ }
        )

        assertEquals(1, promotedCalls)
        assertEquals(0, scanCalls)
        assertEquals(1, cleanupCalls)
    }

    @Test
    fun `scan command starts scanning when preconditions and foreground promotion succeed`() {
        var promotedCalls = 0
        var scanCalls = 0
        var cleanupCalls = 0
        var disconnected = true

        handleScanAndConnectStart(
            hasPermissions = true,
            isLocationEnabled = true,
            isBluetoothEnabled = true,
            promoteToForeground = {
                promotedCalls++
                true
            },
            startScanAndConnect = {
                scanCalls++
                disconnected = false
            },
            isDisconnected = { disconnected },
            onInactiveCleanup = { cleanupCalls++ }
        )

        assertEquals(1, promotedCalls)
        assertEquals(1, scanCalls)
        assertEquals(0, cleanupCalls)
    }
}
