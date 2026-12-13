package com.phoneperiph.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.phoneperiph.MainActivity
import com.phoneperiph.R
import com.phoneperiph.data.LinkConfigRepository
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.feature.FeatureOrchestrator
import com.phoneperiph.feature.FeatureRegistry
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.PcAudioFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason
import com.phoneperiph.protocol.AuthHelper
import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.protocol.ProtocolException
import com.phoneperiph.session.AuthRateLimiter
import com.phoneperiph.session.ProtocolSession
import com.phoneperiph.session.RttStats
import com.phoneperiph.session.SessionRole
import com.phoneperiph.session.SessionState
import com.phoneperiph.transport.DiscoveredPcEndpoint
import com.phoneperiph.transport.Endpoint
import com.phoneperiph.transport.NetworkInterfaceEnumerator
import com.phoneperiph.transport.NsdAdvertiser
import com.phoneperiph.transport.NsdPcDiscovery
import com.phoneperiph.transport.TcpTransport
import com.phoneperiph.transport.TlsTcpTransport
import com.phoneperiph.transport.Transport
import com.phoneperiph.transport.UsbWakeListener
import com.phoneperiph.transport.classifySessionTransport
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/**
 * Foreground service hosting the PhonePeriph transport/session/feature lifecycle.
 *
 * Manifest declares `connectedDevice|microphone|mediaProjection`, while initial start uses ONLY
 * [ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE] so recording/projection permissions are
 * only required when those specific features are activated.
 */
@AndroidEntryPoint
class LinkService : Service(), MicForegroundController.Host, MediaProjectionForegroundController.Host {

    @Inject lateinit var logBuffer: LogBuffer
    @Inject lateinit var featureRegistry: FeatureRegistry
    @Inject lateinit var featureOrchestrator: FeatureOrchestrator
    @Inject lateinit var repository: LinkConfigRepository
    @Inject lateinit var statusHolder: LinkServiceStatusHolder
    @Inject lateinit var micForegroundController: MicForegroundController
    @Inject lateinit var mediaProjectionForegroundController: MediaProjectionForegroundController
    @Inject lateinit var phoneAudioFeature: PhoneAudioFeature
    @Inject lateinit var overlayActionPromptController: OverlayActionPromptController
    @Inject lateinit var nsdAdvertiser: NsdAdvertiser
    @Inject lateinit var nsdPcDiscovery: NsdPcDiscovery
    @Inject lateinit var usbWakeListener: UsbWakeListener

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var heartbeatJob: Job? = null
    private var listenerJob: Job? = null
    private var reverseConnectorJob: Job? = null
    private var wakeCollectorJob: Job? = null
    private var mdnsCollectorJob: Job? = null
    private var serverSocket: ServerSocket? = null
    private var started = false
    private var destroyed = false
    @Volatile private var autoStopRequested = false
    private var startedAtMs = 0L
    @Volatile private var microphoneFgsActive = false
    @Volatile private var mediaProjectionFgsActive = false
    @Volatile private var foregroundWiuLatched = false
    @Volatile private var cachedPairedPcName: String = ""

    private val autoRecoverRunnable = Runnable {
        if (LinkServiceRecoveryPolicy.shouldRecoverFromOnCreateFallback(
                started = started,
                destroyed = destroyed,
                serviceDesired = isServiceDesired(this)
            )
        ) {
            logBuffer.i(
                TAG,
                "onStartCommand not delivered after service creation; auto-recovering runtime (system_restart_onCreate)"
            )
            recoverRuntimeAfterSystemRestart("system_restart_onCreate")
        }
    }

    private val sessionMutex = Mutex()
    private var activeSession: ProtocolSession? = null
    private var activeSessionPriority: Int = Int.MAX_VALUE
    private var activeSessionIsUsb: Boolean = false
    private var activeSessionLogId: Long? = null
    private var activeSessionMonitorJob: Job? = null
    private var activeSessionClosedSignal: CompletableDeferred<Unit>? = null
    private val authRateLimiter = AuthRateLimiter()
    private val reconnectSignal = Channel<Unit>(capacity = Channel.CONFLATED)
    private val latestUsbWakeLock = Any()
    @Volatile private var latestUsbWakeEndpoint: DiscoveredPcEndpoint? = null
    @Volatile private var latestUsbWakeTimestampMs: Long = 0L
    @Volatile private var pcBusyBackoffActive: Boolean = false

    private sealed interface DialAttemptResult {
        data class Connected(val session: ProtocolSession, val transport: TlsTcpTransport) : DialAttemptResult
        data class Busy(val activePeerName: String?, val rawReason: String) : DialAttemptResult
        data object Failed : DialAttemptResult
    }

