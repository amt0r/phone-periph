package com.phoneperiph.feature

import android.media.MediaRecorder
import com.phoneperiph.audio.AudioCaptureBackend
import com.phoneperiph.audio.MediaProjectionCaptureBackend
import com.phoneperiph.audio.OpusAudioCodec
import com.phoneperiph.audio.Pcm16AudioCodec
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.AudioParams
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.FrameKinds
import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.protocol.SettingsDocument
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
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class MicAudioSource(val androidSource: Int, val label: String) {
    MIC(MediaRecorder.AudioSource.MIC, "MIC"),
    VOICE_COMMUNICATION(MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION");

    companion object {
        fun fromWireName(name: String?): MicAudioSource = when (name?.uppercase()) {
            "VOICE_COMMUNICATION" -> VOICE_COMMUNICATION
            else -> MIC
        }
    }
}

/**
 * Phone-side microphone feature (channel 1: Phone -> PC virtual mic).
 * Captures 48000 Hz mono PCM16 in exact 20 ms (960 sample / 1920 byte) frames via [AudioCaptureBackend]
 * when orchestrated (`desired = enabled && connected`).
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

    @Volatile private var gainMultiplier: Double = 1.0
    @Volatile private var preferOpus: Boolean = true
    @Volatile private var currentFrameDurationMs: Int = SettingsDocument.DEFAULT_AUDIO_FRAME_DURATION_MS
    @Volatile private var currentMicBitrateKbps: Int = SettingsDocument.DEFAULT_MIC_BITRATE_KBPS
    @Volatile private var currentOpusComplexity: Int = SettingsDocument.DEFAULT_OPUS_COMPLEXITY
    @Volatile private var currentOpusFec: Boolean = SettingsDocument.DEFAULT_OPUS_FEC
    @Volatile private var activeSession: Session? = null
    private var captureJob: Job? = null
    private var statsJob: Job? = null

    private val framesSentThisSec = AtomicLong(0L)
    private val totalFramesSent = AtomicLong(0L)
    private val txWireBytesThisSec = AtomicLong(0L)
    @Volatile private var lastCodecTag: String = Pcm16AudioCodec.CODEC_ID
    @Volatile private var lastRmsDbfs: Double = -96.0
    @Volatile private var opusCodec: OpusAudioCodec? = null

    fun setAudioSource(source: MicAudioSource) {
        if (_audioSource.value == source) return
        _audioSource.value = source
        logBuffer.i(TAG, "Mic audio source set to ${source.label}")
    }

    suspend fun updateSettings(source: MicAudioSource, gain: Double) {
        updateSettings(
            source = source,
            gain = gain,
            audioCodec = if (preferOpus) AudioParams.CODEC_OPUS else AudioParams.CODEC_PCM16,
            frameDurationMs = currentFrameDurationMs,
            micBitrateKbps = currentMicBitrateKbps,
            opusComplexity = currentOpusComplexity,
            opusFec = currentOpusFec
        )
    }

    suspend fun updateSettings(
        source: MicAudioSource,
        gain: Double,
        audioCodec: String,
        frameDurationMs: Int,
        micBitrateKbps: Int,
        opusComplexity: Int,
        opusFec: Boolean,
    ) {
        val clampedGain = gain.coerceIn(0.0, 4.0)
        val normalizedCodec = SettingsDocument.normalizeAudioCodec(audioCodec)
        val normalizedFrameMs = SettingsDocument.normalizeFrameDurationMs(frameDurationMs)
        val clampedBitrateKbps = micBitrateKbps.coerceIn(
            SettingsDocument.MIN_MIC_BITRATE_KBPS,
            SettingsDocument.MAX_MIC_BITRATE_KBPS
        )
        val clampedComplexity = opusComplexity.coerceIn(
            SettingsDocument.MIN_OPUS_COMPLEXITY,
            SettingsDocument.MAX_OPUS_COMPLEXITY
        )

        val sourceChanged: Boolean
        val frameDurationChanged: Boolean
        val sessionToRestart: Session?
        mutex.withLock {
            gainMultiplier = clampedGain
            preferOpus = (normalizedCodec == AudioParams.CODEC_OPUS)
            currentMicBitrateKbps = clampedBitrateKbps
            currentOpusComplexity = clampedComplexity
            currentOpusFec = opusFec

            sourceChanged = _audioSource.value != source
            if (sourceChanged) {
                _audioSource.value = source
                logBuffer.i(TAG, "Mic audio source updated to ${source.label} (gain=$clampedGain)")
            }

            frameDurationChanged = currentFrameDurationMs != normalizedFrameMs
            if (frameDurationChanged) {
                currentFrameDurationMs = normalizedFrameMs
                opusCodec = null
                logBuffer.i(TAG, "Mic frame duration updated to ${normalizedFrameMs}ms")
            } else {
                opusCodec?.updateEncoderConfig(clampedBitrateKbps * 1000, clampedComplexity, opusFec)
            }

            sessionToRestart = if ((sourceChanged || frameDurationChanged) && captureJob?.isActive == true) {
                activeSession
            } else {
                null
            }
        }

        if (sessionToRestart != null) {
            stopCaptureOnlyLocked()
            val reason = when {
                frameDurationChanged -> "frame_duration:${normalizedFrameMs}ms"
                else -> "source_changed:${source.label}"
            }
            startStreamingInternal(
                params = AudioParams(DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS, AudioParams.CODEC_PCM16),
                session = sessionToRestart,
                trigger = reason
            )
        }
    }

    override suspend fun start(session: Session) {
        startStreamingInternal(
            params = AudioParams(DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS, AudioParams.CODEC_PCM16),
            session = session,
            trigger = "orchestrator"
        )
    }

    override suspend fun migrateSession(session: Session) {
        val needsStart = mutex.withLock {
            activeSession = session
            captureJob?.isActive != true
        }
        if (needsStart) {
            start(session)
        } else {
            logBuffer.i(TAG, "MicFeature migrated seamlessly to session=${session.sessionId}")
        }
    }

    override suspend fun stop() {
        stopStreamingInternal(reason = "orchestrator_stop")
    }

    private suspend fun startStreamingInternal(params: AudioParams, session: Session, trigger: String) {
        mutex.withLock {
            activeSession = session
            if (captureJob?.isActive == true) {
                return
            }

            val backend = selectMicBackend()
            if (backend == null) {
                transition(FeatureState.Error("No AudioCaptureBackend registered"))
                return
            }

            if (!backend.isAvailable()) {
                val msg = "RECORD_AUDIO permission not granted"
                logBuffer.w(TAG, "Cannot start mic ($trigger): $msg")
                transition(FeatureState.NeedsUserAction(UserActionReason.PERMISSION, msg))
                return
            }

            transition(FeatureState.Starting)
            val promoteResult = micForegroundController.promoteToMicrophone(trigger)
            if (promoteResult.isFailure) {
                val err = promoteResult.exceptionOrNull()
                val detail = "${err?.javaClass?.simpleName}: ${err?.message}"
                logBuffer.e(TAG, "FGS microphone promotion failed ($trigger): $detail", err)
                val isForegroundRestriction = err is SecurityException ||
                    err?.javaClass?.simpleName == "ForegroundServiceStartNotAllowedException"
                if (isForegroundRestriction) {
                    transition(FeatureState.NeedsUserAction(UserActionReason.START_FROM_FOREGROUND, detail))
                } else {
                    transition(FeatureState.Error(detail))
                }
                return
            }

            val source = _audioSource.value
            val frameMs = currentFrameDurationMs
            framesSentThisSec.set(0L)
            totalFramesSent.set(0L)
            txWireBytesThisSec.set(0L)
            lastCodecTag = Pcm16AudioCodec.CODEC_ID
            lastRmsDbfs = -96.0
            val existingCodec = opusCodec
            val codec = if (existingCodec != null && existingCodec.frameDurationMs == frameMs) {
                existingCodec.also {
                    it.updateEncoderConfig(currentMicBitrateKbps * 1000, currentOpusComplexity, currentOpusFec)
                    it.reset()
                }
            } else {
                OpusAudioCodec.createForMic(
                    frameDurationMs = frameMs,
                    bitrate = currentMicBitrateKbps * 1000,
                    complexity = currentOpusComplexity,
                    useInbandFec = currentOpusFec
                ).also { opusCodec = it }
            }

            transition(FeatureState.Active)

            captureJob = scope.launch(Dispatchers.IO) {
                try {
                    backend.startCapture(params.sampleRate, params.channels, source.androidSource, frameMs)
                        .collect { rawFrame ->
                            val currentGain = gainMultiplier
                            val pcmFrame = if (abs(currentGain - 1.0) > 1e-4) {
                                applyGain(rawFrame, currentGain)
                            } else {
                                rawFrame
                            }
                            lastRmsDbfs = computeRmsDbfs(pcmFrame)
                            val currentSession = activeSession
                            if (currentSession != null) {
                                val useOpus = preferOpus && currentSession.peerCaps.contains(OpusAudioCodec.CODEC_ID)
                                val payload = if (useOpus) codec.encodePcmBytes(pcmFrame) else pcmFrame
                                val kind = if (useOpus) FrameKinds.AUDIO_OPUS else FrameKinds.DEFAULT
                                lastCodecTag = if (useOpus) OpusAudioCodec.CODEC_ID else Pcm16AudioCodec.CODEC_ID
                                txWireBytesThisSec.addAndGet(payload.size.toLong())

                                val frame = Frame(
                                    channel = Channels.MIC,
                                    kind = kind,
                                    flags = 0,
                                    timestampUs = System.nanoTime() / 1_000L,
                                    payload = payload
                                )
                                currentSession.sendFrame(frame)
                                framesSentThisSec.incrementAndGet()
                                totalFramesSent.incrementAndGet()
                            }
                        }
                } catch (_: CancellationException) {
                    // normal stop
                } catch (t: Throwable) {
                    logBuffer.e(TAG, "Mic capture error", t)
                    transition(FeatureState.Error(t.message ?: "capture_error"))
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
                    val wireBytes = txWireBytesThisSec.getAndSet(0L)
                    val kbps = wireBytes * 8.0 / 1000.0
                    val dbfs = lastRmsDbfs
                    val session = activeSession
                    val sessionState = when {
                        session == null -> "local-only"
                        session.isUdpActive -> "tx $lastCodecTag/udp"
                        else -> "tx $lastCodecTag/tcp"
                    }
                    logBuffer.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "Mic(%s/%s %.1fkbps %dms gain=%.2f): fps=%d total=%d rms=%.1fdBFS",
                            source.label,
                            sessionState,
                            kbps,
                            currentFrameDurationMs,
                            gainMultiplier,
                            fps,
                            total,
                            dbfs
                        )
                    )
                }
            }
        }
    }

    private suspend fun stopCaptureOnlyLocked() {
        mutex.withLock {
            statsJob?.cancel()
            statsJob = null
            captureJob?.cancel()
            captureJob = null
            selectMicBackend()?.let { runCatching { it.stopCapture() } }
        }
    }

    private suspend fun stopStreamingInternal(reason: String) {
        mutex.withLock {
            val wasActive = captureJob != null || _state.value != FeatureState.Off
            statsJob?.cancel()
            statsJob = null
            captureJob?.cancel()
            captureJob = null
            activeSession = null
            selectMicBackend()?.let { runCatching { it.stopCapture() } }
            micForegroundController.demoteFromMicrophone(reason)
            if (wasActive) {
                logBuffer.i(TAG, "Mic streaming stopped (reason=$reason)")
                transition(FeatureState.Off)
            }
        }
    }

    private fun selectMicBackend(): AudioCaptureBackend? =
        captureBackends["standard"]
            ?: captureBackends.entries.firstOrNull { it.key != MediaProjectionCaptureBackend.ID }?.value

    private fun transition(next: FeatureState) {
        val prev = _state.value
        if (prev == next) return
        _state.value = next
        logBuffer.i(TAG, "Feature '$id' state: $prev -> $next")
    }

    companion object {
        const val ID = "mic"
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val DEFAULT_CHANNELS = 1
        private const val TAG = "MicFeature"

        fun applyGain(pcm16Le: ByteArray, gain: Double): ByteArray {
            val out = ByteArray(pcm16Le.size)
            var i = 0
            while (i + 1 < pcm16Le.size) {
                val lo = pcm16Le[i].toInt() and 0xFF
                val hi = pcm16Le[i + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort().toInt()
                val scaled = (sample * gain).roundToInt().coerceIn(-32768, 32767)
                out[i] = (scaled and 0xFF).toByte()
                out[i + 1] = ((scaled shr 8) and 0xFF).toByte()
                i += 2
            }
            return out
        }

        fun computeRmsDbfs(pcm16Le: ByteArray): Double {
            val samples = pcm16Le.size / 2
            if (samples == 0) return -96.0
            var sumSq = 0.0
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
            if (rms <= 1e-6) return -96.0
            return maxOf(-96.0, 20.0 * log10(rms))
        }
    }
}
