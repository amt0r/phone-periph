package com.phoneperiph.service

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
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.phoneperiph.MainActivity
import com.phoneperiph.R
import com.phoneperiph.data.LinkConfigRepository
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.feature.FeatureRegistry
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.protocol.AuthHelper
import com.phoneperiph.protocol.ProtocolException
import com.phoneperiph.session.AuthRateLimiter
import com.phoneperiph.session.ProtocolSession
import com.phoneperiph.session.RttStats
import com.phoneperiph.session.SessionRole
import com.phoneperiph.session.SessionState
import com.phoneperiph.transport.NetworkInterfaceEnumerator
import com.phoneperiph.transport.TcpTransport
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.ServerSocket
import java.net.SocketException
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
    @Inject lateinit var repository: LinkConfigRepository
    @Inject lateinit var statusHolder: LinkServiceStatusHolder
    @Inject lateinit var micForegroundController: MicForegroundController
    @Inject lateinit var mediaProjectionForegroundController: MediaProjectionForegroundController
    @Inject lateinit var micFeature: MicFeature
    @Inject lateinit var phoneAudioFeature: PhoneAudioFeature

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var heartbeatJob: Job? = null
    private var listenerJob: Job? = null
    private var serverSocket: ServerSocket? = null
    private var started = false
    private var startedAtMs = 0L
    @Volatile private var microphoneFgsActive = false
    @Volatile private var mediaProjectionFgsActive = false

    private val sessionMutex = Mutex()
    private var activeSession: ProtocolSession? = null
    private var activeSessionLogId: Long? = null
    private var activeSessionMonitorJob: Job? = null
    private val authRateLimiter = AuthRateLimiter()

    private val lockGuard = Any()
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenReceiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> logSnapshot("SCREEN_OFF")
                Intent.ACTION_SCREEN_ON -> logSnapshot("SCREEN_ON")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        registerScreenReceiver()
        micForegroundController.attach(this)
        mediaProjectionForegroundController.attach(this)
        logBuffer.i(TAG, "LinkService created (SDK=${Build.VERSION.SDK_INT})")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            logBuffer.i(TAG, "Received ACTION_STOP; stopping LinkService")
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val reason = intent?.getStringExtra(EXTRA_START_REASON) ?: "manual"
        val startedForeground = enterForegroundBaseType(reason)
        if (!startedForeground) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!started) {
            started = true
            startedAtMs = System.currentTimeMillis()
            startRuntime(reason)
        } else {
            logBuffer.i(TAG, "LinkService already running (reason=$reason)")
        }

        when (action) {
            ACTION_START_MIC -> {
                logBuffer.i(
                    TAG,
                    "Received ACTION_START_MIC reason=$reason interactive=${isScreenInteractive()}"
                )
                serviceScope.launch {
                    micFeature.startLocal(trigger = reason)
                }
            }
            ACTION_STOP_MIC -> {
                logBuffer.i(TAG, "Received ACTION_STOP_MIC reason=$reason")
                serviceScope.launch {
                    micFeature.stopLocal(trigger = reason)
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
                        phoneAudioFeature.onMediaProjectionConsentResult(resultCode, data, reason)
                    }
                }
            }
            ACTION_STOP_PHONE_AUDIO -> {
                logBuffer.i(TAG, "Received ACTION_STOP_PHONE_AUDIO reason=$reason")
                serviceScope.launch {
                    phoneAudioFeature.stopLocal(trigger = reason)
                }
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        logBuffer.i(TAG, "LinkService destroying")
        micForegroundController.detach(this)
        mediaProjectionForegroundController.detach(this)
        microphoneFgsActive = false
        mediaProjectionFgsActive = false
        heartbeatJob?.cancel()
        listenerJob?.cancel()
        activeSessionMonitorJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        unregisterScreenReceiver()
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
                runCatching { featureRegistry.stopAll() }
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
        super.onDestroy()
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

    private fun enterForegroundBaseType(reason: String): Boolean {
        val fgsType = currentFgsType()
        val label = currentFgsLabel()
        val notification = buildNotification("Running ($reason) • FGS: $label")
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
        microphoneFgsActive = true
        val fgsType = currentFgsType()
        val label = currentFgsLabel()
        val notification = buildNotification("Mic active ($reason) • FGS: $label")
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
            if (reason == "notification_bg") {
                launchTrampolineFallback(reason)
            }
            Result.failure(t)
        }
    }

    override fun demoteFromMicrophone(reason: String) {
        if (!microphoneFgsActive) return
        microphoneFgsActive = false
        val fgsType = currentFgsType()
        val label = currentFgsLabel()
        val notification = buildNotification("Running ($reason) • FGS: $label")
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
        mediaProjectionFgsActive = true
        val fgsType = currentFgsType()
        val label = currentFgsLabel()
        val notification = buildNotification("Phone Audio active ($reason) • FGS: $label")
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
        val notification = buildNotification("Running ($reason) • FGS: $label")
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

    private fun launchTrampolineFallback(reason: String) {
        val trampolineIntent = Intent(this, MicTrampolineActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
            putExtra(EXTRA_START_REASON, "${reason}_trampoline_fallback")
        }
        runCatching {
            startActivity(trampolineIntent)
            logBuffer.i(TAG, "Launched MicTrampolineActivity fallback for reason=$reason")
        }.onFailure { t ->
            logBuffer.w(
                TAG,
                "Direct startActivity(MicTrampolineActivity) blocked (${t::class.java.simpleName}: ${t.message}); use 'Mic Tramp' notification action"
            )
        }
    }

    private fun startRuntime(reason: String) {
        val ifaces = NetworkInterfaceEnumerator.listUpIpv4Interfaces()
        statusHolder.update {
            it.copy(
                running = true,
                startReason = reason,
                fgsType = "connectedDevice",
                listeningPort = TcpTransport.DEFAULT_PORT,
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

        listenerJob?.cancel()
        listenerJob = serviceScope.launch(Dispatchers.IO) {
            runTcpListener()
        }

        serviceScope.launch {
            syncLocksWithActiveFeatures()
            logSnapshot("SERVICE_STARTED($reason)")
        }

        serviceScope.launch {
            featureRegistry.states.collect {
                syncLocksWithActiveFeatures()
            }
        }

        serviceScope.launch {
            phoneAudioFeature.consentRequests.collect { trigger ->
                val nm = getSystemService(NotificationManager::class.java)
                val label = currentFgsLabel()
                nm?.notify(
                    NOTIFICATION_ID,
                    buildNotification("Phone Audio requested ($trigger) • Tap 'Cast Audio' • FGS: $label")
                )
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
            }
        )

        val authenticated = candidateSession.startAndAuthenticate()
        if (!authenticated) {
            runCatching { candidateSession.close("auth_failed") }
            return
        }

        authRateLimiter.recordSuccess(remoteIp)

        val localIp = transport.localAddress
        val transportLabel = resolveTransportLabel(localIp)

        sessionMutex.withLock {
            val oldSession = activeSession
            val oldLogId = activeSessionLogId
            activeSessionMonitorJob?.cancel()

            if (oldSession != null) {
                logBuffer.i(TAG, "Replacing previous active session ${oldSession.sessionId}")
                runCatching { featureRegistry.stopAll() }
                runCatching { oldSession.sendByeAndClose("replaced_by_new_session") }
                if (oldLogId != null) {
                    runCatching {
                        repository.recordServiceSessionEnd(oldLogId, oldSession.rttStats.value.avgMs)
                    }
                }
            }

            activeSession = candidateSession
            activeSessionLogId = runCatching {
                repository.recordServiceSessionStart(transport = transportLabel)
            }.onFailure {
                logBuffer.e(TAG, "Failed inserting SessionLog", it)
            }.getOrNull()

            statusHolder.update {
                it.copy(
                    sessionState = candidateSession.state.value,
                    peerEndpoint = remoteIp,
                    rttStats = candidateSession.rttStats.value
                )
            }

            runCatching { featureRegistry.startAll(candidateSession) }
                .onFailure { logBuffer.e(TAG, "Failed starting features on new session", it) }
            syncLocksWithActiveFeatures()

            activeSessionMonitorJob = serviceScope.launch {
                launch {
                    candidateSession.rttStats.collect { stats ->
                        statusHolder.update { st ->
                            if (activeSession === candidateSession) st.copy(rttStats = stats) else st
                        }
                    }
                }
                candidateSession.state.collect { sessState ->
                    statusHolder.update { st ->
                        if (activeSession === candidateSession) st.copy(sessionState = sessState) else st
                    }
                    if (sessState is SessionState.Closed) {
                        onSessionClosed(candidateSession)
                    }
                }
            }
        }
    }

    private suspend fun onSessionClosed(closedSession: ProtocolSession) {
        sessionMutex.withLock {
            if (activeSession !== closedSession) return
            activeSession = null
            val logId = activeSessionLogId
            activeSessionLogId = null

            runCatching { featureRegistry.stopAll() }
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
                    peerEndpoint = null
                )
            }
        }
    }

    private fun resolveTransportLabel(localIp: String): String {
        val ifaces = NetworkInterfaceEnumerator.listUpIpv4Interfaces()
        val matched = ifaces.firstOrNull { it.ipv4Address == localIp }
        return when {
            matched?.isUsbTether == true -> "tcp-usb(${matched.name})"
            matched != null -> "tcp-lan(${matched.name})"
            else -> "tcp"
        }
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
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PhonePeriph Link Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the PhonePeriph foreground link service alive."
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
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

        val micBgIntent = PendingIntent.getForegroundService(
            this,
            2,
            createStartMicIntent(this, reason = "notification_bg"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val micTrampIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MicTrampolineActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
                putExtra(EXTRA_START_REASON, "notification_trampoline")
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopMicIntent = PendingIntent.getService(
            this,
            4,
            createStopMicIntent(this, reason = "notification_stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val phoneAudioConsentIntent = PendingIntent.getActivity(
            this,
            5,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_REQUEST_MEDIA_PROJECTION, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopPhoneAudioIntent = PendingIntent.getService(
            this,
            6,
            createStopPhoneAudioIntent(this, reason = "notification_stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("PhonePeriph LinkService")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)

        if (microphoneFgsActive) {
            builder.addAction(0, "Stop Mic", stopMicIntent)
        } else {
            builder.addAction(0, "Mic BG", micBgIntent)
            builder.addAction(0, "Mic Tramp", micTrampIntent)
        }

        if (mediaProjectionFgsActive) {
            builder.addAction(0, "Stop Cast", stopPhoneAudioIntent)
        } else {
            builder.addAction(0, "Cast Audio", phoneAudioConsentIntent)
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
        private const val NOTIFICATION_ID = 1001
        private const val HEARTBEAT_INTERVAL_MS = 15_000L
        private const val WIFI_LOCK_TAG = "PhonePeriph:WifiLowLatencyLock"
        private const val WAKE_LOCK_TAG = "PhonePeriph:PartialWakeLock"

        const val ACTION_START = "com.phoneperiph.action.START_LINK_SERVICE"
        const val ACTION_STOP = "com.phoneperiph.action.STOP_LINK_SERVICE"
        const val ACTION_START_MIC = "com.phoneperiph.action.START_MIC"
        const val ACTION_STOP_MIC = "com.phoneperiph.action.STOP_MIC"
        const val ACTION_MEDIA_PROJECTION_CONSENT = "com.phoneperiph.action.MEDIA_PROJECTION_CONSENT"
        const val ACTION_STOP_PHONE_AUDIO = "com.phoneperiph.action.STOP_PHONE_AUDIO"
        const val EXTRA_START_REASON = "start_reason"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_REQUEST_MEDIA_PROJECTION = "request_media_projection"

        fun createStartIntent(context: Context, reason: String = "manual"): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_START_REASON, reason)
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
    }
}
