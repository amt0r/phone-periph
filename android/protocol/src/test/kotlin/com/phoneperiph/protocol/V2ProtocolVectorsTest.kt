package com.phoneperiph.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V2ProtocolVectorsTest {
    @Serializable
    private data class UdpVector(
        val seq: Long,
        val frameChannel: Int,
        val frameKind: Int,
        val frameFlags: Int,
        val frameTimestampUs: Long,
        val framePayloadHex: String,
        val expectedFrameHex: String,
        val expectedDatagramHex: String,
    )

    @Serializable
    private data class PairingVector(
        val version: Int,
        val deviceId: String,
        val deviceName: String,
        val host: String,
        val port: Int,
        val secretBase64: String,
        val fingerprint: String,
        val hosts: List<String>,
        val expectedUri: String,
    )

    @Serializable
    private data class UsbWakeVector(
        val deviceId: String,
        val host: String,
        val port: Int,
        val ts: Long,
        val expectedPacketHex: String,
    )

    @Serializable
    private data class V2VectorsFile(
        val udpKdfDomain: String,
        val secretBase64: String,
        val nonceABase64: String,
        val nonceBBase64: String,
        val deviceIdA: String,
        val deviceIdB: String,
        val expectedKeyAtoBHex: String,
        val expectedKeyBtoAHex: String,
        val expectedSessionTagHex: String,
        val udpVector: UdpVector,
        val udpOfferJson: String,
        val udpOfferPort: Int,
        val pairing: PairingVector,
        val usbWake: UsbWakeVector,
    )

    private val vector: V2VectorsFile by lazy {
        Json.decodeFromString(VectorLoader.loadText("v2_vectors.json"))
    }

    @Test
    fun udpKdfAndAeadGoldenVectorMatchesBitForBit() {
        assertEquals(ProtocolConstants.UDP_KDF_DOMAIN, vector.udpKdfDomain)
        val secret = AuthHelper.decodeSecretBase64(vector.secretBase64)
        val nonceA = AuthHelper.decodeNonceBase64(vector.nonceABase64)
        val nonceB = AuthHelper.decodeNonceBase64(vector.nonceBBase64)

        val keys = AuthHelper.deriveUdpKeys(secret, nonceA, nonceB, vector.deviceIdA, vector.deviceIdB)
        assertEquals(vector.expectedKeyAtoBHex, keys.keyAtoB.toHex())
        assertEquals(vector.expectedKeyBtoAHex, keys.keyBtoA.toHex())
        assertEquals(vector.expectedSessionTagHex, keys.sessionTag.toHex())

        val uv = vector.udpVector
        val frame = Frame(
            channel = uv.frameChannel,
            kind = uv.frameKind,
            flags = uv.frameFlags,
            timestampUs = uv.frameTimestampUs,
            payload = uv.framePayloadHex.hexToBytes(),
        )
        val encodedFrame = FrameCodec.encode(frame)
        assertEquals(uv.expectedFrameHex, encodedFrame.toHex())

        val datagram = UdpPacketCodec.encrypt(keys.keyAtoB, keys.sessionTag, uv.seq, encodedFrame)
        assertEquals(uv.expectedDatagramHex, datagram.toHex())

        val decrypted = UdpPacketCodec.decrypt(keys.keyAtoB, keys.sessionTag, datagram)
        assertEquals(uv.seq, decrypted.seq)
        assertArrayEquals(encodedFrame, decrypted.plaintext)

        // Tamper ciphertext -> fails AEAD
        val tampered = datagram.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0xFF).toByte()
        var failed = false
        try {
            UdpPacketCodec.decrypt(keys.keyAtoB, keys.sessionTag, tampered)
        } catch (_: ProtocolException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun udpOfferRoundTrip() {
        val decoded = ControlJson.decode(vector.udpOfferJson)
        assertEquals(ControlMessage.UdpOffer(vector.udpOfferPort), decoded)
        val reEncoded = ControlJson.encodeToString(decoded)
        assertEquals(decoded, ControlJson.decode(reEncoded))
    }

    @Test
    fun pairingPayloadRoundTripAndNormalization() {
        val pv = vector.pairing
        val payload = PairingPayload(
            version = pv.version,
            deviceId = pv.deviceId,
            deviceName = pv.deviceName,
            host = pv.host,
            port = pv.port,
            secretBase64 = pv.secretBase64,
            certFingerprintSha256 = pv.fingerprint,
            hosts = pv.hosts,
        )
        assertEquals(pv.expectedUri, payload.toUriString())
        val parsed = PairingPayload.parse(pv.expectedUri)
        assertEquals(payload, parsed)

        val colonFp = PairingPayload.formatFingerprintColon(pv.fingerprint)
        assertEquals(pv.fingerprint, PairingPayload.normalizeFingerprint(colonFp))
    }

    @Test
    fun usbWakePacketGoldenVectorAndReplayWindow() {
        val secret = AuthHelper.decodeSecretBase64(vector.secretBase64)
        val wv = vector.usbWake
        val beacon = UsbWakeBeacon(wv.deviceId, wv.host, wv.port, wv.ts)
        val pkt = UsbWakePacket.encode(beacon, secret)
        assertEquals(wv.expectedPacketHex, pkt.toHex())

        val verified = UsbWakePacket.decodeAndVerify(pkt, secret, nowEpochSec = wv.ts + 10)
        assertEquals(beacon, verified)

        // Stale timestamp rejected
        var staleRejected = false
        try {
            UsbWakePacket.decodeAndVerify(pkt, secret, nowEpochSec = wv.ts + 120)
        } catch (_: ProtocolException) {
            staleRejected = true
        }
        assertTrue(staleRejected)

        // ReplayWindow sliding checks
        val win = ReplayWindow()
        assertFalse(win.checkAndAccept(0L))
        assertTrue(win.checkAndAccept(1L))
        assertFalse(win.checkAndAccept(1L))
        assertTrue(win.checkAndAccept(100L))
        assertTrue(win.checkAndAccept(99L))
        assertFalse(win.checkAndAccept(99L))
        assertFalse(win.checkAndAccept(36L)) // 100 - 36 = 64 -> outside 64-packet window
        assertTrue(win.checkAndAccept(37L))
    }
}
