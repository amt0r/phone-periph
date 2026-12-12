package com.phoneperiph.feature

import android.content.Intent
import com.phoneperiph.audio.AudioCaptureBackend
import com.phoneperiph.audio.MediaProjectionCaptureBackend
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.AudioParams
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.ControlJson
import com.phoneperiph.protocol.ControlMessage
import com.phoneperiph.protocol.Frame
import com.phoneperiph.service.MediaProjectionForegroundController
import com.phoneperiph.session.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Phone-side playback audio capture feature (channel 3: Phone audio -> PC speakers).
 * Captures 48000 Hz stereo PCM16 in exact 20 ms (3840 byte) frames via [MediaProjectionCaptureBackend]
 * (AudioPlaybackCaptureConfiguration, NO VirtualDisplay) and sends them on channel 3.
 */
@Singleton
class PhoneAudioFeature @Inject constructor(
    private val captureBackends: Map<String, @JvmSuppressWildcards AudioCaptureBackend>,
    private val mediaProjectionBackend: MediaProjectionCaptureBackend,
    private val foregroundController: MediaProjectionForegroundController,
    private val logBuffer: LogBuffer
) : Feature {

    override val id: String = ID

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    private val _state = MutableStateFlow<FeatureState>(FeatureState.Off)
    override val state: StateFlow<FeatureState> = _state.asStateFlow()

    private val _consentRequests = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val consentRequests: SharedFlow<String> = _consentRequests.asSharedFlow()

    @Volatile private var activeSession: Session? = null
    private var controlJob: Job? = null
    private var captureJob: Job? = null
    private var statsJob: Job? = null

    private val framesSentThisSec = AtomicLong(0L)
    private val totalFramesSent = AtomicLong(0L)
    @Volatile private var lastRmsDbfs: Double = -96.0

    override suspend fun start(session: Session) {
        mutex.withLock {
            controlJob?.cancel()
            activeSession = session
            controlJob = scope.launch {
                listenControlLoop(session)
            }
            if (!mediaProjectionBackend.hasActiveProjection()) {
                transition(FeatureState.NeedsUserAction(MediaProjectionCaptureBackend.CONSENT_REASON))
            }
            logBuffer.i(TAG, "PhoneAudioFeature attached to session=${session.sessionId}")
        }
    }

    override suspend fun stop() {
        stopStreamingInternal(reason = "session_stopped", notifyPeer = false)
        mutex.withLock {
            controlJob?.cancel()
            controlJob = null
            activeSession = null
            transition(FeatureState.Off)
        }
    }

    /**
     * Called by [com.phoneperiph.service.LinkService] after `MediaProjectionManager.createScreenCaptureIntent`
     * returns `RESULT_OK` and the foreground service has been promoted to `mediaProjection`.
     */
    suspend fun onMediaProjectionConsentResult(resultCode: Int, data: Intent, trigger: String = "consent_dialog") {
        val promoteResult = foregroundController.promoteToMediaProjection(trigger)
        if (promoteResult.isFailure) {
            val err = promoteResult.exceptionOrNull()
            logBuffer.e(TAG, "FGS promote(mediaProjection) failed: ${err?.message}", err)
            transition(FeatureState.Error(err?.message ?: "FGS mediaProjection promotion failed"))
            sendFeatureState("error", err?.message ?: "FGS mediaProjection promotion failed")
            return
        }

        val attachResult = mediaProjectionBackend.attachProjectionResult(resultCode, data) { stopReason ->
            scope.launch {
                logBuffer.w(TAG, "MediaProjection stopped externally: $stopReason")
                stopStreamingInternal(reason = "projection_onStop:$stopReason", notifyPeer = true)
            }
        }

        if (attachResult.isFailure) {
            foregroundController.demoteFromMediaProjection("attach_failed")
            val msg = attachResult.exceptionOrNull()?.message ?: "getMediaProjection failed"
            transition(FeatureState.Error(msg))
            sendFeatureState("error", msg)
            return
        }

        val params = AudioParams(DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS, AudioParams.CODEC_PCM16)
        startStreamingInternal(params, trigger)
    }

    suspend fun startLocal(trigger: String = "local_button") {
        val params = AudioParams(DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS, AudioParams.CODEC_PCM16)
        startStreamingInternal(params, trigger)
    }

    suspend fun stopLocal(trigger: String = "local_button") {
        stopStreamingInternal(reason = trigger, notifyPeer = true)
    }

    private suspend fun listenControlLoop(session: Session) {
        try {
            session.incomingFrames(Channels.CONTROL).collect { frame ->
                if (frame.kind != 0) return@collect
                val msg = runCatching { ControlJson.decode(frame.payload) }.getOrNull() ?: return@collect
                when (msg) {
                    is ControlMessage.StartFeature -> {
                        if (msg.feature == ID) {
                            val params = runCatching {
                                if (msg.params.isEmpty()) {
                                    AudioParams(DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS, AudioParams.CODEC_PCM16)
                                } else {
                                    AudioParams.fromJsonObject(msg.params)
                                }
                            }.getOrElse { err ->
                                logBuffer.w(TAG, "Invalid StartFeature(phoneAudio) params: ${err.message}; using 48kHz stereo")
                                AudioParams(DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS, AudioParams.CODEC_PCM16)
                            }
                            startStreamingInternal(params, trigger = "remote_StartFeature")
                        }
                    }
                    is ControlMessage.StopFeature -> {
                        if (msg.feature == ID) {
                            stopStreamingInternal(reason = "remote_StopFeature", notifyPeer = true)
                        }
                    }
                    else -> Unit
                }
            }
        } catch (_: CancellationException) {
            // normal
        } catch (t: Throwable) {
            logBuffer.e(TAG, "PhoneAudioFeature control loop error", t)
        }
    }

    private suspend fun startStreamingInternal(params: AudioParams, trigger: String) {
        mutex.withLock {
            if (captureJob?.isActive == true) {
                logBuffer.i(TAG, "PhoneAudio already streaming (trigger=$trigger)")
                return
            }

            if (!mediaProjectionBackend.hasRecordAudioPermission()) {
                logBuffer.w(TAG, "Cannot start PhoneAudio ($trigger): RECORD_AUDIO permission not granted")
                transition(FeatureState.NeedsUserAction(RECORD_AUDIO_REASON))
                sendFeatureState("needs_user_action", RECORD_AUDIO_REASON)
                return
            }

            if (!mediaProjectionBackend.hasActiveProjection()) {
                logBuffer.w(TAG, "Cannot start PhoneAudio ($trigger): no active MediaProjection -> NeedsUserAction(MEDIA_PROJECTION_CONSENT)")
                transition(FeatureState.NeedsUserAction(MediaProjectionCaptureBackend.CONSENT_REASON))
                sendFeatureState("needs_user_action", MediaProjectionCaptureBackend.CONSENT_REASON)
                _consentRequests.tryEmit(trigger)
                return
            }

            val backend = captureBackends[MediaProjectionCaptureBackend.ID] ?: mediaProjectionBackend
            if (!backend.isAvailable()) {
                val msg = "RECORD_AUDIO permission or MediaProjection missing"
                logBuffer.w(TAG, "Cannot start PhoneAudio ($trigger): $msg")
                transition(FeatureState.NeedsUserAction(RECORD_AUDIO_REASON))
                sendFeatureState("needs_user_action", RECORD_AUDIO_REASON)
                return
            }

            transition(FeatureState.Starting)
            val promoteResult = foregroundController.promoteToMediaProjection(trigger)
            if (promoteResult.isFailure) {
                val err = promoteResult.exceptionOrNull()
                val msg = "FGS mediaProjection promotion failed: ${err?.message}"
                logBuffer.e(TAG, msg, err)
                transition(FeatureState.Error(msg))
                sendFeatureState("error", msg)
                return
            }

            framesSentThisSec.set(0L)
            totalFramesSent.set(0L)
            lastRmsDbfs = -96.0

            transition(FeatureState.Active)
            sendFeatureState("running", "${params.sampleRate}Hz ${params.channels}ch")
            logBuffer.i(
                TAG,
                "PhoneAudio streaming started: ${params.sampleRate}Hz ch=${params.channels} trigger=$trigger"
            )

            captureJob = scope.launch {
                try {
                    backend.startCapture(params.sampleRate, params.channels).collect { pcmFrame ->
                        lastRmsDbfs = computeRmsDbfs(pcmFrame)
                        val session = activeSession ?: return@collect
                        val frame = Frame(
                            channel = Channels.PHONE_AUDIO,
                            kind = 0,
                            flags = 0,
                            timestampUs = System.nanoTime() / 1_000L,
                            payload = pcmFrame
                        )
                        session.sendFrame(frame)
                        framesSentThisSec.incrementAndGet()
                        totalFramesSent.incrementAndGet()
                    }
                } catch (_: CancellationException) {
                    // normal stop
                } catch (t: Throwable) {
                    logBuffer.e(TAG, "PhoneAudio capture loop failed", t)
                    transition(FeatureState.Error(t.message ?: "PhoneAudio capture failed"))
                    sendFeatureState("error", t.message ?: "PhoneAudio capture failed")
                }
            }

            statsJob?.cancel()
            statsJob = scope.launch {
                while (isActive) {
                    delay(1_000L)
                    val fps = framesSentThisSec.getAndSet(0L)
                    val total = totalFramesSent.get()
                    val rms = lastRmsDbfs
                    val bar = formatLevelBar(rms)
                    logBuffer.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "PhoneAudio(tx): fps=%d total=%d rms=%.1fdBFS %s",
                            fps,
                            total,
                            rms,
                            bar
                        )
                    )
                }
            }
        }
    }

    private suspend fun stopStreamingInternal(reason: String, notifyPeer: Boolean) {
        mutex.withLock {
            val wasRunning = captureJob != null || _state.value == FeatureState.Active || _state.value == FeatureState.Starting
            statsJob?.cancel()
            statsJob = null
            captureJob?.cancel()
            captureJob = null

            runCatching { mediaProjectionBackend.stopCapture() }
            foregroundController.demoteFromMediaProjection(reason)

            if (activeSession != null && !mediaProjectionBackend.hasActiveProjection()) {
                transition(FeatureState.NeedsUserAction(MediaProjectionCaptureBackend.CONSENT_REASON))
            } else {
                transition(FeatureState.Off)
            }

            if (wasRunning) {
                logBuffer.i(TAG, "PhoneAudio streaming stopped (reason=$reason, totalFrames=${totalFramesSent.get()})")
                if (notifyPeer) {
                    sendFeatureState("stopped", reason)
                }
            }
        }
    }

    private suspend fun sendFeatureState(state: String, detail: String?) {
        val session = activeSession ?: return
        val msg = ControlMessage.FeatureState(feature = ID, state = state, detail = detail)
        val frame = Frame(
            channel = Channels.CONTROL,
            kind = 0,
            flags = 0,
            timestampUs = System.nanoTime() / 1_000L,
            payload = ControlJson.encode(msg)
        )
        runCatching { session.sendFrame(frame) }
    }

    private fun transition(next: FeatureState) {
        val prev = _state.value
        if (prev == next) return
        _state.value = next
        logBuffer.i(TAG, "Feature '$id' state: $prev -> $next")
    }

    private fun computeRmsDbfs(pcm16Le: ByteArray): Double {
        if (pcm16Le.size < 2) return -96.0
        var sumSq = 0.0
        val sampleCount = pcm16Le.size / 2
        var i = 0
        while (i + 1 < pcm16Le.size) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount)
        return if (rms <= 1e-5) -96.0 else (20.0 * log10(rms)).coerceIn(-96.0, 0.0)
    }

    private fun formatLevelBar(dbfs: Double): String {
        val normalized = ((dbfs + 60.0) / 60.0).coerceIn(0.0, 1.0)
        val filled = (normalized * 10).toInt()
        return "[" + "#".repeat(filled) + ".".repeat(10 - filled) + "]"
    }

    companion object {
        const val ID = "phoneAudio"
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val DEFAULT_CHANNELS = 2
        const val RECORD_AUDIO_REASON = "RECORD_AUDIO_PERMISSION"
        private const val TAG = "PhoneAudioFeature"
    }
}
