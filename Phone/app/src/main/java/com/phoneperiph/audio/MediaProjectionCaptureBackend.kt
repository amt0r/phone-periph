package com.phoneperiph.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import androidx.core.content.ContextCompat
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.ProtocolConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.buffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 'Standard' [AudioCaptureBackend] for internal phone playback audio using [MediaProjection]
 * and [AudioPlaybackCaptureConfiguration] (NO VirtualDisplay, audio-only).
 *
 * Excludes our own UID (`excludeUid(Process.myUid())`) and captures usages
 * `USAGE_MEDIA`, `USAGE_GAME`, and `USAGE_UNKNOWN` at 48 kHz stereo PCM16 in 20 ms frames.
 */
@Singleton
class MediaProjectionCaptureBackend @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val logBuffer: LogBuffer
) : AudioCaptureBackend {

    override val id: String = ID

    private val capturing = AtomicBoolean(false)
    @Volatile private var activeProjection: MediaProjection? = null
    @Volatile private var activeCallback: MediaProjection.Callback? = null
    @Volatile private var activeRecord: AudioRecord? = null
    @Volatile private var captureThread: Thread? = null

    fun hasActiveProjection(): Boolean = activeProjection != null

    fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    override fun isAvailable(): Boolean =
        activeProjection != null && hasRecordAudioPermission()

    /**
     * Acquires the [MediaProjection] from [resultCode] + [data] AFTER the foreground service has
     * already been promoted to `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`, and registers the
     * mandatory [MediaProjection.Callback].
     */
    fun attachProjectionResult(
        resultCode: Int,
        data: Intent,
        onProjectionStopped: (reason: String) -> Unit
    ): Result<Unit> {
        releaseProjection("reattaching_new_projection")
        val manager = context.getSystemService(MediaProjectionManager::class.java)
            ?: return Result.failure(IllegalStateException("MediaProjectionManager unavailable"))

        val projection = try {
            manager.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            logBuffer.e(TAG, "getMediaProjection failed: ${t::class.java.simpleName}: ${t.message}", t)
            return Result.failure(t)
        }

        if (projection == null) {
            return Result.failure(IllegalStateException("getMediaProjection returned null"))
        }

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                val interactive = context.getSystemService(PowerManager::class.java)?.isInteractive ?: true
                val reason = if (!interactive) {
                    "lock_screen_or_system_stop(interactive=false)"
                } else {
                    "user_or_system_stop(interactive=true)"
                }
                logBuffer.w(TAG, "MediaProjection.Callback.onStop: reason=$reason sdk=${Build.VERSION.SDK_INT}")
                val wasThis = activeProjection === projection
                if (wasThis) {
                    activeProjection = null
                    activeCallback = null
                }
                stopInternal(stopProjection = false)
                onProjectionStopped(reason)
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                logBuffer.d(TAG, "MediaProjection visibility changed: isVisible=$isVisible")
            }
        }

        projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        activeProjection = projection
        activeCallback = callback
        logBuffer.i(TAG, "MediaProjection acquired and callback registered (audio-only, no VirtualDisplay)")
        return Result.success(Unit)
    }

    @SuppressLint("MissingPermission")
    override fun startCapture(
        sampleRate: Int,
        channels: Int,
        audioSource: Int,
        frameDurationMs: Int
    ): Flow<ByteArray> = callbackFlow {
        val projection = activeProjection
        if (projection == null) {
            close(IllegalStateException("No active MediaProjection (MEDIA_PROJECTION_CONSENT required)"))
            return@callbackFlow
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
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

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid())
            .build()

        val record = try {
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelConfig)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
        } catch (t: Throwable) {
            logBuffer.e(TAG, "AudioRecord.Builder with AudioPlaybackCaptureConfig failed: ${t.message}", t)
            close(t)
            return@callbackFlow
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            close(IllegalStateException("Playback AudioRecord failed to initialize (state=${record.state})"))
            return@callbackFlow
        }

        activeRecord = record
        capturing.set(true)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            try {
                record.startRecording()
                logBuffer.i(
                    TAG,
                    "Playback AudioRecord started (NO VirtualDisplay): rate=${sampleRate}Hz ch=$channels frameMs=$frameDurationMs " +
                        "excludeUid=${Process.myUid()} bufBytes=$bufferSize frameBytes=$frameBytes"
                )

                while (capturing.get() && !Thread.currentThread().isInterrupted) {
                    val frame = ByteArray(frameBytes)
                    var offset = 0
                    var readFailed = false
                    while (offset < frameBytes && capturing.get()) {
                        val read = record.read(frame, offset, frameBytes - offset, AudioRecord.READ_BLOCKING)
                        if (read < 0) {
                            logBuffer.e(TAG, "Playback AudioRecord.read error: $read")
                            readFailed = true
                            break
                        }
                        if (read == 0) {
                            break
                        }
                        offset += read
                    }

                    if (readFailed) {
                        close(IllegalStateException("Playback AudioRecord.read failed"))
                        break
                    }
                    if (offset == frameBytes) {
                        trySend(frame)
                    }
                }
            } catch (t: Throwable) {
                if (capturing.get()) {
                    logBuffer.e(TAG, "Playback capture thread error", t)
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
                logBuffer.i(TAG, "Playback AudioRecord stopped and released")
            }
        }, "PhonePeriph-PlaybackCapture")

        captureThread = thread
        thread.start()

        awaitClose {
            stopInternal(stopProjection = false)
        }
    }.buffer(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override suspend fun stopCapture() {
        stopInternal(stopProjection = true)
    }

    fun releaseProjection(reason: String) {
        stopInternal(stopProjection = true, reason = reason)
    }

    private fun stopInternal(stopProjection: Boolean, reason: String = "stop") {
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

        if (stopProjection) {
            val proj = activeProjection
            val cb = activeCallback
            activeProjection = null
            activeCallback = null
            if (proj != null) {
                if (cb != null) {
                    runCatching { proj.unregisterCallback(cb) }
                }
                runCatching { proj.stop() }
                logBuffer.i(TAG, "MediaProjection stopped (reason=$reason)")
            }
        }
    }

    companion object {
        const val ID = "media_projection"
        const val CONSENT_REASON = "MEDIA_PROJECTION_CONSENT"
        private const val TAG = "MediaProjectionCapture"
    }
}
