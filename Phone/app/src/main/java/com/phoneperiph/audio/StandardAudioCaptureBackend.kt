package com.phoneperiph.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import androidx.core.content.ContextCompat
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.ProtocolConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Standard Android [AudioRecord] capture backend.
 * Uses a dedicated high-priority audio thread reading exact 20 ms PCM16 LE frames
 * with an internal AudioRecord buffer >= 4x frame size.
 */
@Singleton
class StandardAudioCaptureBackend @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val logBuffer: LogBuffer
) : AudioCaptureBackend {

    override val id: String = ID

    private val capturing = AtomicBoolean(false)
    @Volatile private var activeRecord: AudioRecord? = null
    @Volatile private var captureThread: Thread? = null

    override fun isAvailable(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override fun startCapture(
        sampleRate: Int,
        channels: Int,
        audioSource: Int,
        frameDurationMs: Int
    ): Flow<ByteArray> = callbackFlow {
        if (!isAvailable()) {
            close(SecurityException("RECORD_AUDIO permission not granted"))
            return@callbackFlow
        }

        val channelConfig = if (channels == 1) {
            AudioFormat.CHANNEL_IN_MONO
        } else {
            AudioFormat.CHANNEL_IN_STEREO
        }
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val samplesPerChannel = (sampleRate * frameDurationMs) / 1000
        val frameBytes = samplesPerChannel * channels * 2

        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        if (minBuf <= 0) {
            close(IllegalStateException("AudioRecord.getMinBufferSize failed: $minBuf"))
            return@callbackFlow
        }
        val bufferSize = maxOf(minBuf, frameBytes * 4)

        val record = AudioRecord.Builder()
            .setAudioSource(audioSource)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelConfig)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            close(IllegalStateException("AudioRecord failed to initialize (state=${record.state})"))
            return@callbackFlow
        }

        activeRecord = record
        capturing.set(true)

        val sourceLabel = when (audioSource) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
            MediaRecorder.AudioSource.MIC -> "MIC"
            else -> "SOURCE($audioSource)"
        }

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            try {
                record.startRecording()
                logBuffer.i(
                    TAG,
                    "AudioRecord started: rate=${sampleRate}Hz ch=$channels frameMs=$frameDurationMs source=$sourceLabel " +
                        "bufBytes=$bufferSize (min=$minBuf, >=4x=${frameBytes * 4}) frameBytes=$frameBytes"
                )

                while (capturing.get() && !Thread.currentThread().isInterrupted) {
                    val frame = ByteArray(frameBytes)
                    var offset = 0
                    var readFailed = false
                    while (offset < frameBytes && capturing.get()) {
                        val read = record.read(frame, offset, frameBytes - offset, AudioRecord.READ_BLOCKING)
                        if (read < 0) {
                            logBuffer.e(TAG, "AudioRecord.read error: $read")
                            readFailed = true
                            break
                        }
                        if (read == 0) {
                            break
                        }
                        offset += read
                    }

                    if (readFailed) {
                        close(IllegalStateException("AudioRecord.read failed"))
                        break
                    }
                    if (offset == frameBytes) {
                        trySend(frame)
                    }
                }
            } catch (t: Throwable) {
                if (capturing.get()) {
                    logBuffer.e(TAG, "Capture thread error", t)
                    close(t)
                }
            } finally {
                runCatching {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }
                }
                runCatching { record.release() }
                if (activeRecord === record) {
                    activeRecord = null
                }
                logBuffer.i(TAG, "AudioRecord stopped and released")
            }
        }, "PhonePeriph-AudioRecord")

        captureThread = thread
        thread.start()

        awaitClose {
            stopInternal()
        }
    }.buffer(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override suspend fun stopCapture() {
        stopInternal()
    }

    private fun stopInternal() {
        capturing.set(false)
        val record = activeRecord
        activeRecord = null
        if (record != null) {
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }
        }
        captureThread?.interrupt()
        captureThread = null
    }

    companion object {
        const val ID = "standard"
        private const val TAG = "StandardAudioCapture"
    }
}
