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

class ClusterBleManager(
    context: Context
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _state = MutableStateFlow(ClusterBleUiState())
    val state: StateFlow<ClusterBleUiState> = _state.asStateFlow()

    private val gattQueue = BleGattQueue(mainHandler) { msg -> appendLog(msg) }

    private var scanner: BluetoothLeScanner? = null
    private var isScanning = false
    private var discoveryStarted = false
    private var activeGatt: BluetoothGatt? = null
    private var navChar: BluetoothGattCharacteristic? = null
    private var telemetryChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null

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

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            mainHandler.post {
                if (!isScanning) return@post
                val device = result.device ?: return@post
                val name = safeDeviceName(device, result)
                val advertisedUuids = result.scanRecord?.serviceUuids.orEmpty()
                val matchesUuid = advertisedUuids.any { it.uuid == BleConstants.CLUSTER_SERVICE_UUID }
                val matchesName = name.equals(BleConstants.DEVICE_NAME, ignoreCase = true)
                if (!matchesUuid && !matchesName) {
                    return@post
                }

                appendLog("Found ${name ?: "Unknown"} (${device.address}, ${result.rssi} dBm)")
                stopScanInternal()
                connectDeviceInternal(device, name ?: BleConstants.DEVICE_NAME, result.rssi)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            mainHandler.post {
                stopScanInternal()
                _state.update {
                    it.copy(
                        connectionState = ConnectionState.DISCONNECTED,
                        statusMessage = "BLE scan failed (code=$errorCode)"
                    )
                }
                appendLog("BLE scan failed with errorCode=$errorCode")
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (gatt !== activeGatt) {
                    safeCloseGatt(gatt)
                    return@post
                }

                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    _state.update {
                        it.copy(
                            connectionState = ConnectionState.DISCOVERING,
                            statusMessage = "Connected; negotiating MTU..."
                        )
                    }
                    appendLog("GATT connected; requesting MTU ${BleConstants.PREFERRED_MTU}")
                    val mtuRequested = try {
                        BlePermissions.hasConnectPermission(appContext) &&
                            gatt.requestMtu(BleConstants.PREFERRED_MTU)
                    } catch (_: SecurityException) {
                        false
                    }
                    if (!mtuRequested) {
                        appendLog("requestMtu unavailable; discovering services directly")
                        safeDiscoverServices(gatt)
                    }
                    return@post
                }

                val reason = if (status == BluetoothGatt.GATT_SUCCESS) {
                    "Disconnected from Cluster-BLE"
                } else {
                    "Disconnected (GATT status=$status)"
                }
                appendLog(reason)
                closeActiveGatt(reason)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            mainHandler.post {
                if (gatt !== activeGatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    _state.update { it.copy(negotiatedMtu = mtu) }
                    appendLog("MTU updated: $mtu bytes (max ATT payload ${mtu - 3} B)")
                } else {
                    appendLog("MTU request failed (status=$status), keeping ${_state.value.negotiatedMtu}")
                }
                if (!discoveryStarted) {
                    safeDiscoverServices(gatt)
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (gatt !== activeGatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val reason = "Service discovery failed (status=$status)"
                    appendLog(reason)
                    closeActiveGatt(reason)
                    return@post
                }

                val clusterSvc = gatt.getService(BleConstants.CLUSTER_SERVICE_UUID)
                navChar = clusterSvc?.getCharacteristic(BleConstants.NAV_FRAME_CHAR_UUID)
                telemetryChar = clusterSvc?.getCharacteristic(BleConstants.TELEMETRY_CHAR_UUID)

                val batterySvc = gatt.getService(BleConstants.BATTERY_SERVICE_UUID)
                batteryChar = batterySvc?.getCharacteristic(BleConstants.BATTERY_LEVEL_CHAR_UUID)

                if (navChar == null) {
                    val reason = "Missing Nav Frame characteristic on ${gatt.device.address}"
                    appendLog(reason)
                    closeActiveGatt(reason)
                    return@post
                }

                val mtu = _state.value.negotiatedMtu
                _state.update {
                    it.copy(
                        connectionState = ConnectionState.READY,
                        statusMessage = "Ready (MTU $mtu)"
                    )
                }
                appendLog("GATT ready: Nav=${navChar != null}, Tel=${telemetryChar != null}, BAS=${batteryChar != null}")

                telemetryChar?.let { ch ->
                    gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(ch))
                    enqueueEnableNotifications(gatt, ch, "Cluster Telemetry CCCD")
                }
                batteryChar?.let { ch ->
                    gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(ch))
                    enqueueEnableNotifications(gatt, ch, "Battery 0x2A19 CCCD")
                }
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            mainHandler.post {
                if (gatt !== activeGatt) return@post
                gattQueue.onOperationCompleted(BleGattQueue.OpKind.READ_CHAR, characteristic.uuid)
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    handleIncomingValue(characteristic.uuid, value, isNotification = false)
                } else {
                    appendLog("Read failed for ${characteristic.uuid.toString().take(8)}: status=$status")
                }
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
                    if (gatt !== activeGatt) return@post
                    gattQueue.onOperationCompleted(BleGattQueue.OpKind.READ_CHAR, characteristic.uuid)
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        handleIncomingValue(characteristic.uuid, copy, isNotification = false)
                    } else {
                        appendLog("Read failed for ${characteristic.uuid.toString().take(8)}: status=$status")
                    }
                }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            mainHandler.post {
                if (gatt !== activeGatt) return@post
                handleIncomingValue(characteristic.uuid, value, isNotification = true)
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
                    if (gatt !== activeGatt) return@post
                    handleIncomingValue(characteristic.uuid, copy, isNotification = true)
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            mainHandler.post {
                if (gatt !== activeGatt) return@post
                val completed = gattQueue.onOperationCompleted(
                    BleGattQueue.OpKind.WRITE_CHAR,
                    characteristic.uuid
                )
                if (characteristic.uuid == BleConstants.NAV_FRAME_CHAR_UUID) {
                    val sent = (completed as? BleGattQueue.Operation.WriteCharacteristic)?.tag as? NavFrame
                    if (status == BluetoothGatt.GATT_SUCCESS) {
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
                    } else {
                        appendLog("Nav write failed (status=$status)")
                    }
                }
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            mainHandler.post {
                if (gatt !== activeGatt) return@post
                val charUuid = descriptor.characteristic.uuid
                gattQueue.onOperationCompleted(BleGattQueue.OpKind.WRITE_DESC, charUuid)
                val charTag = charUuid.toString().take(8)
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    appendLog("Notifications enabled for $charTag")
                } else {
                    appendLog("CCCD write failed for $charTag (status=$status)")
                }
            }
        }
    }

    fun isBluetoothEnabled(): Boolean = bluetoothManager.adapter?.isEnabled == true

    fun startScanAndConnect() {
        runOnMain {
            val adapter: BluetoothAdapter? = bluetoothManager.adapter
            if (adapter == null) {
                _state.update { it.copy(statusMessage = "Bluetooth LE not supported on this device") }
                appendLog("BluetoothAdapter unavailable")
                return@runOnMain
            }
            if (!adapter.isEnabled) {
                _state.update { it.copy(statusMessage = "Turn on Bluetooth to connect") }
                appendLog("Bluetooth adapter is disabled")
                return@runOnMain
            }
            if (!BlePermissions.hasScanPermission(appContext) || !BlePermissions.hasConnectPermission(appContext)) {
                _state.update { it.copy(statusMessage = "Grant Nearby Devices / Bluetooth permissions") }
                appendLog("Missing Bluetooth runtime permissions")
                return@runOnMain
            }

            if (isScanning) {
                return@runOnMain
            }

            closeActiveGatt("Restarting scan")
            val leScanner = adapter.bluetoothLeScanner
            if (leScanner == null) {
                _state.update { it.copy(statusMessage = "BLE scanner unavailable") }
                appendLog("BluetoothLeScanner is null")
                return@runOnMain
            }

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

            scanner = leScanner
            isScanning = true
            _state.update {
                it.copy(
                    connectionState = ConnectionState.SCANNING,
                    statusMessage = "Scanning for ${BleConstants.DEVICE_NAME}..."
                )
            }
            appendLog("Scanning for ${BleConstants.DEVICE_NAME}...")

            try {
                leScanner.startScan(filters, settings, scanCallback)
                mainHandler.postDelayed(scanTimeoutRunnable, BleConstants.SCAN_TIMEOUT_MS)
            } catch (sec: SecurityException) {
                isScanning = false
                _state.update {
                    it.copy(
                        connectionState = ConnectionState.DISCONNECTED,
                        statusMessage = "Scan permission error: ${sec.message}"
                    )
                }
            }
        }
    }

    fun disconnect() {
        mainHandler.post {
            stopScanInternal()
            closeActiveGatt("Disconnected by user")
        }
    }

    fun requestTelemetryRefresh() {
        mainHandler.post {
            if (_state.value.connectionState != ConnectionState.READY) {
                return@post
            }
            telemetryChar?.let { gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(it)) }
            batteryChar?.let { gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(it)) }
        }
    }

    fun sendNavFrame(frame: NavFrame): Boolean {
        val ch = navChar
        if (_state.value.connectionState != ConnectionState.READY || activeGatt == null || ch == null) {
            return false
        }

        val maxAttPayload = (_state.value.negotiatedMtu - 3).coerceAtLeast(NavProtocol.HEADER_SIZE)
        val payload = NavProtocol.encode(frame, maxAttPayload)
        mainHandler.post {
            val currentChar = navChar ?: return@post
            if (_state.value.connectionState != ConnectionState.READY) {
                return@post
            }
            gattQueue.enqueue(
                BleGattQueue.Operation.WriteCharacteristic(
                    characteristic = currentChar,
                    payload = payload,
                    writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                    coalesceKey = "NAV_FRAME",
                    label = "nav(seq=${frame.seq})",
                    tag = frame
                )
            )
        }
        return true
    }

    fun shutdown() {
        mainHandler.post {
            stopScanInternal()
            closeActiveGatt("Service stopped")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        if (!isScanning) return
        isScanning = false
        try {
            if (BlePermissions.hasScanPermission(appContext)) {
                scanner?.stopScan(scanCallback)
            }
        } catch (_: SecurityException) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectDeviceInternal(device: BluetoothDevice, name: String, rssi: Int) {
        if (!BlePermissions.hasConnectPermission(appContext)) {
            _state.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    statusMessage = "Missing BLUETOOTH_CONNECT permission"
                )
            }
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

        val gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) {
            closeActiveGatt("connectGatt returned null")
            return
        }
        discoveryStarted = false
        activeGatt = gatt
        gattQueue.attachGatt(gatt)
    }

    @SuppressLint("MissingPermission")
    private fun safeDiscoverServices(gatt: BluetoothGatt) {
        discoveryStarted = true
        try {
            if (!BlePermissions.hasConnectPermission(appContext) || !gatt.discoverServices()) {
                appendLog("discoverServices() failed to start")
                closeActiveGatt("Service discovery failed to start")
            }
        } catch (sec: SecurityException) {
            appendLog("discoverServices() security error: ${sec.message}")
            closeActiveGatt("Service discovery permission error")
        }
    }

    @SuppressLint("MissingPermission")
    private fun enqueueEnableNotifications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        label: String
    ) {
        try {
            if (!gatt.setCharacteristicNotification(characteristic, true)) {
                appendLog("setCharacteristicNotification failed for $label")
                return
            }
        } catch (sec: SecurityException) {
            appendLog("setCharacteristicNotification security error: ${sec.message}")
            return
        }

        val cccd = characteristic.getDescriptor(BleConstants.CCCD_UUID)
        if (cccd == null) {
            appendLog("Missing 0x2902 CCCD on $label")
            return
        }

        gattQueue.enqueue(
            BleGattQueue.Operation.WriteDescriptor(
                descriptor = cccd,
                payload = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
                label = label
            )
        )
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
                        lastTelemetryAtMs = System.currentTimeMillis(),
                        rxTelemetryCount = it.rxTelemetryCount + 1
                    )
                }
                appendLog(
                    "$tag Tel: batt=${decoded.battPct}% (${decoded.battMv}mV) fuel=${decoded.fuelPct}% (${decoded.fuelMv}mV) [${decoded.formatFlags()}]"
                )
            }

            BleConstants.BATTERY_LEVEL_CHAR_UUID -> {
                val pct = TelemetryProtocol.decodeBatteryLevelPct(bytes) ?: return
                _state.update {
                    it.copy(
                        batteryServicePct = pct,
                        lastTelemetryAtMs = System.currentTimeMillis()
                    )
                }
                appendLog("$tag BAS 0x2A19: $pct%")
            }
        }
    }

    private fun closeActiveGatt(statusMessage: String) {
        gattQueue.attachGatt(null)
        discoveryStarted = false
        val oldGatt = activeGatt
        activeGatt = null
        navChar = null
        telemetryChar = null
        batteryChar = null
        safeCloseGatt(oldGatt)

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

    @SuppressLint("MissingPermission")
    private fun safeCloseGatt(gatt: BluetoothGatt?) {
        if (gatt == null) return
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

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice, result: ScanResult): String? {
        val recordName = result.scanRecord?.deviceName
        if (!recordName.isNullOrBlank()) {
            return recordName
        }
        return try {
            if (BlePermissions.hasConnectPermission(appContext)) device.name else null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun appendLog(entry: String) {
        val line = "${timeFormat.format(Date())}  $entry"
        _state.update { current ->
            val updated = (listOf(line) + current.logs).take(24)
            current.copy(logs = updated)
        }
    }
}