    private val lockGuard = Any()
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenReceiverRegistered = false
    private var networkCallbackRegistered = false
    private var tetherReceiverRegistered = false
    private val wifiInterfaceNames = ConcurrentHashMap.newKeySet<String>()
    private val networkTransports = ConcurrentHashMap<Network, String>()
    private val networkInterfaces = ConcurrentHashMap<Network, String>()
    private val networkIpv4s = ConcurrentHashMap<Network, List<String>>()
    @Volatile private var lastConsolidatedActionKey: String? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> logSnapshot("SCREEN_OFF")
                Intent.ACTION_SCREEN_ON -> logSnapshot("SCREEN_ON")
            }
        }
    }

    private val tetherReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_TETHER_STATE_CHANGED) return
            val activeTether = intent.getStringArrayListExtra("tetherArray")
                ?: intent.getStringArrayListExtra("activeArray")
            val ifaces = NetworkInterfaceEnumerator.listUpIpv4Interfaces()
            statusHolder.update { it.copy(localInterfaces = ifaces) }
            logBuffer.i(
                TAG,
                "TETHER_STATE_CHANGED active=${activeTether?.joinToString() ?: "none"} " +
                    "ifaces=${ifaces.joinToString { "${it.name}=${it.ipv4Address}" }.ifEmpty { "none" }}"
            )
            nsdAdvertiser.reregister("tether_state_changed")
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val cm = getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(network)
            val lp = cm?.getLinkProperties(network)
            val transport = classifyNetworkCapabilities(caps)
            val iface = lp?.interfaceName ?: "unknown"
            val ipv4s = extractIpv4Addresses(lp)

            networkTransports[network] = transport
            networkInterfaces[network] = iface
            networkIpv4s[network] = ipv4s
            if (transport == "WIFI" && iface != "unknown") {
                wifiInterfaceNames.add(iface)
            }

            refreshInterfacesStatus()
            logBuffer.i(TAG, "Network available: net=$network transport=$transport iface=$iface ipv4=$ipv4s")
            nsdAdvertiser.reregister("network_available:$transport:$iface")
            nsdPcDiscovery.restart("network_available:$transport:$iface")
            reconnectSignal.trySend(Unit)
        }

        override fun onLost(network: Network) {
            val prevTransport = networkTransports.remove(network) ?: "OTHER"
            val prevIface = networkInterfaces.remove(network) ?: "unknown"
            networkIpv4s.remove(network)
            if (prevTransport == "WIFI") {
                wifiInterfaceNames.remove(prevIface)
            }

            refreshInterfacesStatus()
            logBuffer.i(TAG, "Network lost: net=$network transport=$prevTransport iface=$prevIface")
            nsdAdvertiser.reregister("network_lost:$prevTransport:$prevIface")
            nsdPcDiscovery.restart("network_lost:$prevTransport:$prevIface")
            reconnectSignal.trySend(Unit)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val transport = classifyNetworkCapabilities(networkCapabilities)
            val prev = networkTransports.put(network, transport)
            val iface = networkInterfaces[network]
            if (transport == "WIFI" && iface != null && iface != "unknown") {
                wifiInterfaceNames.add(iface)
            } else if (prev == "WIFI" && transport != "WIFI" && iface != null) {
                wifiInterfaceNames.remove(iface)
            }
            if (prev != null && prev != transport) {
                logBuffer.i(TAG, "Network capabilities changed: net=$network $prev -> $transport iface=${iface ?: "unknown"}")
                nsdAdvertiser.reregister("caps_changed:$transport")
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val iface = linkProperties.interfaceName ?: "unknown"
            val prevIface = networkInterfaces.put(network, iface)
            val transport = networkTransports[network] ?: "OTHER"
            if (transport == "WIFI" && iface != "unknown") {
                wifiInterfaceNames.add(iface)
            }
            val ipv4s = extractIpv4Addresses(linkProperties)
            val prevIpv4s = networkIpv4s.put(network, ipv4s)
            if (prevIface != iface || prevIpv4s != ipv4s) {
                refreshInterfacesStatus()
                logBuffer.i(
                    TAG,
                    "Network link changed: net=$network transport=$transport iface=$iface ipv4=$ipv4s"
                )
                nsdAdvertiser.reregister("link_changed:$transport:$iface")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        ensureNotificationChannel()
        registerScreenReceiver()
        micForegroundController.attach(this)
        mediaProjectionForegroundController.attach(this)
        val desired = isServiceDesired(this)
        logBuffer.i(TAG, "LinkService created (SDK=${Build.VERSION.SDK_INT}, desired=$desired)")
        if (desired) {
            mainHandler.postDelayed(autoRecoverRunnable, AUTO_RECOVER_DELAY_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        mainHandler.removeCallbacks(autoRecoverRunnable)
        val action = intent?.action
        val desired = isServiceDesired(this)
        when (LinkServiceRecoveryPolicy.classifyStartCommand(action, hasIntent = intent != null, serviceDesired = desired)) {
            StartCommandAction.EXPLICIT_STOP -> {
                logBuffer.i(TAG, "Received ACTION_STOP; stopping LinkService")
                markExplicitStop(this)
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            StartCommandAction.STOP_UNWANTED_RESTART -> {
                logBuffer.i(TAG, "Ignoring START_STICKY restart (service was explicitly stopped)")
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            StartCommandAction.RECOVER_SYSTEM_RESTART -> {
                logBuffer.i(TAG, "Received null-intent START_STICKY restart; recovering LinkService runtime")
                recoverRuntimeAfterSystemRestart("system_restart_sticky")
                return START_STICKY
            }
            StartCommandAction.NORMAL_START -> Unit
        }

        setServiceDesired(this, true)
        autoStopRequested = false
        val reason = intent?.getStringExtra(EXTRA_START_REASON) ?: "manual"
        val prewarmMic = intent?.getBooleanExtra(EXTRA_PREWARM_MICROPHONE, false) == true
        if (isForegroundEligibleReason(reason)) {
            foregroundWiuLatched = true
        }
        val startedForeground = enterForegroundForStart(reason, prewarmMic)
        if (!startedForeground) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!started) {
            started = true
            startedAtMs = System.currentTimeMillis()
            startRuntime(reason)
        } else {
            logBuffer.i(TAG, "LinkService already running (reason=$reason, fgs=${currentFgsLabel()})")
        }
        statusHolder.update { it.copy(fgsType = currentFgsLabel()) }
        statusHolder.bumpFgsAck()

        when (action) {
            ACTION_START_MIC -> {
                logBuffer.i(TAG, "Received ACTION_START_MIC reason=$reason interactive=${isScreenInteractive()}")
                serviceScope.launch {
                    featureOrchestrator.setFeatureEnabled(MicFeature.ID, true)
                }
            }
            ACTION_STOP_MIC -> {
                logBuffer.i(TAG, "Received ACTION_STOP_MIC reason=$reason")
                serviceScope.launch {
                    featureOrchestrator.setFeatureEnabled(MicFeature.ID, false)
                }
            }
            ACTION_RETRY_FEATURE -> {
                val featureId = intent.getStringExtra(EXTRA_USER_ACTION_FEATURE) ?: MicFeature.ID
                logBuffer.i(TAG, "Received ACTION_RETRY_FEATURE feature=$featureId reason=$reason")
                serviceScope.launch {
                    featureOrchestrator.retryFeature(featureId, trigger = reason)
                }
            }
            ACTION_MEDIA_PROJECTION_CONSENT -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                logBuffer.i(TAG, "Received ACTION_MEDIA_PROJECTION_CONSENT resultCode=$resultCode hasData=${data != null}")
                if (resultCode == Activity.RESULT_OK && data != null) {
                    serviceScope.launch {
                        try {
                            phoneAudioFeature.onMediaProjectionConsentResult(resultCode, data, reason)
                        } finally {
                            statusHolder.bumpMediaProjectionAck()
                        }
                    }
                } else {
                    statusHolder.bumpMediaProjectionAck()
                }
            }
            ACTION_STOP_PHONE_AUDIO -> {
                logBuffer.i(TAG, "Received ACTION_STOP_PHONE_AUDIO reason=$reason")
                serviceScope.launch {
                    featureOrchestrator.setFeatureEnabled(PhoneAudioFeature.ID, false)
                }
            }
            ACTION_RECONNECT_NOW -> {
                logBuffer.i(TAG, "Received ACTION_RECONNECT_NOW reason=$reason")
                reconnectSignal.trySend(Unit)
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        logBuffer.i(TAG, "onTaskRemoved called (started=$started, desired=${isServiceDesired(this)})")
        super.onTaskRemoved(rootIntent)
    }

    private fun recoverRuntimeAfterSystemRestart(reason: String) {
        if (started || destroyed) return
        val refreshedForeground = enterForegroundBaseType(reason)
        if (!refreshedForeground) {
            logBuffer.w(TAG, "startForeground blocked on $reason; continuing with OS-restored FGS state")
            refreshServiceNotification()
        }
        started = true
        startedAtMs = System.currentTimeMillis()
        startRuntime(reason)
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacks(autoRecoverRunnable)
        logBuffer.i(TAG, "LinkService destroying")
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null) {
                for (offset in 1..9) {
                    nm.cancel(ACTION_NOTIF_BASE_ID + offset)
                }
            }
            lastConsolidatedActionKey = null
        }
        overlayActionPromptController.dismiss()
        micForegroundController.detach(this)
        mediaProjectionForegroundController.detach(this)
        microphoneFgsActive = false
        mediaProjectionFgsActive = false
        foregroundWiuLatched = false
        heartbeatJob?.cancel()
        listenerJob?.cancel()
        reverseConnectorJob?.cancel()
        wakeCollectorJob?.cancel()
        mdnsCollectorJob?.cancel()
        activeSessionMonitorJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        unregisterScreenReceiver()
        unregisterNetworkMonitors()
        nsdAdvertiser.stop()
        nsdPcDiscovery.stop()
        usbWakeListener.stop()
        releaseLocks()

        val oldSession = activeSession
        activeSession = null
        val logId = activeSessionLogId
        activeSessionLogId = null
        serviceScope.launch {
            withContext(NonCancellable) {
                if (oldSession != null) {
                    runCatching { oldSession.sendByeAndClose("service_stopped") }
                }
                runCatching { featureOrchestrator.onSessionDisconnected(preserveMediaProjection = false) }
                    .onFailure { logBuffer.e(TAG, "Failed stopping features", it) }
                if (logId != null) {
                    val avgRtt = oldSession?.rttStats?.value?.avgMs
                    runCatching { repository.recordServiceSessionEnd(logId, avgRtt) }
                        .onFailure { logBuffer.e(TAG, "Failed closing SessionLog id=$logId", it) }
                }
            }
        }.invokeOnCompletion {
            serviceScope.cancel()
        }

        statusHolder.update {
            LinkServiceStatus(
                running = false,
                startReason = null,
                fgsType = "none",
                listeningPort = null,
                sessionState = SessionState.Idle,
                peerEndpoint = null,
                activeTransport = null,
                mdnsServiceName = null,
                rttStats = RttStats(),
                localInterfaces = NetworkInterfaceEnumerator.listUpIpv4Interfaces(),
                wifiLockHeld = false,
                wifiLockMode = "none",
                wakeLockHeld = false,
                wakeLockMode = "none",
                screenInteractive = isScreenInteractive(),
                ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
                uptimeSeconds = 0L
            )
        }
        started = false
        PhonePeriphTileService.requestUpdate(this)
        super.onDestroy()
    }

    private fun stopSelfCleanly(reason: String) {
        if (destroyed || autoStopRequested) return
        autoStopRequested = true
        logBuffer.i(TAG, "Auto-stopping LinkService ($reason)")
        markExplicitStop(this)
        mainHandler.post {
            if (!destroyed) {
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun refreshServiceNotification() {
        if (destroyed || autoStopRequested) return
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun currentFgsType(): Int {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (microphoneFgsActive) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (mediaProjectionFgsActive) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        return type
    }

    private fun currentFgsLabel(): String = buildList {
        add("connectedDevice")
        if (microphoneFgsActive) add("microphone")
        if (mediaProjectionFgsActive) add("mediaProjection")
    }.joinToString("|")

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun enterForegroundForStart(reason: String, prewarmMic: Boolean): Boolean {
        if (prewarmMic && !microphoneFgsActive && hasRecordAudioPermission()) {
            microphoneFgsActive = true
            if (enterForegroundBaseType("${reason}_prewarm_mic")) {
                return true
            }
            microphoneFgsActive = false
            logBuffer.w(TAG, "Pre-warmed microphone FGS failed on start (reason=$reason); falling back to connectedDevice")
            return enterForegroundBaseType("${reason}_fallback_base")
        }
        return enterForegroundBaseType(reason)
    }

    private fun enterForegroundBaseType(reason: String): Boolean {
        val fgsType = currentFgsType()
        val label = currentFgsLabel()
        val notification = buildNotification()
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                fgsType
            )
            logBuffer.i(TAG, "startForeground succeeded with type=$label reason=$reason")
            true
        } catch (t: Throwable) {
            logBuffer.e(TAG, "startForeground($label) failed reason=$reason: ${t::class.java.name}: ${t.message}", t)
            false
        }
    }

    override fun promoteToMicrophone(reason: String): Result<Unit> {
        val interactive = isScreenInteractive()
        if (microphoneFgsActive) {
            val label = currentFgsLabel()
            refreshServiceNotification()
            statusHolder.update { it.copy(fgsType = label) }
            logBuffer.i(
                TAG,
                "FGS promote(microphone) already active (prewarmed) path=$reason type=$label interactive=$interactive"
            )
            return Result.success(Unit)
        }
        microphoneFgsActive = true
        val fgsType = currentFgsType()
        val label = currentFgsLabel()
        val notification = buildNotification()
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                fgsType
            )
            foregroundWiuLatched = true
            statusHolder.update { it.copy(fgsType = label) }
            logBuffer.i(
                TAG,
                "FGS promote(microphone) SUCCEEDED path=$reason type=$label interactive=$interactive"
            )
            Result.success(Unit)
        } catch (t: Throwable) {
            microphoneFgsActive = false
            logBuffer.e(
                TAG,
                "FGS promote(microphone) FAILED path=$reason interactive=$interactive: ${t::class.java.name}: ${t.message}",
                t
            )
            Result.failure(t)
        }
    }

    override fun demoteFromMicrophone(reason: String) {
        if (!microphoneFgsActive) return
        microphoneFgsActive = false
        val fgsType = currentFgsType()
        val label = currentFgsLabel()
        val notification = buildNotification()
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                fgsType
            )
            statusHolder.update { it.copy(fgsType = label) }
            logBuffer.i(TAG, "FGS demote(microphone -> $label) succeeded reason=$reason")
        }.onFailure { t ->
            logBuffer.w(TAG, "FGS demote(microphone -> $label) failed reason=$reason: ${t.message}")
        }
    }

    override fun promoteToMediaProjection(reason: String): Result<Unit> {
        val interactive = isScreenInteractive()
        if (mediaProjectionFgsActive) {
            val label = currentFgsLabel()
            refreshServiceNotification()
            statusHolder.update { it.copy(fgsType = label) }
            logBuffer.i(
                TAG,
                "FGS promote(mediaProjection) already active path=$reason type=$label interactive=$interactive"
            )
            return Result.success(Unit)
        }
        mediaProjectionFgsActive = true
        val fgsType = currentFgsType()
        val label = currentFgsLabel()
        val notification = buildNotification()
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                fgsType
            )
            statusHolder.update { it.copy(fgsType = label) }
            logBuffer.i(
                TAG,
                "FGS promote(mediaProjection) SUCCEEDED path=$reason type=$label interactive=$interactive"
            )
            Result.success(Unit)
        } catch (t: Throwable) {
            mediaProjectionFgsActive = false
            logBuffer.e(
                TAG,
                "FGS promote(mediaProjection) FAILED path=$reason interactive=$interactive: ${t::class.java.name}: ${t.message}",
                t
            )
            Result.failure(t)
        }
    }

    override fun demoteFromMediaProjection(reason: String) {
        if (!mediaProjectionFgsActive) return
        mediaProjectionFgsActive = false
        val fgsType = currentFgsType()
        val label = currentFgsLabel()
        val notification = buildNotification()
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                fgsType
            )
            statusHolder.update { it.copy(fgsType = label) }
            logBuffer.i(TAG, "FGS demote(mediaProjection -> $label) succeeded reason=$reason")
        }.onFailure { t ->
            logBuffer.w(TAG, "FGS demote(mediaProjection -> $label) failed reason=$reason: ${t.message}")
        }
    }

    private fun startRuntime(reason: String) {
        val ifaces = NetworkInterfaceEnumerator.listUpIpv4Interfaces()
        statusHolder.update {
            it.copy(
                running = true,
                startReason = reason,
                fgsType = currentFgsLabel(),
                listeningPort = null,
                sessionState = SessionState.Idle,
                localInterfaces = ifaces,
                screenInteractive = isScreenInteractive(),
                ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
                uptimeSeconds = 0L
            )
        }
        logBuffer.i(
            TAG,
            "Local IPv4 interfaces: ${ifaces.joinToString { "${it.name}=${it.ipv4Address}${if (it.isUsbTether) "(USB)" else ""}" }.ifEmpty { "none" }}"
        )

        registerNetworkMonitors()
        startReverseDiscoveryAndConnector()
        PhonePeriphTileService.requestUpdate(this)

        serviceScope.launch {
            val deviceId = repository.getOrCreateDeviceId()
            nsdAdvertiser.start(deviceId, TcpTransport.DEFAULT_PORT)
            nsdAdvertiser.registeredServiceName.collect { svcName ->
                statusHolder.update { it.copy(mdnsServiceName = svcName) }
            }
        }

        serviceScope.launch {
            featureOrchestrator.initialize()
            syncLocksWithActiveFeatures()
            logSnapshot("SERVICE_STARTED($reason)")
        }

        serviceScope.launch {
            combine(
                featureOrchestrator.localStates,
                featureOrchestrator.settings,
                featureOrchestrator.isConnected,
                statusHolder.status.map { it.quickStartActive to it.mainActivityResumed }.distinctUntilChanged(),
            ) { states, settings, connected, uiFlags ->
                Triple(states, settings, Triple(connected, uiFlags.first, uiFlags.second))
            }.collect { (states, settings, flags) ->
                val (connected, quickStartActive, mainActivityResumed) = flags
                syncLocksWithActiveFeatures()
                syncNeedsUserActionNotifications(states, quickStartActive, mainActivityResumed)
                refreshServiceNotification()
                if (connected && !quickStartActive) {
                    if (!settings.micEnabled &&
                        states[MicFeature.ID] == FeatureState.Off &&
                        microphoneFgsActive
                    ) {
                        demoteFromMicrophone("mic_disabled_in_settings")
                    }
                    if (!settings.phoneAudioEnabled &&
                        states[PhoneAudioFeature.ID] == FeatureState.Off &&
                        (mediaProjectionFgsActive || phoneAudioFeature.hasActiveProjection())
                    ) {
                        phoneAudioFeature.stop()
                    }
                }
            }
        }

        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                syncLocksWithActiveFeatures()
                logSnapshot("HEARTBEAT")
            }
        }
    }

    private fun startReverseDiscoveryAndConnector() {
        nsdPcDiscovery.start()
        usbWakeListener.start(
            secretProvider = {
                kotlinx.coroutines.runBlocking {
                    val s = repository.getDefaultDevice()?.secret.orEmpty().trim()
                    if (s.isEmpty()) null else runCatching { AuthHelper.decodeSecretBase64(s) }.getOrNull()
                }
            },
            expectedPcDeviceIdProvider = {
                kotlinx.coroutines.runBlocking {
                    repository.getLocalAppConfig().pcDeviceId
                }
            }
        )

        wakeCollectorJob?.cancel()
        wakeCollectorJob = serviceScope.launch {
            usbWakeListener.wakeEndpoints.collect { ep ->
                val changed = synchronized(latestUsbWakeLock) {
                    val prev = latestUsbWakeEndpoint
                    latestUsbWakeEndpoint = ep
                    latestUsbWakeTimestampMs = System.currentTimeMillis()
                    prev?.host != ep.host || prev.port != ep.port
                }
                if (changed) {
                    logBuffer.i(TAG, "USB wake beacon verified: PC at ${ep.host}:${ep.port}")
                }
                if (changed || !pcBusyBackoffActive) {
                    reconnectSignal.trySend(Unit)
                }
            }
        }

        mdnsCollectorJob?.cancel()
        mdnsCollectorJob = serviceScope.launch {
            nsdPcDiscovery.endpoints.collect { list ->
                if (list.isNotEmpty() && activeSession == null) {
                    reconnectSignal.trySend(Unit)
                }
            }
        }

        reverseConnectorJob?.cancel()
        reverseConnectorJob = serviceScope.launch(Dispatchers.IO) {
            runReverseConnectorLoop()
        }
    }

    private suspend fun runReverseConnectorLoop() {
        var backoffMs = 1_000L
        val maxBackoffMs = 5_000L
        var lastBusyLabel: String? = null
        var disconnectedSinceElapsedMs: Long? = SystemClock.elapsedRealtime()

        while (serviceScope.isActive && !autoStopRequested) {
            val cfg = repository.getLocalAppConfig()
            cachedPairedPcName = cfg.pcName.trim()
            val secretStr = repository.getDefaultDevice()?.secret.orEmpty().trim()
            val pinnedFp = cfg.pinnedCertFingerprint.trim()
            savePairedFlag(this@LinkService, secretStr.isNotEmpty() && pinnedFp.isNotEmpty())

            if (secretStr.isEmpty() || pinnedFp.isEmpty()) {
                disconnectedSinceElapsedMs = null
                pcBusyBackoffActive = false
                lastBusyLabel = null
                if (cfg.allowLegacyPlaintext && listenerJob?.isActive != true) {
                    statusHolder.update {
                        it.copy(
                            listeningPort = TcpTransport.DEFAULT_PORT,
                            connectionMode = "Legacy Listener",
                            pinnedFingerprintShort = null
                        )
                    }
                    listenerJob = serviceScope.launch(Dispatchers.IO) { runTcpListener() }
                } else {
                    statusHolder.update {
                        it.copy(
                            listeningPort = null,
                            connectionMode = "Unpaired (scan QR)",
                            pinnedFingerprintShort = null
                        )
                    }
                }
                reconnectSignal.receive()
                continue
            }

            if (disconnectedSinceElapsedMs == null) {
                disconnectedSinceElapsedMs = SystemClock.elapsedRealtime()
            }

            // Paired mode: stop legacy plaintext listener if it was running.
            if (listenerJob?.isActive == true) {
                listenerJob?.cancel()
                runCatching { serverSocket?.close() }
                serverSocket = null
            }

            val secretBytes = runCatching { AuthHelper.decodeSecretBase64(secretStr) }.getOrNull()
            if (secretBytes == null) {
                pcBusyBackoffActive = false
                lastBusyLabel = null
                statusHolder.update { it.copy(connectionMode = "Invalid secret") }
                withTimeoutOrNull(3_000L) { reconnectSignal.receive() }
                continue
            }

            if (!pcBusyBackoffActive) {
                statusHolder.update {
                    it.copy(
                        listeningPort = null,
                        connectionMode = "Reverse TLS",
                        pinnedFingerprintShort = pinnedFp.take(12)
                    )
                }
            }

            val candidates = buildReverseCandidates(cfg)
            if (candidates.isEmpty()) {
                if (LinkServiceRecoveryPolicy.hasExceededDisconnectedTimeout(
                        disconnectedSinceElapsedMs,
                        SystemClock.elapsedRealtime()
                    )
                ) {
                    logBuffer.i(
                        TAG,
                        "PC unreachable for ${LinkServiceRecoveryPolicy.DEFAULT_DISCONNECTED_AUTO_STOP_MS / 1000}s; auto-stopping LinkService"
                    )
                    stopSelfCleanly("pc_unreachable_timeout")
                    return
                }
                withTimeoutOrNull(backoffMs) { reconnectSignal.receive() }
                backoffMs = minOf(maxBackoffMs, backoffMs * 2)
                continue
            }

            var connectedOk = false
            var busyHit = false
            for (candidate in candidates) {
                if (!serviceScope.isActive || autoStopRequested) break
                when (val attempt = tryDialPinnedTls(candidate, pinnedFp, secretBytes)) {
                    is DialAttemptResult.Connected -> {
                        val (session, transport) = attempt
                        disconnectedSinceElapsedMs = null
                        pcBusyBackoffActive = false
                        lastBusyLabel = null
                        backoffMs = 1_000L
                        connectedOk = true
                        statusHolder.update {
                            it.copy(
                                listeningPort = null,
                                connectionMode = "Reverse TLS",
                                pinnedFingerprintShort = pinnedFp.take(12)
                            )
                        }
                        val closedDeferred = activateSession(
                            candidateSession = session,
                            transport = transport,
                            remoteIp = candidate.host,
                            priority = candidate.priority,
                            isUsbOverride = candidate.source == "usb-wake",
                            labelPrefix = candidate.source
                        )
                        repository.saveLastSuccessfulPcHost(candidate.host)
                        monitorConnectedReverseSession(session, closedDeferred, pinnedFp, secretBytes)

                        val closedReason = (session.state.value as? SessionState.Closed)?.reason.orEmpty()
                        if (LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose(closedReason)) {
                            logBuffer.i(TAG, "PC shut down ($closedReason); auto-stopping LinkService")
                            stopSelfCleanly("pc_shutdown")
                            return
                        }

                        disconnectedSinceElapsedMs = SystemClock.elapsedRealtime()
                        if (closedReason.contains(ProtocolConstants.BYE_REASON_SWITCHED_TO_OTHER_DEVICE)) {
                            logBuffer.i(TAG, "PC switched to another device; pausing reconnect for ${BUSY_RETRY_INTERVAL_MS / 1000}s")
                            withTimeoutOrNull(BUSY_RETRY_INTERVAL_MS) { reconnectSignal.receive() }
                        }
                        break
                    }
                    is DialAttemptResult.Busy -> {
                        pcBusyBackoffActive = true
                        busyHit = true
                        backoffMs = BUSY_RETRY_INTERVAL_MS
                        val busyLabel = if (!attempt.activePeerName.isNullOrBlank()) {
                            "PC busy (${attempt.activePeerName})"
                        } else {
                            "PC busy"
                        }
                        statusHolder.update {
                            it.copy(
                                listeningPort = null,
                                connectionMode = busyLabel,
                                pinnedFingerprintShort = pinnedFp.take(12),
                                sessionState = SessionState.Closed(attempt.rawReason)
                            )
                        }
                        if (busyLabel != lastBusyLabel) {
                            lastBusyLabel = busyLabel
                            logBuffer.i(TAG, "$busyLabel; standing by (retry every ${BUSY_RETRY_INTERVAL_MS / 1000}s)")
                            refreshServiceNotification()
                        }
                        break
                    }
                    DialAttemptResult.Failed -> Unit
                }
            }

            if (!serviceScope.isActive || autoStopRequested) break
            if (!connectedOk) {
                if (!busyHit && pcBusyBackoffActive) {
                    pcBusyBackoffActive = false
                    lastBusyLabel = null
                    statusHolder.update { it.copy(connectionMode = "Reverse TLS") }
                }
                if (!busyHit && LinkServiceRecoveryPolicy.hasExceededDisconnectedTimeout(
                        disconnectedSinceElapsedMs,
                        SystemClock.elapsedRealtime()
                    )
                ) {
                    logBuffer.i(
                        TAG,
                        "PC unreachable for ${LinkServiceRecoveryPolicy.DEFAULT_DISCONNECTED_AUTO_STOP_MS / 1000}s; auto-stopping LinkService"
                    )
                    stopSelfCleanly("pc_unreachable_timeout")
                    return
                }
                val waitMs = if (busyHit) BUSY_RETRY_INTERVAL_MS else backoffMs
                withTimeoutOrNull(waitMs) { reconnectSignal.receive() }
                if (!busyHit) {
                    backoffMs = minOf(maxBackoffMs, backoffMs * 2)
                }
            }
        }
    }

    private suspend fun monitorConnectedReverseSession(
        session: ProtocolSession,
        closedDeferred: CompletableDeferred<Unit>,
        pinnedFp: String,
        secretBytes: ByteArray,
    ) {
        while (serviceScope.isActive && activeSession === session && !closedDeferred.isCompleted) {
            val wakeArrived = withTimeoutOrNull(2_000L) {
                kotlinx.coroutines.selects.select<Boolean> {
                    closedDeferred.onJoin { false }
                    reconnectSignal.onReceive { true }
                }
            } ?: true

            if (closedDeferred.isCompleted || activeSession !== session) break
            if (!wakeArrived) continue

            // Check if we can seamlessly migrate from Wi-Fi (priority > 1) to USB wake (priority == 1).
            if (activeSessionPriority > 1) {
                val usbEp = synchronized(latestUsbWakeLock) {
                    val ep = latestUsbWakeEndpoint
                    val fresh = (System.currentTimeMillis() - latestUsbWakeTimestampMs) <= 10_000L
                    if (ep != null && fresh) ep else null
                }
                if (usbEp != null) {
                    logBuffer.i(TAG, "USB wake detected while on priority=$activeSessionPriority; dialing ${usbEp.host}:${usbEp.port} for seamless TLS handover")
                    val migrated = tryDialPinnedTls(usbEp, pinnedFp, secretBytes)
                    if (migrated is DialAttemptResult.Connected) {
                        val (newSession, newTransport) = migrated
                        val nextClosed = activateSession(
                            candidateSession = newSession,
                            transport = newTransport,
                            remoteIp = usbEp.host,
                            priority = 1,
                            isUsbOverride = true,
                            labelPrefix = "tls-usb"
                        )
                        // Continue monitoring the new USB session!
                        monitorConnectedReverseSession(newSession, nextClosed, pinnedFp, secretBytes)
                        return
                    }
                }
            }
        }
    }

    private fun buildReverseCandidates(cfg: com.phoneperiph.data.LocalAppConfig): List<DiscoveredPcEndpoint> {
        val list = ArrayList<DiscoveredPcEndpoint>()
        val seen = HashSet<String>()

        val usbEp = synchronized(latestUsbWakeLock) {
            val ep = latestUsbWakeEndpoint
            val fresh = (System.currentTimeMillis() - latestUsbWakeTimestampMs) <= 10_000L
            if (ep != null && fresh) ep else null
        }
        if (usbEp != null && seen.add("${usbEp.host}:${usbEp.port}")) {
            list.add(usbEp)
        }

        val port = cfg.pcPort.takeIf { it in 1..65535 } ?: ProtocolConstants.DEFAULT_PC_TLS_PORT
        val savedHosts = buildList {
            if (cfg.host.isNotBlank()) add(cfg.host.trim())
            for (h in cfg.pcHosts) {
                val trimmed = h.trim()
                if (trimmed.isNotEmpty() && trimmed !in this) add(trimmed)
            }
        }
        for (h in savedHosts) {
            if (seen.add("$h:$port")) {
                list.add(
                    DiscoveredPcEndpoint(
                        host = h,
                        port = port,
                        deviceId = cfg.pcDeviceId.takeIf { it.isNotBlank() },
                        serviceName = cfg.pcName.ifBlank { "PC" },
                        source = "tls-saved",
                        priority = 2
                    )
                )
            }
        }

        for (mdnsEp in nsdPcDiscovery.endpoints.value) {
            if (cfg.pcDeviceId.isNotBlank() &&
                mdnsEp.deviceId != null &&
                mdnsEp.deviceId != cfg.pcDeviceId
            ) {
                continue
            }
            if (seen.add("${mdnsEp.host}:${mdnsEp.port}")) {
                list.add(mdnsEp)
            }
        }
        return list
    }

    private suspend fun tryDialPinnedTls(
        candidate: DiscoveredPcEndpoint,
        pinnedFp: String,
        secretBytes: ByteArray,
    ): DialAttemptResult {
        val transport = TlsTcpTransport(expectedFingerprintHex = pinnedFp)
        var session: ProtocolSession? = null
        return try {
            transport.open(Endpoint(candidate.host, candidate.port, TlsTcpTransport.ID))
            val localDeviceId = repository.getOrCreateDeviceId()
            val localDeviceName = Build.MODEL ?: "Android"
            session = ProtocolSession(
                transport = transport,
                role = SessionRole.INITIATOR,
                localDeviceId = localDeviceId,
                localDeviceName = localDeviceName,
                secretBytes = secretBytes,
                log = { level, tag, msg ->
                    when (level) {
                        'E' -> logBuffer.e(tag, msg)
                        'W' -> logBuffer.w(tag, msg)
                        'D' -> logBuffer.d(tag, msg)
                        else -> logBuffer.i(tag, msg)
                    }
                },
                parentScope = serviceScope
            )
            if (!session.startAndAuthenticate()) {
                val failReason = session.peerAuthFailReason
                runCatching { session.close("auth_failed") }
                if (ProtocolConstants.isBusyAuthFailReason(failReason)) {
                    DialAttemptResult.Busy(
                        activePeerName = ProtocolConstants.extractBusyPeerName(failReason),
                        rawReason = failReason!!
                    )
                } else {
                    DialAttemptResult.Failed
                }
            } else {
                DialAttemptResult.Connected(session, transport)
            }
        } catch (t: Throwable) {
            logBuffer.d(TAG, "Reverse TLS dial ${candidate.host}:${candidate.port} (${candidate.source}) failed: ${t.message}")
            runCatching { session?.close("dial_failed") }
            runCatching { transport.close() }
            DialAttemptResult.Failed
        }
    }

    private suspend fun runTcpListener() {
        val ss = try {
            TcpTransport.bindListener(TcpTransport.DEFAULT_PORT)
        } catch (t: Throwable) {
            logBuffer.e(TAG, "Failed to bind TCP listener on 0.0.0.0:${TcpTransport.DEFAULT_PORT}", t)
            return
        }
        serverSocket = ss
        logBuffer.i(TAG, "TCP listener bound on 0.0.0.0:${TcpTransport.DEFAULT_PORT}")

        try {
            while (serviceScope.isActive && !ss.isClosed) {
                val clientSocket = try {
                    ss.accept()
                } catch (_: SocketException) {
                    break
                }
                val remoteIp = clientSocket.inetAddress?.hostAddress ?: "unknown"
                if (authRateLimiter.isBlocked(remoteIp)) {
                    logBuffer.w(TAG, "Rate-limited inbound connection from $remoteIp")
                    runCatching { clientSocket.close() }
                    continue
                }
                logBuffer.i(TAG, "Accepted TCP connection from $remoteIp:${clientSocket.port}")
                serviceScope.launch {
                    handleInboundConnection(TcpTransport(existingSocket = clientSocket), remoteIp)
                }
            }
        } finally {
            runCatching { ss.close() }
            if (serverSocket === ss) serverSocket = null
        }
    }

    private suspend fun handleInboundConnection(transport: TcpTransport, remoteIp: String) {
        val secretStr = repository.getDefaultDevice()?.secret.orEmpty()
        val secretBytes = try {
            if (secretStr.isBlank()) throw ProtocolException("Secret not configured")
            AuthHelper.decodeSecretBase64(secretStr.trim())
        } catch (t: Throwable) {
            logBuffer.w(TAG, "Rejecting $remoteIp: invalid or missing secret (${t.message})")
            runCatching { transport.close() }
            return
        }

        val localDeviceId = repository.getOrCreateDeviceId()
        val localDeviceName = Build.MODEL ?: "Android"

        val candidateSession = ProtocolSession(
            transport = transport,
            role = SessionRole.RESPONDER,
            localDeviceId = localDeviceId,
            localDeviceName = localDeviceName,
            secretBytes = secretBytes,
            log = { level, tag, msg ->
                when (level) {
                    'E' -> logBuffer.e(tag, msg)
                    'W' -> logBuffer.w(tag, msg)
                    'D' -> logBuffer.d(tag, msg)
                    else -> logBuffer.i(tag, msg)
                }
            },
            parentScope = serviceScope,
            onAuthFailed = { reason ->
                val blocked = authRateLimiter.recordFailure(remoteIp)
                if (blocked) {
                    logBuffer.w(TAG, "IP $remoteIp rate-limited after repeated auth failures ($reason)")
                }
            },
            peerAdmissionValidator = { peerDeviceId, _ ->
                val current = activeSession?.state?.value as? SessionState.Authenticated
                if (current != null && current.peerDeviceId.isNotEmpty() && current.peerDeviceId != peerDeviceId) {
                    ProtocolConstants.formatBusyAuthFailReason(current.peerName)
                } else {
                    null
                }
            }
        )

        val authenticated = candidateSession.startAndAuthenticate()
        if (!authenticated) {
            runCatching { candidateSession.close("auth_failed") }
            return
        }

        authRateLimiter.recordSuccess(remoteIp)
        activateSession(
            candidateSession = candidateSession,
            transport = transport,
            remoteIp = remoteIp,
            priority = 2,
            isUsbOverride = false,
            labelPrefix = "legacy"
        )
    }

    private suspend fun activateSession(
        candidateSession: ProtocolSession,
        transport: Transport,
        remoteIp: String,
        priority: Int,
        isUsbOverride: Boolean,
        labelPrefix: String,
    ): CompletableDeferred<Unit> {
        val localIp = transport.localIp ?: "unknown"
        val ifaces = NetworkInterfaceEnumerator.listUpIpv4Interfaces()
        val transportInfo = classifySessionTransport(localIp, ifaces, wifiInterfaceNames)
        val isUsb = isUsbOverride || transportInfo.transportType == "USB tether"
        val resolvedType = if (isUsb) "USB tether" else transportInfo.transportType
        val scheme = if (transport.tlsProtocol != null) "tls" else "tcp"
        val transportLabel = when {
            isUsb -> "$scheme-usb(${transportInfo.interfaceName})"
            resolvedType == "WIFI" -> "$scheme-wifi(${transportInfo.interfaceName})"
            else -> "$scheme(${transportInfo.interfaceName})"
        }
        val activeTransportDisplay = "$resolvedType (${transportInfo.interfaceName}, $labelPrefix)"

        logBuffer.i(
            TAG,
            "Session ${candidateSession.sessionId} carried by transport=$resolvedType " +
                "interface=${transportInfo.interfaceName} localIp=$localIp remoteIp=$remoteIp tls=${transport.tlsProtocol ?: "none"}"
        )

        val closedDeferred = CompletableDeferred<Unit>()
        var rejectedByBusyName: String? = null
        sessionMutex.withLock {
            val oldSession = activeSession
            val oldAuth = oldSession?.state?.value as? SessionState.Authenticated
            val newAuth = candidateSession.state.value as? SessionState.Authenticated
            if (labelPrefix == "legacy" &&
                oldAuth != null &&
                newAuth != null &&
                oldAuth.peerDeviceId.isNotEmpty() &&
                oldAuth.peerDeviceId != newAuth.peerDeviceId
            ) {
                rejectedByBusyName = oldAuth.peerName.ifBlank { "another device" }
            } else {
                val oldLogId = activeSessionLogId
                val oldClosedDeferred = activeSessionClosedSignal
                activeSessionMonitorJob?.cancel()

                activeSession = candidateSession
                activeSessionPriority = priority
                activeSessionIsUsb = isUsb
                activeSessionClosedSignal = closedDeferred
                activeSessionLogId = runCatching {
                    repository.recordServiceSessionStart(transport = transportLabel)
                }.onFailure {
                    logBuffer.e(TAG, "Failed inserting SessionLog", it)
                }.getOrNull()

                statusHolder.update {
                    it.copy(
                        sessionState = candidateSession.state.value,
                        peerEndpoint = remoteIp,
                        activeTransport = activeTransportDisplay,
                        tlsProtocol = transport.tlsProtocol,
                        udpActive = candidateSession.isUdpActive,
                        rttStats = candidateSession.rttStats.value
                    )
                }
                val peerDisplayName = newAuth?.peerName?.ifBlank { "PC" } ?: "PC"
                if (peerDisplayName.isNotBlank()) cachedPairedPcName = peerDisplayName
                refreshServiceNotification()
                PhonePeriphTileService.requestUpdate(this@LinkService)

                // Re-attach features to the new session before closing the old session so active
                // audio streams and MediaProjection consent migrate seamlessly without stopping.
                runCatching {
                    if (oldSession != null) {
                        featureOrchestrator.onSessionMigrated(candidateSession)
                    } else {
                        featureOrchestrator.onSessionAuthenticated(candidateSession)
                    }
                }.onFailure { logBuffer.e(TAG, "Failed orchestrating features on new session", it) }
                syncLocksWithActiveFeatures()

                if (oldSession != null) {
                    logBuffer.i(
                        TAG,
                        "Seamless handover: closing old session ${oldSession.sessionId} after attaching ${candidateSession.sessionId}"
                    )
                    val byeReason = if (isUsb) "migrated_to_usb" else "replaced_by_new_session"
                    runCatching { oldSession.sendByeAndClose(byeReason) }
                    oldClosedDeferred?.complete(Unit)
                    if (oldLogId != null) {
                        runCatching {
                            repository.recordServiceSessionEnd(oldLogId, oldSession.rttStats.value.avgMs)
                        }
                    }
                }

                activeSessionMonitorJob = serviceScope.launch {
                    launch {
                        candidateSession.rttStats.collect { stats ->
                            statusHolder.update { st ->
                                if (activeSession === candidateSession) {
                                    st.copy(rttStats = stats, udpActive = candidateSession.isUdpActive)
                                } else {
                                    st
                                }
                            }
                        }
                    }
                    candidateSession.state.collect { sessState ->
                        statusHolder.update { st ->
                            if (activeSession === candidateSession) {
                                st.copy(sessionState = sessState, udpActive = candidateSession.isUdpActive)
                            } else {
                                st
                            }
                        }
                        if (sessState is SessionState.Closed) {
                            closedDeferred.complete(Unit)
                            onSessionClosed(candidateSession)
                        }
                    }
                }
            }
        }
        if (rejectedByBusyName != null) {
            logBuffer.i(TAG, "Rejecting inbound legacy session ${candidateSession.sessionId}; busy with $rejectedByBusyName")
            runCatching { candidateSession.sendByeAndClose(ProtocolConstants.formatBusyAuthFailReason(rejectedByBusyName)) }
            closedDeferred.complete(Unit)
        }
        return closedDeferred
    }

    private suspend fun onSessionClosed(closedSession: ProtocolSession) {
        sessionMutex.withLock {
            if (activeSession !== closedSession) return
            activeSession = null
            activeSessionPriority = Int.MAX_VALUE
            activeSessionIsUsb = false
            activeSessionClosedSignal?.complete(Unit)
            activeSessionClosedSignal = null
            val logId = activeSessionLogId
            activeSessionLogId = null

            val closedReason = (closedSession.state.value as? SessionState.Closed)?.reason
            val willAutoStop = LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose(closedReason)
            runCatching { featureOrchestrator.onSessionDisconnected(preserveMediaProjection = !willAutoStop) }
            syncLocksWithActiveFeatures()
            if (logId != null) {
                runCatching {
                    repository.recordServiceSessionEnd(logId, closedSession.rttStats.value.avgMs)
                }.onFailure {
                    logBuffer.e(TAG, "Failed closing SessionLog id=$logId", it)
                }
            }
            statusHolder.update {
                it.copy(
                    sessionState = closedSession.state.value,
                    peerEndpoint = null,
                    activeTransport = null,
                    tlsProtocol = null,
                    udpActive = false
                )
            }
            if (willAutoStop) {
                stopSelfCleanly("pc_shutdown")
            } else {
                refreshServiceNotification()
                PhonePeriphTileService.requestUpdate(this@LinkService)
            }
        }
    }

    private fun registerNetworkMonitors() {
        if (!networkCallbackRegistered) {
            val cm = getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                runCatching {
                    val request = NetworkRequest.Builder().build()
                    cm.registerNetworkCallback(request, networkCallback)
                    networkCallbackRegistered = true
                    logBuffer.i(TAG, "Registered ConnectivityManager.NetworkCallback")
                }.onFailure { t ->
                    logBuffer.w(TAG, "Failed registering NetworkCallback: ${t.message}")
                }
            }
        }
        if (!tetherReceiverRegistered) {
            runCatching {
                val filter = IntentFilter(ACTION_TETHER_STATE_CHANGED)
                ContextCompat.registerReceiver(
                    this,
                    tetherReceiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                tetherReceiverRegistered = true
            }.onFailure { t ->
                logBuffer.w(TAG, "Failed registering TETHER_STATE_CHANGED receiver: ${t.message}")
            }
        }
    }

    private fun unregisterNetworkMonitors() {
        if (networkCallbackRegistered) {
            val cm = getSystemService(ConnectivityManager::class.java)
            runCatching { cm?.unregisterNetworkCallback(networkCallback) }
            networkCallbackRegistered = false
        }
        if (tetherReceiverRegistered) {
            runCatching { unregisterReceiver(tetherReceiver) }
            tetherReceiverRegistered = false
        }
        networkTransports.clear()
        networkInterfaces.clear()
        networkIpv4s.clear()
        wifiInterfaceNames.clear()
    }

    private fun refreshInterfacesStatus() {
        val ifaces = NetworkInterfaceEnumerator.listUpIpv4Interfaces()
        statusHolder.update { it.copy(localInterfaces = ifaces) }
    }

    private fun classifyNetworkCapabilities(caps: NetworkCapabilities?): String {
        if (caps == null) return "OTHER"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_USB) -> "USB tether"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            else -> "OTHER"
        }
    }

    private fun extractIpv4Addresses(lp: LinkProperties?): List<String> {
        if (lp == null) return emptyList()
        return lp.linkAddresses
            .mapNotNull { it.address as? Inet4Address }
            .filter { !it.isLoopbackAddress }
            .mapNotNull { it.hostAddress }
    }

    /**
     * Acquires [WifiManager.WIFI_MODE_FULL_LOW_LATENCY] and [PowerManager.PARTIAL_WAKE_LOCK]
     * only while at least one feature needs active execution.
     */
    private fun syncLocksWithActiveFeatures() {
        synchronized(lockGuard) {
            val needsLocks = featureRegistry.features.values.any {
                val st = it.state.value
                st is FeatureState.Active || st is FeatureState.Starting
            }
            if (needsLocks) {
                acquireLocksIfNeededLocked()
            } else {
                releaseLocksLocked()
            }
        }
    }

    private fun acquireLocksIfNeededLocked() {
        val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
        if (wifiLock == null && wifiManager != null) {
            wifiLock = wifiManager.createWifiLock(
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                WIFI_LOCK_TAG
            ).apply {
                setReferenceCounted(false)
            }
        }
        if (wifiLock?.isHeld == false) {
            runCatching {
                wifiLock?.acquire()
                logBuffer.i(TAG, "Acquired WifiLock mode=WIFI_MODE_FULL_LOW_LATENCY held=${wifiLock?.isHeld}")
            }.onFailure {
                logBuffer.e(TAG, "Failed acquiring WifiLock", it)
            }
        }

        val powerManager = getSystemService(PowerManager::class.java)
        if (wakeLock == null && powerManager != null) {
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                WAKE_LOCK_TAG
            ).apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld == false) {
            runCatching {
                wakeLock?.acquire()
                logBuffer.i(TAG, "Acquired WakeLock mode=PARTIAL_WAKE_LOCK held=${wakeLock?.isHeld}")
            }.onFailure {
                logBuffer.e(TAG, "Failed acquiring WakeLock", it)
            }
        }
    }

    private fun releaseLocks() {
        synchronized(lockGuard) {
            releaseLocksLocked()
        }
    }

    private fun releaseLocksLocked() {
        if (wifiLock?.isHeld == true) {
            runCatching { wifiLock?.release() }
            logBuffer.i(TAG, "Released WifiLock")
        }
        if (wakeLock?.isHeld == true) {
            runCatching { wakeLock?.release() }
            logBuffer.i(TAG, "Released WakeLock")
        }
    }

    private fun logSnapshot(event: String) {
        val interactive = isScreenInteractive()
        val powerManager = getSystemService(PowerManager::class.java)
        val doze = powerManager?.isDeviceIdleMode ?: false
        val ignoringOpt = isIgnoringBatteryOptimizations()
        val wifiHeld = wifiLock?.isHeld == true
        val wakeHeld = wakeLock?.isHeld == true
        val wifiMode = if (wifiHeld) "WIFI_MODE_FULL_LOW_LATENCY" else "none"
        val wakeMode = if (wakeHeld) "PARTIAL_WAKE_LOCK" else "none"
        val networkSummary = describeNetworkState()
        val uptimeSec = if (startedAtMs > 0L) (System.currentTimeMillis() - startedAtMs) / 1000L else 0L

        val ifaces = NetworkInterfaceEnumerator.listUpIpv4Interfaces()
        statusHolder.update {
            it.copy(
                localInterfaces = ifaces,
                wifiLockHeld = wifiHeld,
                wifiLockMode = wifiMode,
                wakeLockHeld = wakeHeld,
                wakeLockMode = wakeMode,
                screenInteractive = interactive,
                ignoringBatteryOptimizations = ignoringOpt,
                uptimeSeconds = uptimeSec
            )
        }

        logBuffer.i(
            TAG,
            "$event | uptime=${uptimeSec}s interactive=$interactive doze=$doze " +
                "batteryOptIgnored=$ignoringOpt wifiLock=$wifiHeld($wifiMode) " +
                "wakeLock=$wakeHeld($wakeMode) net=$networkSummary"
        )
    }

    private fun describeNetworkState(): String {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val network = cm.activeNetwork ?: return "none"
        val caps = cm.getNetworkCapabilities(network) ?: return "no-caps"
        return buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cell")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("eth")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)) add("usb")
        }.ifEmpty { listOf("other") }.joinToString("+")
    }

    private fun isScreenInteractive(): Boolean {
        return getSystemService(PowerManager::class.java)?.isInteractive ?: true
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) ?: false
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PhonePeriph Link Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the PhonePeriph foreground link service alive."
            }
            nm.createNotificationChannel(channel)
        }
        if (nm.getNotificationChannel(ACTION_CHANNEL_ID) == null) {
            val actionChannel = NotificationChannel(
                ACTION_CHANNEL_ID,
                "PhonePeriph Required Actions",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High-priority prompts when a feature requires permission, consent, or foreground start."
            }
            nm.createNotificationChannel(actionChannel)
        }
    }

    private fun isForegroundEligibleReason(reason: String): Boolean =
        reason == "user" ||
            reason == "qs_tile" ||
            reason.startsWith("qs_tile") ||
            reason.startsWith("notification_consolidated") ||
            reason.startsWith("notification_start_mic") ||
            reason.startsWith("notification_cast_audio") ||
            reason.startsWith("overlay_")

    private fun syncNeedsUserActionNotifications(
        states: Map<String, FeatureState>,
        quickStartActive: Boolean = statusHolder.status.value.quickStartActive,
        mainActivityResumed: Boolean = statusHolder.status.value.mainActivityResumed,
    ) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val consolidated = QuickStartPolicy.consolidateNeedsUserActions(
            states = states,
            quickStartActive = quickStartActive,
            mainActivityResumed = mainActivityResumed,
        )
        if (consolidated == null) {
            if (lastConsolidatedActionKey != null) {
                lastConsolidatedActionKey = null
                nm.cancel(CONSOLIDATED_ACTION_NOTIF_ID)
            }
            overlayActionPromptController.dismiss()
            return
        }

        val key = "${consolidated.needPermission}|${consolidated.needMicForeground}|" +
            "${consolidated.needMediaProjection}|${consolidated.targetFeatureIds.joinToString(",")}"
        if (lastConsolidatedActionKey != key) {
            lastConsolidatedActionKey = key
            nm.notify(CONSOLIDATED_ACTION_NOTIF_ID, buildConsolidatedActionNotification(consolidated))
            overlayActionPromptController.show(consolidated)
            logBuffer.i(TAG, "Raised consolidated NeedsUserAction notification: $key")
        }
    }

    private fun buildConsolidatedActionNotification(consolidated: ConsolidatedActionNotification): Notification {
        val targetIntent = QuickStartActivity.createResolveActionsIntent(
            context = this,
            needMic = consolidated.needMicForeground || consolidated.needPermission,
            needPhoneAudio = consolidated.needMediaProjection,
            reason = "notification_consolidated_action",
        )
        val actionIntent = PendingIntent.getActivity(
            this,
            200 + CONSOLIDATED_ACTION_NOTIF_ID,
            targetIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, ACTION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_phoneperiph)
            .setContentTitle(consolidated.title)
            .setContentText(consolidated.text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(actionIntent)
            .addAction(0, consolidated.buttonLabel, actionIntent)
            .build()
    }

    private fun buildNotification(): Notification {
        val model = OngoingNotificationFormatter.format(
            status = statusHolder.status.value,
            pairedPcName = cachedPairedPcName,
            featureStates = featureOrchestrator.localStates.value,
        )

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            createStopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val reconnectIntent = PendingIntent.getService(
            this,
            7,
            createReconnectNowIntent(this, reason = "notification_reconnect"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val startMicIntent = if (foregroundWiuLatched && hasRecordAudioPermission()) {
            PendingIntent.getService(
                this,
                2,
                createStartMicIntent(this, reason = "notification_start_mic_direct"),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        } else {
            PendingIntent.getActivity(
                this,
                2,
                QuickStartActivity.createEnableMicIntent(this, reason = "notification_start_mic"),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val stopMicIntent = PendingIntent.getService(
            this,
            4,
            createStopMicIntent(this, reason = "notification_stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val phoneAudioConsentIntent = PendingIntent.getActivity(
            this,
            5,
            QuickStartActivity.createCastAudioIntent(this, reason = "notification_cast_audio"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopPhoneAudioIntent = PendingIntent.getService(
            this,
            6,
            createStopPhoneAudioIntent(this, reason = "notification_stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_phoneperiph)
            .setContentTitle(model.title)
            .setContentText(model.text)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)

        model.subText?.let { builder.setSubText(it) }

        if (model.connected) {
            if (microphoneFgsActive) {
                builder.addAction(0, "Stop Mic", stopMicIntent)
            } else {
                builder.addAction(0, "Start Mic", startMicIntent)
            }

            if (mediaProjectionFgsActive) {
                builder.addAction(0, "Stop Cast", stopPhoneAudioIntent)
            } else {
                builder.addAction(0, "Cast Audio", phoneAudioConsentIntent)
            }

            builder.addAction(0, "Disconnect", stopIntent)
        } else {
            builder.addAction(0, "Reconnect", reconnectIntent)
            builder.addAction(0, "Stop", stopIntent)
        }

        return builder.build()
    }

    private fun registerScreenReceiver() {
        if (!screenReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenReceiver, filter)
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "LinkService"
        private const val CHANNEL_ID = "phoneperiph_link"
        private const val ACTION_CHANNEL_ID = "phoneperiph_user_action"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_NOTIF_BASE_ID = 2000
        private const val CONSOLIDATED_ACTION_NOTIF_ID = ACTION_NOTIF_BASE_ID + 1
        private const val HEARTBEAT_INTERVAL_MS = 15_000L
        private const val BUSY_RETRY_INTERVAL_MS = 5_000L
        private const val WIFI_LOCK_TAG = "PhonePeriph:WifiLowLatencyLock"
        private const val WAKE_LOCK_TAG = "PhonePeriph:PartialWakeLock"
        private const val ACTION_TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
        private const val PREFS_NAME = "phoneperiph_service_state"
        private const val KEY_SERVICE_DESIRED = "service_desired"
        private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
        private const val KEY_PAIRED = "quick_start_paired"
        private const val KEY_MIC_ENABLED = "quick_start_mic_enabled"
        private const val KEY_PHONE_AUDIO_ENABLED = "quick_start_phone_audio_enabled"
        private const val AUTO_RECOVER_DELAY_MS = 250L

        const val ACTION_START = "com.phoneperiph.action.START_LINK_SERVICE"
        const val ACTION_STOP = "com.phoneperiph.action.STOP_LINK_SERVICE"
        const val ACTION_START_MIC = "com.phoneperiph.action.START_MIC"
        const val ACTION_STOP_MIC = "com.phoneperiph.action.STOP_MIC"
        const val ACTION_RETRY_FEATURE = "com.phoneperiph.action.RETRY_FEATURE"
        const val ACTION_MEDIA_PROJECTION_CONSENT = "com.phoneperiph.action.MEDIA_PROJECTION_CONSENT"
        const val ACTION_STOP_PHONE_AUDIO = "com.phoneperiph.action.STOP_PHONE_AUDIO"
        const val ACTION_RECONNECT_NOW = "com.phoneperiph.action.RECONNECT_NOW"
        const val EXTRA_START_REASON = "start_reason"
        const val EXTRA_PREWARM_MICROPHONE = "prewarm_microphone"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_REQUEST_MEDIA_PROJECTION = "request_media_projection"
        const val EXTRA_USER_ACTION_FEATURE = "user_action_feature"
        const val EXTRA_USER_ACTION_REASON = "user_action_reason"

        fun isServiceDesired(context: Context): Boolean {
            return context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_SERVICE_DESIRED, false)
        }

        fun setServiceDesired(context: Context, desired: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SERVICE_DESIRED, desired)
                .commit()
        }

        fun markExplicitStop(context: Context) {
            setServiceDesired(context, false)
        }

        fun isAutoStartOnBootEnabled(context: Context): Boolean {
            return context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_START_ON_BOOT, false)
        }

        fun setAutoStartOnBootEnabled(context: Context, enabled: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_START_ON_BOOT, enabled)
                .commit()
        }

        fun saveQuickStartFeatureFlags(
            context: Context,
            micEnabled: Boolean,
            phoneAudioEnabled: Boolean,
        ) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_MIC_ENABLED, micEnabled)
                .putBoolean(KEY_PHONE_AUDIO_ENABLED, phoneAudioEnabled)
                .apply()
        }

        fun savePairedFlag(context: Context, paired: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_PAIRED, paired)
                .apply()
        }

        fun readQuickStartSnapshot(context: Context): QuickStartPrefsSnapshot {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return QuickStartPrefsSnapshot(
                paired = prefs.getBoolean(KEY_PAIRED, false),
                micEnabled = prefs.getBoolean(KEY_MIC_ENABLED, false),
                phoneAudioEnabled = prefs.getBoolean(KEY_PHONE_AUDIO_ENABLED, false),
            )
        }

        fun userActionButtonLabel(reason: UserActionReason): String = when (reason) {
            UserActionReason.PERMISSION -> "Grant Permission"
            UserActionReason.MEDIA_PROJECTION_CONSENT -> "Grant Cast Consent"
            UserActionReason.START_FROM_FOREGROUND -> "Start from Foreground"
        }

        fun createStartIntent(
            context: Context,
            reason: String = "manual",
            prewarmMic: Boolean = false,
        ): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_START_REASON, reason)
                putExtra(EXTRA_PREWARM_MICROPHONE, prewarmMic)
            }
        }

        fun createStartMicIntent(context: Context, reason: String = "activity_button"): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_START_MIC
                putExtra(EXTRA_START_REASON, reason)
            }
        }

        fun createStopMicIntent(context: Context, reason: String = "manual"): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_STOP_MIC
                putExtra(EXTRA_START_REASON, reason)
            }
        }

        fun createStopIntent(context: Context): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_STOP
            }
        }

        fun createMediaProjectionConsentIntent(
            context: Context,
            resultCode: Int,
            data: Intent,
            reason: String = "consent_dialog"
        ): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_MEDIA_PROJECTION_CONSENT
                putExtra(EXTRA_START_REASON, reason)
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
        }

        fun createStopPhoneAudioIntent(context: Context, reason: String = "manual"): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_STOP_PHONE_AUDIO
                putExtra(EXTRA_START_REASON, reason)
            }
        }

        fun createRetryFeatureIntent(context: Context, featureId: String, reason: String = "retry"): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_RETRY_FEATURE
                putExtra(EXTRA_USER_ACTION_FEATURE, featureId)
                putExtra(EXTRA_START_REASON, reason)
            }
        }

        fun createReconnectNowIntent(context: Context, reason: String = "qr_paired"): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_RECONNECT_NOW
                putExtra(EXTRA_START_REASON, reason)
            }
        }
    }
}
