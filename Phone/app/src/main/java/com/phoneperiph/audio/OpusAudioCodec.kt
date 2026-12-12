package com.phoneperiph.audio

import com.phoneperiph.protocol.ProtocolConstants
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder

/**
 * RFC 6716 Opus codec powered by Concentus (pure JVM, 20 ms frames at 48 kHz).
 */
class OpusAudioCodec(
    val sampleRate: Int = 48_000,
    val channels: Int = 2,
    val bitrate: Int = 96_000,
    application: OpusApplication = OpusApplication.OPUS_APPLICATION_AUDIO,
    complexity: Int = 5,
) : AudioCodec {

    override val id: String = CODEC_ID

    private val frameSizePerChannel: Int = (sampleRate * ProtocolConstants.AUDIO_FRAME_DURATION_MS) / 1000 // 960
    val pcmFrameBytes: Int = frameSizePerChannel * channels * 2

    private val encodeLock = Any()
    private val decodeLock = Any()

    private val encoder: OpusEncoder = OpusEncoder(sampleRate, channels, application).apply {
        this.bitrate = this@OpusAudioCodec.bitrate
        this.complexity = complexity
        this.useInbandFEC = true
        this.packetLossPercent = 2
    }

    private val decoder: OpusDecoder = OpusDecoder(sampleRate, channels)

    private val encodeShorts = ShortArray(frameSizePerChannel * channels)
    private val encodeBytes = ByteArray(MAX_OPUS_PACKET_BYTES)
    private val decodeShorts = ShortArray(frameSizePerChannel * channels)

    override fun encode(pcm16: ShortArray): ByteArray {
        val expectedSamples = frameSizePerChannel * channels
        require(pcm16.size == expectedSamples) {
            "Expected $expectedSamples PCM16 samples, got ${pcm16.size}"
        }
        synchronized(encodeLock) {
            val len = encoder.encode(pcm16, 0, frameSizePerChannel, encodeBytes, 0, encodeBytes.size)
            return encodeBytes.copyOf(len)
        }
    }

    fun encodePcmBytes(pcm16Le: ByteArray): ByteArray {
        require(pcm16Le.size == pcmFrameBytes) {
            "Expected $pcmFrameBytes PCM16 bytes, got ${pcm16Le.size}"
        }
        synchronized(encodeLock) {
            Pcm16AudioCodec.bytesToPcm16(pcm16Le, encodeShorts)
            val len = encoder.encode(encodeShorts, 0, frameSizePerChannel, encodeBytes, 0, encodeBytes.size)
            return encodeBytes.copyOf(len)
        }
    }

    override fun decode(payload: ByteArray): ShortArray {
        synchronized(decodeLock) {
            val decodedPerChannel = decoder.decode(payload, 0, payload.size, decodeShorts, 0, frameSizePerChannel, false)
            return decodeShorts.copyOf(decodedPerChannel * channels)
        }
    }

    fun decodeToPcmBytes(opusPayload: ByteArray): ByteArray {
        synchronized(decodeLock) {
            val decodedPerChannel = decoder.decode(opusPayload, 0, opusPayload.size, decodeShorts, 0, frameSizePerChannel, false)
            val totalSamples = decodedPerChannel * channels
            val pcmBytes = ByteArray(totalSamples * 2)
            Pcm16AudioCodec.pcm16ToBytes(decodeShorts, pcmBytes, totalSamples)
            return pcmBytes
        }
    }

    fun decodePlcToPcmBytes(): ByteArray {
        synchronized(decodeLock) {
            val decodedPerChannel = decoder.decode(null, 0, 0, decodeShorts, 0, frameSizePerChannel, false)
            val totalSamples = decodedPerChannel * channels
            val pcmBytes = ByteArray(totalSamples * 2)
            Pcm16AudioCodec.pcm16ToBytes(decodeShorts, pcmBytes, totalSamples)
            return pcmBytes
        }
    }

    fun reset() {
        synchronized(encodeLock) { encoder.resetState() }
        synchronized(decodeLock) { decoder.resetState() }
    }

    companion object {
        const val CODEC_ID = "opus"
        const val MAX_OPUS_PACKET_BYTES = 1275

        fun createForMic(): OpusAudioCodec =
            OpusAudioCodec(48_000, 1, 32_000, OpusApplication.OPUS_APPLICATION_VOIP, complexity = 5)

        fun createForStereoAudio(): OpusAudioCodec =
            OpusAudioCodec(48_000, 2, 96_000, OpusApplication.OPUS_APPLICATION_AUDIO, complexity = 5)
    }
}
