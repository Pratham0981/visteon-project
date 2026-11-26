package com.visteon.cluster.companion.nav

import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class OsmAndTurnMapperTest {

    @Test
    fun `maps active OsmAnd turn info and direction info into navigating frame`() {
        val sample = OsmAndNavSample(
            routeActive = true,
            directionDistanceM = 240,
            directionTurnType = 2, // TurnType.TL
            isLeftSide = false,
            nextTurnTypeCode = "TL",
            nextTurnDistanceM = 250,
            nextTurnName = "MG Road",
            currentTurnName = "Brigade Rd",
            leftTimeSec = 310, // 5m 10s -> 6 min ceil
            leftDistanceM = 2_460 // 24.6 -> 25 (2.5 km)
        )

        val frame = OsmAndTurnMapper.toNavFrame(sample, seq = 17)

        assertEquals(
            NavFrame(
                seq = 17,
                status = NavStatus.NAVIGATING,
                maneuver = NavManeuver.LEFT,
                roundaboutExit = 0,
                distToTurnM = 240L,
                etaMin = 6,
                remDist100m = 25,
                street = "MG Road"
            ),
            frame
        )
    }

    @Test
    fun `maps roundabout codes and direction integer fallback codes`() {
        val roundabout = OsmAndNavSample(
            routeActive = true,
            directionDistanceM = 180,
            directionTurnType = 13,
            nextTurnTypeCode = "RNDB2",
            nextTurnDistanceM = 180,
            nextTurnName = "Ring Rd",
            leftTimeSec = 60,
            leftDistanceM = 950
        )
        val rFrame = OsmAndTurnMapper.toNavFrame(roundabout, seq = 1)
        assertEquals(NavManeuver.ROUNDABOUT, rFrame.maneuver)
        assertEquals(2, rFrame.roundaboutExit)
        assertEquals(1, rFrame.etaMin)
        assertEquals(10, rFrame.remDist100m)

        val leftSideRoundabout = roundabout.copy(
            isLeftSide = true,
            directionTurnType = 14,
            nextTurnTypeCode = "RNLB3"
        )
        val rlFrame = OsmAndTurnMapper.toNavFrame(leftSideRoundabout, seq = 2)
        assertEquals(NavManeuver.ROUNDABOUT, rlFrame.maneuver)
        assertEquals(3, rlFrame.roundaboutExit)

        // Fallback to ADirectionInfo.turnType integer when turnInfo bundle code is absent
        val fallbackTurnCodes = mapOf(
            1 to NavManeuver.STRAIGHT,
            2 to NavManeuver.LEFT,
            3 to NavManeuver.SLIGHT_LEFT,
            4 to NavManeuver.SHARP_LEFT,
            5 to NavManeuver.RIGHT,
            6 to NavManeuver.SLIGHT_RIGHT,
            7 to NavManeuver.SHARP_RIGHT,
            8 to NavManeuver.KEEP_LEFT,
            9 to NavManeuver.KEEP_RIGHT,
            10 to NavManeuver.UTURN_LEFT,
            11 to NavManeuver.UTURN_RIGHT,
            13 to NavManeuver.ROUNDABOUT,
            14 to NavManeuver.ROUNDABOUT
        )
        for ((code, expectedManeuver) in fallbackTurnCodes) {
            val mapped = OsmAndTurnMapper.toNavFrame(
                OsmAndNavSample(
                    routeActive = true,
                    directionDistanceM = 120,
                    directionTurnType = code,
                    nextTurnTypeCode = null
                ),
                seq = 3
            )
            assertEquals("turnType=$code", expectedManeuver, mapped.maneuver)
        }
    }

    @Test
    fun `maps off-route final approach arrived and cancelled idle transitions`() {
        val offRoute = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = 45,
                directionTurnType = 12, // TurnType.OFFR
                nextTurnTypeCode = "OFFR",
                currentTurnName = "Residency Rd",
                leftTimeSec = 180,
                leftDistanceM = 1_200
            ),
            seq = 4
        )
        assertEquals(NavStatus.REROUTING, offRoute.status)
        assertEquals(NavManeuver.NONE, offRoute.maneuver)
        assertEquals(45L, offRoute.distToTurnM)
        assertEquals("Residency Rd", offRoute.street)

        // Final leg: route active with remaining distance, no next turn left
        val finalLeg = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(
                routeActive = true,
                directionDistanceM = -1,
                directionTurnType = -1,
                nextTurnTypeCode = null,
                currentTurnName = "Test Lab Gate",
                leftTimeSec = 25,
                leftDistanceM = 80
            ),
            seq = 5
        )
        assertEquals(NavStatus.NAVIGATING, finalLeg.status)
        assertEquals(NavManeuver.ARRIVE, finalLeg.maneuver)
        assertEquals(80L, finalLeg.distToTurnM)
        assertEquals(1, finalLeg.etaMin)
        assertEquals(1, finalLeg.remDist100m) // non-zero distance rounds up to at least 0.1 km
        assertEquals("Test Lab Gate", finalLeg.street)

        // Route clears when destination was within arrival window (<= 150 m) -> ARRIVED
        val arrived = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(routeActive = false),
            seq = 6,
            wasRouteActive = true,
            prevLeftDistanceM = 40
        )
        assertEquals(NavStatus.ARRIVED, arrived.status)
        assertEquals(NavManeuver.ARRIVE, arrived.maneuver)

        // Route clears when cancelled far from destination -> IDLE
        val cancelled = OsmAndTurnMapper.toNavFrame(
            OsmAndNavSample(routeActive = false),
            seq = 7,
            wasRouteActive = true,
            prevLeftDistanceM = 1_500
        )
        assertEquals(NavStatus.IDLE, cancelled.status)
        assertEquals(NavManeuver.NONE, cancelled.maneuver)
        assertEquals("", cancelled.street)
    }
}
