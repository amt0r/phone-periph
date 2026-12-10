package com.phoneperiph.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FrameCodecTest {
    @Serializable
    private data class ValidFrameVector(
        val name: String,
        val description: String,
        val channel: Int,
        val kind: Int,
        val flags: Int,
        val timestampUs: String,
        val payloadHex: String,
        val frameHex: String,
    )

    @Serializable
    private data class OversizeHeaderVector(
        val name: String,
        val payloadLength: Long,
        val headerHex: String,
    )

    @Serializable
    private data class FrameVectorsFile(
        val maxPayloadLength: Int,
        val valid: List<ValidFrameVector>,
        val oversizeHeaders: List<OversizeHeaderVector>,
    )

    private val vectors: FrameVectorsFile by lazy {
        Json.decodeFromString(VectorLoader.loadText("frame_vectors.json"))
    }

    @Test
    fun goldenVectorsEncodeAndDecodeSingleShot() {
        assertEquals(ProtocolConstants.MAX_PAYLOAD_LENGTH, vectors.maxPayloadLength)
        for (v in vectors.valid) {
            val payload = v.payloadHex.hexToBytes()
            val expectedFrameBytes = v.frameHex.hexToBytes()
            val timestampUs = v.timestampUs.toULong().toLong()
            val frame = Frame(
                channel = v.channel,
                kind = v.kind,
                flags = v.flags,
                timestampUs = timestampUs,
                payload = payload,
            )

            val encoded = FrameCodec.encode(frame)
            assertEquals("encode hex mismatch for ${v.name}", v.frameHex, encoded.toHex())

            val decoder = FrameCodec.createDecoder()
            val decoded = decoder.feed(expectedFrameBytes)
            assertEquals("decoded count for ${v.name}", 1, decoded.size)
            assertEquals("decoded frame for ${v.name}", frame, decoded[0])
            assertFalse("pending bytes after complete frame for ${v.name}", decoder.hasPendingBytes)
        }
    }

    @Test
    fun goldenVectorsByteByByteFeeding() {
        for (v in vectors.valid) {
            val frameBytes = v.frameHex.hexToBytes()
            val decoder = FrameCodec.createDecoder()
            val emitted = mutableListOf<Frame>()
            for (i in frameBytes.indices) {
                val chunk = byteArrayOf(frameBytes[i])
                val out = decoder.feed(chunk)
                emitted.addAll(out)
                if (i < frameBytes.lastIndex) {
                    assertTrue("expected pending bytes at index $i for ${v.name}", decoder.hasPendingBytes)
                }
            }
            assertEquals("byte-by-byte count for ${v.name}", 1, emitted.size)
            assertEquals(v.channel, emitted[0].channel)
            assertEquals(v.kind, emitted[0].kind)
            assertEquals(v.flags, emitted[0].flags)
            assertEquals(v.timestampUs.toULong().toLong(), emitted[0].timestampUs)
            assertArrayEquals(v.payloadHex.hexToBytes(), emitted[0].payload)
            assertFalse(decoder.hasPendingBytes)
        }
    }

    @Test
    fun coalescedFramesAcrossArbitraryChunkSizes() {
        val expectedFrames = vectors.valid.map { v ->
            Frame(
                channel = v.channel,
                kind = v.kind,
                flags = v.flags,
                timestampUs = v.timestampUs.toULong().toLong(),
                payload = v.payloadHex.hexToBytes(),
            )
        }
        val stream = expectedFrames.flatMap { FrameCodec.encode(it).asIterable() }.toByteArray()

        for (chunkSize in listOf(1, 2, 3, 5, 7, 13, 16, 17, 64, stream.size)) {
            val decoder = FrameCodec.createDecoder()
            val actual = mutableListOf<Frame>()
            var pos = 0
            while (pos < stream.size) {
                val len = minOf(chunkSize, stream.size - pos)
                actual.addAll(decoder.feed(stream, pos, len))
                pos += len
            }
            assertEquals("chunkSize=$chunkSize count mismatch", expectedFrames, actual)
            assertFalse("chunkSize=$chunkSize left pending bytes", decoder.hasPendingBytes)
        }
    }

    @Test
    fun truncatedFramesHoldPartialStateWithoutThrowing() {
        val frame = Frame(channel = Channels.CONTROL, timestampUs = 55L, payload = """{"t":"Ping","id":7}""".encodeToByteArray())
        val wire = FrameCodec.encode(frame)

        // Truncated inside header (10 bytes)
        val decoder1 = FrameCodec.createDecoder()
        assertTrue(decoder1.feed(wire.copyOfRange(0, 10)).isEmpty())
        assertTrue(decoder1.hasPendingBytes)
        assertEquals(10, decoder1.pendingByteCount)

        // Truncated inside payload (header + 3 bytes)
        val decoder2 = FrameCodec.createDecoder()
        assertTrue(decoder2.feed(wire.copyOfRange(0, ProtocolConstants.HEADER_SIZE + 3)).isEmpty())
        assertTrue(decoder2.hasPendingBytes)
        assertEquals(ProtocolConstants.HEADER_SIZE + 3, decoder2.pendingByteCount)

        // Complete with remaining bytes
        val rest = decoder2.feed(wire.copyOfRange(ProtocolConstants.HEADER_SIZE + 3, wire.size))
        assertEquals(listOf(frame), rest)
        assertFalse(decoder2.hasPendingBytes)
    }

    @Test
    fun oversizeHeadersThrowProtocolExceptionImmediately() {
        for (ov in vectors.oversizeHeaders) {
            val hdr = ov.headerHex.hexToBytes()
            val decoder = FrameCodec.createDecoder()
            var threw = false
            try {
                // Feed byte-by-byte: must throw right on the 16th header byte without waiting for payload
                for (b in hdr) {
                    decoder.feed(byteArrayOf(b))
                }
            } catch (_: ProtocolException) {
                threw = true
            }
            assertTrue("Expected ProtocolException for ${ov.name}", threw)
            assertTrue("Decoder must enter failed state for ${ov.name}", decoder.isFailed)

            // Subsequent feeds must also fail
            var threwAgain = false
            try {
                decoder.feed(byteArrayOf(0, 1, 2))
            } catch (_: ProtocolException) {
                threwAgain = true
            }
            assertTrue("Expected ProtocolException on subsequent feed for ${ov.name}", threwAgain)
        }
    }

    @Test
    fun exactOneMibPayloadAllowedAndOneByteOverRejected() {
        val maxPayload = ByteArray(ProtocolConstants.MAX_PAYLOAD_LENGTH) { (it and 0xFF).toByte() }
        val maxFrame = Frame(channel = Channels.MIC, timestampUs = 123L, payload = maxPayload)
        val encoded = FrameCodec.encode(maxFrame)
        val decoded = FrameCodec.createDecoder().feed(encoded)
        assertEquals(1, decoded.size)
        assertEquals(maxFrame, decoded[0])

        var threw = false
        try {
            Frame(channel = Channels.MIC, payload = ByteArray(ProtocolConstants.MAX_PAYLOAD_LENGTH + 1))
        } catch (_: ProtocolException) {
            threw = true
        }
        assertTrue("Payload 1 MiB + 1 must throw ProtocolException", threw)
    }

    @Test
    fun randomBytesNeverCrashWithUncaughtNonProtocolExceptions() {
        val rng = Random(20261210)
        repeat(200) {
            val bytes = rng.nextBytes(128)
            val decoder = FrameCodec.createDecoder()
            try {
                var pos = 0
                while (pos < bytes.size) {
                    val step = rng.nextInt(1, 20)
                    val len = minOf(step, bytes.size - pos)
                    decoder.feed(bytes, pos, len)
                    pos += len
                }
            } catch (_: ProtocolException) {
                assertTrue(decoder.isFailed)
            }
        }
    }
}
