package com.phoneperiph.feature

import android.media.MediaRecorder
import com.phoneperiph.audio.AudioCaptureBackend
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.AudioParams
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.ControlJson
import com.phoneperiph.protocol.ControlMessage
import com.phoneperiph.protocol.Frame
import com.phoneperiph.service.MicForegroundController
import com.phoneperiph.session.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

enum class MicAudioSource(val androidSource: Int, val label: String) {
    MIC(MediaRecorder.AudioSource.MIC, "MIC"),
    VOICE_COMMUNICATION(MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION")
}

/**
 * Phone-side microphone feature (channel 1: Phone -> PC virtual mic).
 * Captures 48000 Hz mono PCM16 in exact 20 ms (960 sample / 1920 byte) frames via [AudioCaptureBackend]
 * on either remote `StartFeature` from PC or local UI / notification trigger.
 */
@Singleton
class MicFeature @Inject constructor(
    private val captureBackends: Map<String, @JvmSuppressWildcards AudioCaptureBackend>,
    private val micForegroundController: MicForegroundController,
    private val logBuffer: LogBuffer
) : Feature {

    override val id: String = ID

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    private val _state = MutableStateFlow<FeatureState>(FeatureState.Off)
    override val state: StateFlow<FeatureState> = _state.asStateFlow()

    private val _audioSource = MutableStateFlow(MicAudioSource.MIC)
    val audioSource: StateFlow<MicAudioSource> = _audioSource.asStateFlow()

    @Volatile private var activeSession: Session? = null
    private var controlJob: Job? = null
    private var captureJob: Job? = null
    private var statsJob: Job? = null

    private val framesSentThisSec = AtomicLong(0L)
    private val totalFramesSent = AtomicLong(0L)
    @Volatile private var lastRmsDbfs: Double = -96.0

    fun setAudioSource(source: MicAudioSource) {
        if (_audioSource.value == source) return
        _audioSource.value = source
        logBuffer.i(TAG, "Mic audio source set to ${source.label}")
    }

    override suspend fun start(session: Session) {
        mutex.withLock {
            controlJob?.cancel()
            activeSession = session
            controlJob = scope.launch {
                listenControlLoop(session)
            }
            logBuffer.i(TAG, "MicFeature attached to session=${session.sessionId} (ready for StartFeature or local start)")
        }
    }

    override suspend fun stop() {
        stopStreamingInternal(reason = "session_stopped", notifyPeer = false)
        mutex.withLock {
            controlJob?.cancel()
            controlJob = null
            activeSession = null
        }
    }

    suspend fun startLocal(trigger: String = "local_button") {
        val params = AudioParams(sampleRate = DEFAULT_SAMPLE_RATE, channels = DEFAULT_CHANNELS, codec = AudioParams.CODEC_PCM16)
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
                                logBuffer.w(TAG, "Invalid StartFeature(mic) params: ${err.message}; using 48kHz mono")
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
            logBuffer.e(TAG, "MicFeature control loop error", t)
        }
    }

