package com.visteon.cluster.companion.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.visteon.cluster.companion.MainActivity
import com.visteon.cluster.companion.R
import com.visteon.cluster.companion.nav.NavSourceCoordinator
import com.visteon.cluster.companion.nav.NavSourceMode
import com.visteon.cluster.companion.nav.NavUiSnapshot
import com.visteon.cluster.companion.nav.OsmAndAidlClient
import com.visteon.cluster.companion.protocol.NavStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.WeakHashMap

class ClusterBleService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): ClusterBleService = this@ClusterBleService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val simHandler = Handler(Looper.getMainLooper())

    private lateinit var bleManager: ClusterBleManager
    private lateinit var osmAndClient: OsmAndAidlClient
    private val navCoordinator = NavSourceCoordinator()
    private val _navState = MutableStateFlow(navCoordinator.snapshot())

    private var isForegroundActive = false
    private var hasActiveBleSession = false
    private var lastNotificationBody: String? = null
    private var lastConnectionState = ConnectionState.DISCONNECTED

    val bleState: StateFlow<ClusterBleUiState> get() = bleManager.state
    val navState: StateFlow<NavUiSnapshot> get() = _navState.asStateFlow()

    private val simTickRunnable = object : Runnable {
        override fun run() {
            val frame = navCoordinator.tickDemo()
            val snap = navCoordinator.snapshot()
            _navState.value = snap
            if (frame != null) {
                bleManager.sendNavFrame(frame)
            }
            if (snap.sourceMode == NavSourceMode.DEMO && snap.isSimRunning) {
                simHandler.postDelayed(this, SIM_TICK_INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        bleManager = ClusterBleManager(this)
        osmAndClient = OsmAndAidlClient(
            context = this,
            onState = { status, pkg, message ->
                val frame = navCoordinator.onOsmAndStateChanged(status, pkg, message)
                _navState.value = navCoordinator.snapshot()
                if (frame != null) {
                    bleManager.sendNavFrame(frame)
                }
            },
            onSample = { sample ->
                val frame = navCoordinator.onOsmAndSample(sample)
                _navState.value = navCoordinator.snapshot()
                if (frame != null) {
                    bleManager.sendNavFrame(frame)
                }
            }
        )

        if (savedNavModes[modeStoreKey()] == NavSourceMode.OSMAND) {
            navCoordinator.selectSource(NavSourceMode.OSMAND)
            _navState.value = navCoordinator.snapshot()
            osmAndClient.connect()
        }

        serviceScope.launch {
            bleManager.state.collect { state ->
                val becameReady = lastConnectionState != ConnectionState.READY &&
                    state.connectionState == ConnectionState.READY
                lastConnectionState = state.connectionState

                if (becameReady) {
                    val currentFrame = navCoordinator.snapshot().frame
                    if (currentFrame.status != NavStatus.IDLE) {
                        bleManager.sendNavFrame(currentFrame)
                    }
                }

                if (state.connectionState != ConnectionState.DISCONNECTED) {
                    hasActiveBleSession = true
                    if (isForegroundActive) {
                        updateNotification(state)
                    }
                } else {
                    if (navCoordinator.snapshot().isSimRunning) {
                        pauseDemoRoute()
                    }
                    if (hasActiveBleSession) {
                        hasActiveBleSession = false
                        stopForegroundCompat()
                        stopSelf()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SCAN_AND_CONNECT -> {
                promoteToForegroundIfPermitted()
                if (BlePermissions.hasBlePermissions(this) && bleManager.isBluetoothEnabled()) {
                    bleManager.startScanAndConnect()
                }
                if (bleManager.state.value.connectionState == ConnectionState.DISCONNECTED) {
                    hasActiveBleSession = false
                    stopForegroundCompat()
                    stopSelf()
                }
            }
            ACTION_DISCONNECT -> {
                disconnect()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        simHandler.removeCallbacks(simTickRunnable)
        osmAndClient.shutdown()
        bleManager.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun isBluetoothEnabled(): Boolean = bleManager.isBluetoothEnabled()

    fun disconnect() {
        hasActiveBleSession = false
        pauseDemoRoute()
        bleManager.disconnect()
        stopForegroundCompat()
        stopSelf()
    }

    fun refreshTelemetry() {
        bleManager.requestTelemetryRefresh()
    }

    fun selectNavSource(mode: NavSourceMode) {
        savedNavModes[modeStoreKey()] = mode
        if (mode == navCoordinator.snapshot().sourceMode) return
        simHandler.removeCallbacks(simTickRunnable)
        val frame = navCoordinator.selectSource(mode)
        _navState.value = navCoordinator.snapshot()
        if (frame != null) {
            bleManager.sendNavFrame(frame)
        }
        if (mode == NavSourceMode.OSMAND) {
            osmAndClient.connect()
        } else {
            osmAndClient.disconnect()
        }
    }

    fun reconnectOsmAnd() {
        if (navCoordinator.snapshot().sourceMode == NavSourceMode.OSMAND) {
            osmAndClient.connect()
        }
    }

    fun buildOsmAndPermissionIntent(): Intent? = osmAndClient.buildPermissionIntent()

    fun buildOsmAndLaunchIntent(): Intent? = osmAndClient.buildLaunchAppIntent()

    fun resetOsmAndToIdle() {
        val frame = navCoordinator.resetOsmAndToIdle()
        _navState.value = navCoordinator.snapshot()
        if (frame != null) {
            bleManager.sendNavFrame(frame)
        }
    }

    fun startOrResumeDemoRoute() {
        val frame = navCoordinator.startOrResumeDemo()
        val snap = navCoordinator.snapshot()
        _navState.value = snap
        if (frame != null) {
            bleManager.sendNavFrame(frame)
        }
        simHandler.removeCallbacks(simTickRunnable)
        if (snap.isSimRunning) {
            simHandler.postDelayed(simTickRunnable, SIM_TICK_INTERVAL_MS)
        }
    }

    fun pauseDemoRoute() {
        simHandler.removeCallbacks(simTickRunnable)
        navCoordinator.pauseDemo()
        _navState.value = navCoordinator.snapshot()
    }

    fun nextDemoStep() {
        simHandler.removeCallbacks(simTickRunnable)
        val frame = navCoordinator.nextDemoStep()
        val snap = navCoordinator.snapshot()
        _navState.value = snap
        if (frame != null) {
            bleManager.sendNavFrame(frame)
        }
        if (snap.isSimRunning) {
            simHandler.postDelayed(simTickRunnable, SIM_TICK_INTERVAL_MS)
        }
    }

    fun resetDemoRouteToIdle() {
        simHandler.removeCallbacks(simTickRunnable)
        val frame = navCoordinator.resetDemoToIdle()
        _navState.value = navCoordinator.snapshot()
        if (frame != null) {
            bleManager.sendNavFrame(frame)
        }
    }

    private fun promoteToForegroundIfPermitted() {
        if (isForegroundActive || !BlePermissions.hasConnectPermission(this)) {
            return
        }
        val notification = buildNotification(bleManager.state.value)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
        } catch (_: Exception) {
            isForegroundActive = false
        }
    }

    private fun stopForegroundCompat() {
        lastNotificationBody = null
        if (!isForegroundActive) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        isForegroundActive = false
    }

    private fun updateNotification(state: ClusterBleUiState) {
        val body = notificationBody(state)
        if (body == lastNotificationBody) {
            return
        }
        lastNotificationBody = body
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(state, body))
    }

    private fun notificationBody(state: ClusterBleUiState): String {
        val tel = state.telemetry
        return if (tel != null) {
            "${state.connectionState.label} • Batt ${tel.battPct}% • Fuel ${tel.fuelPct}%"
        } else {
            state.statusMessage
        }
    }

    private fun buildNotification(
        state: ClusterBleUiState,
        body: String = notificationBody(state)
    ): Notification {
        val launchIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ClusterBleService::class.java).apply {
                action = ACTION_DISCONNECT
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        lastNotificationBody = body
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cluster_link)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(launchIntent)
            .addAction(0, getString(R.string.action_disconnect), disconnectIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun modeStoreKey(): Context = applicationContext ?: this

    companion object {
        const val CHANNEL_ID = "cluster_ble_link"
        const val NOTIFICATION_ID = 401
        const val ACTION_SCAN_AND_CONNECT = "com.visteon.cluster.companion.ACTION_SCAN_AND_CONNECT"
        const val ACTION_DISCONNECT = "com.visteon.cluster.companion.ACTION_DISCONNECT"
        private const val SIM_TICK_INTERVAL_MS = 1_000L

        private val savedNavModes: MutableMap<Context, NavSourceMode> =
            Collections.synchronizedMap(WeakHashMap())
    }
}
