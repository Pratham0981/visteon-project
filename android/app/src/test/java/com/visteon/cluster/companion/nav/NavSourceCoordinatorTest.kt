package com.visteon.cluster.companion.nav

import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavSourceCoordinatorTest {

    @Test
    fun `switches between demo and OsmAnd while isolating stray demo ticks and keeping seq monotonic`() {
        val coord = NavSourceCoordinator()
        assertEquals(NavSourceMode.DEMO, coord.snapshot().sourceMode)

        val demoStart = coord.startOrResumeDemo()
        assertNotNull(demoStart)
        assertEquals(1, demoStart!!.seq)
        assertEquals(NavStatus.NAVIGATING, demoStart.status)
        assertEquals(NavManeuver.STRAIGHT, demoStart.maneuver)
        assertTrue(coord.snapshot().isSimRunning)

        // Switching to OsmAnd pauses demo and emits IDLE so ESP32 clears demo maneuver
        val switchedToOsmAnd = coord.selectSource(NavSourceMode.OSMAND)
        assertNotNull(switchedToOsmAnd)
        assertEquals(2, switchedToOsmAnd!!.seq)
        assertEquals(NavStatus.IDLE, switchedToOsmAnd.status)
        assertEquals(NavSourceMode.OSMAND, coord.snapshot().sourceMode)
        assertFalse(coord.snapshot().isSimRunning)

        // Stray demo ticks or button calls must not leak while in OsmAnd mode
        assertNull(coord.tickDemo())
        assertNull(coord.nextDemoStep())

        // Live OsmAnd sample emits with continuous seq=3
        val live1 = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 200,
                directionTurnType = 5, // TR
                nextTurnTypeCode = "TR",
                nextTurnName = "Church St",
                leftTimeSec = 180,
                leftDistanceM = 1_500
            )
        )
        assertNotNull(live1)
        assertEquals(3, live1!!.seq)
        assertEquals(NavManeuver.RIGHT, live1.maneuver)
        assertEquals("Church St", live1.street)
        assertEquals(OsmAndLinkStatus.NAVIGATING, coord.snapshot().osmAndStatus)

        // Identical OsmAnd sample is deduplicated (returns null, no BLE spam)
        val duplicate = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 200,
                directionTurnType = 5,
                nextTurnTypeCode = "TR",
                nextTurnName = "Church St",
                leftTimeSec = 180,
                leftDistanceM = 1_500
            )
        )
        assertNull(duplicate)

        // Distance change emits seq=4
        val live2 = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 150,
                directionTurnType = 5,
                nextTurnTypeCode = "TR",
                nextTurnName = "Church St",
                leftTimeSec = 175,
                leftDistanceM = 1_450
            )
        )
        assertNotNull(live2)
        assertEquals(4, live2!!.seq)
        assertEquals(150L, live2.distToTurnM)
    }

    @Test
    fun `clears active navigation to IDLE if OsmAnd link drops and ignores OsmAnd frames in demo mode`() {
        val coord = NavSourceCoordinator()
        coord.selectSource(NavSourceMode.OSMAND)

        val live = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 100,
                directionTurnType = 2,
                nextTurnTypeCode = "TL",
                nextTurnName = "Park Rd",
                leftTimeSec = 60,
                leftDistanceM = 400
            )
        )
        assertNotNull(live)

        // If OsmAnd disconnects or loses permission while navigating, cluster resets to IDLE
        val dropped = coord.onOsmAndStateChanged(
            status = OsmAndLinkStatus.PERMISSION_REQUIRED,
            packageName = "net.osmand.plus",
            statusMessage = "Grant location & navigation permissions in OsmAnd"
        )
        assertNotNull(dropped)
        assertEquals(NavStatus.IDLE, dropped!!.status)
        assertEquals(NavManeuver.NONE, dropped.maneuver)

        // Switch back to DEMO; incoming OsmAnd samples do not overwrite Demo UI/BLE stream
        coord.selectSource(NavSourceMode.DEMO)
        val demoStep = coord.nextDemoStep()
        assertNotNull(demoStep)
        assertEquals(NavStatus.NAVIGATING, demoStep!!.status)

        val backgroundOsmAnd = coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 300,
                directionTurnType = 5,
                nextTurnTypeCode = "TR",
                nextTurnName = "Ignored Rd",
                leftTimeSec = 120,
                leftDistanceM = 900
            )
        )
        assertNull(backgroundOsmAnd)
        assertEquals(demoStep.street, coord.snapshot().frame.street)
    }

    @Test
    fun `detects OsmAnd arrival when route ends inside 150m arrival window`() {
        val coord = NavSourceCoordinator()
        coord.selectSource(NavSourceMode.OSMAND)

        coord.onOsmAndSample(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = -1,
                directionTurnType = -1,
                leftTimeSec = 15,
                leftDistanceM = 45,
                currentTurnName = "Visteon Gate"
            )
        )
        val arrived = coord.onOsmAndSample(OsmAndNavSample(routeActive = false))
        assertNotNull(arrived)
        assertEquals(NavStatus.ARRIVED, arrived!!.status)
        assertEquals(NavManeuver.ARRIVE, arrived.maneuver)
        assertEquals(OsmAndLinkStatus.CONNECTED_IDLE, coord.snapshot().osmAndStatus)

        // Subsequent 1 Hz idle poll keeps ARRIVED visible instead of flashing back to IDLE
        assertNull(coord.onOsmAndSample(OsmAndNavSample(routeActive = false)))
        assertEquals(NavStatus.ARRIVED, coord.snapshot().frame.status)

        // Explicit reset clears ARRIVED back to IDLE
        val reset = coord.resetOsmAndToIdle()
        assertNotNull(reset)
        assertEquals(NavStatus.IDLE, reset!!.status)
        assertEquals(NavManeuver.NONE, reset.maneuver)
    }
}
