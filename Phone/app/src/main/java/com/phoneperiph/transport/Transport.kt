package com.phoneperiph.transport

import kotlinx.coroutines.flow.StateFlow

sealed interface TransportState {
    data object Disconnected : TransportState
    data object Connecting : TransportState
    data class Connected(val endpoint: Endpoint) : TransportState
    data class Error(val reason: String) : TransportState
}

data class Endpoint(
    val host: String,
    val port: Int,
    val transportId: String
)

/**
 * Byte-stream transport abstraction (USB tethering, LAN TCP, etc.).
 * Implementations must remain independent of protocol framing and features.
 */
interface Transport {
    val id: String
    val state: StateFlow<TransportState>
    val remoteIp: String? get() = null
    val localIp: String? get() = null
    val tlsProtocol: String? get() = null

    suspend fun open(endpoint: Endpoint)
    suspend fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size): Int
    suspend fun write(data: ByteArray, offset: Int = 0, length: Int = data.size)
    suspend fun close()
}

/**
 * Discovers or resolves candidate host endpoints for a given transport type.
 */
interface EndpointResolver {
    val id: String
    suspend fun resolve(preferredHost: String?): List<Endpoint>
}
