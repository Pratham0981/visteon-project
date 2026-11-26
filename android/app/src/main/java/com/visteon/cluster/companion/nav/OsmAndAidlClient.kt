package com.visteon.cluster.companion.nav

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.view.KeyEvent
import net.osmand.aidlapi.IOsmAndAidlCallback
import net.osmand.aidlapi.IOsmAndAidlInterface
import net.osmand.aidlapi.gpx.AGpxBitmap
import net.osmand.aidlapi.info.AppInfoParams
import net.osmand.aidlapi.logcat.OnLogcatMessageParams
import net.osmand.aidlapi.navigation.ADirectionInfo
import net.osmand.aidlapi.navigation.ANavigationUpdateParams
import net.osmand.aidlapi.navigation.OnVoiceNavigationParams
import net.osmand.aidlapi.search.SearchResult
import java.util.concurrent.atomic.AtomicInteger

/**
 * Binds to OsmAnd's V2 AIDL service (`net.osmand.aidl.OsmandAidlServiceV2`) across F-Droid
 * (`OsmAnd~`) and Play Store packages, runs all Binder IPC off the UI thread, and merges
 * `registerForNavigationUpdates()` callbacks with 1 Hz `getAppInfo()` snapshots.
 */
class OsmAndAidlClient(
    private val context: Context,
    private val onState: (OsmAndLinkStatus, String?, String) -> Unit,
    private val onSample: (OsmAndNavSample) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ipcThread = HandlerThread("OsmAndAidlIpc").apply { start() }
    private val ipcHandler = Handler(ipcThread.looper)

    @Volatile
    private var aidl: IOsmAndAidlInterface? = null

    @Volatile
    private var boundPackage: String? = null

    private var isBound = false

    @Volatile
    private var isActive = false

    @Volatile
    private var isShutdown = false

    private val sessionToken = AtomicInteger(0)

    // Confined strictly to ipcThread
    private var navCallbackId = -1L
    private var lastDirectionInfo: ADirectionInfo? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isActive || isShutdown || aidl == null) return
            pollAndEmit(sessionToken.get())
            ipcHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private val aidlCallback = object : IOsmAndAidlCallback.Stub() {
        override fun onSearchComplete(resultSet: MutableList<SearchResult>?) = Unit
        override fun onUpdate() = Unit
        override fun onAppInitialized() = Unit
        override fun onGpxBitmapCreated(bitmap: AGpxBitmap?) = Unit

        override fun updateNavigationInfo(directionInfo: ADirectionInfo?) {
            val token = sessionToken.get()
            ipcHandler.post {
                if (!isActive || isShutdown || token != sessionToken.get()) return@post
                lastDirectionInfo = directionInfo
                ipcHandler.removeCallbacks(pollRunnable)
                pollAndEmit(token)
                ipcHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
            }
        }

        override fun onContextMenuButtonClicked(buttonId: Int, pointId: String?, layerId: String?) = Unit
        override fun onVoiceRouterNotify(params: OnVoiceNavigationParams?) = Unit
        override fun onKeyEvent(params: KeyEvent?) = Unit
        override fun onLogcatMessage(params: OnLogcatMessageParams?) = Unit
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!isActive || isShutdown) {
                safeUnbind()
                return
            }
            val proxy = IOsmAndAidlInterface.Stub.asInterface(service)
            aidl = proxy
            val pkg = boundPackage
            val token = sessionToken.incrementAndGet()
            ipcHandler.post {
                initializeSession(proxy, pkg, token)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            handleRemoteDrop("OsmAnd service disconnected.")
        }

        override fun onBindingDied(name: ComponentName?) {
            handleRemoteDrop("OsmAnd binding died.")
        }

        override fun onNullBinding(name: ComponentName?) {
            handleRemoteDrop("OsmAnd returned a null AIDL binder.")
        }
    }

    fun resolveInstalledPackage(): String? {
        val pm = context.packageManager
        for (pkg in OSMAND_PACKAGES) {
            val intent = Intent(ACTION_AIDL_SERVICE_V2).setPackage(pkg)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveService(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveService(intent, 0)
            }
            if (resolved != null) {
                return pkg
            }
        }
        return null
    }

    fun hasPermissionPromptActivity(pkg: String?): Boolean {
        if (pkg == null) return false
        val pm = context.packageManager
        val intent = Intent(ACTION_REQUEST_PERMISSIONS).setPackage(pkg)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, 0)
        }
        return resolved != null
    }

    fun buildPermissionIntent(): Intent? {
        val pkg = boundPackage ?: resolveInstalledPackage() ?: return null
        if (!hasPermissionPromptActivity(pkg)) {
            return null
        }
        return Intent(ACTION_REQUEST_PERMISSIONS)
            .setPackage(pkg)
            .putExtra(EXTRA_PERMISSION_GROUPS, arrayOf("location", "navigation"))
    }

    fun buildLaunchAppIntent(): Intent? {
        val pkg = boundPackage ?: resolveInstalledPackage() ?: return null
        return context.packageManager.getLaunchIntentForPackage(pkg)
    }

    fun connect() {
        if (isShutdown) return
        isActive = true

        val pkg = resolveInstalledPackage()
        if (pkg == null) {
            boundPackage = null
            emitState(
                OsmAndLinkStatus.NOT_INSTALLED,
                null,
                "Install OsmAnd~ (F-Droid) or OsmAnd to stream live navigation."
            )
            return
        }

        if (isBound && aidl != null && boundPackage == pkg) {
            val proxy = aidl
            val token = sessionToken.incrementAndGet()
            ipcHandler.post {
                if (proxy != null) {
                    initializeSession(proxy, pkg, token)
                }
            }
            return
        }

        safeUnbind()
        boundPackage = pkg
        emitState(OsmAndLinkStatus.BINDING, pkg, "Connecting to $pkg...")

        val bindIntent = Intent(ACTION_AIDL_SERVICE_V2).setPackage(pkg)
        val ok = try {
            context.bindService(bindIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            false
        }
        if (ok) {
            isBound = true
        } else {
            safeUnbind()
            emitState(
                OsmAndLinkStatus.DISCONNECTED,
                pkg,
                "Unable to bind to $pkg AIDL service."
            )
        }
    }

    fun disconnect() {
        isActive = false
        val token = sessionToken.incrementAndGet()
        val proxy = aidl
        aidl = null

        ipcHandler.removeCallbacks(pollRunnable)
        ipcHandler.post {
            val cbId = navCallbackId
            navCallbackId = -1L
            lastDirectionInfo = null
            if (proxy != null && cbId >= 0L) {
                unregisterCallbackQuietly(proxy, cbId)
            }
            if (token == sessionToken.get()) {
                mainHandler.post {
                    if (!isActive && !isShutdown) {
                        onState(OsmAndLinkStatus.DISCONNECTED, boundPackage, "OsmAnd disconnected.")
                    }
                }
            }
        }
        safeUnbind()
    }

    fun shutdown() {
        isShutdown = true
        disconnect()
        ipcThread.quitSafely()
    }

    private fun initializeSession(proxy: IOsmAndAidlInterface, pkg: String?, token: Int) {
        if (!isActive || isShutdown || token != sessionToken.get()) return

        val appInfo = try {
            proxy.appInfo
        } catch (_: RemoteException) {
            handleRemoteDrop("OsmAnd IPC error during getAppInfo().")
            return
        }

        val cbId = if (navCallbackId >= 0L) {
            navCallbackId
        } else {
            try {
                proxy.registerForNavigationUpdates(ANavigationUpdateParams(), aidlCallback)
            } catch (_: RemoteException) {
                handleRemoteDrop("OsmAnd IPC error registering for navigation updates.")
                return
            }
        }

        if (appInfo == null || cbId < 0L) {
            if (cbId >= 0L) {
                unregisterCallbackQuietly(proxy, cbId)
            }
            navCallbackId = -1L
            emitState(
                OsmAndLinkStatus.PERMISSION_REQUIRED,
                pkg,
                permissionHelpMessage(pkg)
            )
            return
        }

        navCallbackId = cbId
        val sample = buildSample(appInfo, lastDirectionInfo)
        mainHandler.post {
            if (!isActive || isShutdown || token != sessionToken.get()) return@post
            onSample(sample)
        }
        ipcHandler.removeCallbacks(pollRunnable)
        ipcHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    private fun pollAndEmit(token: Int) {
        val proxy = aidl ?: return
        if (!isActive || isShutdown || token != sessionToken.get()) return
        val appInfo = try {
            proxy.appInfo
        } catch (_: RemoteException) {
            handleRemoteDrop("Lost OsmAnd connection.")
            return
        }
        if (appInfo == null) {
            navCallbackId = -1L
            ipcHandler.removeCallbacks(pollRunnable)
            emitState(
                OsmAndLinkStatus.PERMISSION_REQUIRED,
                boundPackage,
                permissionHelpMessage(boundPackage)
            )
            return
        }
        val sample = buildSample(appInfo, lastDirectionInfo)
        mainHandler.post {
            if (!isActive || isShutdown || token != sessionToken.get()) return@post
            onSample(sample)
        }
    }

    private fun handleRemoteDrop(message: String) {
        sessionToken.incrementAndGet()
        val pkg = boundPackage
        aidl = null
        ipcHandler.removeCallbacks(pollRunnable)
        ipcHandler.post {
            navCallbackId = -1L
            lastDirectionInfo = null
        }
        mainHandler.post {
            safeUnbind()
            if (isActive && !isShutdown) {
                onState(OsmAndLinkStatus.DISCONNECTED, pkg, message)
            }
        }
    }

    private fun unregisterCallbackQuietly(proxy: IOsmAndAidlInterface, cbId: Long) {
        try {
            val unsubParams = ANavigationUpdateParams().apply {
                isSubscribeToUpdates = false
                callbackId = cbId
            }
            proxy.registerForNavigationUpdates(unsubParams, aidlCallback)
        } catch (_: RemoteException) {
        }
    }

    private fun safeUnbind() {
        if (!isBound) return
        isBound = false
        try {
            context.unbindService(serviceConnection)
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun emitState(status: OsmAndLinkStatus, pkg: String?, message: String) {
        mainHandler.post {
            if (!isShutdown) {
                onState(status, pkg, message)
            }
        }
    }

    private fun permissionHelpMessage(pkg: String?): String {
        return if (hasPermissionPromptActivity(pkg)) {
            "Tap 'Authorize OsmAnd' to grant Location & Navigation access."
        } else {
            "Open OsmAnd › Menu › Plugins, enable Cluster BLE Companion, then return here."
        }
    }

    private fun buildSample(appInfo: AppInfoParams, direction: ADirectionInfo?): OsmAndNavSample {
        val turnBundle: Bundle? = appInfo.turnInfo?.apply {
            classLoader = AppInfoParams::class.java.classLoader
        }
        val nextType = turnBundle?.getString(KEY_NEXT_TURN_TYPE)
        val nextDist = if (turnBundle != null && turnBundle.containsKey(KEY_NEXT_TURN_DISTANCE)) {
            turnBundle.getInt(KEY_NEXT_TURN_DISTANCE)
        } else {
            null
        }
        val nextName = turnBundle?.getString(KEY_NEXT_TURN_NAME)
        val currentName = turnBundle?.getString(KEY_CURRENT_TURN_NAME)

        val dirDist = direction?.distanceTo ?: -1
        val dirTurnType = direction?.turnType ?: -1
        val dirLeftSide = direction?.isLeftSide ?: false

        val routeActive = (turnBundle != null) ||
            (appInfo.leftDistance > 0) ||
            (appInfo.leftTime > 0) ||
            (dirDist >= 0 && dirTurnType >= 0)

        return OsmAndNavSample(
            routeActive = routeActive,
            directionDistanceM = dirDist,
            directionTurnType = dirTurnType,
            isLeftSide = dirLeftSide,
            nextTurnTypeCode = nextType,
            nextTurnDistanceM = nextDist,
            nextTurnName = nextName,
            currentTurnName = currentName,
            leftTimeSec = appInfo.leftTime,
            leftDistanceM = appInfo.leftDistance
        )
    }

    companion object {
        const val ACTION_AIDL_SERVICE_V2 = "net.osmand.aidl.OsmandAidlServiceV2"
        const val ACTION_REQUEST_PERMISSIONS = "net.osmand.aidl.REQUEST_PERMISSIONS"
        const val EXTRA_PERMISSION_GROUPS = "groups"
        private const val POLL_INTERVAL_MS = 1_000L

        // Keys emitted by OsmAnd ExternalApiHelper.getRouteDirectionsInfo()
        private const val KEY_NEXT_TURN_DISTANCE = "next_turn_distance"
        private const val KEY_NEXT_TURN_TYPE = "next_turn_type"
        private const val KEY_NEXT_TURN_NAME = "next_turn_name"
        private const val KEY_CURRENT_TURN_NAME = "current_turn_name"

        val OSMAND_PACKAGES = listOf(
            "net.osmand.plus", // F-Droid OsmAnd~ and Play Store OsmAnd+
            "net.osmand",      // Play Store free OsmAnd
            "net.osmand.dev"   // Nightly build
        )
    }
}
