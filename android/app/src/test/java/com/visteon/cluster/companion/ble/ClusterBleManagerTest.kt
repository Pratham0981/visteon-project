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
        var deferRunOnMain = false
        val deferredMainTasks = ArrayDeque<Runnable>()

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
            if (deferRunOnMain) {
                deferredMainTasks.addLast(Runnable { block() })
            } else {
                block()
            }
        }

        fun drainMainTasks() {
            while (deferredMainTasks.isNotEmpty()) {
                deferredMainTasks.removeFirst().run()
            }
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

    @Test
    fun `connect watchdog closes wedged CONNECTING link and recovers to scan`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)

        manager.startScanAndConnect()
        platform.activeScanFoundCallback!!.invoke(FakeBleDevice(), BleConstants.DEVICE_NAME, -60)
        val wedgedLink = platform.createdLinks.last()
        assertEquals(ConnectionState.CONNECTING, manager.state.value.connectionState)

        assertTrue(platform.fireNextDelayed(BleConstants.CONNECT_TIMEOUT_MS))
        assertTrue(wedgedLink.closed)
        assertEquals(ConnectionState.SCANNING, manager.state.value.connectionState)
        assertEquals(2, platform.startScanCalls)
        assertTrue(manager.state.value.logs.any { it.contains("GATT connect timeout") })
    }

    @Test
    fun `mtu watchdog falls back to service discovery with default MTU 23 and reaches READY`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)

        manager.startScanAndConnect()
        platform.activeScanFoundCallback!!.invoke(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        val link = platform.createdLinks.last()
        val listener = platform.lastGattListener!!

        listener.onConnected(link)
        assertEquals(ConnectionState.DISCOVERING, manager.state.value.connectionState)
        assertEquals(1, link.requestMtuCalls)
        assertEquals(0, link.discoverServicesCalls)

        // Fire MTU watchdog before onMtuChanged arrives.
        assertTrue(platform.fireNextDelayed(BleConstants.MTU_TIMEOUT_MS))
        assertEquals(1, link.discoverServicesCalls)
        assertEquals(23, manager.state.value.negotiatedMtu)
        assertTrue(manager.state.value.logs.any { it.contains("MTU request timed out") })

        // Service discovery completes normally; late onMtuChanged must not re-run discoverServices.
        listener.onServicesDiscovered(link, BleGattQueue.STATUS_SUCCESS)
        assertEquals(ConnectionState.READY, manager.state.value.connectionState)
        listener.onMtuChanged(link, BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS)
        assertEquals(1, link.discoverServicesCalls)
    }

    @Test
    fun `service discovery watchdog closes wedged DISCOVERING link and pauses after max retries`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)

        manager.startScanAndConnect()
        for (attempt in 1..ClusterBleManager.MAX_CONSECUTIVE_TIMEOUT_RECOVERIES) {
            platform.activeScanFoundCallback!!.invoke(FakeBleDevice(), BleConstants.DEVICE_NAME, -52)
            val link = platform.createdLinks.last()
            val listener = platform.lastGattListener!!
            listener.onConnected(link)
            listener.onMtuChanged(link, BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS)
            assertEquals(ConnectionState.DISCOVERING, manager.state.value.connectionState)

            assertTrue(platform.fireNextDelayed(BleConstants.DISCOVER_TIMEOUT_MS))
            assertTrue(link.closed)
            assertEquals(ConnectionState.SCANNING, manager.state.value.connectionState)
        }

        // Next discovery timeout exceeds MAX_CONSECUTIVE_TIMEOUT_RECOVERIES and stops looping.
        platform.activeScanFoundCallback!!.invoke(FakeBleDevice(), BleConstants.DEVICE_NAME, -52)
        val finalLink = platform.createdLinks.last()
        val finalListener = platform.lastGattListener!!
        finalListener.onConnected(finalLink)
        finalListener.onMtuChanged(finalLink, BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS)
        assertTrue(platform.fireNextDelayed(BleConstants.DISCOVER_TIMEOUT_MS))
        assertTrue(finalLink.closed)
        assertEquals(ConnectionState.DISCONNECTED, manager.state.value.connectionState)
        assertTrue(manager.state.value.logs.any { it.contains("GATT timeout recovery paused") })
        assertTrue(manager.state.value.logs.none { it.contains("attempt 4/3") })
    }

    @Test
    fun `late onScanFailed during CONNECTING READY or after disconnect is ignored`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)

        manager.startScanAndConnect()
        val staleOnFailed = platform.activeScanFailedCallback!!
        platform.activeScanFoundCallback!!.invoke(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        val link = platform.createdLinks.last()
        assertEquals(ConnectionState.CONNECTING, manager.state.value.connectionState)

        // Late onScanFailed arriving during CONNECTING must be ignored.
        staleOnFailed(2)
        assertEquals(ConnectionState.CONNECTING, manager.state.value.connectionState)
        assertFalse(link.closed)

        // Advance to READY and fire late onScanFailed again.
        val listener = platform.lastGattListener!!
        listener.onConnected(link)
        listener.onMtuChanged(link, BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS)
        listener.onServicesDiscovered(link, BleGattQueue.STATUS_SUCCESS)
        assertEquals(ConnectionState.READY, manager.state.value.connectionState)

        staleOnFailed(2)
        assertEquals(ConnectionState.READY, manager.state.value.connectionState)
        assertFalse(link.closed)

        // User disconnect followed by late onScanFailed keeps user disconnect reason.
        manager.disconnect()
        staleOnFailed(2)
        assertEquals(ConnectionState.DISCONNECTED, manager.state.value.connectionState)
        assertEquals("Disconnected by user", manager.state.value.statusMessage)
    }

    @Test
    fun `bluetooth off mid-scan and connectGatt SecurityException recover cleanly`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)

        // Disable BT while scan is active and invoke startScanAndConnect() -> clears isScanning.
        manager.startScanAndConnect()
        assertEquals(ConnectionState.SCANNING, manager.state.value.connectionState)
        platform.bluetoothEnabled = false
        manager.startScanAndConnect()
        assertEquals(ConnectionState.DISCONNECTED, manager.state.value.connectionState)
        assertEquals(1, platform.stopScanCalls)

        // Re-enable BT -> startScanAndConnect() resumes scanning cleanly.
        platform.bluetoothEnabled = true
        manager.startScanAndConnect()
        assertEquals(ConnectionState.SCANNING, manager.state.value.connectionState)
        assertEquals(2, platform.startScanCalls)

        // connectGatt throwing SecurityException transitions cleanly to DISCONNECTED.
        platform.nextGattLinkFactory = { throw SecurityException("BLUETOOTH_CONNECT revoked") }
        platform.activeScanFoundCallback!!.invoke(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        assertEquals(ConnectionState.DISCONNECTED, manager.state.value.connectionState)
        assertEquals("Bluetooth connect permission error", manager.state.value.statusMessage)
    }

    @Test
    fun `sendNavFrame encodes on main thread against current negotiatedMtu after fallback`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)

        // Connect with MTU 256.
        val link1 = connectToReady(platform, manager)
        assertEquals(256, manager.state.value.negotiatedMtu)

        // Defer runOnMain to simulate caller thread calling sendNavFrame just before MTU 23 fallback.
        platform.deferRunOnMain = true
        val longStreet = "Very Long Street Name Exceeding Twenty Byte ATT Payload Limit"
        assertTrue(manager.sendNavFrame(navFrame(seq = 5, street = longStreet)))

        // Disconnect and reconnect on link2 using MTU fallback (23 bytes -> 20 B ATT payload).
        val listener = platform.lastGattListener!!
        listener.onDisconnected(link1, BleGattQueue.STATUS_SUCCESS)
        platform.deferRunOnMain = false
        manager.startScanAndConnect()
        platform.activeScanFoundCallback!!.invoke(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        val link2 = platform.createdLinks.last()
        val listener2 = platform.lastGattListener!!
        listener2.onConnected(link2)
        platform.fireNextDelayed(BleConstants.MTU_TIMEOUT_MS)
        listener2.onServicesDiscovered(link2, BleGattQueue.STATUS_SUCCESS)
        assertEquals(23, manager.state.value.negotiatedMtu)

        // Drain the deferred sendNavFrame runnable now that link2 has MTU 23.
        platform.drainMainTasks()
        assertEquals(1, link2.dispatchedOps.size)
        val sentOp = link2.dispatchedOps.single() as BleGattQueue.Operation.WriteCharacteristic
        assertTrue(sentOp.payload.size <= 20)
    }

    @Test
    fun `duplicate connect or discover ignored and CCCD write retries boundedly`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)

        manager.startScanAndConnect()
        platform.activeScanFoundCallback!!.invoke(FakeBleDevice(), BleConstants.DEVICE_NAME, -50)
        val link = platform.createdLinks.last()
        val listener = platform.lastGattListener!!

        // First onConnected moves CONNECTING -> DISCOVERING; duplicate onConnected is ignored.
        listener.onConnected(link)
        assertEquals(1, link.requestMtuCalls)
        listener.onConnected(link)
        assertEquals(1, link.requestMtuCalls)

        listener.onMtuChanged(link, BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS)

        // Fake link with Telemetry enabled.
        val platform2 = FakeBlePlatform()
        val manager2 = ClusterBleManager(platform2)
        val telLink = connectToReady(platform2, manager2) {
            FakeGattLink(hasNav = true, hasTelemetry = true, hasBattery = false)
        }
        val telListener = platform2.lastGattListener!!

        // Duplicate onServicesDiscovered after READY must be ignored (no extra read/CCCD ops).
        telListener.onServicesDiscovered(telLink, BleGattQueue.STATUS_SUCCESS)
        telListener.onCharacteristicRead(telLink, BleConstants.TELEMETRY_CHAR_UUID, ByteArray(8), BleGattQueue.STATUS_SUCCESS)
        assertEquals(2, telLink.dispatchedOps.size) // 1 read + 1 initial CCCD write

        // CCCD write fails twice, then succeeds on attempt 3/3.
        telListener.onDescriptorWrite(telLink, BleConstants.TELEMETRY_CHAR_UUID, 133)
        assertEquals(3, telLink.dispatchedOps.size)
        telListener.onDescriptorWrite(telLink, BleConstants.TELEMETRY_CHAR_UUID, 133)
        assertEquals(4, telLink.dispatchedOps.size)
        telListener.onDescriptorWrite(telLink, BleConstants.TELEMETRY_CHAR_UUID, BleGattQueue.STATUS_SUCCESS)
        assertTrue(manager2.state.value.logs.any { it.contains("Notifications enabled") })

        // Test exhaustion with Battery CCCD failing all 3 attempts -> degraded status surfaced.
        val platform3 = FakeBlePlatform()
        val manager3 = ClusterBleManager(platform3)
        val battLink = connectToReady(platform3, manager3) {
            FakeGattLink(hasNav = true, hasTelemetry = false, hasBattery = true)
        }
        val battListener = platform3.lastGattListener!!
        // Invalid 0x2A19 read length logs warning instead of silently dropping.
        battListener.onCharacteristicRead(battLink, BleConstants.BATTERY_LEVEL_CHAR_UUID, byteArrayOf(50, 1), BleGattQueue.STATUS_SUCCESS)
        assertTrue(manager3.state.value.logs.any { it.contains("0x2A19 invalid length") })

        repeat(ClusterBleManager.MAX_CCCD_WRITE_ATTEMPTS) {
            battListener.onDescriptorWrite(battLink, BleConstants.BATTERY_LEVEL_CHAR_UUID, 133)
        }
        assertTrue(manager3.state.value.statusMessage.contains("notifications degraded"))
        assertTrue(manager3.state.value.logs.any { it.contains("notifications degraded") })
    }

    @Test
    fun `disconnect followed immediately by startScanAndConnect runs in FIFO order and shutdown closes synchronously`() {
        val platform = FakeBlePlatform()
        val manager = ClusterBleManager(platform)
        val link1 = connectToReady(platform, manager)

        manager.disconnect()
        manager.startScanAndConnect()

        assertTrue(link1.closed)
        assertEquals(ConnectionState.SCANNING, manager.state.value.connectionState)

        val link2 = connectToReady(platform, manager)
        manager.shutdown()
        assertTrue(link2.closed)
        assertEquals(ConnectionState.DISCONNECTED, manager.state.value.connectionState)
    }
}
