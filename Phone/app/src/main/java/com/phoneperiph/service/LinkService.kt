package com.phoneperiph.service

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
import com.phoneperiph.session.LocalStubSession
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
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Foreground service hosting the PhonePeriph transport/session/feature lifecycle.
 *
 * Manifest declares `connectedDevice|microphone|mediaProjection`, while initial start uses ONLY
 * [ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE] so recording/projection permissions are
 * only required when those specific features are activated.
 */
@AndroidEntryPoint
class LinkService : Service() {

    @Inject lateinit var logBuffer: LogBuffer
    @Inject lateinit var featureRegistry: FeatureRegistry
    @Inject lateinit var repository: LinkConfigRepository
    @Inject lateinit var statusHolder: LinkServiceStatusHolder

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var heartbeatJob: Job? = null
    private var started = false
    private var startedAtMs = 0L
    private var activeSessionLogId: Long? = null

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

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        logBuffer.i(TAG, "LinkService destroying")
        heartbeatJob?.cancel()
        unregisterScreenReceiver()
        releaseLocks()

        val logId = activeSessionLogId
        activeSessionLogId = null
        serviceScope.launch {
            withContext(NonCancellable) {
                runCatching { featureRegistry.stopAll() }
                    .onFailure { logBuffer.e(TAG, "Failed stopping features", it) }
                if (logId != null) {
                    runCatching { repository.recordServiceSessionEnd(logId) }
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

    private fun enterForegroundBaseType(reason: String): Boolean {
        val notification = buildNotification("Running ($reason) • FGS: connectedDevice")
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
            logBuffer.i(TAG, "startForeground succeeded with base type=connectedDevice reason=$reason")
            true
        } catch (t: Throwable) {
            logBuffer.e(TAG, "startForeground(connectedDevice) failed reason=$reason", t)
            false
        }
    }

    private fun startRuntime(reason: String) {
        statusHolder.update {
            it.copy(
                running = true,
                startReason = reason,
                fgsType = "connectedDevice",
                screenInteractive = isScreenInteractive(),
                ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
                uptimeSeconds = 0L
            )
        }

        serviceScope.launch {
            activeSessionLogId = runCatching {
                repository.recordServiceSessionStart(transport = "skeleton-$reason")
            }.onFailure {
                logBuffer.e(TAG, "Failed inserting SessionLog", it)
            }.getOrNull()

            featureRegistry.startAll(LocalStubSession(logBuffer))
            syncLocksWithActiveFeatures()
            logSnapshot("SERVICE_STARTED($reason)")
        }

        serviceScope.launch {
            featureRegistry.states.collect {
                syncLocksWithActiveFeatures()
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

        statusHolder.update {
            it.copy(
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("PhonePeriph LinkService")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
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
        const val EXTRA_START_REASON = "start_reason"

        fun createStartIntent(context: Context, reason: String = "manual"): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_START_REASON, reason)
            }
        }

        fun createStopIntent(context: Context): Intent {
            return Intent(context, LinkService::class.java).apply {
                action = ACTION_STOP
            }
        }
    }
}
