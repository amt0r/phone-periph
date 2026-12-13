package com.phoneperiph

import com.phoneperiph.audio.OpusAudioCodec
import com.phoneperiph.audio.Pcm16AudioCodec
import com.phoneperiph.protocol.ProtocolConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class OpusAudioCodecTest {

    private fun generateSinePcm16(
        sampleRate: Int,
        channels: Int,
        freqHz: Double,
        frameIndex: Int,
        frameDurationMs: Int = ProtocolConstants.AUDIO_FRAME_DURATION_MS
    ): ByteArray {
        val samplesPerChannel = (sampleRate * frameDurationMs) / 1000
        val shorts = ShortArray(samplesPerChannel * channels)
        for (i in 0 until samplesPerChannel) {
            val t = (frameIndex * samplesPerChannel + i).toDouble() / sampleRate.toDouble()
            val sample = (sin(2.0 * PI * freqHz * t) * 16000.0).toInt().toShort()
            for (c in 0 until channels) {
                shorts[i * channels + c] = sample
            }
        }
        val bytes = ByteArray(shorts.size * 2)
        Pcm16AudioCodec.pcm16ToBytes(shorts, bytes)
        return bytes
    }

    private fun computeRmsDbfs(pcm16Le: ByteArray): Double {
        var sumSq = 0.0
        val samples = pcm16Le.size / 2
        var i = 0
        while (i + 1 < pcm16Le.size) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toInt()
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        val rms = sqrt(sumSq / samples)
        return if (rms <= 1e-6) -96.0 else 20.0 * log10(rms)
    }

    @Test
    fun monoAndStereoOpusRoundTripPreservesAudioAndCompresses() {
        val mono = OpusAudioCodec.createForMic()
        val stereo = OpusAudioCodec.createForStereoAudio()

        var lastMonoDecoded = ByteArray(0)
        var monoTotalBytes = 0
        for (f in 0 until 10) {
            val pcm = generateSinePcm16(48_000, 1, 440.0, f)
            val encoded = mono.encodePcmBytes(pcm)
            assertTrue("Expected compressed mono Opus packet, got ${encoded.size}", encoded.size in 10..250)
            monoTotalBytes += encoded.size
            lastMonoDecoded = mono.decodeToPcmBytes(encoded)
            assertEquals(1920, lastMonoDecoded.size)
        }
        assertTrue(monoTotalBytes < 1920 * 10 / 10)
        assertTrue("Expected mono RMS > -15 dBFS", computeRmsDbfs(lastMonoDecoded) > -15.0)

        var lastStereoDecoded = ByteArray(0)
        var stereoTotalBytes = 0
        for (f in 0 until 10) {
            val pcm = generateSinePcm16(48_000, 2, 440.0, f)
            val encoded = stereo.encodePcmBytes(pcm)
            assertTrue("Expected compressed stereo Opus packet, got ${encoded.size}", encoded.size in 20..450)
            stereoTotalBytes += encoded.size
            lastStereoDecoded = stereo.decodeToPcmBytes(encoded)
            assertEquals(3840, lastStereoDecoded.size)
        }
        assertTrue(stereoTotalBytes < 3840 * 10 / 8)
        assertTrue("Expected stereo RMS > -15 dBFS", computeRmsDbfs(lastStereoDecoded) > -15.0)
    }

    @Test
    fun supports10msAnd40msFramingLiveConfigUpdateAndCrossDurationDecode() {
        for (frameMs in listOf(10, 40)) {
            val expectedBytes = (48_000 * frameMs / 1000) * 2 * 2
            val codec = OpusAudioCodec.createForStereoAudio(
                frameDurationMs = frameMs,
                bitrate = 128_000,
                complexity = 8,
                useInbandFec = false
            )
            codec.updateEncoderConfig(bitrate = 256_000, complexity = 10, useInbandFec = true)
            var lastDecoded = ByteArray(0)
            for (f in 0 until 6) {
                val pcm = generateSinePcm16(48_000, 2, 440.0, f, frameDurationMs = frameMs)
                assertEquals(expectedBytes, pcm.size)
                val encoded = codec.encodePcmBytes(pcm)
                lastDecoded = codec.decodeToPcmBytes(encoded)
                assertEquals(expectedBytes, lastDecoded.size)
            }
            assertTrue("Expected audible RMS for ${frameMs}ms frame", computeRmsDbfs(lastDecoded) > -15.0)
        }

        // Cross-duration decode: 20ms decoder safely decodes 10ms & 40ms Opus packets
        val dec20 = OpusAudioCodec.createForStereoAudio(frameDurationMs = 20)
        val enc10 = OpusAudioCodec.createForStereoAudio(frameDurationMs = 10)
        val enc40 = OpusAudioCodec.createForStereoAudio(frameDurationMs = 40)
        val pkt10 = enc10.encodePcmBytes(generateSinePcm16(48_000, 2, 440.0, 0, frameDurationMs = 10))
        val pkt40 = enc40.encodePcmBytes(generateSinePcm16(48_000, 2, 440.0, 0, frameDurationMs = 40))
        assertEquals(1920, dec20.decodeToPcmBytes(pkt10).size)
        assertEquals(7680, dec20.decodeToPcmBytes(pkt40).size)
    }
}
