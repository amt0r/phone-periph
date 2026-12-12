package com.phoneperiph.protocol

import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class UdpSessionKeys(
    val keyAtoB: ByteArray,
    val keyBtoA: ByteArray,
    val sessionTag: ByteArray,
) {
    init {
        if (keyAtoB.size != UdpPacketCodec.AES_KEY_LENGTH) {
            throw ProtocolException("keyAtoB must be ${UdpPacketCodec.AES_KEY_LENGTH} bytes")
        }
        if (keyBtoA.size != UdpPacketCodec.AES_KEY_LENGTH) {
            throw ProtocolException("keyBtoA must be ${UdpPacketCodec.AES_KEY_LENGTH} bytes")
        }
        if (sessionTag.size != UdpPacketCodec.SESSION_TAG_LENGTH) {
            throw ProtocolException("sessionTag must be ${UdpPacketCodec.SESSION_TAG_LENGTH} bytes")
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UdpSessionKeys) return false
        return keyAtoB.contentEquals(other.keyAtoB) &&
            keyBtoA.contentEquals(other.keyBtoA) &&
            sessionTag.contentEquals(other.sessionTag)
    }

    override fun hashCode(): Int {
        var result = keyAtoB.contentHashCode()
        result = 31 * result + keyBtoA.contentHashCode()
        result = 31 * result + sessionTag.contentHashCode()
        return result
    }
}

data class DecryptedUdpPacket(
    val seq: Long,
    val plaintext: ByteArray,
)

/**
 * 64-bit sliding anti-replay window for strictly monotonic 1-based unsigned sequence numbers.
 */
class ReplayWindow {
    private var maxSeq: Long = 0L
    private var bitmap: Long = 0L
    private val lock = Any()

    fun checkAndAccept(seq: Long): Boolean = synchronized(lock) {
        if (seq == 0L) return false
        if (maxSeq == 0L) {
            maxSeq = seq
            bitmap = 1L
            return true
        }
        val cmp = java.lang.Long.compareUnsigned(seq, maxSeq)
        if (cmp > 0) {
            val shift = seq - maxSeq
            bitmap = if (java.lang.Long.compareUnsigned(shift, 64L) >= 0) {
                1L
            } else {
                (bitmap shl shift.toInt()) or 1L
            }
            maxSeq = seq
            return true
        }
        val diff = maxSeq - seq
        if (java.lang.Long.compareUnsigned(diff, 64L) >= 0) {
            return false
        }
        val bit = 1L shl diff.toInt()
        if ((bitmap and bit) != 0L) {
            return false
        }
        bitmap = bitmap or bit
        return true
    }

    fun reset() = synchronized(lock) {
        maxSeq = 0L
        bitmap = 0L
    }
}

/**
 * Encrypted UDP datagram codec:
 * `[sessionTag (4B)] || [seq (u64 LE, 8B)] || [AES-256-GCM ciphertext] || [GCM tag (16B)]`
 * Nonce (12B) = AAD (12B) = `sessionTag || seq_le64`.
 */
object UdpPacketCodec {
    const val AES_KEY_LENGTH: Int = 32
    const val SESSION_TAG_LENGTH: Int = 4
    const val SEQ_LENGTH: Int = 8
    const val HEADER_LENGTH: Int = SESSION_TAG_LENGTH + SEQ_LENGTH // 12
    const val GCM_TAG_LENGTH: Int = 16
    const val OVERHEAD_LENGTH: Int = HEADER_LENGTH + GCM_TAG_LENGTH // 28

    fun encrypt(
        key: ByteArray,
        sessionTag: ByteArray,
        seq: Long,
        plaintext: ByteArray,
    ): ByteArray {
        validateInputs(key, sessionTag, seq)
        val nonce = buildHeader(sessionTag, seq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_LENGTH * 8, nonce))
        cipher.updateAAD(nonce)
        val cipherAndTag = cipher.doFinal(plaintext)

        val out = ByteArray(HEADER_LENGTH + cipherAndTag.size)
        nonce.copyInto(out, 0)
        cipherAndTag.copyInto(out, HEADER_LENGTH)
        return out
    }

    fun decrypt(
        key: ByteArray,
        expectedSessionTag: ByteArray,
        datagram: ByteArray,
        offset: Int = 0,
        length: Int = datagram.size - offset,
    ): DecryptedUdpPacket {
        if (key.size != AES_KEY_LENGTH) {
            throw ProtocolException("key must be $AES_KEY_LENGTH bytes")
        }
        if (expectedSessionTag.size != SESSION_TAG_LENGTH) {
            throw ProtocolException("expectedSessionTag must be $SESSION_TAG_LENGTH bytes")
        }
        if (offset < 0 || length < OVERHEAD_LENGTH || offset + length > datagram.size) {
            throw ProtocolException("UDP datagram too short: $length bytes")
        }

        val packetTag = datagram.copyOfRange(offset, offset + SESSION_TAG_LENGTH)
        if (!MessageDigest.isEqual(expectedSessionTag, packetTag)) {
            throw ProtocolException("UDP sessionTag mismatch")
        }

        val nonce = datagram.copyOfRange(offset, offset + HEADER_LENGTH)
        val seq = readU64Le(datagram, offset + SESSION_TAG_LENGTH)
        if (seq == 0L) {
            throw ProtocolException("UDP packet seq must not be 0")
        }

        val cipherLen = length - HEADER_LENGTH
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_LENGTH * 8, nonce))
            cipher.updateAAD(nonce)
            cipher.doFinal(datagram, offset + HEADER_LENGTH, cipherLen)
        } catch (e: GeneralSecurityException) {
            throw ProtocolException("UDP AES-GCM authentication failed", e)
        }

        return DecryptedUdpPacket(seq = seq, plaintext = plaintext)
    }

    private fun validateInputs(key: ByteArray, sessionTag: ByteArray, seq: Long) {
        if (key.size != AES_KEY_LENGTH) {
            throw ProtocolException("key must be $AES_KEY_LENGTH bytes")
        }
        if (sessionTag.size != SESSION_TAG_LENGTH) {
            throw ProtocolException("sessionTag must be $SESSION_TAG_LENGTH bytes")
        }
        if (seq == 0L) {
            throw ProtocolException("seq must be >= 1")
        }
    }

    private fun buildHeader(sessionTag: ByteArray, seq: Long): ByteArray {
        val hdr = ByteArray(HEADER_LENGTH)
        sessionTag.copyInto(hdr, 0)
        for (i in 0 until 8) {
            hdr[SESSION_TAG_LENGTH + i] = ((seq ushr (i * 8)) and 0xFFL).toByte()
        }
        return hdr
    }

    private fun readU64Le(buf: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = v or ((buf[offset + i].toLong() and 0xFFL) shl (i * 8))
        }
        return v
    }
}
