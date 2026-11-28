package com.visteon.cluster.companion.ble

import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class ClusterBleManagerTest {

    private class FakeBleDevice(
        override val address: String = "1C:DB:D4:44:58:15"
    ) : ClusterBleManager.BleDeviceHandle

    private class FakeGattLink(
        override val address: String = "1C:DB:D4:44:58:15",
        private val hasNav: Boolean = true,
        private val hasTelemetry: Boolean = false,
        private val hasBattery: Boolean = false
    ) : ClusterBleManager.GattLinkHandle {
        val dispatchedOps = mutableListOf<BleGattQueue.Operation>()
        var closed = false
        var requestMtuCalls = 0
        var discoverServicesCalls = 0

        override fun dispatch(op: BleGattQueue.Operation): BleGattQueue.DispatchOutcome {
            dispatchedOps.add(op)
            return BleGattQueue.DispatchOutcome.Started
        }

        override fun requestMtu(mtu: Int): Boolean {
            requestMtuCalls += 1
            return true
        }

        override fun discoverServices(): Boolean {
            discoverServicesCalls += 1
            return true
        }

        override fun setupServices(): ClusterBleManager.DiscoveredServices =
            ClusterBleManager.DiscoveredServices(
                hasNav = hasNav,
                hasTelemetry = hasTelemetry,
                hasBattery = hasBattery
            )

        override fun prepareEnableNotifications(
            charUuid: UUID,
            label: String
        ): ClusterBleManager.NotificationPrepResult =
            ClusterBleManager.NotificationPrepResult.Ready(
                BleGattQueue.Operation.WriteDescriptor(
                    targetUuid = charUuid,
                    payload = byteArrayOf(0x01, 0x00),
                    label = label
                )
            )

        override fun close() {
            closed = true
        }
    }

    private class FakeBlePlatform : ClusterBleManager.BlePlatform {
        var bluetoothSupported = true
        var bluetoothEnabled = true
        var scanPermission = true
        var connectPermission = true
        var scanStartResult: ClusterBleManager.ScanStartResult = ClusterBleManager.ScanStartResult.Started
        var currentTimeMs = 1_000_000L

        val delayedTasks = mutableListOf<Pair<Long, Runnable>>()
        var startScanCalls = 0
        var stopScanCalls = 0
        var activeScanFoundCallback: ((ClusterBleManager.BleDeviceHandle, String?, Int) -> Unit)? = null
        var activeScanFailedCallback: ((Int) -> Unit)? = null
        var nextGattLinkFactory: (() -> FakeGattLink?) = { FakeGattLink() }
        var lastGattListener: ClusterBleManager.GattLinkListener? = null
        val createdLinks = mutableListOf<FakeGattLink>()

        override val timeoutScheduler = object : BleGattQueue.TimeoutScheduler {
            override fun schedule(delayMs: Long, task: Runnable) {
                delayedTasks.add(delayMs to task)
            }

            override fun cancel(task: Runnable) {
                delayedTasks.removeAll { it.second === task }
            }
        }

        override fun nowMs(): Long = currentTimeMs

        override fun runOnMain(block: () -> Unit) {
            block()
        }

        override fun postMain(block: () -> Unit) {
            block()
        }

        override fun postDelayed(delayMs: Long, task: Runnable) {
            delayedTasks.add(delayMs to task)
        }

        override fun removeCallbacks(task: Runnable) {
            delayedTasks.removeAll { it.second === task }
        }

        override fun isBluetoothSupported(): Boolean = bluetoothSupported

        override fun isBluetoothEnabled(): Boolean = bluetoothEnabled

        override fun hasScanPermission(): Boolean = scanPermission

        override fun hasConnectPermission(): Boolean = connectPermission

        override fun startScan(
            onFound: (ClusterBleManager.BleDeviceHandle, String?, Int) -> Unit,
            onFailed: (Int) -> Unit
        ): ClusterBleManager.ScanStartResult {
            startScanCalls += 1
            if (scanStartResult is ClusterBleManager.ScanStartResult.Started) {
                activeScanFoundCallback = onFound
                activeScanFailedCallback = onFailed
            }
            return scanStartResult
        }

        override fun stopScan() {
            stopScanCalls += 1
            activeScanFoundCallback = null
            activeScanFailedCallback = null
        }

        override fun connectGatt(
            device: ClusterBleManager.BleDeviceHandle,
            listener: ClusterBleManager.GattLinkListener
        ): ClusterBleManager.GattLinkHandle? {
            lastGattListener = listener
            val link = nextGattLinkFactory() ?: return null
            createdLinks.add(link)
            return link
        }

        fun fireNextDelayed(delayMs: Long): Boolean {
            val idx = delayedTasks.indexOfFirst { it.first == delayMs }
            if (idx < 0) return false
            val (_, task) = delayedTasks.removeAt(idx)
            task.run()
            return true
        }
    }

    private fun connectToReady(
        platform: FakeBlePlatform,
        manager: ClusterBleManager,
        linkFactory: () -> FakeGattLink = { FakeGattLink() }
    ): FakeGattLink {
        platform.nextGattLinkFactory = linkFactory
        if (manager.state.value.connectionState != ConnectionState.SCANNING) {
            manager.startScanAndConnect()
        }
        assertEquals(ConnectionState.SCANNING, manager.state.value.connectionState)

        platform.activeScanFoundCallback!!.invoke(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        val link = platform.createdLinks.last()
        val listener = platform.lastGattListener!!
        listener.onConnected(link)
        listener.onMtuChanged(link, BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS)
        listener.onServicesDiscovered(link, BleGattQueue.STATUS_SUCCESS)
        assertEquals(ConnectionState.READY, manager.state.value.connectionState)
        return link
    }

    private fun navFrame(seq: Int, street: String = "MG Road"): NavFrame = NavFrame(
        seq = seq,
        status = NavStatus.NAVIGATING,
        maneuver = NavManeuver.RIGHT,
        distToTurnM = 250L,
        etaMin = 6,
        remDist100m = 18,
        street = street
    )

    @Test
    fun `unmatched and failed write callbacks never increment txNavAckCount or update lastSentNav`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)
        val link = connectToReady(platform, manager) {
            FakeGattLink(hasNav = true, hasTelemetry = true, hasBattery = false)
        }
        val listener = platform.lastGattListener!!

        // A telemetry ReadCharacteristic is currently in flight (NOT a Nav write).
        assertEquals(1, link.dispatchedOps.size)
        assertEquals(BleGattQueue.OpKind.READ_CHAR, link.dispatchedOps[0].kind)

        // Spurious GATT_SUCCESS write callback while a read is in flight must be ignored.
        listener.onCharacteristicWrite(link, BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS)
        assertEquals(0, manager.state.value.txNavAckCount)
        assertNull(manager.state.value.lastSentNav)

        // Drain initial telemetry read and CCCD enable write.
        listener.onCharacteristicRead(link, BleConstants.TELEMETRY_CHAR_UUID, ByteArray(8), BleGattQueue.STATUS_SUCCESS)
        listener.onDescriptorWrite(link, BleConstants.TELEMETRY_CHAR_UUID, BleGattQueue.STATUS_SUCCESS)

        // Spurious GATT_SUCCESS write callback when queue is idle must be ignored.
        listener.onCharacteristicWrite(link, BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS)
        assertEquals(0, manager.state.value.txNavAckCount)
        assertNull(manager.state.value.lastSentNav)

        // Failed matched write (status=133) must NOT increment ack count or update lastSentNav.
        val frame1 = navFrame(seq = 1, street = "Fail St")
        assertTrue(manager.sendNavFrame(frame1))
        listener.onCharacteristicWrite(link, BleConstants.NAV_FRAME_CHAR_UUID, 133)
        assertEquals(0, manager.state.value.txNavAckCount)
        assertNull(manager.state.value.lastSentNav)

        // Confirmed matched write updates both lastSentNav and txNavAckCount.
        val frame2 = navFrame(seq = 2, street = "Ack St")
        assertTrue(manager.sendNavFrame(frame2))
        listener.onCharacteristicWrite(link, BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS)
        assertEquals(1, manager.state.value.txNavAckCount)
        assertEquals(frame2, manager.state.value.lastSentNav)
    }

    @Test
    fun `frame A timeout with frame B pending triggers Option A recovery and late A callback never acks B`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)
        val link1 = connectToReady(platform, manager)
        val listener = platform.lastGattListener!!

        val frameA = navFrame(seq = 1, street = "First Ave")
        val frameB = navFrame(seq = 2, street = "Second Ave")
        assertTrue(manager.sendNavFrame(frameA))
        assertTrue(manager.sendNavFrame(frameB))

        // Only frame A was dispatched on link1; frame B is pending.
        assertEquals(1, link1.dispatchedOps.size)
        assertEquals(
            frameA,
            (link1.dispatchedOps[0] as BleGattQueue.Operation.WriteCharacteristic).tag
        )

        // Fire the 4000 ms GATT timeout for frame A.
        assertTrue(platform.fireNextDelayed(BleConstants.GATT_OP_TIMEOUT_MS))

        // Option A recovery checks:
        // 1. Frame B was never dispatched on wedged link1.
        assertEquals(1, link1.dispatchedOps.size)
        // 2. Wedged link1 was closed.
        assertTrue(link1.closed)
        // 3. Recovery was logged.
        assertTrue(manager.state.value.logs.any { it.contains("Recovering from GATT timeout") })
        // 4. Clean auto-reconnect scan started immediately without leaving link in DISCONNECTED.
        assertEquals(ConnectionState.SCANNING, manager.state.value.connectionState)
        assertEquals(2, platform.startScanCalls)
        assertEquals(0, manager.state.value.txNavAckCount)
        assertNull(manager.state.value.lastSentNav)

        // Late success callback arriving for wedged link1 must be ignored completely.
        listener.onCharacteristicWrite(link1, BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS)
        assertEquals(0, manager.state.value.txNavAckCount)
        assertNull(manager.state.value.lastSentNav)

        // Reconnect succeeds onto link2, sends frame B fresh, and late link1 callback still cannot ack B.
        val link2 = connectToReady(platform, manager)
        assertTrue(manager.sendNavFrame(frameB))
        assertEquals(1, link2.dispatchedOps.size)

        listener.onCharacteristicWrite(link1, BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS)
        assertEquals(0, manager.state.value.txNavAckCount)
        assertNull(manager.state.value.lastSentNav)

        // Genuine callback on link2 acknowledges frame B.
        listener.onCharacteristicWrite(link2, BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS)
        assertEquals(1, manager.state.value.txNavAckCount)
        assertEquals(frameB, manager.state.value.lastSentNav)
    }

    @Test
    fun `timeout recovery falls back to DISCONNECTED if Bluetooth or scan fails and guards against tight loops`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)

        // Part 1: Bluetooth disabled before timeout -> recovery closes link and falls back to DISCONNECTED.
        val link1 = connectToReady(platform, manager)
        assertTrue(manager.sendNavFrame(navFrame(seq = 1)))
        platform.bluetoothEnabled = false

        assertTrue(platform.fireNextDelayed(BleConstants.GATT_OP_TIMEOUT_MS))
        assertTrue(link1.closed)
        assertEquals(ConnectionState.DISCONNECTED, manager.state.value.connectionState)
        assertEquals("Turn on Bluetooth to connect", manager.state.value.statusMessage)
        assertTrue(manager.state.value.logs.any { it.contains("Recovering from GATT timeout") })

        // Part 2: Re-enable Bluetooth and verify tight reconnect loop guard after consecutive timeouts.
        platform.bluetoothEnabled = true
        manager.startScanAndConnect()

        for (attempt in 1..ClusterBleManager.MAX_CONSECUTIVE_TIMEOUT_RECOVERIES) {
            val link = connectToReady(platform, manager)
            assertTrue(manager.sendNavFrame(navFrame(seq = attempt)))
            assertTrue(platform.fireNextDelayed(BleConstants.GATT_OP_TIMEOUT_MS))
            assertTrue(link.closed)
            assertEquals(ConnectionState.SCANNING, manager.state.value.connectionState)
        }

        // Next consecutive timeout exceeds MAX_CONSECUTIVE_TIMEOUT_RECOVERIES and stops looping.
        val finalLink = connectToReady(platform, manager)
        assertTrue(manager.sendNavFrame(navFrame(seq = 99)))
        assertTrue(platform.fireNextDelayed(BleConstants.GATT_OP_TIMEOUT_MS))
        assertTrue(finalLink.closed)
        assertEquals(ConnectionState.DISCONNECTED, manager.state.value.connectionState)
        assertFalse(manager.sendNavFrame(navFrame(seq = 100)))
    }
}
