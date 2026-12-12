package com.phoneperiph.transport

import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.protocol.UsbWakePacket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Listens on UDP `:47803` for signed [UsbWakePacket] beacons from the PC over USB tethering,
 * emitting high-priority (`priority = 1`) PC endpoints so the phone immediately switches from Wi-Fi to USB TLS.
 */
@Singleton
class UsbWakeListener @Inject constructor(
    private val logBuffer: LogBuffer,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _wakeEndpoints = MutableSharedFlow<DiscoveredPcEndpoint>(extraBufferCapacity = 16)
    val wakeEndpoints: SharedFlow<DiscoveredPcEndpoint> = _wakeEndpoints.asSharedFlow()

    @Volatile private var secretProvider: (() -> ByteArray?)? = null
    @Volatile private var expectedPcDeviceIdProvider: (() -> String?)? = null
    private var socket: DatagramSocket? = null
    private var listenJob: Job? = null

    fun start(
        secretProvider: () -> ByteArray?,
        expectedPcDeviceIdProvider: () -> String?,
        port: Int = ProtocolConstants.DEFAULT_USB_WAKE_PORT,
    ) {
        this.secretProvider = secretProvider
        this.expectedPcDeviceIdProvider = expectedPcDeviceIdProvider
        if (listenJob?.isActive == true) return

        listenJob = scope.launch {
            val sock = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
                }
            }.onFailure { t ->
                logBuffer.w(TAG, "Failed binding USB wake UDP listener on :$port: ${t.message}")
            }.getOrNull() ?: return@launch

            socket = sock
            logBuffer.i(TAG, "USB wake listener bound on 0.0.0.0:$port")

            val buf = ByteArray(1024)
            val pkt = DatagramPacket(buf, buf.size)
            try {
                while (isActive && !sock.isClosed) {
                    pkt.length = buf.size
                    sock.receive(pkt)

                    val secret = secretProvider() ?: continue
                    val raw = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                    val beacon = try {
                        UsbWakePacket.decodeAndVerify(raw, secret)
                    } catch (_: Throwable) {
                        continue
                    }

                    val expectedId = expectedPcDeviceIdProvider()?.takeIf { it.isNotBlank() }
                    if (expectedId != null && beacon.deviceId != expectedId) {
                        continue
                    }

                    _wakeEndpoints.tryEmit(
                        DiscoveredPcEndpoint(
                            host = beacon.host,
                            port = beacon.port,
                            deviceId = beacon.deviceId,
                            serviceName = "usb-wake",
                            source = "usb-wake",
                            priority = 1,
                        )
                    )
                }
            } catch (_: CancellationException) {
                // normal stop
            } catch (_: SocketException) {
                // closed
            } catch (t: Throwable) {
                logBuffer.w(TAG, "USB wake listener stopped: ${t.message}")
            } finally {
                runCatching { sock.close() }
                if (socket === sock) socket = null
            }
        }
    }

    fun stop() {
        runCatching { socket?.close() }
        socket = null
        listenJob?.cancel()
        listenJob = null
    }

    companion object {
        private const val TAG = "UsbWakeListener"
    }
}