    private suspend fun startStreamingInternal(params: AudioParams, trigger: String) {
        mutex.withLock {
            if (captureJob?.isActive == true) {
                logBuffer.i(TAG, "Mic already streaming (trigger=$trigger)")
                return
            }

            val backend = captureBackends["standard"] ?: captureBackends.values.firstOrNull()
            if (backend == null) {
                transition(FeatureState.Error("No AudioCaptureBackend registered"))
                sendFeatureState("error", "No AudioCaptureBackend")
                return
            }

            if (!backend.isAvailable()) {
                val msg = "RECORD_AUDIO permission not granted"
                logBuffer.w(TAG, "Cannot start mic ($trigger): $msg")
                transition(FeatureState.NeedsUserAction(msg))
                sendFeatureState("error", msg)
                return
            }

            transition(FeatureState.Starting)
            val promoteResult = micForegroundController.promoteToMicrophone(trigger)
            if (promoteResult.isFailure) {
                val err = promoteResult.exceptionOrNull()
                val detail = "${err?.javaClass?.simpleName}: ${err?.message}"
                logBuffer.e(TAG, "FGS microphone promotion failed ($trigger): $detail", err)
                transition(FeatureState.NeedsUserAction(detail))
                sendFeatureState("error", detail)
                return
            }

            val source = _audioSource.value
            framesSentThisSec.set(0L)
            totalFramesSent.set(0L)
            lastRmsDbfs = -96.0

            transition(FeatureState.Active)
            sendFeatureState("running", "${params.sampleRate}Hz ${params.channels}ch ${source.label}")

            captureJob = scope.launch(Dispatchers.IO) {
                try {
                    backend.startCapture(params.sampleRate, params.channels, source.androidSource)
                        .collect { pcmFrame ->
                            lastRmsDbfs = computeRmsDbfs(pcmFrame)
                            val session = activeSession
                            if (session != null) {
                                val frame = Frame(
                                    channel = Channels.MIC,
                                    kind = 0,
                                    flags = 0,
                                    timestampUs = System.nanoTime() / 1_000L,
                                    payload = pcmFrame
                                )
                                session.sendFrame(frame)
                                framesSentThisSec.incrementAndGet()
                                totalFramesSent.incrementAndGet()
                            }
                        }
                } catch (_: CancellationException) {
                    // normal stop
                } catch (t: Throwable) {
                    logBuffer.e(TAG, "Mic capture error", t)
                    transition(FeatureState.Error(t.message ?: "capture_error"))
                    sendFeatureState("error", t.message ?: "capture_error")
                } finally {
                    runCatching { backend.stopCapture() }
                }
            }

            statsJob?.cancel()
            statsJob = scope.launch {
                while (isActive) {
                    delay(1_000L)
                    val fps = framesSentThisSec.getAndSet(0L)
                    val total = totalFramesSent.get()
                    val dbfs = lastRmsDbfs
                    val sessionState = if (activeSession != null) "tx" else "local-only"
                    logBuffer.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "Mic(%s/%s): fps=%d total=%d rms=%.1fdBFS",
                            source.label,
                            sessionState,
                            fps,
                            total,
                            dbfs
                        )
                    )
                }
            }
        }
    }

    private suspend fun stopStreamingInternal(reason: String, notifyPeer: Boolean) {
        mutex.withLock {
            val wasActive = captureJob != null || _state.value != FeatureState.Off
            statsJob?.cancel()
            statsJob = null
            captureJob?.cancel()
            captureJob = null
            captureBackends.values.forEach { runCatching { it.stopCapture() } }
            micForegroundController.demoteFromMicrophone(reason)
            if (wasActive) {
                logBuffer.i(TAG, "Mic streaming stopped (reason=$reason)")
                transition(FeatureState.Off)
                if (notifyPeer) {
                    sendFeatureState("stopped", reason)
                }
            }
        }
    }

    private suspend fun sendFeatureState(state: String, detail: String?) {
        val session = activeSession ?: return
        val payload = ControlJson.encode(ControlMessage.FeatureState(ID, state, detail))
        val frame = Frame(
            channel = Channels.CONTROL,
            kind = 0,
            flags = 0,
            timestampUs = System.nanoTime() / 1_000L,
            payload = payload
        )
        runCatching { session.sendFrame(frame) }
    }

    private fun transition(next: FeatureState) {
        val prev = _state.value
        _state.value = next
        logBuffer.i(TAG, "Feature '$id' state: $prev -> $next")
    }

    companion object {
        const val ID = "mic"
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val DEFAULT_CHANNELS = 1
        private const val TAG = "MicFeature"

        fun computeRmsDbfs(pcm16Le: ByteArray): Double {
            val samples = pcm16Le.size / 2
            if (samples == 0) return -96.0
            var sumSq = 0.0
            var i = 0
            while (i + 1 < pcm16Le.size) {
                val lo = pcm16Le[i].toInt() and 0xFF
                val hi = pcm16Le[i + 1].toInt()
                val sample = (hi shl 8) or lo
                val norm = sample / 32768.0
                sumSq += norm * norm
                i += 2
            }
            val rms = sqrt(sumSq / samples)
            if (rms <= 1e-6) return -96.0
            return maxOf(-96.0, 20.0 * log10(rms))
        }
    }
}
