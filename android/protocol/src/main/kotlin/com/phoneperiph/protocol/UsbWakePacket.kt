package com.phoneperiph.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Signed USB-tether wake beacon sent from PC to phone gateway `:47803` so the phone can
 * discover the PC's USB RNDIS IP immediately and migrate from Wi-Fi to USB TLS.
 *
 * Wire format:
 * `ASCII("PPW2") (4B) || u16 LE jsonLen (2B) || UTF8(json) || HMAC-SHA256(secret, magic || u16_le || json) (32B)`
 */
@Serializable
data class UsbWakeBeacon(
    val deviceId: String,
    val host: String,
    val port: Int,
    val ts: Long,
) {
    init {
        if (deviceId.isBlank()) throw ProtocolException("UsbWakeBeacon deviceId must not be empty")
        if (host.isBlank()) throw ProtocolException("UsbWakeBeacon host must not be empty")
        if (port !in 1..65535) throw ProtocolException("UsbWakeBeacon port out of range: $port")
    }
}

object UsbWakePacket {
    private val magicBytes = ProtocolConstants.USB_WAKE_MAGIC.toByteArray(Charsets.US_ASCII)
    private const val HEADER_LEN = 4 + 2 // "PPW2" + u16 LE length
    private const val HMAC_LEN = 32
    const val DEFAULT_MAX_DRIFT_SEC: Long = 60L

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(beacon: UsbWakeBeacon, secret: ByteArray): ByteArray {
        if (secret.size != ProtocolConstants.SECRET_LENGTH) {
            throw ProtocolException("secret must be ${ProtocolConstants.SECRET_LENGTH} bytes")
        }
        val jsonBytes = json.encodeToString(UsbWakeBeacon.serializer(), beacon).encodeToByteArray()
        if (jsonBytes.size > 0xFFFF) {
            throw ProtocolException("UsbWakeBeacon JSON too large: ${jsonBytes.size}")
        }

        val bodyLen = HEADER_LEN + jsonBytes.size
        val out = ByteArray(bodyLen + HMAC_LEN)
        magicBytes.copyInto(out, 0)
        out[4] = (jsonBytes.size and 0xFF).toByte()
        out[5] = ((jsonBytes.size ushr 8) and 0xFF).toByte()
        jsonBytes.copyInto(out, HEADER_LEN)

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        mac.update(out, 0, bodyLen)
        val tag = mac.doFinal()
        tag.copyInto(out, bodyLen)
        return out
    }

    fun decodeAndVerify(
        packet: ByteArray,
        secret: ByteArray,
        nowEpochSec: Long? = System.currentTimeMillis() / 1000L,
        maxDriftSec: Long = DEFAULT_MAX_DRIFT_SEC,
    ): UsbWakeBeacon {
        if (secret.size != ProtocolConstants.SECRET_LENGTH) {
            throw ProtocolException("secret must be ${ProtocolConstants.SECRET_LENGTH} bytes")
        }
        if (packet.size < HEADER_LEN + HMAC_LEN) {
            throw ProtocolException("UsbWakePacket too short: ${packet.size}")
        }
        for (i in 0 until 4) {
            if (packet[i] != magicBytes[i]) {
                throw ProtocolException("Invalid UsbWakePacket magic")
            }
        }
        val jsonLen = (packet[4].toInt() and 0xFF) or ((packet[5].toInt() and 0xFF) shl 8)
        val expectedLen = HEADER_LEN + jsonLen + HMAC_LEN
        if (packet.size != expectedLen) {
            throw ProtocolException("UsbWakePacket length mismatch: expected=$expectedLen actual=${packet.size}")
        }

        val bodyLen = HEADER_LEN + jsonLen
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        mac.update(packet, 0, bodyLen)
        val expectedTag = mac.doFinal()
        val actualTag = packet.copyOfRange(bodyLen, packet.size)
        if (!MessageDigest.isEqual(expectedTag, actualTag)) {
            throw ProtocolException("UsbWakePacket HMAC verification failed")
        }

        val jsonStr = packet.copyOfRange(HEADER_LEN, bodyLen).decodeToString()
        val beacon = try {
            json.decodeFromString(UsbWakeBeacon.serializer(), jsonStr)
        } catch (e: SerializationException) {
            throw ProtocolException("Malformed UsbWakeBeacon JSON", e)
        } catch (e: IllegalArgumentException) {
            throw ProtocolException("Invalid UsbWakeBeacon", e)
        }

        if (nowEpochSec != null && abs(nowEpochSec - beacon.ts) > maxDriftSec) {
            throw ProtocolException("UsbWakeBeacon timestamp drift too large: ts=${beacon.ts} now=$nowEpochSec")
        }
        return beacon
    }
}
