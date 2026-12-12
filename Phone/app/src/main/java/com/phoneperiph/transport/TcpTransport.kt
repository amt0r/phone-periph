package com.phoneperiph.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * TCP byte-stream [Transport] supporting both accepted server sockets and outbound client sockets.
 * Configures TCP_NODELAY, SO_KEEPALIVE, and enforces a write timeout by closing the socket on stall.
 */
class TcpTransport(
    private val existingSocket: Socket? = null,
    private val writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS,
    override val id: String = ID
) : Transport {

    private val _state = MutableStateFlow<TransportState>(
        if (existingSocket != null && existingSocket.isConnected && !existingSocket.isClosed) {
            val remote = existingSocket.inetAddress?.hostAddress.orEmpty()
            TransportState.Connected(Endpoint(remote, existingSocket.port, id))
        } else {
            TransportState.Disconnected
        }
    )
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val socketLock = Any()
    @Volatile
    private var socket: Socket? = existingSocket?.also { configureSocket(it) }

    val remoteAddress: String
        get() = socket?.inetAddress?.hostAddress ?: "unknown"

    val localAddress: String
        get() = socket?.localAddress?.hostAddress ?: "unknown"

    override val remoteIp: String?
        get() = socket?.inetAddress?.hostAddress

    override val localIp: String?
        get() = socket?.localAddress?.hostAddress

    override suspend fun open(endpoint: Endpoint) {
        if (socket != null) {
            throw IllegalStateException("TcpTransport is already open")
        }
        _state.value = TransportState.Connecting
        try {
            val connected = withContext(Dispatchers.IO) {
                Socket().apply {
                    configureSocket(this)
                    connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
                }
            }
            synchronized(socketLock) {
                socket = connected
            }
            _state.value = TransportState.Connected(endpoint)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            _state.value = TransportState.Error(t.message ?: "connect_failed")
            throw t
        }
    }

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val active = socket ?: throw IOException("Transport not open")
        return withContext(Dispatchers.IO) {
            active.getInputStream().read(buffer, offset, length)
        }
    }

    override suspend fun write(data: ByteArray, offset: Int, length: Int) {
        val active = socket ?: throw IOException("Transport not open")
        try {
            withTimeout(writeTimeoutMs) {
                withContext(Dispatchers.IO) {
                    val out = active.getOutputStream()
                    out.write(data, offset, length)
                    out.flush()
                }
            }
        } catch (ce: CancellationException) {
            runCatching { close() }
            throw ce
        } catch (t: Throwable) {
            runCatching { close() }
            throw t
        }
    }

    override suspend fun close() {
        val toClose = synchronized(socketLock) {
            val current = socket
            socket = null
            current
        }
        if (toClose != null) {
            withContext(Dispatchers.IO) {
                runCatching { toClose.close() }
            }
        }
        _state.value = TransportState.Disconnected
    }

    private fun configureSocket(s: Socket) {
        runCatching { s.tcpNoDelay = true }
        runCatching { s.keepAlive = true }
        runCatching { s.sendBufferSize = 32 * 1024 }
        runCatching { s.receiveBufferSize = 32 * 1024 }
        // DSCP EF (0xB8) maps to WMM AC_VO on Android/Linux Wi-Fi to avoid power-save batching.
        runCatching { s.trafficClass = 0xB8 }
    }

    companion object {
        const val ID = "tcp"
        const val DEFAULT_PORT = 47800
        const val CONNECT_TIMEOUT_MS = 5_000
        const val DEFAULT_WRITE_TIMEOUT_MS = 5_000L

        fun bindListener(port: Int = DEFAULT_PORT): ServerSocket {
            return ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
            }
        }
    }
}
