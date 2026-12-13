package com.phoneperiph.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthHelperTest {
    @Serializable
    private data class AuthVector(
        val name: String,
        val secretBase64: String,
        val secretHex: String,
        val nonceABase64: String,
        val nonceAHex: String,
        val nonceBBase64: String,
        val nonceBHex: String,
        val deviceIdA: String,
        val deviceIdB: String,
        val expectedInputHex: String,
        val expectedProofHex: String,
        val expectedProofBase64: String,
    )

    @Serializable
    private data class AuthVectorsFile(
        val domain: String,
        val vectors: List<AuthVector>,
    )

    private val vectors: AuthVectorsFile by lazy {
        Json.decodeFromString(VectorLoader.loadText("auth_vectors.json"))
    }

    @Test
    fun goldenAuthVectorsMatchBitForBit() {
        assertEquals(ProtocolConstants.AUTH_DOMAIN, vectors.domain)
        for (v in vectors.vectors) {
            val secret = AuthHelper.decodeSecretBase64(v.secretBase64)
            assertArrayEquals(v.secretHex.hexToBytes(), secret)

            val nonceA = AuthHelper.decodeNonceBase64(v.nonceABase64)
            assertArrayEquals(v.nonceAHex.hexToBytes(), nonceA)

            val nonceB = AuthHelper.decodeNonceBase64(v.nonceBBase64)
            assertArrayEquals(v.nonceBHex.hexToBytes(), nonceB)

            val input = AuthHelper.buildProofInput(nonceA, nonceB, v.deviceIdA, v.deviceIdB)
            assertEquals("input hex for ${v.name}", v.expectedInputHex, input.toHex())

            val proof = AuthHelper.computeProof(secret, nonceA, nonceB, v.deviceIdA, v.deviceIdB)
            assertEquals("proof hex for ${v.name}", v.expectedProofHex, proof.toHex())
            assertEquals(
                "proof b64 for ${v.name}",
                v.expectedProofBase64,
                AuthHelper.computeProofBase64(secret, nonceA, nonceB, v.deviceIdA, v.deviceIdB),
            )

            assertTrue(AuthHelper.verifyProof(secret, nonceA, nonceB, v.deviceIdA, v.deviceIdB, proof))
            assertTrue(AuthHelper.verifyProofBase64(secret, nonceA, nonceB, v.deviceIdA, v.deviceIdB, v.expectedProofBase64))

            // Tamper 1 bit -> verify fails
            val tampered = proof.copyOf()
            tampered[0] = (tampered[0].toInt() xor 0x01).toByte()
            assertFalse(AuthHelper.verifyProof(secret, nonceA, nonceB, v.deviceIdA, v.deviceIdB, tampered))
            assertFalse(AuthHelper.verifyProof(secret, nonceA, nonceB, v.deviceIdA, v.deviceIdB, ByteArray(31)))
            assertFalse(AuthHelper.verifyProofBase64(secret, nonceA, nonceB, v.deviceIdA, v.deviceIdB, "not-valid-base64!"))
        }
    }

    @Test
    fun versionNegotiationAndGeneration() {
        val secret = AuthHelper.generateSecret()
        assertEquals(32, secret.size)
        val nonce = AuthHelper.generateNonce()
        assertEquals(16, nonce.size)

        assertEquals(1, AuthHelper.negotiateVersion(1, 1))
        assertEquals(1, AuthHelper.negotiateVersion(2, 1))
        assertEquals(1, AuthHelper.negotiateVersion(1, 2))

        var threw = false
        try {
            AuthHelper.negotiateVersion(1, 0)
        } catch (_: ProtocolException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun busyAuthFailReasonHelpersFormatParseAndDetectCorrectly() {
        assertEquals("busy", ProtocolConstants.formatBusyAuthFailReason(null))
        assertEquals("busy", ProtocolConstants.formatBusyAuthFailReason("   "))
        assertEquals("busy:OnePlus 11", ProtocolConstants.formatBusyAuthFailReason(" OnePlus 11 "))

        assertTrue(ProtocolConstants.isBusyAuthFailReason("busy"))
        assertTrue(ProtocolConstants.isBusyAuthFailReason("busy:OnePlus 11"))
        assertFalse(ProtocolConstants.isBusyAuthFailReason("invalid_proof"))
        assertFalse(ProtocolConstants.isBusyAuthFailReason("busy_other"))
        assertFalse(ProtocolConstants.isBusyAuthFailReason(null))

        assertEquals(null, ProtocolConstants.extractBusyPeerName("busy"))
        assertEquals(null, ProtocolConstants.extractBusyPeerName("busy:   "))
        assertEquals(null, ProtocolConstants.extractBusyPeerName("invalid_proof"))
        assertEquals("OnePlus 11", ProtocolConstants.extractBusyPeerName("busy:OnePlus 11"))
    }

    @Test
    fun pcShutdownByeReasonDetection() {
        assertTrue(ProtocolConstants.isPcShutdownByeReason(ProtocolConstants.BYE_REASON_PC_SHUTDOWN))
        assertTrue(ProtocolConstants.isPcShutdownByeReason(ProtocolConstants.BYE_REASON_AGENT_STOPPED))
        assertFalse(ProtocolConstants.isPcShutdownByeReason(ProtocolConstants.BYE_REASON_SWITCHED_TO_OTHER_DEVICE))
        assertFalse(ProtocolConstants.isPcShutdownByeReason("user_disconnect"))
        assertFalse(ProtocolConstants.isPcShutdownByeReason(null))
    }
}
