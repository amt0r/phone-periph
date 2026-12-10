package com.phoneperiph.audio

import kotlinx.coroutines.flow.Flow

/**
 * Audio capture backend seam (Stage 2B adds Standard AudioRecord; Privileged/ADB impl can be added later
 * without modifying features).
 */
interface AudioCaptureBackend {
    val id: String
    fun isAvailable(): Boolean
    suspend fun startCapture(sampleRate: Int, channels: Int): Flow<ByteArray>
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
