package com.phoneperiph.service

import com.phoneperiph.session.RttStats
import com.phoneperiph.session.SessionState
import com.phoneperiph.transport.LocalNetworkInterface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class LinkServiceStatus(
    val running: Boolean = false,
    val startReason: String? = null,
    val fgsType: String = "none",
    val listeningPort: Int? = null,
    val sessionState: SessionState = SessionState.Idle,
    val peerEndpoint: String? = null,
    val activeTransport: String? = null,
    val tlsProtocol: String? = null,
    val pinnedFingerprintShort: String? = null,
    val udpActive: Boolean = false,
    val connectionMode: String = "Unpaired",
    val mdnsServiceName: String? = null,
    val rttStats: RttStats = RttStats(),
    val localInterfaces: List<LocalNetworkInterface> = emptyList(),
    val wifiLockHeld: Boolean = false,
    val wifiLockMode: String = "none",
    val wakeLockHeld: Boolean = false,
    val wakeLockMode: String = "none",
    val screenInteractive: Boolean = true,
    val ignoringBatteryOptimizations: Boolean = false,
    val uptimeSeconds: Long = 0L,
    val fgsAckSeq: Long = 0L,
    val mediaProjectionAckSeq: Long = 0L,
    val quickStartActive: Boolean = false,
    val mainActivityResumed: Boolean = false,
)

@Singleton
class LinkServiceStatusHolder @Inject constructor() {
    private val _status = MutableStateFlow(LinkServiceStatus())
    val status: StateFlow<LinkServiceStatus> = _status.asStateFlow()

    fun update(transform: (LinkServiceStatus) -> LinkServiceStatus) {
        _status.value = transform(_status.value)
    }

    fun setQuickStartActive(active: Boolean) {
        update { it.copy(quickStartActive = active) }
    }

    fun setMainActivityResumed(resumed: Boolean) {
        update { it.copy(mainActivityResumed = resumed) }
    }

    fun bumpFgsAck() {
        update { it.copy(fgsAckSeq = it.fgsAckSeq + 1L) }
    }

    fun bumpMediaProjectionAck() {
        update { it.copy(mediaProjectionAckSeq = it.mediaProjectionAckSeq + 1L) }
    }
}
