package com.phoneperiph.audio

import com.phoneperiph.protocol.ProtocolConstants
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder

/**
 * RFC 6716 Opus codec powered by Concentus (pure JVM, 10/20/40 ms frames at 48 kHz).
 */
class OpusAudioCodec(
    val sampleRate: Int = 48_000,
    val channels: Int = 2,
    val bitrate: Int = 96_000,
    application: OpusApplication = OpusApplication.OPUS_APPLICATION_AUDIO,
    complexity: Int = 5,
    val frameDurationMs: Int = ProtocolConstants.AUDIO_FRAME_DURATION_MS,
    useInbandFec: Boolean = true,
) : AudioCodec {

    init {
        require(frameDurationMs == 10 || frameDurationMs == 20 || frameDurationMs == 40) {
            "frameDurationMs must be 10, 20, or 40, got $frameDurationMs"
        }
    }

    override val id: String = CODEC_ID

    private val frameSizePerChannel: Int = (sampleRate * frameDurationMs) / 1000
    val pcmFrameBytes: Int = frameSizePerChannel * channels * 2

    private val encodeLock = Any()
    private val decodeLock = Any()

    private val encoder: OpusEncoder = OpusEncoder(sampleRate, channels, application).apply {
        this.bitrate = this@OpusAudioCodec.bitrate
        this.complexity = complexity.coerceIn(0, 10)
        this.useInbandFEC = useInbandFec
        this.packetLossPercent = if (useInbandFec) 2 else 0
    }

    private val decoder: OpusDecoder = OpusDecoder(sampleRate, channels)

    private val encodeShorts = ShortArray(frameSizePerChannel * channels)
    private val encodeBytes = ByteArray(MAX_OPUS_PACKET_BYTES)
    private val decodeShorts = ShortArray(MAX_DECODE_SAMPLES_PER_CHANNEL * channels)

    fun updateEncoderConfig(bitrate: Int, complexity: Int, useInbandFec: Boolean) {
        synchronized(encodeLock) {
            encoder.bitrate = bitrate
            encoder.complexity = complexity.coerceIn(0, 10)
            encoder.useInbandFEC = useInbandFec
            encoder.packetLossPercent = if (useInbandFec) 2 else 0
        }
    }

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
            val decodedPerChannel = decoder.decode(
                payload,
                0,
                payload.size,
                decodeShorts,
                0,
                MAX_DECODE_SAMPLES_PER_CHANNEL,
                false
            )
            return decodeShorts.copyOf(decodedPerChannel * channels)
        }
    }

    fun decodeToPcmBytes(opusPayload: ByteArray): ByteArray {
        synchronized(decodeLock) {
            val decodedPerChannel = decoder.decode(
                opusPayload,
                0,
                opusPayload.size,
                decodeShorts,
                0,
                MAX_DECODE_SAMPLES_PER_CHANNEL,
                false
            )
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
        private const val MAX_DECODE_SAMPLES_PER_CHANNEL = 2880 // 60 ms at 48 kHz

        fun createForMic(
            frameDurationMs: Int = ProtocolConstants.AUDIO_FRAME_DURATION_MS,
            bitrate: Int = 32_000,
            complexity: Int = 5,
            useInbandFec: Boolean = true,
        ): OpusAudioCodec = OpusAudioCodec(
            sampleRate = 48_000,
            channels = 1,
            bitrate = bitrate,
            application = OpusApplication.OPUS_APPLICATION_VOIP,
            complexity = complexity,
            frameDurationMs = frameDurationMs,
            useInbandFec = useInbandFec,
        )

        fun createForStereoAudio(
            frameDurationMs: Int = ProtocolConstants.AUDIO_FRAME_DURATION_MS,
            bitrate: Int = 96_000,
            complexity: Int = 5,
            useInbandFec: Boolean = true,
        ): OpusAudioCodec = OpusAudioCodec(
            sampleRate = 48_000,
            channels = 2,
            bitrate = bitrate,
            application = OpusApplication.OPUS_APPLICATION_AUDIO,
            complexity = complexity,
            frameDurationMs = frameDurationMs,
            useInbandFec = useInbandFec,
        )
    }
}
