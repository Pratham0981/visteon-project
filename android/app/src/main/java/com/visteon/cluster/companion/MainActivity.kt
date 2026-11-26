package com.visteon.cluster.companion

import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.visteon.cluster.companion.ble.BlePermissions
import com.visteon.cluster.companion.ble.ClusterBleService
import com.visteon.cluster.companion.ble.ClusterBleUiState
import com.visteon.cluster.companion.ble.ConnectionState
import com.visteon.cluster.companion.databinding.ActivityMainBinding
import com.visteon.cluster.companion.nav.NavSourceMode
import com.visteon.cluster.companion.nav.NavUiSnapshot
import com.visteon.cluster.companion.nav.OsmAndLinkStatus
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var bleService: ClusterBleService? = null
    private var isBound = false
    private var collectorJob: Job? = null
    private var pendingConnectAfterPrompt = false
    private var promptedOptionalPermissions = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshReadinessBanner()
            if (pendingConnectAfterPrompt && BlePermissions.hasBlePermissions(this)) {
                pendingConnectAfterPrompt = false
                startBleConnectionFlow()
            } else {
                pendingConnectAfterPrompt = false
            }
        }

    private val enableBluetoothLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshReadinessBanner()
            if (pendingConnectAfterPrompt && bleService?.isBluetoothEnabled() == true) {
                pendingConnectAfterPrompt = false
                startBleConnectionFlow()
            } else {
                pendingConnectAfterPrompt = false
            }
        }

    private val osmAndPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            bleService?.reconnectOsmAnd()
        }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val localBinder = service as? ClusterBleService.LocalBinder ?: return
            val boundService = localBinder.getService()
            bleService = boundService
            observeServiceFlows()
            refreshReadinessBanner()
            if (boundService.navState.value.sourceMode == NavSourceMode.OSMAND &&
                boundService.navState.value.osmAndStatus == OsmAndLinkStatus.PERMISSION_REQUIRED
            ) {
                boundService.reconnectOsmAnd()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            collectorJob?.cancel()
            bleService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            pendingConnectAfterPrompt = savedInstanceState.getBoolean(KEY_PENDING_CONNECT, false)
            promptedOptionalPermissions = savedInstanceState.getBoolean(KEY_PROMPTED_OPTIONAL, false)
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupClickListeners()
        refreshReadinessBanner()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PENDING_CONNECT, pendingConnectAfterPrompt)
        outState.putBoolean(KEY_PROMPTED_OPTIONAL, promptedOptionalPermissions)
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, ClusterBleService::class.java)
        isBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        refreshReadinessBanner()
    }

    override fun onStop() {
        collectorJob?.cancel()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        super.onStop()
    }

    private fun setupClickListeners() {
        binding.btnGrantPermissions.setOnClickListener {
            if (!BlePermissions.hasBlePermissions(this)) {
                permissionLauncher.launch(BlePermissions.missingPermissionsForPrompt(this))
            } else if (bleService?.isBluetoothEnabled() == false) {
                requestEnableBluetooth()
            }
        }

        binding.btnConnectToggle.setOnClickListener {
            val state = bleService?.bleState?.value?.connectionState ?: ConnectionState.DISCONNECTED
            if (state == ConnectionState.DISCONNECTED) {
                pendingConnectAfterPrompt = true
                startBleConnectionFlow()
            } else {
                bleService?.disconnect()
            }
        }

        binding.btnRefreshTelemetry.setOnClickListener {
            bleService?.refreshTelemetry()
        }

        binding.toggleNavSource.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnSourceOsmAnd -> NavSourceMode.OSMAND
                else -> NavSourceMode.DEMO
            }
            val service = bleService ?: return@addOnButtonCheckedListener
            if (service.navState.value.sourceMode != mode) {
                service.selectNavSource(mode)
            }
        }

        binding.btnSimStartPause.setOnClickListener {
            val service = bleService ?: return@setOnClickListener
            if (service.navState.value.isSimRunning) {
                service.pauseDemoRoute()
            } else {
                service.startOrResumeDemoRoute()
            }
        }

        binding.btnSimNext.setOnClickListener {
            bleService?.nextDemoStep()
        }

        binding.btnSimReset.setOnClickListener {
            bleService?.resetDemoRouteToIdle()
        }

        binding.btnOsmAndAction.setOnClickListener {
            val service = bleService ?: return@setOnClickListener
            val nav = service.navState.value
            if (nav.osmAndStatus == OsmAndLinkStatus.PERMISSION_REQUIRED) {
                val permIntent = service.buildOsmAndPermissionIntent()
                if (permIntent != null) {
                    try {
                        osmAndPermissionLauncher.launch(permIntent)
                        return@setOnClickListener
                    } catch (_: ActivityNotFoundException) {
                        // Fall through to launch OsmAnd below.
                    }
                }
                val launchIntent = service.buildOsmAndLaunchIntent()
                if (launchIntent != null) {
                    try {
                        startActivity(launchIntent)
                        return@setOnClickListener
                    } catch (_: ActivityNotFoundException) {
                        // Fall through to reconnect below.
                    }
                }
            }
            service.reconnectOsmAnd()
        }

        binding.btnOsmAndReset.setOnClickListener {
            bleService?.resetOsmAndToIdle()
        }
    }

    private fun startBleConnectionFlow() {
        val missingAll = BlePermissions.missingPermissionsForPrompt(this)
        if (!BlePermissions.hasBlePermissions(this)) {
            promptedOptionalPermissions = true
            permissionLauncher.launch(missingAll)
            return
        }
        if (!promptedOptionalPermissions && missingAll.isNotEmpty()) {
            promptedOptionalPermissions = true
            permissionLauncher.launch(missingAll)
            return
        }
        val service = bleService ?: return
        if (!service.isBluetoothEnabled()) {
            requestEnableBluetooth()
            return
        }
        pendingConnectAfterPrompt = false
        val intent = Intent(this, ClusterBleService::class.java).apply {
            action = ClusterBleService.ACTION_SCAN_AND_CONNECT
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun requestEnableBluetooth() {
        if (!BlePermissions.hasConnectPermission(this)) return
        enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
    }

    private fun observeServiceFlows() {
        val service = bleService ?: return
        collectorJob?.cancel()
        collectorJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    service.bleState.collect { renderBleState(it) }
                }
                launch {
                    service.navState.collect { renderNavState(it) }
                }
            }
        }
    }

    private fun refreshReadinessBanner() {
        val missingBle = !BlePermissions.hasBlePermissions(this)
        val btDisabled = bleService?.isBluetoothEnabled() == false

        when {
            missingBle -> {
                binding.cardPermissionBanner.visibility = View.VISIBLE
                binding.tvPermissionTitle.text = "Bluetooth Permissions Needed"
                binding.tvPermissionBody.text =
                    "Grant Nearby Devices and Notifications permissions to scan and hold the BLE connection."
                binding.btnGrantPermissions.text = getString(R.string.action_grant_permissions)
            }
            btDisabled -> {
                binding.cardPermissionBanner.visibility = View.VISIBLE
                binding.tvPermissionTitle.text = "Bluetooth Is Turned Off"
                binding.tvPermissionBody.text = "Enable Bluetooth to connect to Cluster-BLE."
                binding.btnGrantPermissions.text = "Enable Bluetooth"
            }
            else -> {
                binding.cardPermissionBanner.visibility = View.GONE
            }
        }
    }

    private fun renderBleState(state: ClusterBleUiState) {
        val isReady = state.connectionState == ConnectionState.READY
        val isDisconnected = state.connectionState == ConnectionState.DISCONNECTED

        binding.tvLinkBadge.text = state.connectionState.label
        binding.tvLinkBadge.setTextColor(
            ContextCompat.getColor(
                this,
                when (state.connectionState) {
                    ConnectionState.READY -> R.color.accent_green
                    ConnectionState.DISCONNECTED -> R.color.text_secondary
                    else -> R.color.accent_amber
                }
            )
        )
        binding.tvLinkStatus.text = state.statusMessage

        val peerText = if (state.deviceAddress != null) {
            val rssi = state.rssiDbm?.let { " ($it dBm)" } ?: ""
            "${state.deviceName ?: "Cluster-BLE"} ${state.deviceAddress}$rssi"
        } else {
            "--"
        }
        binding.tvLinkMetrics.text =
            "Peer: $peerText  |  MTU: ${state.negotiatedMtu}  |  TX: ${state.txNavAckCount}  RX: ${state.rxTelemetryCount}"

        binding.btnConnectToggle.text = if (isDisconnected) {
            getString(R.string.action_scan_connect)
        } else {
            getString(R.string.action_disconnect)
        }
        binding.btnRefreshTelemetry.isEnabled = isReady
        binding.btnSimStartPause.isEnabled = isReady
        binding.btnSimNext.isEnabled = isReady
        binding.btnSimReset.isEnabled = isReady

        val tel = state.telemetry
        if (tel != null) {
            val battVolts = String.format(Locale.US, "%.2f V", tel.battMv / 1000.0)
            binding.tvBatteryValue.text = "${tel.battPct}% • $battVolts (${tel.battMv} mV)"
            binding.progBattery.setProgress(tel.battPct, true)
            binding.progBattery.setIndicatorColor(
                ContextCompat.getColor(
                    this,
                    if (tel.isLowBattery) R.color.accent_red else R.color.accent_green
                )
            )
            binding.tvBatteryWarn.visibility = if (tel.isLowBattery) View.VISIBLE else View.GONE

            binding.tvFuelValue.text = "${tel.fuelPct}% • ${tel.fuelMv} mV"
            binding.progFuel.setProgress(tel.fuelPct, true)
            binding.progFuel.setIndicatorColor(
                ContextCompat.getColor(
                    this,
                    if (tel.isLowFuel) R.color.accent_amber else R.color.accent_cyan
                )
            )
            binding.tvFuelWarn.visibility = if (tel.isLowFuel) View.VISIBLE else View.GONE

            binding.tvTelemetrySourceBadge.text = if (tel.isSimulated) "SIM" else "ADC"
            binding.tvTelemetrySourceBadge.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (tel.isSimulated) R.color.accent_cyan else R.color.accent_green
                )
            )
            val basStr = state.batteryServicePct?.let { "$it%" } ?: "--%"
            val timeStr = state.lastTelemetryAtMs?.let { timeFormat.format(Date(it)) } ?: "--"
            binding.tvTelemetryMeta.text =
                "SIG 0x2A19: $basStr  |  Flags: ${tel.formatFlags()}  |  Updated: $timeStr"
        } else {
            binding.tvBatteryValue.text = "--% (-- mV)"
            binding.progBattery.progress = 0
            binding.tvBatteryWarn.visibility = View.GONE

            binding.tvFuelValue.text = "--% (-- mV)"
            binding.progFuel.progress = 0
            binding.tvFuelWarn.visibility = View.GONE

            binding.tvTelemetrySourceBadge.text = "--"
            binding.tvTelemetrySourceBadge.setTextColor(
                ContextCompat.getColor(this, R.color.text_secondary)
            )
            val basStr = state.batteryServicePct?.let { "$it%" } ?: "--%"
            binding.tvTelemetryMeta.text = "SIG 0x2A19: $basStr  |  Flags: --  |  Waiting for telemetry"
        }

        binding.tvBleLog.text = if (state.logs.isEmpty()) {
            "Ready."
        } else {
            state.logs.joinToString("\n")
        }
        refreshReadinessBanner()
    }

    private fun renderNavState(nav: NavUiSnapshot) {
        val targetToggleId = if (nav.sourceMode == NavSourceMode.OSMAND) {
            R.id.btnSourceOsmAnd
        } else {
            R.id.btnSourceDemo
        }
        if (binding.toggleNavSource.checkedButtonId != targetToggleId) {
            binding.toggleNavSource.check(targetToggleId)
        }

        val isDemo = nav.sourceMode == NavSourceMode.DEMO
        binding.layoutDemoControls.visibility = if (isDemo) View.VISIBLE else View.GONE
        binding.layoutOsmAndControls.visibility = if (isDemo) View.GONE else View.VISIBLE

        val frame = nav.frame
        binding.viewManeuverIcon.setManeuver(frame.maneuver, frame.roundaboutExit)

        binding.tvNavStatusBadge.text = frame.status.label
        binding.tvNavStatusBadge.setTextColor(
            ContextCompat.getColor(
                this,
                when (frame.status) {
                    NavStatus.NAVIGATING -> R.color.accent_green
                    NavStatus.REROUTING, NavStatus.ARRIVED -> R.color.accent_amber
                    NavStatus.IDLE -> R.color.accent_cyan
                }
            )
        )

        binding.tvNavDistance.text = when {
            frame.status == NavStatus.IDLE -> "-- m"
            frame.distToTurnM >= 1000L -> String.format(Locale.US, "%.1f km", frame.distToTurnM / 1000.0)
            else -> "${frame.distToTurnM} m"
        }

        val maneuverTitle = if (frame.maneuver == NavManeuver.ROUNDABOUT && frame.roundaboutExit > 0) {
            "ROUNDABOUT (EXIT ${frame.roundaboutExit})"
        } else {
            frame.maneuver.label
        }
        binding.tvNavManeuverStreet.text = when {
            frame.status == NavStatus.IDLE && !isDemo -> nav.statusMessage
            frame.status == NavStatus.IDLE -> "Waiting to start demo route"
            frame.status == NavStatus.REROUTING && frame.street.isNotBlank() -> "REROUTING • ${frame.street}"
            frame.status == NavStatus.REROUTING -> "REROUTING"
            frame.street.isNotBlank() -> "$maneuverTitle • ${frame.street}"
            else -> maneuverTitle
        }

        val remKm = String.format(Locale.US, "%.1f km", frame.remDist100m / 10.0)
        binding.tvNavEta.text = if (isDemo) {
            "ETA ${frame.etaMin} min • $remKm • leg ${nav.legIndex + 1}/${nav.totalLegs} • seq=${frame.seq}"
        } else {
            "ETA ${frame.etaMin} min • $remKm • ${nav.osmAndStatus.label} • seq=${frame.seq}"
        }

        binding.btnSimStartPause.text = when {
            nav.isSimRunning -> getString(R.string.action_pause_route)
            frame.status == NavStatus.NAVIGATING -> getString(R.string.action_resume_route)
            else -> getString(R.string.action_start_route)
        }

        binding.tvOsmAndStatus.text = nav.statusMessage
        binding.btnOsmAndAction.text = if (nav.osmAndStatus == OsmAndLinkStatus.PERMISSION_REQUIRED) {
            getString(R.string.action_authorize_osmand)
        } else {
            getString(R.string.action_reconnect_osmand)
        }
    }

    companion object {
        private const val KEY_PENDING_CONNECT = "pending_connect_after_prompt"
        private const val KEY_PROMPTED_OPTIONAL = "prompted_optional_permissions"
    }
}
