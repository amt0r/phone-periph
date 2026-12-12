package com.phoneperiph.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.phoneperiph.data.LogBuffer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Registers the PhonePeriph DNS-SD (`_phoneperiph._tcp`) mDNS service via [NsdManager]
 * while [com.phoneperiph.service.LinkService] is running and re-registers on network transitions.
 */
@Singleton
class NsdAdvertiser @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logBuffer: LogBuffer
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _registeredServiceName = MutableStateFlow<String?>(null)
    val registeredServiceName: StateFlow<String?> = _registeredServiceName.asStateFlow()

    @Volatile private var active = false
    private var currentDeviceId: String = ""
    private var currentPort: Int = TcpTransport.DEFAULT_PORT
    private var activeListener: NsdManager.RegistrationListener? = null
    private var reregisterJob: Job? = null

    fun start(deviceId: String, port: Int = TcpTransport.DEFAULT_PORT) {
        active = true
        currentDeviceId = deviceId
        currentPort = port
        scheduleReregister(delayMs = 0L, reason = "service_start")
    }

    fun reregister(reason: String) {
        if (!active || currentDeviceId.isBlank()) return
        scheduleReregister(delayMs = REREGISTER_DEBOUNCE_MS, reason = reason)
    }

    fun stop() {
        active = false
        reregisterJob?.cancel()
        reregisterJob = null
        scope.launch {
            mutex.withLock {
                unregisterLocked("service_stop")
            }
        }
    }

    private fun scheduleReregister(delayMs: Long, reason: String) {
        reregisterJob?.cancel()
        reregisterJob = scope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            if (!active) return@launch
            mutex.withLock {
                if (!active) return@withLock
                unregisterLocked("reregister:$reason")
                delay(150L)
                if (!active) return@withLock
                registerLocked(reason)
            }
        }
    }

    private fun registerLocked(reason: String) {
        val nsdManager = context.getSystemService(NsdManager::class.java)
        if (nsdManager == null) {
            logBuffer.w(TAG, "NsdManager unavailable; cannot advertise $SERVICE_TYPE")
            return
        }

        val serviceName = sanitizeServiceName("PhonePeriph-${Build.MODEL ?: "Android"}")
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = SERVICE_TYPE
            this.port = currentPort
            setAttribute("deviceId", currentDeviceId)
            setAttribute("v", "1")
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                val registeredName = nsdServiceInfo.serviceName
                _registeredServiceName.value = registeredName
                logBuffer.i(
                    TAG,
                    "mDNS registered: name='$registeredName' type=$SERVICE_TYPE port=$currentPort deviceId=$currentDeviceId ($reason)"
                )
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                if (activeListener === this) {
                    activeListener = null
                }
                _registeredServiceName.value = null
                logBuffer.w(TAG, "mDNS registration failed (errorCode=$errorCode, reason=$reason)")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                if (activeListener === this) {
                    activeListener = null
                    _registeredServiceName.value = null
                }
                logBuffer.d(TAG, "mDNS unregistered: name='${serviceInfo.serviceName}'")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                logBuffer.w(TAG, "mDNS unregistration failed (errorCode=$errorCode)")
            }
        }

        activeListener = listener
        runCatching {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { t ->
            if (activeListener === listener) {
                activeListener = null
            }
            _registeredServiceName.value = null
            logBuffer.e(TAG, "NsdManager.registerService threw (${t.message})", t)
        }
    }

    private fun unregisterLocked(reason: String) {
        val listener = activeListener ?: return
        activeListener = null
        _registeredServiceName.value = null
        val nsdManager = context.getSystemService(NsdManager::class.java) ?: return
        runCatching {
            nsdManager.unregisterService(listener)
            logBuffer.d(TAG, "Requested mDNS unregister ($reason)")
        }.onFailure { t ->
            logBuffer.d(TAG, "mDNS unregister skipped ($reason): ${t.message}")
        }
    }

    companion object {
        private const val TAG = "NsdAdvertiser"
        const val SERVICE_TYPE = "_phoneperiph._tcp"
        private const val REREGISTER_DEBOUNCE_MS = 500L

        internal fun sanitizeServiceName(raw: String): String {
            val cleaned = raw.replace(Regex("[^A-Za-z0-9\\- ]"), "-").trim()
            return if (cleaned.isEmpty()) "PhonePeriph" else cleaned.take(48)
        }
    }
}
