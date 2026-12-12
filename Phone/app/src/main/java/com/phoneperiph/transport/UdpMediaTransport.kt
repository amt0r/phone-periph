package com.phoneperiph.transport

import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.FrameCodec
import com.phoneperiph.protocol.FrameKinds
import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.protocol.ReplayWindow
import com.phoneperiph.protocol.UdpPacketCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Encrypted UDP media/HID transport using AES-256-GCM ([UdpPacketCodec])
 * and a 64-bit sliding [ReplayWindow].
 */
class UdpMediaTransport(
    private val sendKey: ByteArray,
    private val recvKey: ByteArray,
    private val sessionTag: ByteArray,
    preferredPort: Int = ProtocolConstants.DEFAULT_UDP_MEDIA_PORT,
    private val onFrameReceived: suspend (Frame) -> Unit,
    private val log: (level: Char, tag: String, message: String) -> Unit = { _, _, _ -> },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val socket: DatagramSocket = bindSocket(preferredPort).apply { configureSocket(this) }
    private val replayWindow = ReplayWindow()
    private val nextSeq = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    private val remoteLock = Any()

    @Volatile private var remoteAddress: InetSocketAddress? = null
    @Volatile private var ready: Boolean = false
    private var rxJob: Job? = null

    private val txPacketsCount = AtomicLong(0L)
    private val rxPacketsCount = AtomicLong(0L)
    private val droppedPacketsCount = AtomicLong(0L)

    val localPort: Int
        get() = socket.localPort

    val isReady: Boolean
        get() = ready

    val txPackets: Long
        get() = txPacketsCount.get()

    val rxPackets: Long
        get() = rxPacketsCount.get()

    val droppedPackets: Long
        get() = droppedPacketsCount.get()

    fun start() {
        if (rxJob != null || closed.get()) return
        rxJob = scope.launch { receiveLoop() }
    }

    fun setRemoteEndpoint(host: String, port: Int) {
        if (host.isBlank() || port !in 1..65535 || closed.get()) return
        scope.launch {
            val resolved = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return@launch
            val target = InetSocketAddress(resolved, port)
            synchronized(remoteLock) {
                remoteAddress = target
            }
            log('I', TAG, "UDP media remote endpoint set to ${resolved.hostAddress}:$port (localPort=$localPort)")
            sendProbeBurst(target)
        }
    }

    suspend fun sendEncodedFrame(encodedFrame: ByteArray): Boolean {
        if (closed.get()) return false
        val target = synchronized(remoteLock) { remoteAddress } ?: return false
        val seq = nextSeq.incrementAndGet()
        val datagram = UdpPacketCodec.encrypt(sendKey, sessionTag, seq, encodedFrame)
        return withContext(Dispatchers.IO) {
            try {
                val pkt = DatagramPacket(datagram, datagram.size, target)
                socket.send(pkt)
                txPacketsCount.incrementAndGet()
                true
            } catch (t: Throwable) {
                if (!closed.get()) {
                    log('D', TAG, "UDP send error: ${t.message}")
                }
                false
            }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready = false
        runCatching { socket.close() }
        rxJob?.cancel()
        scope.cancel()
    }

    private suspend fun sendProbeBurst(target: InetSocketAddress) {
        val encoded = FrameCodec.encode(
            Frame(
                channel = Channels.CONTROL,
                kind = FrameKinds.UDP_PROBE,
                flags = 0,
                timestampUs = 0L,
                payload = ByteArray(0),
            )
        )
        for (i in 0 until 3) {
            if (closed.get() || ready || !scope.isActive) break
            synchronized(remoteLock) {
                if (remoteAddress == null) remoteAddress = target
            }
            sendEncodedFrame(encoded)
            delay(100L)
        }
    }

    private suspend fun receiveLoop() {
        val buf = ByteArray(2048)
        val packet = DatagramPacket(buf, buf.size)
        try {
            while (scope.isActive && !closed.get()) {
                packet.length = buf.size
                socket.receive(packet)

                val decrypted = try {
                    UdpPacketCodec.decrypt(recvKey, sessionTag, packet.data, packet.offset, packet.length)
                } catch (_: Throwable) {
                    droppedPacketsCount.incrementAndGet()
                    continue
                }

                if (!replayWindow.checkAndAccept(decrypted.seq)) {
                    droppedPacketsCount.incrementAndGet()
                    continue
                }

                val frame = decodeSingleFrame(decrypted.plaintext)
                if (frame == null) {
                    droppedPacketsCount.incrementAndGet()
                    continue
                }

                rxPacketsCount.incrementAndGet()

                if (frame.channel == Channels.CONTROL && frame.kind == FrameKinds.UDP_PROBE) {
                    val sender = InetSocketAddress(packet.address, packet.port)
                    synchronized(remoteLock) {
                        remoteAddress = sender
                    }
                    val firstReady = !ready
                    ready = true
                    if (firstReady) {
                        log('I', TAG, "UDP media path READY (probe rx from ${packet.address.hostAddress}:${packet.port})")
                    }
                    val ackEncoded = FrameCodec.encode(
                        Frame(channel = Channels.CONTROL, kind = FrameKinds.UDP_PROBE_ACK)
                    )
                    sendEncodedFrame(ackEncoded)
                    continue
                }

                if (frame.channel == Channels.CONTROL && frame.kind == FrameKinds.UDP_PROBE_ACK) {
                    val sender = InetSocketAddress(packet.address, packet.port)
                    synchronized(remoteLock) {
                        remoteAddress = sender
                    }
                    val firstReady = !ready
                    ready = true
                    if (firstReady) {
                        log('I', TAG, "UDP media path READY (probe ack from ${packet.address.hostAddress}:${packet.port})")
                    }
                    continue
                }

                onFrameReceived(frame)
            }
        } catch (_: CancellationException) {
            // normal shutdown
        } catch (_: SocketException) {
            // socket closed
        } catch (t: Throwable) {
            if (!closed.get()) {
                log('W', TAG, "UDP receive loop ended: ${t.message}")
            }
        }
    }

    private fun decodeSingleFrame(plaintext: ByteArray): Frame? {
        if (plaintext.size < ProtocolConstants.HEADER_SIZE) return null
        return try {
            val hdr = FrameCodec.decodeHeader(plaintext, 0)
            if (ProtocolConstants.HEADER_SIZE + hdr.payloadLength != plaintext.size) {
                return null
            }
            val payload = if (hdr.payloadLength == 0) {
                ByteArray(0)
            } else {
                plaintext.copyOfRange(ProtocolConstants.HEADER_SIZE, plaintext.size)
            }
            Frame(
                channel = hdr.channel,
                kind = hdr.kind,
                flags = hdr.flags,
                timestampUs = hdr.timestampUs,
                payload = payload,
            )
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TAG = "UdpMedia"

        private fun bindSocket(preferredPort: Int): DatagramSocket {
            if (preferredPort > 0) {
                runCatching {
                    return DatagramSocket(InetSocketAddress(InetAddress.getByName("0.0.0.0"), preferredPort))
                }
            }
            return DatagramSocket(0)
        }

        private fun configureSocket(s: DatagramSocket) {
            runCatching { s.sendBufferSize = 32 * 1024 }
            runCatching { s.receiveBufferSize = 32 * 1024 }
            runCatching { s.trafficClass = 0xB8 }
        }
    }
}
