package com.phoneperiph.audio

import android.media.MediaRecorder
import kotlinx.coroutines.flow.Flow

/**
 * Audio capture backend seam (Stage 4 adds Standard AudioRecord; Privileged/ADB impl can be added later
 * without modifying features).
 */
interface AudioCaptureBackend {
    val id: String
    fun isAvailable(): Boolean
    fun startCapture(
        sampleRate: Int,
        channels: Int,
        audioSource: Int = MediaRecorder.AudioSource.MIC,
        frameDurationMs: Int = com.phoneperiph.protocol.ProtocolConstants.AUDIO_FRAME_DURATION_MS
    ): Flow<ByteArray>
    suspend fun stopCapture()
}

/**
 * Audio codec seam (MVP uses PCM16 LE).
 */
interface AudioCodec {
    val id: String
    fun encode(pcm16: ShortArray): ByteArray
    fun decode(payload: ByteArray): ShortArray
}
