package com.phoneperiph.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HidPayloadsTest {
    @Serializable
    private data class MouseVector(
        val name: String,
        val dx: Short,
        val dy: Short,
        val wheel: Short,
        val buttonsMask: Int,
        val payloadHex: String,
    )

    @Serializable
    private data class KeyboardVector(
        val name: String,
        val op: Int,
        val text: String? = null,
        val virtualKeyCode: Int? = null,
        val rawDataHex: String? = null,
        val payloadHex: String,
    )

    @Serializable
    private data class HidVectorsFile(
        val mouse: List<MouseVector>,
        val keyboard: List<KeyboardVector>,
    )

    private val vectors: HidVectorsFile by lazy {
        Json.decodeFromString(VectorLoader.loadText("hid_vectors.json"))
    }

    @Test
    fun goldenMouseVectors() {
        for (v in vectors.mouse) {
            val ev = MouseEvent(v.dx, v.dy, v.wheel, v.buttonsMask)
            assertEquals(v.name, v.payloadHex, ev.encode().toHex())
            assertEquals(v.name, ev, MouseEvent.decode(v.payloadHex.hexToBytes()))
        }

        var threw = false
        try {
            MouseEvent.decode(ByteArray(6))
        } catch (_: ProtocolException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun goldenKeyboardVectors() {
        for (v in vectors.keyboard) {
            val expectedBytes = v.payloadHex.hexToBytes()
            val decoded = KeyboardEvent.decode(expectedBytes)
            when (v.op) {
                KeyboardEvent.OP_TEXT -> assertEquals(KeyboardEvent.Text(v.text!!), decoded)
                KeyboardEvent.OP_KEY_DOWN -> assertEquals(KeyboardEvent.KeyDown(v.virtualKeyCode!!), decoded)
                KeyboardEvent.OP_KEY_UP -> assertEquals(KeyboardEvent.KeyUp(v.virtualKeyCode!!), decoded)
                else -> assertEquals(KeyboardEvent.Unknown(v.op, v.rawDataHex!!.hexToBytes()), decoded)
            }
            assertEquals(v.name, v.payloadHex, decoded.encode().toHex())
        }
    }
}
