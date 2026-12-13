package com.phoneperiph

import com.phoneperiph.protocol.AuthHelper
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.FrameCodec
import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.session.ProtocolSession
import com.phoneperiph.session.SessionRole
import com.phoneperiph.session.SessionState
import com.phoneperiph.transport.Endpoint
import com.phoneperiph.transport.Transport
import com.phoneperiph.transport.TransportState
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class ProtocolSessionTest {

    private class InMemoryTransport(
        private val inbound: Channel<ByteArray>,
        private val outbound: Channel<ByteArray>,
        override val id: String = "fake-mem"
    ) : Transport {
        private val _state = MutableStateFlow<TransportState>(
            TransportState.Connected(Endpoint("mem", 0, id))
        )
        override val state: StateFlow<TransportState> = _state.asStateFlow()

        private val closed = AtomicBoolean(false)
        private var currentChunk: ByteArray? = null
        private var currentOffset = 0

        override suspend fun open(endpoint: Endpoint) {
            _state.value = TransportState.Connected(endpoint)
        }

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (closed.get()) return -1
            var chunk = currentChunk
            if (chunk == null || currentOffset >= chunk.size) {
                chunk = inbound.receiveCatching().getOrNull() ?: return -1
                currentChunk = chunk
                currentOffset = 0
            }
            val avail = chunk.size - currentOffset
            val toCopy = minOf(avail, length)
            chunk.copyInto(buffer, destinationOffset = offset, startIndex = currentOffset, endIndex = currentOffset + toCopy)
            currentOffset += toCopy
            if (currentOffset >= chunk.size) {
                currentChunk = null
                currentOffset = 0
            }
            return toCopy
        }

        override suspend fun write(data: ByteArray, offset: Int, length: Int) {
            if (closed.get()) throw IOException("Closed")
            val copy = data.copyOfRange(offset, offset + length)
            val sent = outbound.trySend(copy)
            if (!sent.isSuccess) {
                outbound.send(copy)
            }
        }

        override suspend fun close() {
            if (closed.compareAndSet(false, true)) {
                inbound.close()
                outbound.close()
                _state.value = TransportState.Disconnected
            }
        }
    }

    private fun createPipePair(): Pair<InMemoryTransport, InMemoryTransport> {
        val aToB = Channel<ByteArray>(Channel.UNLIMITED)
        val bToA = Channel<ByteArray>(Channel.UNLIMITED)
        return InMemoryTransport(bToA, aToB, "mem-a") to InMemoryTransport(aToB, bToA, "mem-b")
    }

    @Test
    fun mutualAuthAndPingPongSucceed() = runBlocking {
        val secret = AuthHelper.generateSecret()
        val (tA, tB) = createPipePair()

        val sA = ProtocolSession(
            transport = tA,
            role = SessionRole.INITIATOR,
            localDeviceId = "pc-1",
            localDeviceName = "PC",
            secretBytes = secret,
            pingIntervalMs = 80L,
            rttLogIntervalMs = 5_000L
        )
        val sB = ProtocolSession(
            transport = tB,
            role = SessionRole.RESPONDER,
            localDeviceId = "phone-1",
            localDeviceName = "Phone",
            secretBytes = secret,
            pingIntervalMs = 80L,
            rttLogIntervalMs = 5_000L
        )

        val authA = async { sA.startAndAuthenticate() }
        val authB = async { sB.startAndAuthenticate() }
        assertTrue(authA.await())
        assertTrue(authB.await())
        assertTrue(sA.state.value is SessionState.Authenticated)
        assertTrue(sB.state.value is SessionState.Authenticated)

        // Wait for at least one Ping/Pong RTT sample on both sides
        withTimeout(3_000L) {
            sA.rttStats.first { it.sampleCount60s >= 1 }
            sB.rttStats.first { it.sampleCount60s >= 1 }
        }

        // Send frame on mouse channel (subscribe before sending)
        val receiveJob = async {
            withTimeout(2_000L) { sA.incomingFrames(Channels.MOUSE).first() }
        }
        delay(20)
        sB.sendFrame(Frame(Channels.MOUSE, payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7)))
        val received = receiveJob.await()
        assertEquals(7, received.payload.size)

        sA.close("test_done")
        sB.close("test_done")
    }

    @Test
    fun garbageBytesClosesSessionCleanly() = runBlocking {
        val secret = AuthHelper.generateSecret()
        val (tA, tB) = createPipePair()

        val sB = ProtocolSession(
            transport = tB,
            role = SessionRole.RESPONDER,
            localDeviceId = "phone-1",
            localDeviceName = "Phone",
            secretBytes = secret,
            handshakeTimeoutMs = 2_000L
        )

        val authB = async { sB.startAndAuthenticate() }

        // Send a valid header on channel 0 with invalid/garbage JSON payload
        val garbageJson = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x01, 0x7B, 0x21)
        val frame = Frame(Channels.CONTROL, payload = garbageJson)
        tA.write(FrameCodec.encode(frame))

        assertFalse(authB.await())
        assertTrue(sB.state.value is SessionState.Closed)
        tA.close()
    }

    @Test
    fun oversizeFrameClosesSessionImmediately() = runBlocking {
        val secret = AuthHelper.generateSecret()
        val (tA, tB) = createPipePair()

        val sB = ProtocolSession(
            transport = tB,
            role = SessionRole.RESPONDER,
            localDeviceId = "phone-1",
            localDeviceName = "Phone",
            secretBytes = secret,
            handshakeTimeoutMs = 2_000L
        )

        val authB = async { sB.startAndAuthenticate() }

        // Craft 16-byte header with payloadLength = MAX_PAYLOAD_LENGTH + 1 (1,048,577)
        val oversizeLen = ProtocolConstants.MAX_PAYLOAD_LENGTH + 1
        val header = ByteArray(ProtocolConstants.HEADER_SIZE)
        header[0] = (oversizeLen and 0xFF).toByte()
        header[1] = ((oversizeLen ushr 8) and 0xFF).toByte()
        header[2] = ((oversizeLen ushr 16) and 0xFF).toByte()
        header[3] = ((oversizeLen ushr 24) and 0xFF).toByte()
        tA.write(header)

        assertFalse(authB.await())
        val closed = sB.state.value as SessionState.Closed
        assertTrue("Expected protocol_error, got ${closed.reason}", closed.reason.contains("protocol_error") || closed.reason.contains("handshake_failed"))
        tA.close()
    }

    @Test
    fun wrongSecretFailsAuthAndCloses() = runBlocking {
        val secretA = AuthHelper.generateSecret()
        val secretB = AuthHelper.generateSecret()
        val (tA, tB) = createPipePair()

        val sA = ProtocolSession(
            transport = tA,
            role = SessionRole.INITIATOR,
            localDeviceId = "pc-1",
            localDeviceName = "PC",
            secretBytes = secretA,
            handshakeTimeoutMs = 2_000L
        )
        val sB = ProtocolSession(
            transport = tB,
            role = SessionRole.RESPONDER,
            localDeviceId = "phone-1",
            localDeviceName = "Phone",
            secretBytes = secretB,
            handshakeTimeoutMs = 2_000L
        )

        val authA = async { sA.startAndAuthenticate() }
        val authB = async { sB.startAndAuthenticate() }

        assertFalse(authA.await())
        assertFalse(authB.await())
        assertTrue(sA.state.value is SessionState.Closed)
        assertTrue(sB.state.value is SessionState.Closed)
    }

    @Test
    fun disconnectMidFrameClosesCleanly() = runBlocking {
        val secret = AuthHelper.generateSecret()
        val (tA, tB) = createPipePair()

        val sB = ProtocolSession(
            transport = tB,
            role = SessionRole.RESPONDER,
            localDeviceId = "phone-1",
            localDeviceName = "Phone",
            secretBytes = secret,
            handshakeTimeoutMs = 2_000L
        )

        val authB = async { sB.startAndAuthenticate() }

        // Send only 7 bytes of a 16-byte header, then close transport
        tA.write(byteArrayOf(10, 0, 0, 0, 0, 0, 0))
        delay(50)
        tA.close()

        assertFalse(authB.await())
        assertTrue(sB.state.value is SessionState.Closed)
    }

    @Test
    fun peerAdmissionValidatorRejectsBeforeAuthOkWithBusyReason() = runBlocking {
        val secret = AuthHelper.generateSecret()
        val (tA, tB) = createPipePair()

        val initiator = ProtocolSession(
            transport = tA,
            role = SessionRole.INITIATOR,
            localDeviceId = "phone-2",
            localDeviceName = "Pixel 8",
            secretBytes = secret,
            handshakeTimeoutMs = 2_000L
        )
        val responder = ProtocolSession(
            transport = tB,
            role = SessionRole.RESPONDER,
            localDeviceId = "pc-1",
            localDeviceName = "PC",
            secretBytes = secret,
            handshakeTimeoutMs = 2_000L,
            peerAdmissionValidator = { peerId, _ ->
                if (peerId == "phone-2") ProtocolConstants.formatBusyAuthFailReason("OnePlus 11") else null
            }
        )

        val authA = async { initiator.startAndAuthenticate() }
        val authB = async { responder.startAndAuthenticate() }

        assertFalse(authA.await())
        assertFalse(authB.await())
        assertEquals("busy:OnePlus 11", responder.localAuthRejectReason)
        assertEquals("busy:OnePlus 11", initiator.peerAuthFailReason)
        assertTrue(initiator.state.value is SessionState.Closed)
        assertTrue(responder.state.value is SessionState.Closed)
    }
}
