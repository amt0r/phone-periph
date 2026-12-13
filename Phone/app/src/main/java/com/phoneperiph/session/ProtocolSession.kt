package com.phoneperiph.session

import com.phoneperiph.protocol.AuthHelper
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.ControlJson
import com.phoneperiph.protocol.ControlMessage
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.FrameCodec
import com.phoneperiph.protocol.FrameDecoder
import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.protocol.ProtocolException
import com.phoneperiph.transport.Transport
import com.phoneperiph.transport.UdpMediaTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class SessionRole {
    INITIATOR,
    RESPONDER
}

/**
 * Multiplexed protocol session over an abstract byte-stream [Transport].
 * Handles framing, mutual authentication, priority outbound queuing, channel dispatch, and 1s Ping/Pong RTT tracking.
 */
class ProtocolSession(
    private val transport: Transport,
    private val role: SessionRole,
    private val localDeviceId: String,
    private val localDeviceName: String,
    private val secretBytes: ByteArray,
    private val caps: List<String> = DEFAULT_CAPS,
    private val log: (level: Char, tag: String, message: String) -> Unit = { _, _, _ -> },
    parentScope: CoroutineScope? = null,
    override val sessionId: String = UUID.randomUUID().toString(),
    private val handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS,
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    private val rttLogIntervalMs: Long = DEFAULT_RTT_LOG_INTERVAL_MS,
    private val readIdleTimeoutMs: Long = DEFAULT_READ_IDLE_TIMEOUT_MS,
    private val enableUdpMedia: Boolean = true,
    private val preferredUdpPort: Int = ProtocolConstants.DEFAULT_UDP_MEDIA_PORT,
    private val peerIpOverride: String? = null,
    private val onAuthFailed: ((String) -> Unit)? = null,
    private val peerAdmissionValidator: ((peerDeviceId: String, peerDeviceName: String) -> String?)? = null
) : Session {

    @Volatile var localAuthRejectReason: String? = null
        private set
    @Volatile var peerAuthFailReason: String? = null
        private set

    private val sessionJob = SupervisorJob(parentScope?.coroutineContext?.get(Job))
    private val scope = CoroutineScope(sessionJob + Dispatchers.Default)

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    override val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _rttStats = MutableStateFlow(RttStats())
    override val rttStats: StateFlow<RttStats> = _rttStats.asStateFlow()

    @Volatile private var _peerCaps: Set<String> = emptySet()
    override val peerCaps: Set<String>
        get() = _peerCaps

    @Volatile private var udpTransport: UdpMediaTransport? = null
    @Volatile private var resolvedPeerIp: String? = null
    @Volatile override var preferUdpMedia: Boolean = enableUdpMedia

    override val isUdpActive: Boolean
        get() = preferUdpMedia && udpTransport?.isReady == true

    override val tlsProtocol: String?
        get() = transport.tlsProtocol

    private val rttTracker = RttTracker()
    private val pendingPings = ConcurrentHashMap<Long, Long>()
    private val nextPingId = AtomicLong(1L)

    private val highPriorityQueue = Channel<Frame>(capacity = QUEUE_CAPACITY)
    private val normalPriorityQueue = Channel<Frame>(
        capacity = NORMAL_QUEUE_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val handshakeChannel = Channel<ControlMessage>(capacity = 32)
    private val postAuthReady = CompletableDeferred<Unit>()
    private val channelFlows = ConcurrentHashMap<Int, MutableSharedFlow<Frame>>()
    private val controlPendingLock = Any()
    private val pendingControlFrames = ArrayDeque<Frame>()
    private var controlSubscriberAttached = false

    private val decoder = FrameDecoder()
    private val closed = AtomicBoolean(false)
    private val lastRxNs = AtomicLong(System.nanoTime())

    private var readJob: Job? = null
    private var writeJob: Job? = null
    private var pingJob: Job? = null
    private var rttLogJob: Job? = null

    /**
     * Starts the reader/writer loops and runs the mutual-auth handshake to completion or failure.
     * Returns true if authenticated, false if handshake failed or closed.
     */
    suspend fun startAndAuthenticate(): Boolean {
        if (closed.get()) return false
        lastRxNs.set(System.nanoTime())
        _state.value = SessionState.Handshaking
        log('I', TAG, "Session $sessionId starting handshake as $role")

        writeJob = scope.launch { writeLoop() }
        readJob = scope.launch { readLoop() }

        return try {
            withTimeout(handshakeTimeoutMs) {
                performHandshake()
            }
            true
        } catch (ce: CancellationException) {
            close("handshake_cancelled")
            false
        } catch (t: Throwable) {
            val reason = t.message ?: t::class.simpleName ?: "handshake_error"
            val isPolicyOrBusy = localAuthRejectReason != null ||
                ProtocolConstants.isBusyAuthFailReason(peerAuthFailReason)
            if (isPolicyOrBusy) {
                log('I', TAG, "Session $sessionId handshake declined: $reason")
            } else {
                log('W', TAG, "Session $sessionId handshake failed: $reason")
                onAuthFailed?.invoke(reason)
            }
            close("handshake_failed:$reason")
            false
        }
    }

    override suspend fun sendFrame(frame: Frame) {
        if (closed.get()) return
        val udp = udpTransport
        if (preferUdpMedia &&
            udp != null &&
            udp.isReady &&
            isUdpEligibleChannel(frame.channel) &&
            (frame.flags and ProtocolConstants.FLAG_RELIABLE) == 0
        ) {
            val encoded = FrameCodec.encode(frame)
            if (encoded.size <= ProtocolConstants.MAX_UDP_FRAME_BYTES && udp.sendEncodedFrame(encoded)) {
                return
            }
        }
        val target = if (isHighPriorityChannel(frame.channel)) highPriorityQueue else normalPriorityQueue
        target.send(frame)
    }

    override fun incomingFrames(channel: Int): Flow<Frame> {
        val shared = getOrCreateChannelFlow(channel)
        if (channel != Channels.CONTROL) return shared
        return shared.onSubscription {
            val backlog = synchronized(controlPendingLock) {
                if (!controlSubscriberAttached) {
                    controlSubscriberAttached = true
                    pendingControlFrames.toList().also { pendingControlFrames.clear() }
                } else {
                    emptyList()
                }
            }
            for (frame in backlog) {
                emit(frame)
            }
        }
    }

    override suspend fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        log('I', TAG, "Closing session $sessionId reason=$reason")
        if (_state.value !is SessionState.Closed) {
            _state.value = SessionState.Closed(reason)
        }
        highPriorityQueue.close()
        normalPriorityQueue.close()
        handshakeChannel.close()
        postAuthReady.cancel()
        val udp = udpTransport
        udpTransport = null
        runCatching { udp?.close() }
        withContext(NonCancellable) {
            runCatching { transport.close() }
        }
        scope.cancel(CancellationException(reason))
    }

    suspend fun sendByeAndClose(reason: String) {
        if (!closed.get() && _state.value is SessionState.Authenticated) {
            runCatching {
                sendControl(ControlMessage.Bye(reason))
                delay(30)
            }
        }
        close(reason)
    }

    private suspend fun performHandshake() {
        val localNonce = AuthHelper.generateNonce()
        val localHello = ControlMessage.Hello(
            v = ProtocolConstants.PROTOCOL_VERSION,
            deviceId = localDeviceId,
            deviceName = localDeviceName,
            nonce = AuthHelper.encodeBase64(localNonce),
            caps = caps
        )
        sendControl(localHello)

        val peerHello = awaitHandshakeMessage<ControlMessage.Hello>("Hello")
        if (peerHello.v < ProtocolConstants.MIN_PROTOCOL_VERSION) {
            sendAuthFailAndWait("unsupported_version")
            throw ProtocolException("Unsupported peer version: ${peerHello.v}")
        }
        if (peerHello.deviceId.isEmpty()) {
            sendAuthFailAndWait("invalid_hello")
            throw ProtocolException("Empty peer deviceId")
        }
        val peerNonce = try {
            AuthHelper.decodeNonceBase64(peerHello.nonce)
        } catch (e: ProtocolException) {
            sendAuthFailAndWait("invalid_hello")
            throw e
        }
        val negotiatedVersion = AuthHelper.negotiateVersion(ProtocolConstants.PROTOCOL_VERSION, peerHello.v)

        val (nonceA, deviceIdA, nonceB, deviceIdB) = if (role == SessionRole.INITIATOR) {
            Quad(localNonce, localDeviceId, peerNonce, peerHello.deviceId)
        } else {
            Quad(peerNonce, peerHello.deviceId, localNonce, localDeviceId)
        }

        val myProof = AuthHelper.computeProofBase64(secretBytes, nonceA, nonceB, deviceIdA, deviceIdB)
        sendControl(ControlMessage.AuthProof(myProof))

        val peerProof = awaitHandshakeMessage<ControlMessage.AuthProof>("AuthProof")
        val valid = AuthHelper.verifyProofBase64(
            secret = secretBytes,
            nonceA = nonceA,
            nonceB = nonceB,
            deviceIdA = deviceIdA,
            deviceIdB = deviceIdB,
            actualProofBase64 = peerProof.proof
        )
        if (!valid) {
            sendAuthFailAndWait("invalid_proof")
            throw ProtocolException("invalid_proof")
        }

        val rejectReason = peerAdmissionValidator?.invoke(peerHello.deviceId, peerHello.deviceName)
        if (!rejectReason.isNullOrEmpty()) {
            localAuthRejectReason = rejectReason
            sendAuthFailAndWait(rejectReason)
            throw ProtocolException("Peer rejected: $rejectReason")
        }

        sendControl(ControlMessage.AuthOk)
        awaitHandshakeMessage<ControlMessage.AuthOk>("AuthOk")

        _peerCaps = peerHello.caps.toSet()
        _state.value = SessionState.Authenticated(peerHello.deviceId, peerHello.deviceName)
        postAuthReady.complete(Unit)
        log(
            'I',
            TAG,
            "Session $sessionId authenticated peer=${peerHello.deviceName} (${peerHello.deviceId}) " +
                "tls=${tlsProtocol ?: "none"} caps=${peerHello.caps}"
        )
        tryStartUdpMedia(negotiatedVersion, nonceA, nonceB, deviceIdA, deviceIdB)
        startPingAndStatsLoops()
    }

    private suspend fun tryStartUdpMedia(
        negotiatedVersion: Int,
        nonceA: ByteArray,
        nonceB: ByteArray,
        deviceIdA: String,
        deviceIdB: String,
    ) {
        if (!enableUdpMedia || negotiatedVersion < 2 || !_peerCaps.contains("udp")) return
        val peerIp = peerIpOverride?.takeIf { it.isNotBlank() } ?: transport.remoteIp?.takeIf { it.isNotBlank() } ?: return

        resolvedPeerIp = peerIp
        val keys = AuthHelper.deriveUdpKeys(secretBytes, nonceA, nonceB, deviceIdA, deviceIdB)
        val (sendKey, recvKey) = if (role == SessionRole.INITIATOR) {
            keys.keyAtoB to keys.keyBtoA
        } else {
            keys.keyBtoA to keys.keyAtoB
        }
        val udp = UdpMediaTransport(
            sendKey = sendKey,
            recvKey = recvKey,
            sessionTag = keys.sessionTag,
            preferredPort = preferredUdpPort,
            onFrameReceived = { frame -> handleIncomingUdpFrame(frame) },
            log = log,
        )
        udp.start()
        udpTransport = udp
        log('I', TAG, "Advertising UdpOffer(port=${udp.localPort}) to peer $peerIp")
        sendControl(ControlMessage.UdpOffer(udp.localPort))
    }

    private suspend inline fun <reified T : ControlMessage> awaitHandshakeMessage(expected: String): T {
        while (true) {
            val msg = handshakeChannel.receiveCatching().getOrNull()
                ?: throw ProtocolException("Connection closed while awaiting $expected")
            when (msg) {
                is ControlMessage.Unknown -> continue
                is ControlMessage.AuthFail -> {
                    peerAuthFailReason = msg.reason
                    throw ProtocolException("Peer AuthFail: ${msg.reason}")
                }
                is T -> return msg
                else -> {
                    sendAuthFailAndWait("unexpected_message")
                    throw ProtocolException("Expected $expected, got ${msg::class.simpleName}")
                }
            }
        }
    }

    private suspend fun sendAuthFailAndWait(reason: String) {
        runCatching {
            sendControl(ControlMessage.AuthFail(reason))
            delay(40)
        }
    }

    private suspend fun sendControl(msg: ControlMessage) {
        val payload = ControlJson.encode(msg)
        val frame = Frame(
            channel = Channels.CONTROL,
            kind = 0,
            flags = 0,
            timestampUs = System.nanoTime() / 1_000L,
            payload = payload
        )
        sendFrame(frame)
    }

    private fun startPingAndStatsLoops() {
        pingJob = scope.launch {
            while (isActive && !closed.get()) {
                delay(pingIntervalMs)
                if (_state.value !is SessionState.Authenticated) break
                val idleMs = (System.nanoTime() - lastRxNs.get()) / 1_000_000L
                if (idleMs > readIdleTimeoutMs) {
                    log('W', TAG, "Session $sessionId read idle timeout (${idleMs}ms > ${readIdleTimeoutMs}ms); closing")
                    close("ping_timeout")
                    break
                }
                val id = nextPingId.getAndIncrement()
                pendingPings[id] = System.nanoTime()
                pruneStalePings()
                runCatching { sendControl(ControlMessage.Ping(id)) }
            }
        }
        rttLogJob = scope.launch {
            while (isActive && !closed.get()) {
                delay(rttLogIntervalMs)
                val s = _rttStats.value
                val udp = udpTransport
                if (s.sampleCount60s > 0) {
                    val udpInfo = if (udp != null) {
                        " | UDP(ready=${udp.isReady} tx=${udp.txPackets} rx=${udp.rxPackets} drop=${udp.droppedPackets})"
                    } else {
                        ""
                    }
                    log(
                        'I',
                        TAG,
                        String.format(
                            Locale.US,
                            "RTT(60s n=%d): last=%.2fms ewma=%.2fms p50=%.2fms p95=%.2fms%s",
                            s.sampleCount60s,
                            s.lastMs ?: 0.0,
                            s.ewmaMs ?: 0.0,
                            s.p50Ms ?: 0.0,
                            s.p95Ms ?: 0.0,
                            udpInfo
                        )
                    )
                }
            }
        }
    }

    private fun pruneStalePings() {
        val cutoff = System.nanoTime() - 60_000_000_000L
        val it = pendingPings.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value < cutoff) it.remove()
        }
    }

    private suspend fun readLoop() {
        val buf = ByteArray(READ_BUFFER_SIZE)
        try {
            while (!closed.get()) {
                val read = transport.read(buf, 0, buf.size)
                if (read <= 0) {
                    val reason = if (decoder.hasPendingBytes) "eof_mid_frame" else "eof"
                    close(reason)
                    return
                }
                lastRxNs.set(System.nanoTime())
                val frames = decoder.feed(buf, 0, read)
                for (frame in frames) {
                    handleIncomingFrame(frame)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (pe: ProtocolException) {
            log('E', TAG, "Protocol error on session $sessionId: ${pe.message}")
            close("protocol_error:${pe.message}")
        } catch (t: Throwable) {
            if (!closed.get()) {
                log('W', TAG, "Read error on session $sessionId: ${t.message}")
                close("read_error:${t.message}")
            }
        }
    }

    private suspend fun handleIncomingFrame(frame: Frame) {
        if (frame.channel == Channels.CONTROL) {
            if (frame.kind != 0) return
            val msg = ControlJson.decode(frame.payload)
            if (msg is ControlMessage.Unknown) return

            if (_state.value !is SessionState.Authenticated) {
                if (msg is ControlMessage.StartFeature ||
                    msg is ControlMessage.StopFeature ||
                    msg is ControlMessage.Settings
                ) {
                    throw ProtocolException("Control message ${msg::class.simpleName} received before AuthOk")
                }
                handshakeChannel.trySend(msg)
                if (msg is ControlMessage.AuthOk) {
                    postAuthReady.await()
                }
                return
            }

            when (msg) {
                is ControlMessage.Ping -> {
                    runCatching { sendControl(ControlMessage.Pong(msg.id)) }
                }
                is ControlMessage.Pong -> {
                    val sentNs = pendingPings.remove(msg.id)
                    if (sentNs != null) {
                        val rttMs = (System.nanoTime() - sentNs) / 1_000_000.0
                        _rttStats.value = rttTracker.recordSample(rttMs)
                    }
                }
                is ControlMessage.UdpOffer -> {
                    val ip = resolvedPeerIp
                    if (!ip.isNullOrBlank()) {
                        udpTransport?.setRemoteEndpoint(ip, msg.port)
                    }
                }
                is ControlMessage.Bye -> {
                    log('I', TAG, "Received Bye from peer: ${msg.reason}")
                    close("peer_bye:${msg.reason}")
                    return
                }
                else -> Unit
            }
            val buffered = synchronized(controlPendingLock) {
                if (!controlSubscriberAttached) {
                    if (pendingControlFrames.size >= MAX_PENDING_CONTROL_FRAMES) {
                        pendingControlFrames.removeFirst()
                    }
                    pendingControlFrames.addLast(frame)
                    true
                } else {
                    false
                }
            }
            if (!buffered) {
                getOrCreateChannelFlow(Channels.CONTROL).tryEmit(frame)
            }
        } else {
            if (_state.value !is SessionState.Authenticated) {
                log('W', TAG, "Ignoring pre-auth frame on channel=${frame.channel}")
                return
            }
            getOrCreateChannelFlow(frame.channel).tryEmit(frame)
        }
    }

    private fun handleIncomingUdpFrame(frame: Frame) {
        if (closed.get() || _state.value !is SessionState.Authenticated) return
        if (!isUdpEligibleChannel(frame.channel)) return
        lastRxNs.set(System.nanoTime())
        getOrCreateChannelFlow(frame.channel).tryEmit(frame)
    }

    private suspend fun writeLoop() {
        try {
            while (!closed.get()) {
                val frame = highPriorityQueue.tryReceive().getOrNull()
                    ?: select<Frame?> {
                        highPriorityQueue.onReceiveCatching { it.getOrNull() }
                        normalPriorityQueue.onReceiveCatching { it.getOrNull() }
                    }
                    ?: break

                val encoded = FrameCodec.encode(frame)
                withTimeout(writeTimeoutMs) {
                    transport.write(encoded, 0, encoded.size)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!closed.get()) {
                log('W', TAG, "Write error on session $sessionId: ${t.message}")
                close("write_error:${t.message}")
            }
        }
    }

    private fun getOrCreateChannelFlow(channel: Int): MutableSharedFlow<Frame> =
        channelFlows.computeIfAbsent(channel) {
            MutableSharedFlow(extraBufferCapacity = 128, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        }

    private data class Quad(
        val nonceA: ByteArray,
        val deviceIdA: String,
        val nonceB: ByteArray,
        val deviceIdB: String
    )

    companion object {
        private const val TAG = "ProtocolSession"
        private const val READ_BUFFER_SIZE = 16 * 1024
        private const val QUEUE_CAPACITY = 256
        private const val NORMAL_QUEUE_CAPACITY = 32
        private const val MAX_PENDING_CONTROL_FRAMES = 64
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 10_000L
        const val DEFAULT_WRITE_TIMEOUT_MS = 5_000L
        const val DEFAULT_PING_INTERVAL_MS = 1_000L
        const val DEFAULT_RTT_LOG_INTERVAL_MS = 5_000L
        const val DEFAULT_READ_IDLE_TIMEOUT_MS = 8_000L

        val DEFAULT_CAPS = ProtocolConstants.DEFAULT_V2_CAPS

        fun isHighPriorityChannel(channel: Int): Boolean =
            channel == Channels.CONTROL || channel == Channels.MOUSE || channel == Channels.KEYBOARD

        fun isUdpEligibleChannel(channel: Int): Boolean =
            channel == Channels.MIC ||
                channel == Channels.PC_AUDIO ||
                channel == Channels.PHONE_AUDIO ||
                channel == Channels.MOUSE
    }
}
