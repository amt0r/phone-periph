package com.phoneperiph.protocol

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Mutual-authentication and version-negotiation helper per docs/PROTOCOL.md.
 *
 * proof = HMAC-SHA256(secret, "phoneperiph-v1" || nonceA || nonceB || deviceIdA || deviceIdB)
 * where A = connecting side (PC) and B = listening side (phone).
 */
object AuthHelper {
    private val secureRandom = SecureRandom()
    private val domainBytes = ProtocolConstants.AUTH_DOMAIN.toByteArray(Charsets.US_ASCII)

    fun generateSecret(): ByteArray = ByteArray(ProtocolConstants.SECRET_LENGTH).also {
        secureRandom.nextBytes(it)
    }

    fun generateNonce(): ByteArray = ByteArray(ProtocolConstants.NONCE_LENGTH).also {
        secureRandom.nextBytes(it)
    }

    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun decodeNonceBase64(nonceBase64: String): ByteArray {
        val decoded = decodeBase64Strict(nonceBase64, "nonce")
        if (decoded.size != ProtocolConstants.NONCE_LENGTH) {
            throw ProtocolException(
                "Invalid nonce length: expected ${ProtocolConstants.NONCE_LENGTH} bytes, got ${decoded.size}"
            )
        }
        return decoded
    }

    fun decodeSecretBase64(secretBase64: String): ByteArray {
        val decoded = decodeBase64Strict(secretBase64, "secret")
        if (decoded.size != ProtocolConstants.SECRET_LENGTH) {
            throw ProtocolException(
                "Invalid secret length: expected ${ProtocolConstants.SECRET_LENGTH} bytes, got ${decoded.size}"
            )
        }
        return decoded
    }

    fun buildProofInput(
        nonceA: ByteArray,
        nonceB: ByteArray,
        deviceIdA: String,
        deviceIdB: String,
    ): ByteArray {
        if (nonceA.size != ProtocolConstants.NONCE_LENGTH) {
            throw ProtocolException("nonceA must be ${ProtocolConstants.NONCE_LENGTH} bytes")
        }
        if (nonceB.size != ProtocolConstants.NONCE_LENGTH) {
            throw ProtocolException("nonceB must be ${ProtocolConstants.NONCE_LENGTH} bytes")
        }
        if (deviceIdA.isEmpty()) {
            throw ProtocolException("deviceIdA must not be empty")
        }
        if (deviceIdB.isEmpty()) {
            throw ProtocolException("deviceIdB must not be empty")
        }

        val idABytes = deviceIdA.toByteArray(Charsets.UTF_8)
        val idBBytes = deviceIdB.toByteArray(Charsets.UTF_8)
        val totalSize = domainBytes.size + nonceA.size + nonceB.size + idABytes.size + idBBytes.size
        val out = ByteArray(totalSize)
        var offset = 0
        domainBytes.copyInto(out, offset)
        offset += domainBytes.size
        nonceA.copyInto(out, offset)
        offset += nonceA.size
        nonceB.copyInto(out, offset)
        offset += nonceB.size
        idABytes.copyInto(out, offset)
        offset += idABytes.size
        idBBytes.copyInto(out, offset)
        return out
    }

    fun computeProof(
        secret: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray,
        deviceIdA: String,
        deviceIdB: String,
    ): ByteArray {
        if (secret.size != ProtocolConstants.SECRET_LENGTH) {
            throw ProtocolException("secret must be ${ProtocolConstants.SECRET_LENGTH} bytes")
        }
        val input = buildProofInput(nonceA, nonceB, deviceIdA, deviceIdB)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(input)
    }

    fun computeProofBase64(
        secret: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray,
        deviceIdA: String,
        deviceIdB: String,
    ): String = encodeBase64(computeProof(secret, nonceA, nonceB, deviceIdA, deviceIdB))

    fun verifyProof(
        secret: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray,
        deviceIdA: String,
        deviceIdB: String,
        actualProof: ByteArray,
    ): Boolean {
        if (actualProof.size != ProtocolConstants.AUTH_PROOF_LENGTH) {
            return false
        }
        val expected = computeProof(secret, nonceA, nonceB, deviceIdA, deviceIdB)
        return MessageDigest.isEqual(expected, actualProof)
    }

    fun verifyProofBase64(
        secret: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray,
        deviceIdA: String,
        deviceIdB: String,
        actualProofBase64: String,
    ): Boolean {
        val decoded = try {
            Base64.getDecoder().decode(actualProofBase64)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return verifyProof(secret, nonceA, nonceB, deviceIdA, deviceIdB, decoded)
    }

    fun negotiateVersion(localVersion: Int, peerVersion: Int): Int {
        val negotiated = minOf(localVersion, peerVersion)
        if (negotiated < ProtocolConstants.MIN_PROTOCOL_VERSION) {
            throw ProtocolException("Unsupported protocol version: peer=$peerVersion, local=$localVersion")
        }
        return negotiated
    }

    fun deriveUdpKeys(
        secret: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray,
        deviceIdA: String,
        deviceIdB: String,
    ): UdpSessionKeys {
        if (secret.size != ProtocolConstants.SECRET_LENGTH) {
            throw ProtocolException("secret must be ${ProtocolConstants.SECRET_LENGTH} bytes")
        }
        if (nonceA.size != ProtocolConstants.NONCE_LENGTH) {
            throw ProtocolException("nonceA must be ${ProtocolConstants.NONCE_LENGTH} bytes")
        }
        if (nonceB.size != ProtocolConstants.NONCE_LENGTH) {
            throw ProtocolException("nonceB must be ${ProtocolConstants.NONCE_LENGTH} bytes")
        }
        if (deviceIdA.isEmpty()) {
            throw ProtocolException("deviceIdA must not be empty")
        }
        if (deviceIdB.isEmpty()) {
            throw ProtocolException("deviceIdB must not be empty")
        }

        val kdfDomain = ProtocolConstants.UDP_KDF_DOMAIN.toByteArray(Charsets.UTF_8)
        val idABytes = deviceIdA.toByteArray(Charsets.UTF_8)
        val idBBytes = deviceIdB.toByteArray(Charsets.UTF_8)
        val baseLen = kdfDomain.size + nonceA.size + nonceB.size + idABytes.size + idBBytes.size
        val input = ByteArray(baseLen + 1)
        var offset = 0
        kdfDomain.copyInto(input, offset)
        offset += kdfDomain.size
        nonceA.copyInto(input, offset)
        offset += nonceA.size
        nonceB.copyInto(input, offset)
        offset += nonceB.size
        idABytes.copyInto(input, offset)
        offset += idABytes.size
        idBBytes.copyInto(input, offset)

        fun hmacWithTag(tagByte: Byte): ByteArray {
            input[baseLen] = tagByte
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret, "HmacSHA256"))
            return mac.doFinal(input)
        }

        val keyAtoB = hmacWithTag(0x01)
        val keyBtoA = hmacWithTag(0x02)
        val sessionTag = hmacWithTag(0x03).copyOfRange(0, UdpPacketCodec.SESSION_TAG_LENGTH)
        return UdpSessionKeys(
            keyAtoB = keyAtoB,
            keyBtoA = keyBtoA,
            sessionTag = sessionTag,
        )
    }

    private fun decodeBase64Strict(value: String, label: String): ByteArray = try {
        Base64.getDecoder().decode(value)
    } catch (e: IllegalArgumentException) {
        throw ProtocolException("Invalid Base64 for $label", e)
    }
}
