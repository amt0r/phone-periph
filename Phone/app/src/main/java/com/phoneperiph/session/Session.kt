package com.phoneperiph.session

import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.Frame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

sealed interface SessionState {
    data object Idle : SessionState
    data object Handshaking : SessionState
    data class Authenticated(val peerDeviceId: String, val peerName: String) : SessionState
    data class Closed(val reason: String) : SessionState
}

/**
 * Authenticated multiplexed protocol session passed to [com.phoneperiph.feature.Feature.start].
 * Features interact with channels solely through this interface and never touch transports directly.
 */
interface Session {
    val sessionId: String
    val state: StateFlow<SessionState>
    val rttStats: StateFlow<RttStats>
    val peerCaps: Set<String> get() = emptySet()
    val isUdpActive: Boolean get() = false
    var preferUdpMedia: Boolean
        get() = true
        set(_) {}
    val tlsProtocol: String? get() = null

    suspend fun sendFrame(frame: Frame)
    fun incomingFrames(channel: Int): Flow<Frame>
    suspend fun close(reason: String = "closed")
}

/**
 * Stage 2A local stub session used to exercise feature lifecycles without networking.
 */
class LocalStubSession(
    private val logBuffer: LogBuffer,
    override val sessionId: String = "local-stub"
) : Session {
    private val _state = MutableStateFlow<SessionState>(
        SessionState.Authenticated(peerDeviceId = "stub-pc", peerName = "NoNetworkStub")
    )
    override val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _rttStats = MutableStateFlow(RttStats())
    override val rttStats: StateFlow<RttStats> = _rttStats.asStateFlow()

    override suspend fun sendFrame(frame: Frame) {
        logBuffer.d(TAG, "StubSession drop outbound frame channel=${frame.channel} len=${frame.payload.size}")
    }

    override fun incomingFrames(channel: Int): Flow<Frame> = emptyFlow()

    override suspend fun close(reason: String) {
        _state.value = SessionState.Closed(reason)
    }

    companion object {
        private const val TAG = "StubSession"
    }
}
