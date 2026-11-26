package com.visteon.cluster.companion.nav

import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import com.visteon.cluster.companion.sim.DemoRouteSimulator

enum class NavSourceMode(val label: String) {
    DEMO("DEMO"),
    OSMAND("OSMAND")
}

enum class OsmAndLinkStatus(val label: String) {
    DISCONNECTED("DISCONNECTED"),
    NOT_INSTALLED("NOT INSTALLED"),
    BINDING("BINDING"),
    PERMISSION_REQUIRED("NEED PERMISSION"),
    CONNECTED_IDLE("OSMAND IDLE"),
    NAVIGATING("OSMAND LIVE")
}

data class NavUiSnapshot(
    val sourceMode: NavSourceMode,
    val isSimRunning: Boolean,
    val legIndex: Int,
    val totalLegs: Int,
    val osmAndStatus: OsmAndLinkStatus,
    val osmAndPackage: String?,
    val statusMessage: String,
    val frame: NavFrame
)

/**
 * Coordinates exclusive navigation output between [DemoRouteSimulator] and OsmAnd AIDL,
 * keeping BLE sequence numbers monotonic across source switches and deduplicating identical frames.
 */
class NavSourceCoordinator(
    private val simulator: DemoRouteSimulator = DemoRouteSimulator()
) {
    private var seq = 0
    private var sourceMode = NavSourceMode.DEMO
    private var activeFrame = idleFrame(seq = 0)

    private var osmAndStatus = OsmAndLinkStatus.DISCONNECTED
    private var osmAndPackage: String? = null
    private var osmAndMessage = "OsmAnd not connected."
    private var wasOsmAndRouteActive = false
    private var prevOsmAndLeftDistM = 0
    private var latestOsmAndFrame = idleFrame(seq = 0)

    fun snapshot(): NavUiSnapshot {
        val simSnap = simulator.snapshot()
        val statusMsg = when (sourceMode) {
            NavSourceMode.DEMO -> if (simSnap.isRunning) {
                "Demo running • leg ${simSnap.legIndex + 1}/${simSnap.totalLegs}"
            } else {
                "Demo ready • leg ${simSnap.legIndex + 1}/${simSnap.totalLegs}"
            }
            NavSourceMode.OSMAND -> osmAndMessage
        }
        return NavUiSnapshot(
            sourceMode = sourceMode,
            isSimRunning = simSnap.isRunning,
            legIndex = simSnap.legIndex,
            totalLegs = simSnap.totalLegs,
            osmAndStatus = osmAndStatus,
            osmAndPackage = osmAndPackage,
            statusMessage = statusMsg,
            frame = activeFrame
        )
    }

    fun selectSource(mode: NavSourceMode): NavFrame? {
        if (mode == sourceMode) {
            return null
        }
        if (mode == NavSourceMode.OSMAND) {
            simulator.pause()
            sourceMode = NavSourceMode.OSMAND
            val target = if (osmAndStatus == OsmAndLinkStatus.NAVIGATING) {
                latestOsmAndFrame
            } else {
                idleFrame(seq = 0)
            }
            return emitIfChanged(target)
        }

        sourceMode = NavSourceMode.DEMO
        return emitIfChanged(simulator.snapshot().frame)
    }

    fun startOrResumeDemo(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        val snap = simulator.startOrResume()
        return emit(snap.frame)
    }

    fun pauseDemo(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        simulator.pause()
        return null
    }

    fun nextDemoStep(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        val snap = simulator.nextStep()
        return emit(snap.frame)
    }

    fun resetDemoToIdle(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        val snap = simulator.resetToIdle()
        return emit(snap.frame)
    }

    fun tickDemo(): NavFrame? {
        if (sourceMode != NavSourceMode.DEMO) return null
        val snap = simulator.tick() ?: return null
        return emit(snap.frame)
    }

    fun onOsmAndStateChanged(
        status: OsmAndLinkStatus,
        packageName: String?,
        statusMessage: String
    ): NavFrame? {
        osmAndStatus = status
        osmAndPackage = packageName
        osmAndMessage = statusMessage
        if (status != OsmAndLinkStatus.CONNECTED_IDLE && status != OsmAndLinkStatus.NAVIGATING) {
            wasOsmAndRouteActive = false
            prevOsmAndLeftDistM = 0
            latestOsmAndFrame = idleFrame(seq = 0)
            if (sourceMode == NavSourceMode.OSMAND) {
                return emitIfChanged(latestOsmAndFrame)
            }
        }
        return null
    }

    fun resetOsmAndToIdle(): NavFrame? {
        if (sourceMode != NavSourceMode.OSMAND) return null
        wasOsmAndRouteActive = false
        prevOsmAndLeftDistM = 0
        latestOsmAndFrame = idleFrame(seq = 0)
        if (osmAndStatus == OsmAndLinkStatus.NAVIGATING) {
            osmAndStatus = OsmAndLinkStatus.CONNECTED_IDLE
        }
        return emitIfChanged(latestOsmAndFrame)
    }

    fun onOsmAndSample(sample: OsmAndNavSample): NavFrame? {
        val mapped = if (!sample.routeActive &&
            !wasOsmAndRouteActive &&
            latestOsmAndFrame.status == NavStatus.ARRIVED
        ) {
            // Keep ARRIVED displayed across subsequent idle polls until a new route starts or reset is pressed.
            latestOsmAndFrame
        } else {
            OsmAndTurnMapper.toNavFrame(
                sample = sample,
                seq = seq,
                wasRouteActive = wasOsmAndRouteActive,
                prevLeftDistanceM = prevOsmAndLeftDistM
            )
        }
        wasOsmAndRouteActive = sample.routeActive
        prevOsmAndLeftDistM = if (sample.routeActive) sample.leftDistanceM else 0
        latestOsmAndFrame = mapped
        osmAndStatus = if (sample.routeActive) {
            OsmAndLinkStatus.NAVIGATING
        } else {
            OsmAndLinkStatus.CONNECTED_IDLE
        }
        osmAndMessage = when (mapped.status) {
            NavStatus.NAVIGATING -> "Live route active (${osmAndPackage ?: "OsmAnd"})"
            NavStatus.REROUTING -> "Rerouting (${osmAndPackage ?: "OsmAnd"})"
            NavStatus.ARRIVED -> "Arrived at destination"
            NavStatus.IDLE -> "Connected to ${osmAndPackage ?: "OsmAnd"} • Start a route in OsmAnd"
        }

        if (sourceMode != NavSourceMode.OSMAND) {
            return null
        }
        return emitIfChanged(mapped)
    }

    private fun emitIfChanged(candidate: NavFrame): NavFrame? {
        return if (sameNavContent(activeFrame, candidate)) null else emit(candidate)
    }

    private fun emit(frame: NavFrame): NavFrame {
        seq = (seq + 1) and 0xFF
        val stamped = frame.copy(seq = seq)
        activeFrame = stamped
        return stamped
    }

    companion object {
        private fun idleFrame(seq: Int) = NavFrame(
            seq = seq,
            status = NavStatus.IDLE,
            maneuver = NavManeuver.NONE
        )

        private fun sameNavContent(a: NavFrame, b: NavFrame): Boolean {
            return a.status == b.status &&
                a.maneuver == b.maneuver &&
                a.roundaboutExit == b.roundaboutExit &&
                a.distToTurnM == b.distToTurnM &&
                a.etaMin == b.etaMin &&
                a.remDist100m == b.remDist100m &&
                a.street == b.street
        }
    }
}
