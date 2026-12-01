package com.visteon.cluster.companion.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.visteon.cluster.companion.protocol.ClusterTelemetry
import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavProtocol
import com.visteon.cluster.companion.protocol.TelemetryProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class ConnectionState(val label: String) {
    DISCONNECTED("Disconnected"),
    SCANNING("Scanning..."),
    CONNECTING("Connecting..."),
    DISCOVERING("Discovering GATT..."),
    READY("Connected")
}

data class ClusterBleUiState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val deviceName: String? = null,
    val deviceAddress: String? = null,
    val rssiDbm: Int? = null,
    val negotiatedMtu: Int = 23,
    val statusMessage: String = "Tap Scan & Connect to find Cluster-BLE",
    val telemetry: ClusterTelemetry? = null,
    val batteryServicePct: Int? = null,
    val lastTelemetryAtMs: Long? = null,
    val lastSentNav: NavFrame? = null,
    val txNavAckCount: Int = 0,
    val rxTelemetryCount: Int = 0,
    val logs: List<String> = emptyList()
)

class ClusterBleManager internal constructor(
    private val platform: BlePlatform
) {
    constructor(context: Context) : this(AndroidBlePlatform(context.applicationContext))

    internal data class DiscoveredServices(
        val hasNav: Boolean,
        val hasTelemetry: Boolean,
        val hasBattery: Boolean
    )

    internal sealed class ScanStartResult {
        data object Started : ScanStartResult()
        data object ScannerUnavailable : ScanStartResult()
        data class SecurityError(val message: String?) : ScanStartResult()
    }

    internal interface BleDeviceHandle {
        val address: String
    }

    internal sealed class NotificationPrepResult {
        data class Ready(val op: BleGattQueue.Operation.WriteDescriptor) : NotificationPrepResult()
        data class Failed(val reason: String) : NotificationPrepResult()
    }

    internal interface GattLinkHandle : BleGattQueue.GattSession {
        val address: String
        fun requestMtu(mtu: Int): Boolean
        fun discoverServices(): Boolean
        fun setupServices(): DiscoveredServices
        fun prepareEnableNotifications(charUuid: UUID, label: String): NotificationPrepResult
        fun close()
    }

    internal interface GattLinkListener {
        fun onConnected(link: GattLinkHandle)
        fun onDisconnected(link: GattLinkHandle, status: Int)
        fun onMtuChanged(link: GattLinkHandle, mtu: Int, status: Int)
        fun onServicesDiscovered(link: GattLinkHandle, status: Int)
        fun onCharacteristicRead(link: GattLinkHandle, uuid: UUID, value: ByteArray, status: Int)
        fun onCharacteristicChanged(link: GattLinkHandle, uuid: UUID, value: ByteArray)
        fun onCharacteristicWrite(link: GattLinkHandle, uuid: UUID, status: Int)
        fun onDescriptorWrite(link: GattLinkHandle, charUuid: UUID, status: Int)
    }

    internal interface BlePlatform {
        val timeoutScheduler: BleGattQueue.TimeoutScheduler
        fun nowMs(): Long
        fun runOnMain(block: () -> Unit)
        fun postMain(block: () -> Unit)
        fun postDelayed(delayMs: Long, task: Runnable)
        fun removeCallbacks(task: Runnable)
        fun isBluetoothSupported(): Boolean
        fun isBluetoothEnabled(): Boolean
        fun hasScanPermission(): Boolean
        fun hasConnectPermission(): Boolean
        fun startScan(
            onFound: (BleDeviceHandle, String?, Int) -> Unit,
            onFailed: (Int) -> Unit
        ): ScanStartResult
        fun stopScan()
        fun connectGatt(device: BleDeviceHandle, listener: GattLinkListener): GattLinkHandle?
    }

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _state = MutableStateFlow(ClusterBleUiState())
    val state: StateFlow<ClusterBleUiState> = _state.asStateFlow()

    private val gattQueue = BleGattQueue(
        scheduler = platform.timeoutScheduler,
        onWriteOutcome = { outcome -> handleWriteOutcome(outcome) },
        onDescriptorOutcome = { outcome -> handleDescriptorOutcome(outcome) },
        onTimeoutRecovery = { op, sessionId -> handleGattTimeout(op, sessionId) },
        onLog = { msg -> appendLog(msg) }
    )

    private var isScanning = false
    private var discoveryStarted = false
    @Volatile
    private var activeLink: GattLinkHandle? = null
    private var activeSessionId: Long = 0L
    @Volatile
    private var hasNavChar = false
    private var hasTelemetryChar = false
    private var hasBatteryChar = false
    private var consecutiveTimeoutRecoveries = 0

    private val scanTimeoutRunnable = Runnable {
        if (isScanning) {
            stopScanInternal()
            _state.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    statusMessage = "Cluster-BLE not found (12s scan timeout)"
                )
            }
            appendLog("Scan timed out without finding ${BleConstants.DEVICE_NAME}")
        }
    }

    private val connectTimeoutRunnable = Runnable {
        val link = activeLink
        if (link != null && _state.value.connectionState == ConnectionState.CONNECTING) {
            recoverFromTimeout("GATT connect timeout")
        }
    }

    private val mtuTimeoutRunnable = Runnable {
        val link = activeLink
        if (link != null && _state.value.connectionState == ConnectionState.DISCOVERING && !discoveryStarted) {
            appendLog("MTU request timed out; discovering services with MTU ${_state.value.negotiatedMtu}")
            safeDiscoverServices(link)
        }
    }

    private val discoverTimeoutRunnable = Runnable {
        val link = activeLink
        if (link != null && _state.value.connectionState == ConnectionState.DISCOVERING) {
            recoverFromTimeout("GATT service discovery timeout")
        }
    }

    private val gattLinkListener = object : GattLinkListener {
        override fun onConnected(link: GattLinkHandle) {
            if (link !== activeLink) {
                link.close()
                return
            }
            if (_state.value.connectionState != ConnectionState.CONNECTING) {
                return
            }
            platform.removeCallbacks(connectTimeoutRunnable)
            _state.update {
                it.copy(
                    connectionState = ConnectionState.DISCOVERING,
                    statusMessage = "Connected; negotiating MTU..."
                )
            }
            appendLog("GATT connected; requesting MTU ${BleConstants.PREFERRED_MTU}")
            val mtuRequested = try {
                platform.hasConnectPermission() && link.requestMtu(BleConstants.PREFERRED_MTU)
            } catch (_: SecurityException) {
                false
            }
            if (mtuRequested) {
                platform.postDelayed(BleConstants.MTU_TIMEOUT_MS, mtuTimeoutRunnable)
            } else {
                appendLog("requestMtu unavailable; discovering services directly")
                safeDiscoverServices(link)
            }
        }

        override fun onDisconnected(link: GattLinkHandle, status: Int) {
            if (link !== activeLink) {
                link.close()
                return
            }
            val reason = if (status == BleGattQueue.STATUS_SUCCESS) {
                "Disconnected from Cluster-BLE"
            } else {
                "Disconnected (GATT status=$status)"
            }
            appendLog(reason)
            closeActiveGatt(reason)
        }

        override fun onMtuChanged(link: GattLinkHandle, mtu: Int, status: Int) {
            if (link !== activeLink) return
            platform.removeCallbacks(mtuTimeoutRunnable)
            if (status == BleGattQueue.STATUS_SUCCESS) {
                _state.update { it.copy(negotiatedMtu = mtu) }
                appendLog("MTU updated: $mtu bytes (max ATT payload ${mtu - 3} B)")
            } else {
                appendLog("MTU request failed (status=$status), keeping ${_state.value.negotiatedMtu}")
            }
            if (!discoveryStarted) {
                safeDiscoverServices(link)
            }
        }

        override fun onServicesDiscovered(link: GattLinkHandle, status: Int) {
            if (link !== activeLink) return
            if (_state.value.connectionState != ConnectionState.DISCOVERING) return
            platform.removeCallbacks(discoverTimeoutRunnable)
            if (status != BleGattQueue.STATUS_SUCCESS) {
                val reason = "Service discovery failed (status=$status)"
                appendLog(reason)
                closeActiveGatt(reason)
                return
            }

            val discovered = link.setupServices()
            hasNavChar = discovered.hasNav
            hasTelemetryChar = discovered.hasTelemetry
            hasBatteryChar = discovered.hasBattery

            if (!hasNavChar) {
                val reason = "Missing Nav Frame characteristic on ${link.address}"
                appendLog(reason)
                closeActiveGatt(reason)
                return
            }

            val mtu = _state.value.negotiatedMtu
            _state.update {
                it.copy(
                    connectionState = ConnectionState.READY,
                    statusMessage = "Ready (MTU $mtu)"
                )
            }
            appendLog("GATT ready: Nav=$hasNavChar, Tel=$hasTelemetryChar, BAS=$hasBatteryChar")

            if (hasTelemetryChar) {
                gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(BleConstants.TELEMETRY_CHAR_UUID))
                enqueueEnableNotifications(link, BleConstants.TELEMETRY_CHAR_UUID, "Cluster Telemetry CCCD")
            }
            if (hasBatteryChar) {
                gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(BleConstants.BATTERY_LEVEL_CHAR_UUID))
                enqueueEnableNotifications(link, BleConstants.BATTERY_LEVEL_CHAR_UUID, "Battery 0x2A19 CCCD")
            }
        }

        override fun onCharacteristicRead(
            link: GattLinkHandle,
            uuid: UUID,
            value: ByteArray,
            status: Int
        ) {
            if (link !== activeLink) return
            val completed = gattQueue.onOperationCompleted(
                sessionId = activeSessionId,
                kind = BleGattQueue.OpKind.READ_CHAR,
                uuid = uuid,
                status = status
            ) ?: return
            if (completed !is BleGattQueue.Operation.ReadCharacteristic) return

            consecutiveTimeoutRecoveries = 0
            if (status == BleGattQueue.STATUS_SUCCESS) {
                handleIncomingValue(uuid, value, isNotification = false)
            } else {
                appendLog("Read failed for ${uuid.toString().take(8)}: status=$status")
            }
        }

        override fun onCharacteristicChanged(
            link: GattLinkHandle,
            uuid: UUID,
            value: ByteArray
        ) {
            if (link !== activeLink) return
            handleIncomingValue(uuid, value, isNotification = true)
        }

        override fun onCharacteristicWrite(
            link: GattLinkHandle,
            uuid: UUID,
            status: Int
        ) {
            if (link !== activeLink) return
            gattQueue.onCharacteristicWrite(activeSessionId, uuid, status)
        }

        override fun onDescriptorWrite(
            link: GattLinkHandle,
            charUuid: UUID,
            status: Int
        ) {
            if (link !== activeLink) return
            gattQueue.onOperationCompleted(
                sessionId = activeSessionId,
                kind = BleGattQueue.OpKind.WRITE_DESC,
                uuid = charUuid,
                status = status
            )
        }
    }

    fun isBluetoothEnabled(): Boolean = platform.isBluetoothEnabled()

    fun startScanAndConnect() {
        platform.runOnMain {
            consecutiveTimeoutRecoveries = 0
            startScanInternal()
        }
    }

    fun disconnect() {
        platform.runOnMain {
            consecutiveTimeoutRecoveries = 0
            stopScanInternal()
            closeActiveGatt("Disconnected by user")
        }
    }

    fun requestTelemetryRefresh() {
        platform.postMain {
            if (_state.value.connectionState != ConnectionState.READY) {
                return@postMain
            }
            if (hasTelemetryChar) {
                gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(BleConstants.TELEMETRY_CHAR_UUID))
            }
            if (hasBatteryChar) {
                gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(BleConstants.BATTERY_LEVEL_CHAR_UUID))
            }
        }
    }

    fun sendNavFrame(frame: NavFrame): Boolean {
        if (
            _state.value.connectionState != ConnectionState.READY ||
            activeLink == null ||
            !hasNavChar ||
            gattQueue.isSessionWedged()
        ) {
            return false
        }

        var result = true
        platform.runOnMain {
            if (
                _state.value.connectionState != ConnectionState.READY ||
                activeLink == null ||
                !hasNavChar ||
                gattQueue.isSessionWedged()
            ) {
                result = false
                return@runOnMain
            }
            val maxAttPayload = (_state.value.negotiatedMtu - 3).coerceAtLeast(NavProtocol.HEADER_SIZE)
            val payload = NavProtocol.encode(frame, maxAttPayload)
            result = gattQueue.enqueue(
                BleGattQueue.Operation.WriteCharacteristic(
                    targetUuid = BleConstants.NAV_FRAME_CHAR_UUID,
                    payload = payload,
                    writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                    coalesceKey = "NAV_FRAME",
                    label = "nav(seq=${frame.seq})",
                    tag = frame
                )
            )
        }
        return result
    }

    fun shutdown() {
        platform.runOnMain {
            consecutiveTimeoutRecoveries = 0
            stopScanInternal()
            closeActiveGatt("Service stopped")
        }
    }

    private fun startScanInternal() {
        if (!platform.isBluetoothSupported()) {
            closeActiveGatt("Bluetooth LE not supported on this device")
            appendLog("BluetoothAdapter unavailable")
            return
        }
        if (!platform.isBluetoothEnabled()) {
            closeActiveGatt("Turn on Bluetooth to connect")
            appendLog("Bluetooth adapter is disabled")
            return
        }
        if (!platform.hasScanPermission() || !platform.hasConnectPermission()) {
            closeActiveGatt("Grant Nearby Devices / Bluetooth permissions")
            appendLog("Missing Bluetooth runtime permissions")
            return
        }

        if (isScanning) {
            return
        }

        detachAndCloseLink()

        when (
            val startResult = platform.startScan(
                onFound = { device, name, rssi ->
                    if (!isScanning) return@startScan
                    appendLog("Found ${name ?: "Unknown"} (${device.address}, $rssi dBm)")
                    stopScanInternal()
                    connectDeviceInternal(device, name ?: BleConstants.DEVICE_NAME, rssi)
                },
                onFailed = { errorCode ->
                    if (!isScanning) return@startScan
                    stopScanInternal()
                    _state.update {
                        it.copy(
                            connectionState = ConnectionState.DISCONNECTED,
                            statusMessage = "BLE scan failed (code=$errorCode)"
                        )
                    }
                    appendLog("BLE scan failed with errorCode=$errorCode")
                }
            )
        ) {
            ScanStartResult.ScannerUnavailable -> {
                closeActiveGatt("BLE scanner unavailable")
                appendLog("BluetoothLeScanner is null")
            }

            is ScanStartResult.SecurityError -> {
                closeActiveGatt("Scan permission error: ${startResult.message}")
            }

            ScanStartResult.Started -> {
                isScanning = true
                _state.update {
                    it.copy(
                        connectionState = ConnectionState.SCANNING,
                        negotiatedMtu = 23,
                        telemetry = null,
                        batteryServicePct = null,
                        lastTelemetryAtMs = null,
                        lastSentNav = null,
                        statusMessage = "Scanning for ${BleConstants.DEVICE_NAME}..."
                    )
                }
                appendLog("Scanning for ${BleConstants.DEVICE_NAME}...")
                platform.postDelayed(BleConstants.SCAN_TIMEOUT_MS, scanTimeoutRunnable)
            }
        }
    }

    private fun handleWriteOutcome(outcome: BleGattQueue.WriteOutcome) {
        if (outcome.sessionId != activeSessionId) {
            return
        }
        when (outcome) {
            is BleGattQueue.WriteOutcome.Acknowledged -> {
                consecutiveTimeoutRecoveries = 0
                if (outcome.operation.targetUuid == BleConstants.NAV_FRAME_CHAR_UUID) {
                    val sent = outcome.operation.tag as? NavFrame
                    _state.update {
                        it.copy(
                            lastSentNav = sent ?: it.lastSentNav,
                            txNavAckCount = it.txNavAckCount + 1
                        )
                    }
                    if (sent != null) {
                        appendLog(
                            "TX Nav seq=${sent.seq} ${sent.status.label}/${sent.maneuver.label} ${sent.distToTurnM}m \"${sent.street}\""
                        )
                    }
                }
            }

            is BleGattQueue.WriteOutcome.Failed -> {
                if (outcome.status != null) {
                    consecutiveTimeoutRecoveries = 0
                }
                if (outcome.operation.targetUuid == BleConstants.NAV_FRAME_CHAR_UUID) {
                    appendLog("Nav write failed (${outcome.reason})")
                }
            }
        }
    }

    private fun handleDescriptorOutcome(outcome: BleGattQueue.DescriptorWriteOutcome) {
        if (outcome.sessionId != activeSessionId) {
            return
        }
        val charTag = outcome.operation.targetUuid.toString().take(8)
        when (outcome) {
            is BleGattQueue.DescriptorWriteOutcome.Acknowledged -> {
                consecutiveTimeoutRecoveries = 0
                appendLog("Notifications enabled for $charTag")
            }

            is BleGattQueue.DescriptorWriteOutcome.Failed -> {
                if (outcome.status != null) {
                    consecutiveTimeoutRecoveries = 0
                }
                if (outcome.operation.attempt < MAX_CCCD_WRITE_ATTEMPTS) {
                    val retryOp = outcome.operation.retry()
                    appendLog(
                        "CCCD write failed for $charTag (${outcome.reason}); " +
                            "retrying (${retryOp.attempt}/$MAX_CCCD_WRITE_ATTEMPTS)"
                    )
                    gattQueue.enqueue(retryOp)
                } else {
                    appendLog(
                        "CCCD write failed for $charTag (${outcome.reason}) " +
                            "after $MAX_CCCD_WRITE_ATTEMPTS attempts; notifications degraded"
                    )
                    _state.update { current ->
                        if (current.connectionState == ConnectionState.READY) {
                            current.copy(
                                statusMessage = "Ready (MTU ${current.negotiatedMtu}, notifications degraded)"
                            )
                        } else {
                            current
                        }
                    }
                }
            }
        }
    }

    private fun handleGattTimeout(op: BleGattQueue.Operation, sessionId: Long) {
        if (sessionId != activeSessionId || activeLink == null) {
            return
        }
        recoverFromTimeout("GATT timeout on ${op.targetUuid.toString().take(8)}")
    }

    private fun recoverFromTimeout(reason: String) {
        stopScanInternal()
        detachAndCloseLink()

        consecutiveTimeoutRecoveries += 1
        if (consecutiveTimeoutRecoveries > MAX_CONSECUTIVE_TIMEOUT_RECOVERIES) {
            val pausedReason = "GATT timeout recovery paused after $MAX_CONSECUTIVE_TIMEOUT_RECOVERIES attempts"
            appendLog(pausedReason)
            closeActiveGatt(pausedReason)
            return
        }

        appendLog(
            "Recovering from $reason " +
                "(attempt $consecutiveTimeoutRecoveries/$MAX_CONSECUTIVE_TIMEOUT_RECOVERIES)"
        )
        startScanInternal()
    }

    private fun stopScanInternal() {
        platform.removeCallbacks(scanTimeoutRunnable)
        if (!isScanning) return
        isScanning = false
        platform.stopScan()
    }

    private fun connectDeviceInternal(device: BleDeviceHandle, name: String, rssi: Int) {
        if (!platform.hasConnectPermission()) {
            closeActiveGatt("Missing BLUETOOTH_CONNECT permission")
            return
        }

        _state.update {
            it.copy(
                connectionState = ConnectionState.CONNECTING,
                deviceName = name,
                deviceAddress = device.address,
                rssiDbm = rssi,
                negotiatedMtu = 23,
                statusMessage = "Connecting to $name (${device.address})..."
            )
        }
        appendLog("Connecting GATT to $name (${device.address})")

        val link = try {
            platform.connectGatt(device, gattLinkListener)
        } catch (sec: SecurityException) {
            appendLog("connectGatt() security error: ${sec.message}")
            closeActiveGatt("Bluetooth connect permission error")
            return
        }
        if (link == null) {
            closeActiveGatt("connectGatt returned null")
            return
        }
        discoveryStarted = false
        activeLink = link
        activeSessionId = gattQueue.attachSession(link)
        platform.postDelayed(BleConstants.CONNECT_TIMEOUT_MS, connectTimeoutRunnable)
    }

    private fun safeDiscoverServices(link: GattLinkHandle) {
        platform.removeCallbacks(mtuTimeoutRunnable)
        discoveryStarted = true
        try {
            if (!platform.hasConnectPermission() || !link.discoverServices()) {
                appendLog("discoverServices() failed to start")
                closeActiveGatt("Service discovery failed to start")
                return
            }
            platform.postDelayed(BleConstants.DISCOVER_TIMEOUT_MS, discoverTimeoutRunnable)
        } catch (sec: SecurityException) {
            appendLog("discoverServices() security error: ${sec.message}")
            closeActiveGatt("Service discovery permission error")
        }
    }

    private fun enqueueEnableNotifications(
        link: GattLinkHandle,
        charUuid: UUID,
        label: String
    ) {
        val result = try {
            link.prepareEnableNotifications(charUuid, label)
        } catch (sec: SecurityException) {
            NotificationPrepResult.Failed("setCharacteristicNotification security error: ${sec.message}")
        }
        when (result) {
            is NotificationPrepResult.Ready -> gattQueue.enqueue(result.op)
            is NotificationPrepResult.Failed -> appendLog(result.reason)
        }
    }

    private fun handleIncomingValue(uuid: UUID, bytes: ByteArray, isNotification: Boolean) {
        val tag = if (isNotification) "NTF" else "RD"
        when (uuid) {
            BleConstants.TELEMETRY_CHAR_UUID -> {
                val decoded = TelemetryProtocol.decodeClusterTelemetry(bytes)
                if (decoded == null) {
                    appendLog("$tag Telemetry invalid length (${bytes.size} B)")
                    return
                }
                _state.update {
                    it.copy(
                        telemetry = decoded,
                        lastTelemetryAtMs = platform.nowMs(),
                        rxTelemetryCount = it.rxTelemetryCount + 1
                    )
                }
                appendLog(
                    "$tag Tel: batt=${decoded.battPct}% (${decoded.battMv}mV) fuel=${decoded.fuelPct}% (${decoded.fuelMv}mV) [${decoded.formatFlags()}]"
                )
            }

            BleConstants.BATTERY_LEVEL_CHAR_UUID -> {
                val pct = TelemetryProtocol.decodeBatteryLevelPct(bytes)
                if (pct == null) {
                    appendLog("$tag BAS 0x2A19 invalid length (${bytes.size} B)")
                    return
                }
                _state.update {
                    it.copy(
                        batteryServicePct = pct,
                        lastTelemetryAtMs = platform.nowMs()
                    )
                }
                appendLog("$tag BAS 0x2A19: $pct%")
            }
        }
    }

    private fun cancelPhaseTimeouts() {
        platform.removeCallbacks(connectTimeoutRunnable)
        platform.removeCallbacks(mtuTimeoutRunnable)
        platform.removeCallbacks(discoverTimeoutRunnable)
    }

    private fun detachAndCloseLink() {
        cancelPhaseTimeouts()
        activeSessionId = gattQueue.attachSession(null)
        discoveryStarted = false
        val oldLink = activeLink
        activeLink = null
        hasNavChar = false
        hasTelemetryChar = false
        hasBatteryChar = false
        oldLink?.close()
    }

    private fun closeActiveGatt(statusMessage: String) {
        stopScanInternal()
        detachAndCloseLink()
        _state.update {
            it.copy(
                connectionState = ConnectionState.DISCONNECTED,
                negotiatedMtu = 23,
                statusMessage = statusMessage,
                telemetry = null,
                batteryServicePct = null,
                lastTelemetryAtMs = null,
                lastSentNav = null
            )
        }
    }

    private fun appendLog(entry: String) {
        val line = "${timeFormat.format(Date(platform.nowMs()))}  $entry"
        _state.update { current ->
            val updated = (listOf(line) + current.logs).take(24)
            current.copy(logs = updated)
        }
    }

    private class AndroidBlePlatform(
        private val appContext: Context
    ) : BlePlatform {
        private val mainHandler = Handler(Looper.getMainLooper())
        private val bluetoothManager =
            appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

        override val timeoutScheduler: BleGattQueue.TimeoutScheduler =
            BleGattQueue.HandlerTimeoutScheduler(mainHandler)

        private var scanner: BluetoothLeScanner? = null
        private var activeScanCallback: ScanCallback? = null

        override fun nowMs(): Long = System.currentTimeMillis()

        override fun runOnMain(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                block()
            } else {
                mainHandler.post(block)
            }
        }

        override fun postMain(block: () -> Unit) {
            mainHandler.post(block)
        }

        override fun postDelayed(delayMs: Long, task: Runnable) {
            mainHandler.postDelayed(task, delayMs)
        }

        override fun removeCallbacks(task: Runnable) {
            mainHandler.removeCallbacks(task)
        }

        override fun isBluetoothSupported(): Boolean = bluetoothManager.adapter != null

        override fun isBluetoothEnabled(): Boolean = bluetoothManager.adapter?.isEnabled == true

        override fun hasScanPermission(): Boolean = BlePermissions.hasScanPermission(appContext)

        override fun hasConnectPermission(): Boolean = BlePermissions.hasConnectPermission(appContext)

        @SuppressLint("MissingPermission")
        override fun startScan(
            onFound: (BleDeviceHandle, String?, Int) -> Unit,
            onFailed: (Int) -> Unit
        ): ScanStartResult {
            val adapter: BluetoothAdapter = bluetoothManager.adapter ?: return ScanStartResult.ScannerUnavailable
            val leScanner = adapter.bluetoothLeScanner ?: return ScanStartResult.ScannerUnavailable

            val filters = listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(BleConstants.CLUSTER_SERVICE_UUID))
                    .build(),
                ScanFilter.Builder()
                    .setDeviceName(BleConstants.DEVICE_NAME)
                    .build()
            )
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()

            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val self = this
                    mainHandler.post {
                        if (activeScanCallback !== self) return@post
                        val device = result.device ?: return@post
                        val name = safeDeviceName(device, result)
                        val advertisedUuids = result.scanRecord?.serviceUuids.orEmpty()
                        val matchesUuid = advertisedUuids.any { it.uuid == BleConstants.CLUSTER_SERVICE_UUID }
                        val matchesName = name.equals(BleConstants.DEVICE_NAME, ignoreCase = true)
                        if (!matchesUuid && !matchesName) {
                            return@post
                        }
                        onFound(AndroidBleDevice(device), name, result.rssi)
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    val self = this
                    mainHandler.post {
                        if (activeScanCallback !== self) return@post
                        onFailed(errorCode)
                    }
                }
            }

            scanner = leScanner
            activeScanCallback = callback
            return try {
                leScanner.startScan(filters, settings, callback)
                ScanStartResult.Started
            } catch (sec: SecurityException) {
                activeScanCallback = null
                ScanStartResult.SecurityError(sec.message)
            }
        }

        @SuppressLint("MissingPermission")
        override fun stopScan() {
            val callback = activeScanCallback ?: return
            activeScanCallback = null
            try {
                if (hasScanPermission()) {
                    scanner?.stopScan(callback)
                }
            } catch (_: SecurityException) {
            }
        }

        @SuppressLint("MissingPermission")
        override fun connectGatt(device: BleDeviceHandle, listener: GattLinkListener): GattLinkHandle? {
            val androidDevice = (device as? AndroidBleDevice)?.device ?: return null
            var handle: AndroidGattLinkHandle? = null
            val gattCallback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    mainHandler.post {
                        val current = handle ?: return@post
                        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                            listener.onConnected(current)
                        } else if (newState == BluetoothProfile.STATE_CONNECTING && status == BluetoothGatt.GATT_SUCCESS) {
                            // Transient connecting event; wait for CONNECTED or DISCONNECTED.
                        } else {
                            listener.onDisconnected(current, status)
                        }
                    }
                }

                override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                    mainHandler.post {
                        val current = handle ?: return@post
                        listener.onMtuChanged(current, mtu, status)
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    mainHandler.post {
                        val current = handle ?: return@post
                        listener.onServicesDiscovered(current, status)
                    }
                }

                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                    status: Int
                ) {
                    mainHandler.post {
                        val current = handle ?: return@post
                        listener.onCharacteristicRead(current, characteristic.uuid, value, status)
                    }
                }

                @Deprecated("Deprecated in API 33")
                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        @Suppress("DEPRECATION")
                        val copy = characteristic.value?.copyOf() ?: ByteArray(0)
                        mainHandler.post {
                            val current = handle ?: return@post
                            listener.onCharacteristicRead(current, characteristic.uuid, copy, status)
                        }
                    }
                }

                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    mainHandler.post {
                        val current = handle ?: return@post
                        listener.onCharacteristicChanged(current, characteristic.uuid, value)
                    }
                }

                @Deprecated("Deprecated in API 33")
                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        @Suppress("DEPRECATION")
                        val copy = characteristic.value?.copyOf() ?: ByteArray(0)
                        mainHandler.post {
                            val current = handle ?: return@post
                            listener.onCharacteristicChanged(current, characteristic.uuid, copy)
                        }
                    }
                }

                override fun onCharacteristicWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    mainHandler.post {
                        val current = handle ?: return@post
                        listener.onCharacteristicWrite(current, characteristic.uuid, status)
                    }
                }

                override fun onDescriptorWrite(
                    gatt: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                    status: Int
                ) {
                    mainHandler.post {
                        val current = handle ?: return@post
                        listener.onDescriptorWrite(current, descriptor.characteristic.uuid, status)
                    }
                }
            }

            val gatt = try {
                androidDevice.connectGatt(
                    appContext,
                    false,
                    gattCallback,
                    BluetoothDevice.TRANSPORT_LE
                )
            } catch (_: SecurityException) {
                null
            } ?: return null
            handle = AndroidGattLinkHandle(appContext, gatt)
            return handle
        }

        @SuppressLint("MissingPermission")
        private fun safeDeviceName(device: BluetoothDevice, result: ScanResult): String? {
            val recordName = result.scanRecord?.deviceName
            if (!recordName.isNullOrBlank()) {
                return recordName
            }
            return try {
                if (hasConnectPermission()) device.name else null
            } catch (_: SecurityException) {
                null
            }
        }
    }

    private class AndroidBleDevice(
        val device: BluetoothDevice
    ) : BleDeviceHandle {
        override val address: String get() = device.address
    }

    private class AndroidGattLinkHandle(
        private val appContext: Context,
        private val gatt: BluetoothGatt
    ) : GattLinkHandle {
        private var navChar: BluetoothGattCharacteristic? = null
        private var telemetryChar: BluetoothGattCharacteristic? = null
        private var batteryChar: BluetoothGattCharacteristic? = null
        private var closed = false

        private val session = BleGattQueue.AndroidGattSession(
            gatt = gatt,
            resolveCharacteristic = { uuid -> characteristicFor(uuid) },
            resolveDescriptor = { uuid -> characteristicFor(uuid)?.getDescriptor(BleConstants.CCCD_UUID) }
        )

        override val address: String get() = gatt.device.address

        override fun dispatch(op: BleGattQueue.Operation): BleGattQueue.DispatchOutcome =
            session.dispatch(op)

        @SuppressLint("MissingPermission")
        override fun requestMtu(mtu: Int): Boolean = gatt.requestMtu(mtu)

        @SuppressLint("MissingPermission")
        override fun discoverServices(): Boolean = gatt.discoverServices()

        override fun setupServices(): DiscoveredServices {
            val clusterSvc = gatt.getService(BleConstants.CLUSTER_SERVICE_UUID)
            navChar = clusterSvc?.getCharacteristic(BleConstants.NAV_FRAME_CHAR_UUID)
            telemetryChar = clusterSvc?.getCharacteristic(BleConstants.TELEMETRY_CHAR_UUID)

            val batterySvc = gatt.getService(BleConstants.BATTERY_SERVICE_UUID)
            batteryChar = batterySvc?.getCharacteristic(BleConstants.BATTERY_LEVEL_CHAR_UUID)

            return DiscoveredServices(
                hasNav = navChar != null,
                hasTelemetry = telemetryChar != null,
                hasBattery = batteryChar != null
            )
        }

        @SuppressLint("MissingPermission")
        override fun prepareEnableNotifications(
            charUuid: UUID,
            label: String
        ): NotificationPrepResult {
            val characteristic = characteristicFor(charUuid)
                ?: return NotificationPrepResult.Failed("Missing characteristic for $label")
            if (!gatt.setCharacteristicNotification(characteristic, true)) {
                return NotificationPrepResult.Failed("setCharacteristicNotification failed for $label")
            }
            val cccd = characteristic.getDescriptor(BleConstants.CCCD_UUID)
                ?: return NotificationPrepResult.Failed("Missing 0x2902 CCCD on $label")
            return NotificationPrepResult.Ready(
                BleGattQueue.Operation.WriteDescriptor(
                    descriptor = cccd,
                    payload = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
                    label = label
                )
            )
        }

        @SuppressLint("MissingPermission")
        override fun close() {
            if (closed) return
            closed = true
            try {
                if (BlePermissions.hasConnectPermission(appContext)) {
                    gatt.disconnect()
                }
            } catch (_: SecurityException) {
            }
            try {
                gatt.close()
            } catch (_: SecurityException) {
            }
        }

        private fun characteristicFor(uuid: UUID): BluetoothGattCharacteristic? = when (uuid) {
            BleConstants.NAV_FRAME_CHAR_UUID -> navChar
            BleConstants.TELEMETRY_CHAR_UUID -> telemetryChar
            BleConstants.BATTERY_LEVEL_CHAR_UUID -> batteryChar
            else -> null
        }
    }

    companion object {
        internal const val MAX_CONSECUTIVE_TIMEOUT_RECOVERIES = 3
        internal const val MAX_CCCD_WRITE_ATTEMPTS = 3
    }
}
