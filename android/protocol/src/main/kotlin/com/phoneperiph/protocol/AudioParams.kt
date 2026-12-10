package com.phoneperiph.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Audio stream parameters declared in [ControlMessage.StartFeature.params].
 */
data class AudioParams(
    val sampleRate: Int,
    val channels: Int,
    val codec: String = CODEC_PCM16,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive: $sampleRate" }
        require(channels == 1 || channels == 2) { "channels must be 1 or 2: $channels" }
        require(codec.isNotEmpty()) { "codec must not be empty" }
    }

    /**
     * Exact byte count for one PCM16 LE interleaved frame of [durationMs] (20 ms default).
     */
    fun frameByteSize(durationMs: Int = ProtocolConstants.AUDIO_FRAME_DURATION_MS): Int {
        require(durationMs > 0) { "durationMs must be positive" }
        if (codec != CODEC_PCM16) {
            throw ProtocolException("Unsupported audio codec '$codec' for PCM frame size calculation")
        }
        val samplesPerChannel = (sampleRate * durationMs) / 1000
        return samplesPerChannel * channels * 2
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("sampleRate", sampleRate)
        put("channels", channels)
        put("codec", codec)
    }

    companion object {
        const val CODEC_PCM16: String = "pcm16"
        const val CODEC_OPUS: String = "opus"

        fun fromJsonObject(obj: JsonObject): AudioParams {
            val sampleRate = (obj["sampleRate"] as? JsonPrimitive)?.intOrNull
                ?: throw ProtocolException("Audio params missing integer 'sampleRate'")
            val channels = (obj["channels"] as? JsonPrimitive)?.intOrNull
                ?: throw ProtocolException("Audio params missing integer 'channels'")
            val codecPrim = obj["codec"] as? JsonPrimitive
            val codec = if (codecPrim != null && codecPrim.isString) {
                codecPrim.content
            } else {
                throw ProtocolException("Audio params missing string 'codec'")
            }
            if (sampleRate <= 0 || (channels != 1 && channels != 2) || codec.isEmpty()) {
                throw ProtocolException("Invalid audio params: sampleRate=$sampleRate channels=$channels codec=$codec")
            }
            return AudioParams(sampleRate = sampleRate, channels = channels, codec = codec)
        }
    }
}
