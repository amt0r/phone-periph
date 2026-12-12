package com.phoneperiph

import com.phoneperiph.protocol.AuthHelper
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.FrameCodec
import com.phoneperiph.protocol.FrameKinds
import com.phoneperiph.protocol.MouseEvent
import com.phoneperiph.transport.PinnedTrustManager
import com.phoneperiph.transport.UdpMediaTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.nio.file.Files

class TlsAndUdpTest {

    private fun createSelfSignedCertWithKeytool(): X509Certificate {
        val dir = Files.createTempDirectory("pp-cert-test").toFile()
        try {
            val ksFile = dir.resolve("test.p12")
            val keytool = (System.getProperty("java.home") ?: error("java.home not set")) + "/bin/keytool"
            val proc = ProcessBuilder(
                keytool, "-genkeypair",
                "-alias", "test",
                "-keyalg", "EC",
                "-groupname", "secp256r1",
                "-dname", "CN=PhonePeriphTest",
                "-validity", "30",
                "-storetype", "PKCS12",
                "-keystore", ksFile.absolutePath,
                "-storepass", "changeit",
                "-keypass", "changeit"
            ).redirectErrorStream(true).start()
            val exit = proc.waitFor()
            require(exit == 0) { "keytool failed ($exit): ${proc.inputStream.bufferedReader().readText()}" }

            val ks = KeyStore.getInstance("PKCS12")
            ksFile.inputStream().use { ks.load(it, "changeit".toCharArray()) }
            return ks.getCertificate("test") as X509Certificate
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pinnedTrustManagerAcceptsExactPinAndRejectsMismatchOrEmptyChain() {
        val cert = createSelfSignedCertWithKeytool()
        val fp = PinnedTrustManager.computeSha256Hex(cert)
        val tm = PinnedTrustManager(fp)

        tm.checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
        assertEquals(fp, tm.lastVerifiedFingerprintHex)

        val wrongFp = (if (fp[0] == '0') '1' else '0') + fp.substring(1)
        val wrongTm = PinnedTrustManager(wrongFp)
        var mismatchRejected = false
        try {
            wrongTm.checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
        } catch (_: CertificateException) {
            mismatchRejected = true
        }
        assertTrue(mismatchRejected)

        var emptyRejected = false
        try {
            tm.checkServerTrusted(emptyArray(), "ECDHE_ECDSA")
        } catch (_: CertificateException) {
            emptyRejected = true
        }
        assertTrue(emptyRejected)
    }

    @Test
    fun udpMediaTransportLoopbackProbeTransfersEncryptedFramesAndDropsTampered() = runBlocking {
        val secret = AuthHelper.generateSecret()
        val nonceA = AuthHelper.generateNonce()
        val nonceB = AuthHelper.generateNonce()
        val keys = AuthHelper.deriveUdpKeys(secret, nonceA, nonceB, "phone-1", "pc-1")

        val rxA = CompletableDeferred<Frame>()
        val rxB = CompletableDeferred<Frame>()

        val udpA = UdpMediaTransport(
            sendKey = keys.keyAtoB,
            recvKey = keys.keyBtoA,
            sessionTag = keys.sessionTag,
            preferredPort = 0,
            onFrameReceived = { frame -> rxA.complete(frame) }
        )
        val udpB = UdpMediaTransport(
            sendKey = keys.keyBtoA,
            recvKey = keys.keyAtoB,
            sessionTag = keys.sessionTag,
            preferredPort = 0,
            onFrameReceived = { frame -> rxB.complete(frame) }
        )

        try {
            udpA.start()
            udpB.start()
            udpA.setRemoteEndpoint("127.0.0.1", udpB.localPort)
            udpB.setRemoteEndpoint("127.0.0.1", udpA.localPort)

            withTimeout(3_000L) {
                while (!udpA.isReady || !udpB.isReady) {
                    delay(20L)
                }
            }

            val opusBytes = byteArrayOf(11, 22, 33, 44, 55)
            val frameToB = Frame(Channels.MIC, FrameKinds.AUDIO_OPUS, 0, 1234L, opusBytes)
            assertTrue(udpA.sendEncodedFrame(FrameCodec.encode(frameToB)))
            val gotB = withTimeout(2_000L) { rxB.await() }
            assertEquals(Channels.MIC, gotB.channel)
            assertEquals(FrameKinds.AUDIO_OPUS, gotB.kind)
            assertArrayEquals(opusBytes, gotB.payload)

            val mouseBytes = MouseEvent(10, -5, 0, 0).encode()
            val frameToA = Frame(Channels.MOUSE, 0, 0, 5678L, mouseBytes)
            assertTrue(udpB.sendEncodedFrame(FrameCodec.encode(frameToA)))
            val gotA = withTimeout(2_000L) { rxA.await() }
            assertEquals(Channels.MOUSE, gotA.channel)
            assertArrayEquals(mouseBytes, gotA.payload)

            // Send bogus/tampered packet to udpB -> droppedPackets increases
            val beforeDrop = udpB.droppedPackets
            DatagramSocket().use { raw ->
                val bogus = ByteArray(40) { 0x5A }
                raw.send(DatagramPacket(bogus, bogus.size, InetAddress.getByName("127.0.0.1"), udpB.localPort))
            }
            withTimeout(1_000L) {
                while (udpB.droppedPackets == beforeDrop) {
                    delay(15L)
                }
            }
            assertTrue(udpB.droppedPackets > beforeDrop)
        } finally {
            udpA.close()
            udpB.close()
        }
    }
}
