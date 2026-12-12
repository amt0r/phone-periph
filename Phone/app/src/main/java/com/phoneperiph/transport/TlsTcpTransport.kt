package com.phoneperiph.transport

import com.phoneperiph.protocol.PairingPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * [X509TrustManager] that strictly pins the leaf server certificate by its SHA-256 fingerprint.
 * Uses constant-time [MessageDigest.isEqual] and never falls back to system CAs or plaintext.
 */
class PinnedTrustManager(expectedFingerprintHex: String) : X509TrustManager {
    val normalizedExpectedHex: String = PairingPayload.normalizeFingerprint(expectedFingerprintHex)
    private val expectedBytes: ByteArray = hexToBytes(normalizedExpectedHex)

    @Volatile
    var lastVerifiedFingerprintHex: String? = null
        private set

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificates are not accepted by PinnedTrustManager")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("Empty server certificate chain")
        }
        val leaf = chain[0]
        val actualDigest = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        if (!MessageDigest.isEqual(expectedBytes, actualDigest)) {
            val actualHex = bytesToHex(actualDigest)
            throw CertificateException(
                "TLS certificate pin mismatch: expected=${normalizedExpectedHex.take(16)}... actual=${actualHex.take(16)}..."
            )
        }
        lastVerifiedFingerprintHex = normalizedExpectedHex
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    companion object {
        fun computeSha256Hex(cert: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            return bytesToHex(digest)
        }

        private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}

/**
 * Outbound pinned-TLS [Transport] over [SSLSocket] (TLS 1.3 / TLS 1.2).
 */
class TlsTcpTransport(
    expectedFingerprintHex: String,
    private val writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS,
    override val id: String = ID,
) : Transport {

    private val trustManager = PinnedTrustManager(expectedFingerprintHex)

    private val _state = MutableStateFlow<TransportState>(TransportState.Disconnected)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val socketLock = Any()
    @Volatile private var sslSocket: SSLSocket? = null
    @Volatile private var negotiatedTlsProtocol: String? = null

    override val remoteIp: String?
        get() = sslSocket?.inetAddress?.hostAddress

    override val localIp: String?
        get() = sslSocket?.localAddress?.hostAddress

    override val tlsProtocol: String?
        get() = negotiatedTlsProtocol

    val peerFingerprintHex: String?
        get() = trustManager.lastVerifiedFingerprintHex

    override suspend fun open(endpoint: Endpoint) {
        if (sslSocket != null) {
            throw IllegalStateException("TlsTcpTransport is already open")
        }
        _state.value = TransportState.Connecting
        try {
            val connected = withContext(Dispatchers.IO) {
                val raw = Socket()
                try {
                    configureSocket(raw)
                    raw.connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
                    raw.soTimeout = CONNECT_TIMEOUT_MS

                    val sslCtx = SSLContext.getInstance("TLS")
                    sslCtx.init(null, arrayOf(trustManager), SecureRandom())
                    val ssl = sslCtx.socketFactory.createSocket(
                        raw,
                        endpoint.host,
                        endpoint.port,
                        true
                    ) as SSLSocket

                    val supported = ssl.supportedProtocols.toSet()
                    val preferred = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
                    if (preferred.isNotEmpty()) {
                        ssl.enabledProtocols = preferred.toTypedArray()
                    }
                    ssl.useClientMode = true
                    ssl.startHandshake()
                    raw.soTimeout = 0
                    ssl
                } catch (t: Throwable) {
                    runCatching { raw.close() }
                    throw t
                }
            }
            synchronized(socketLock) {
                sslSocket = connected
                negotiatedTlsProtocol = connected.session?.protocol
            }
            _state.value = TransportState.Connected(endpoint)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            _state.value = TransportState.Error(t.message ?: "tls_connect_failed")
            throw t
        }
    }

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val active = sslSocket ?: throw IOException("TlsTcpTransport not open")
        return withContext(Dispatchers.IO) {
            active.inputStream.read(buffer, offset, length)
        }
    }

    override suspend fun write(data: ByteArray, offset: Int, length: Int) {
        val active = sslSocket ?: throw IOException("TlsTcpTransport not open")
        try {
            withTimeout(writeTimeoutMs) {
                withContext(Dispatchers.IO) {
                    val out = active.outputStream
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
            val current = sslSocket
            sslSocket = null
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
        runCatching { s.trafficClass = 0xB8 }
    }

    companion object {
        const val ID = "tls"
        const val CONNECT_TIMEOUT_MS = 5_000
        const val DEFAULT_WRITE_TIMEOUT_MS = 5_000L
    }
}
