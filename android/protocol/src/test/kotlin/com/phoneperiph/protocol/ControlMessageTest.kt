package com.phoneperiph.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlMessageTest {
    @Serializable
    private data class ValidControlVector(
        val name: String,
        val expectedType: String,
        val unknownTypeName: String? = null,
        val json: String,
        val roundtrip: Boolean,
    )

    @Serializable
    private data class InvalidControlVector(
        val name: String,
        val json: String,
    )

    @Serializable
    private data class ControlVectorsFile(
        val valid: List<ValidControlVector>,
        val invalid: List<InvalidControlVector>,
    )

    private val vectors: ControlVectorsFile by lazy {
        Json.decodeFromString(VectorLoader.loadText("control_vectors.json"))
    }

    @Test
    fun goldenControlVectorsDecodeAndRoundtrip() {
        for (v in vectors.valid) {
            val decoded = ControlJson.decode(v.json)
            when (v.expectedType) {
                "Hello" -> assertTrue(v.name, decoded is ControlMessage.Hello)
                "AuthProof" -> assertTrue(v.name, decoded is ControlMessage.AuthProof)
                "AuthOk" -> assertEquals(v.name, ControlMessage.AuthOk, decoded)
                "AuthFail" -> assertTrue(v.name, decoded is ControlMessage.AuthFail)
                "Ping" -> assertTrue(v.name, decoded is ControlMessage.Ping)
                "Pong" -> assertTrue(v.name, decoded is ControlMessage.Pong)
                "StartFeature" -> assertTrue(v.name, decoded is ControlMessage.StartFeature)
                "StopFeature" -> assertTrue(v.name, decoded is ControlMessage.StopFeature)
                "FeatureState" -> assertTrue(v.name, decoded is ControlMessage.FeatureState)
                "Settings" -> assertTrue(v.name, decoded is ControlMessage.Settings)
                "Bye" -> assertTrue(v.name, decoded is ControlMessage.Bye)
                "Unknown" -> {
                    assertTrue(v.name, decoded is ControlMessage.Unknown)
                    assertEquals(v.unknownTypeName, (decoded as ControlMessage.Unknown).type)
                }
                else -> error("Unexpected expectedType ${v.expectedType}")
            }

            if (v.name == "unknown_fields_ignored") {
                assertEquals(ControlMessage.Pong(99L), decoded)
            }
            if (v.name == "out_of_order_discriminator") {
                assertEquals(ControlMessage.Ping(123L), decoded)
            }
            if (v.name == "feature_state_no_detail") {
                val fs = decoded as ControlMessage.FeatureState
                assertEquals("mouse", fs.feature)
                assertEquals("stopped", fs.state)
                assertNull(fs.detail)
            }
            if (v.name == "start_feature_mic") {
                val sf = decoded as ControlMessage.StartFeature
                val audioParams = AudioParams.fromJsonObject(sf.params)
                assertEquals(48000, audioParams.sampleRate)
                assertEquals(1, audioParams.channels)
                assertEquals(AudioParams.CODEC_PCM16, audioParams.codec)
                assertEquals(1920, audioParams.frameByteSize())
            }

            if (v.roundtrip) {
                val reencoded = ControlJson.encode(decoded)
                val redecoded = ControlJson.decode(reencoded)
                assertEquals("Roundtrip mismatch for ${v.name}", decoded, redecoded)
            }
        }
    }

    @Test
    fun invalidControlVectorsThrowProtocolException() {
        for (v in vectors.invalid) {
            var threw = false
            try {
                ControlJson.decode(v.json)
            } catch (_: ProtocolException) {
                threw = true
            }
            assertTrue("Expected ProtocolException for ${v.name}", threw)
        }
    }

    @Test
    fun audioParamsFrameByteSizes() {
        assertEquals(1920, AudioParams(48000, 1).frameByteSize())
        assertEquals(3840, AudioParams(48000, 2).frameByteSize())
        assertEquals(1764, AudioParams(44100, 1).frameByteSize())
        assertEquals(3528, AudioParams(44100, 2).frameByteSize())
        assertEquals(640, AudioParams(16000, 1).frameByteSize())

        val roundtrip = AudioParams.fromJsonObject(AudioParams(48000, 2).toJsonObject())
        assertEquals(48000, roundtrip.sampleRate)
        assertEquals(2, roundtrip.channels)
        assertEquals("pcm16", roundtrip.codec)
        assertEquals(48000, roundtrip.toJsonObject()["sampleRate"]!!.jsonPrimitive.int)
    }
}
