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
    private var isBindingPending = false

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
            val token = sessionToken.get()
            if (!isActive || isShutdown || aidl == null) return
            if (pollAndEmit(token) && isActive && !isShutdown && aidl != null && token == sessionToken.get()) {
                ipcHandler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    private val aidlCallback = object : IOsmAndAidlCallback.Stub() {
        override fun onSearchComplete(resultSet: MutableList<SearchResult>?) = Unit
        override fun onUpdate() = Unit
        override fun onAppInitialized() = Unit
        override fun onGpxBitmapCreated(bitmap: AGpxBitmap?) = Unit

        override fun updateNavigationInfo(directionInfo: ADirectionInfo?) {
            if (!isActive || isShutdown) return
            val token = sessionToken.get()
            ipcHandler.post {
                if (!isActive || isShutdown || token != sessionToken.get()) return@post
                lastDirectionInfo = directionInfo
                ipcHandler.removeCallbacks(pollRunnable)
                if (pollAndEmit(token) && isActive && !isShutdown && aidl != null && token == sessionToken.get()) {
                    ipcHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
                }
            }
        }

        override fun onContextMenuButtonClicked(buttonId: Int, pointId: String?, layerId: String?) = Unit
        override fun onVoiceRouterNotify(params: OnVoiceNavigationParams?) = Unit
        override fun onKeyEvent(params: KeyEvent?) = Unit
        override fun onLogcatMessage(params: OnLogcatMessageParams?) = Unit
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!isCurrentPackageCallback(name)) {
                return
            }
            isBindingPending = false
            if (!isActive || isShutdown) {
                safeUnbind()
                return
            }
            val proxy = IOsmAndAidlInterface.Stub.asInterface(service)
            if (proxy == null) {
                handleRemoteDrop("OsmAnd returned a null AIDL binder.")
                return
            }
            aidl = proxy
            val pkg = boundPackage
            val token = sessionToken.incrementAndGet()
            ipcHandler.post {
                initializeSession(proxy, pkg, token, isFreshBind = true)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (!isCurrentPackageCallback(name)) return
            handleRemoteDrop("OsmAnd service disconnected.")
        }

        override fun onBindingDied(name: ComponentName?) {
            if (!isCurrentPackageCallback(name)) return
            handleRemoteDrop("OsmAnd binding died.")
        }

        override fun onNullBinding(name: ComponentName?) {
            if (!isCurrentPackageCallback(name)) return
            handleRemoteDrop("OsmAnd returned a null AIDL binder.")
        }
    }

    private fun isCurrentPackageCallback(name: ComponentName?): Boolean {
        val expectedPkg = boundPackage
        return name == null || expectedPkg == null || name.packageName == expectedPkg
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
            val token = teardownSession(emitDisconnected = false, unbindSynchronously = true)
            boundPackage = null
            emitState(
                OsmAndLinkStatus.NOT_INSTALLED,
                null,
                "Install OsmAnd~ (F-Droid) or OsmAnd to stream live navigation.",
                expectedToken = token
            )
            return
        }

        val proxy = aidl
        if (isBound && proxy != null && boundPackage == pkg) {
            isBindingPending = false
            val token = sessionToken.incrementAndGet()
            ipcHandler.post {
                initializeSession(proxy, pkg, token, isFreshBind = false)
            }
            return
        }

        if (isBound && isBindingPending && boundPackage == pkg && proxy == null) {
            return
        }

        val token = sessionToken.incrementAndGet()
        safeUnbind()
        boundPackage = pkg
        emitState(OsmAndLinkStatus.BINDING, pkg, "Connecting to $pkg...", expectedToken = token)

        val bindIntent = Intent(ACTION_AIDL_SERVICE_V2).setPackage(pkg)
        val ok = try {
            context.bindService(bindIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            false
        }
        if (ok) {
            isBound = true
            isBindingPending = true
        } else {
            isBindingPending = false
            safeUnbind()
            emitState(
                OsmAndLinkStatus.DISCONNECTED,
                pkg,
                "Unable to bind to $pkg AIDL service.",
                expectedToken = token
            )
        }
    }

    fun disconnect() {
        teardownSession(emitDisconnected = !isShutdown, unbindSynchronously = isShutdown)
    }

    fun shutdown() {
        if (isShutdown) return
        isShutdown = true
        teardownSession(emitDisconnected = false, unbindSynchronously = true)
        ipcThread.quitSafely()
    }

    private fun teardownSession(
        emitDisconnected: Boolean,
        unbindSynchronously: Boolean = isShutdown
    ): Int {
        isActive = false
        isBindingPending = false
        val token = sessionToken.incrementAndGet()
        val proxy = aidl
        aidl = null
        val pkg = boundPackage
        ipcHandler.removeCallbacks(pollRunnable)

        if (unbindSynchronously) {
            if (proxy != null) {
                ipcHandler.post {
                    val cbId = navCallbackId
                    navCallbackId = -1L
                    lastDirectionInfo = null
                    if (cbId >= 0L) {
                        unregisterCallbackQuietly(proxy, cbId)
                    }
                }
            }
            safeUnbind()
            return token
        }

        ipcHandler.post {
            val cbId = navCallbackId
            navCallbackId = -1L
            lastDirectionInfo = null
            if (proxy != null && cbId >= 0L) {
                unregisterCallbackQuietly(proxy, cbId)
            }
            if (token == sessionToken.get() && !isShutdown) {
                mainHandler.post {
                    if (token == sessionToken.get() && !isShutdown) {
                        safeUnbind()
                        if (emitDisconnected && !isActive) {
                            onState(OsmAndLinkStatus.DISCONNECTED, pkg, "OsmAnd disconnected.")
                        }
                    }
                }
            }
        }
        return token
    }

    private fun initializeSession(
        proxy: IOsmAndAidlInterface,
        pkg: String?,
        token: Int,
        isFreshBind: Boolean
    ) {
        if (!isActive || isShutdown || token != sessionToken.get()) return

        if (isFreshBind) {
            navCallbackId = -1L
            lastDirectionInfo = null
        }

        val appInfo = try {
            proxy.appInfo
        } catch (_: RemoteException) {
            if (token == sessionToken.get()) {
                handleRemoteDrop("OsmAnd IPC error during getAppInfo().", expectedToken = token)
            }
            return
        }

        if (!isActive || isShutdown || token != sessionToken.get()) return

        val hadExistingCallback = navCallbackId >= 0L
        val cbId = if (hadExistingCallback) {
            navCallbackId
        } else {
            try {
                proxy.registerForNavigationUpdates(ANavigationUpdateParams(), aidlCallback)
            } catch (_: RemoteException) {
                if (token == sessionToken.get()) {
                    handleRemoteDrop(
                        "OsmAnd IPC error registering for navigation updates.",
                        expectedToken = token
                    )
                }
                return
            }
        }

        if (!isActive || isShutdown || token != sessionToken.get()) {
            if (!hadExistingCallback && cbId >= 0L) {
                unregisterCallbackQuietly(proxy, cbId)
            }
            return
        }

        if (appInfo == null || cbId < 0L) {
            if (cbId >= 0L) {
                unregisterCallbackQuietly(proxy, cbId)
            }
            navCallbackId = -1L
            if (!isActive || isShutdown || token != sessionToken.get()) return
            emitState(
                OsmAndLinkStatus.PERMISSION_REQUIRED,
                pkg,
                permissionHelpMessage(pkg),
                expectedToken = token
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

    private fun pollAndEmit(token: Int): Boolean {
        val proxy = aidl ?: return false
        if (!isActive || isShutdown || token != sessionToken.get()) return false
        val appInfo = try {
            proxy.appInfo
        } catch (_: RemoteException) {
            if (token == sessionToken.get()) {
                handleRemoteDrop("Lost OsmAnd connection.", expectedToken = token)
            }
            return false
        }
        if (!isActive || isShutdown || token != sessionToken.get()) return false
        val pkg = boundPackage
        if (appInfo == null) {
            val cbId = navCallbackId
            navCallbackId = -1L
            ipcHandler.removeCallbacks(pollRunnable)
            if (cbId >= 0L) {
                unregisterCallbackQuietly(proxy, cbId)
            }
            if (!isActive || isShutdown || token != sessionToken.get()) return false
            emitState(
                OsmAndLinkStatus.PERMISSION_REQUIRED,
                pkg,
                permissionHelpMessage(pkg),
                expectedToken = token
            )
            return false
        }
        val sample = buildSample(appInfo, lastDirectionInfo)
        mainHandler.post {
            if (!isActive || isShutdown || token != sessionToken.get()) return@post
            onSample(sample)
        }
        return true
    }

    private fun handleRemoteDrop(message: String, expectedToken: Int? = null) {
        val droppedToken = if (expectedToken != null) {
            val next = expectedToken + 1
            if (!sessionToken.compareAndSet(expectedToken, next)) {
                return
            }
            next
        } else {
            sessionToken.incrementAndGet()
        }
        val pkg = boundPackage
        aidl = null
        isBindingPending = false
        ipcHandler.removeCallbacks(pollRunnable)
        if (Looper.myLooper() == ipcThread.looper) {
            navCallbackId = -1L
            lastDirectionInfo = null
        } else {
            ipcHandler.post {
                if (droppedToken == sessionToken.get()) {
                    navCallbackId = -1L
                    lastDirectionInfo = null
                }
            }
        }
        val completeDropOnMain = {
            if (droppedToken == sessionToken.get() && !isShutdown) {
                safeUnbind()
                if (isActive) {
                    onState(OsmAndLinkStatus.DISCONNECTED, pkg, message)
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            completeDropOnMain()
        } else {
            mainHandler.post(completeDropOnMain)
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
        isBindingPending = false
        if (!isBound) return
        isBound = false
        try {
            context.unbindService(serviceConnection)
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun emitState(
        status: OsmAndLinkStatus,
        pkg: String?,
        message: String,
        expectedToken: Int? = null
    ) {
        mainHandler.post {
            if (isShutdown) return@post
            if (expectedToken != null && expectedToken != sessionToken.get()) return@post
            onState(status, pkg, message)
        }
    }

    private fun permissionHelpMessage(pkg: String?): String {
        return if (hasPermissionPromptActivity(pkg)) {
            "Tap 'Authorize OsmAnd' to grant Location & Navigation access."
        } else {
            "Open OsmAnd › Menu › Plugins, enable Cluster BLE Companion, then return here."
        }
    }

    @Suppress("DEPRECATION")
    private fun buildSample(appInfo: AppInfoParams, direction: ADirectionInfo?): OsmAndNavSample {
        val turnBundle: Bundle? = appInfo.turnInfo?.apply {
            classLoader = AppInfoParams::class.java.classLoader
        }
        return extractNavSample(
            turnLookup = turnBundle?.let { bundle -> { key -> bundle.get(key) } },
            leftTimeSec = appInfo.leftTime,
            leftDistanceM = appInfo.leftDistance,
            directionDistanceM = direction?.distanceTo ?: -1,
            directionTurnType = direction?.turnType ?: -1,
            isLeftSide = direction?.isLeftSide ?: false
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

        internal fun extractNavSample(
            turnLookup: ((String) -> Any?)?,
            leftTimeSec: Int,
            leftDistanceM: Int,
            directionDistanceM: Int = -1,
            directionTurnType: Int = -1,
            isLeftSide: Boolean = false
        ): OsmAndNavSample {
            val nextType = turnLookup?.invoke(KEY_NEXT_TURN_TYPE) as? String
            val nextDist = turnLookup?.invoke(KEY_NEXT_TURN_DISTANCE) as? Int
            val nextName = turnLookup?.invoke(KEY_NEXT_TURN_NAME) as? String
            val currentName = turnLookup?.invoke(KEY_CURRENT_TURN_NAME) as? String

            val routeActive = (turnLookup != null) ||
                (leftDistanceM > 0) ||
                (leftTimeSec > 0) ||
                (directionDistanceM >= 0 && directionTurnType >= 0)

            return OsmAndNavSample(
                routeActive = routeActive,
                directionDistanceM = directionDistanceM,
                directionTurnType = directionTurnType,
                isLeftSide = isLeftSide,
                nextTurnTypeCode = nextType,
                nextTurnDistanceM = nextDist,
                nextTurnName = nextName,
                currentTurnName = currentName,
                leftTimeSec = leftTimeSec,
                leftDistanceM = leftDistanceM
            )
        }
    }
}
