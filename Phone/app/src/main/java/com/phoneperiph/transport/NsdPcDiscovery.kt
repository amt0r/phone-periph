package com.phoneperiph.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.phoneperiph.data.LogBuffer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

data class DiscoveredPcEndpoint(
    val host: String,
    val port: Int,
    val deviceId: String?,
    val serviceName: String,
    val source: String,
    val priority: Int,
)

/**
 * Discovers the PC agent's `_phoneperiph-pc._tcp` mDNS service via [NsdManager].
 * Uses [NsdManager.registerServiceInfoCallback] on API 34+ and `resolveService` fallback on API 29–33.
 */
@Singleton
class NsdPcDiscovery @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val logBuffer: LogBuffer,
) {
    private val _endpoints = MutableStateFlow<List<DiscoveredPcEndpoint>>(emptyList())
    val endpoints: StateFlow<List<DiscoveredPcEndpoint>> = _endpoints.asStateFlow()

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor()
    private val resolvedByService = ConcurrentHashMap<String, DiscoveredPcEndpoint>()
    private val activeInfoCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    @Volatile private var active = false

    fun start() {
        synchronized(lock) {
            if (active) return
            active = true
            startDiscoveryLocked()
        }
    }

    fun restart(reason: String) {
        synchronized(lock) {
            if (!active) return
            stopDiscoveryLocked()
            resolvedByService.clear()
            _endpoints.value = emptyList()
            logBuffer.d(TAG, "Restarting PC mDNS discovery ($reason)")
            startDiscoveryLocked()
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!active) return
            active = false
            stopDiscoveryLocked()
            resolvedByService.clear()
            _endpoints.value = emptyList()
        }
    }

    private fun startDiscoveryLocked() {
        val nsd = context.getSystemService(NsdManager::class.java)
        if (nsd == null) {
            logBuffer.w(TAG, "NsdManager unavailable; PC mDNS discovery disabled")
            return
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                logBuffer.w(TAG, "PC mDNS discovery start failed: code=$errorCode")
                synchronized(lock) {
                    if (discoveryListener === this) discoveryListener = null
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                logBuffer.d(TAG, "PC mDNS discovery stop failed: code=$errorCode")
            }

            override fun onDiscoveryStarted(serviceType: String) {
                logBuffer.i(TAG, "PC mDNS discovery started for $SERVICE_TYPE")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                logBuffer.d(TAG, "PC mDNS discovery stopped")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!active) return
                resolveFoundService(nsd, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    activeInfoCallbacks.remove(name)?.let { cb ->
                        runCatching { nsd.unregisterServiceInfoCallback(cb) }
                    }
                }
                if (resolvedByService.remove(name) != null) {
                    publishSnapshot()
                    logBuffer.d(TAG, "PC mDNS service lost: $name")
                }
            }
        }

        discoveryListener = listener
        runCatching {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { t ->
            if (discoveryListener === listener) discoveryListener = null
            logBuffer.w(TAG, "NsdManager.discoverServices threw: ${t.message}")
        }
    }

    private fun stopDiscoveryLocked() {
        val nsd = context.getSystemService(NsdManager::class.java)
        if (nsd != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for ((_, cb) in activeInfoCallbacks) {
                runCatching { nsd.unregisterServiceInfoCallback(cb) }
            }
        }
        activeInfoCallbacks.clear()

        val listener = discoveryListener
        discoveryListener = null
        if (nsd != null && listener != null) {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    private fun resolveFoundService(nsd: NsdManager, foundInfo: NsdServiceInfo) {
        val svcName = foundInfo.serviceName ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (activeInfoCallbacks.containsKey(svcName)) return
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    activeInfoCallbacks.remove(svcName)
                    logBuffer.d(TAG, "ServiceInfoCallback reg failed for '$svcName': $errorCode")
                }

                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    handleResolvedService(serviceInfo)
                }

                override fun onServiceLost() {
                    if (resolvedByService.remove(svcName) != null) {
                        publishSnapshot()
                    }
                }

                override fun onServiceInfoCallbackUnregistered() {
                    activeInfoCallbacks.remove(svcName)
                }
            }
            activeInfoCallbacks[svcName] = cb
            runCatching {
                nsd.registerServiceInfoCallback(foundInfo, executor, cb)
            }.onFailure {
                activeInfoCallbacks.remove(svcName)
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                nsd.resolveService(foundInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        logBuffer.d(TAG, "Legacy resolveService failed for '$svcName': $errorCode")
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        handleResolvedService(serviceInfo)
                    }
                })
            }
        }
    }

    private fun handleResolvedService(info: NsdServiceInfo) {
        val ipv4 = extractIpv4Host(info) ?: return
        val port = info.port
        if (port <= 0) return
        val deviceId = info.attributes["deviceId"]?.decodeToString()?.trim()?.takeIf { it.isNotEmpty() }
        val endpoint = DiscoveredPcEndpoint(
            host = ipv4,
            port = port,
            deviceId = deviceId,
            serviceName = info.serviceName ?: "PC",
            source = "mdns-pc",
            priority = 3,
        )
        resolvedByService[endpoint.serviceName] = endpoint
        publishSnapshot()
        logBuffer.i(
            TAG,
            "Discovered PC via mDNS: '${endpoint.serviceName}' $ipv4:$port deviceId=${deviceId ?: "?"}"
        )
    }

    private fun extractIpv4Host(info: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val ipv4 = info.hostAddresses
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress }
            if (ipv4 != null) return ipv4.hostAddress
        }
        @Suppress("DEPRECATION")
        val legacyHost = info.host
        if (legacyHost is Inet4Address && !legacyHost.isLoopbackAddress && !legacyHost.isAnyLocalAddress) {
            return legacyHost.hostAddress
        }
        return null
    }

    private fun publishSnapshot() {
        _endpoints.value = resolvedByService.values.toList()
    }

    companion object {
        private const val TAG = "NsdPcDiscovery"
        const val SERVICE_TYPE = "_phoneperiph-pc._tcp"
    }
}
