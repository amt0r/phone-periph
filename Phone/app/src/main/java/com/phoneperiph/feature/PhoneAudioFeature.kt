package com.phoneperiph.feature

import android.content.Intent
import com.phoneperiph.audio.AudioCaptureBackend
import com.phoneperiph.audio.MediaProjectionCaptureBackend
import com.phoneperiph.audio.OpusAudioCodec
import com.phoneperiph.audio.Pcm16AudioCodec
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.AudioParams
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.FrameKinds
import com.phoneperiph.service.MediaProjectionForegroundController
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

    @Volatile private var activeSession: Session? = null
    private var captureJob: Job? = null
    private var statsJob: Job? = null

    private val framesSentThisSec = AtomicLong(0L)
    private val totalFramesSent = AtomicLong(0L)
    private val txWireBytesThisSec = AtomicLong(0L)
    @Volatile private var lastCodecTag: String = Pcm16AudioCodec.CODEC_ID
    @Volatile private var lastRmsDbfs: Double = -96.0
    @Volatile private var opusCodec: OpusAudioCodec? = null

    fun hasActiveProjection(): Boolean = mediaProjectionBackend.hasActiveProjection()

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
            logBuffer.i(TAG, "PhoneAudioFeature migrated seamlessly to session=${session.sessionId}")
        }
    }

    override suspend fun stop() {
        stopStreamingInternal(reason = "orchestrator_stop", releaseProjection = true, demoteFgs = true)
    }

    /**
     * Stops only the capture/send loop when the transport drops transiently, keeping the
     * [android.media.projection.MediaProjection] token and FGS type alive so reconnect resumes
     * streaming with zero extra user prompts.
     */
    suspend fun pauseForReconnect() {
        stopStreamingInternal(
            reason = "session_disconnected_keep_projection",
            releaseProjection = false,
            demoteFgs = false,
        )
    }

    /**
     * Called by [com.phoneperiph.service.LinkService] after `MediaProjectionManager.createScreenCaptureIntent`
     * returns `RESULT_OK` and the foreground service has been promoted to `mediaProjection`.
     */
    suspend fun onMediaProjectionConsentResult(resultCode: Int, data: Intent, trigger: String = "consent_dialog") {
        val promoteResult = foregroundController.promoteToMediaProjection(trigger)
        if (promoteResult.isFailure) {
            val err = promoteResult.exceptionOrNull()
            val detail = "${err?.javaClass?.simpleName}: ${err?.message}"
            logBuffer.e(TAG, "FGS promote(mediaProjection) failed: $detail", err)
            val isForegroundRestriction = err is SecurityException ||
                err?.javaClass?.simpleName == "ForegroundServiceStartNotAllowedException"
            if (isForegroundRestriction) {
                transition(FeatureState.NeedsUserAction(UserActionReason.START_FROM_FOREGROUND, detail))
            } else {
                transition(FeatureState.Error(detail))
            }
            return
        }

        mutex.withLock {
            statsJob?.cancel()
            statsJob = null
            captureJob?.cancel()
            captureJob = null
        }

        val attachResult = mediaProjectionBackend.attachProjectionResult(resultCode, data) { stopReason ->
            scope.launch {
                logBuffer.w(TAG, "MediaProjection stopped externally: $stopReason")
                val hasSession = mutex.withLock { activeSession != null }
                stopStreamingInternal(reason = "projection_onStop:$stopReason", releaseProjection = false)
                if (hasSession) {
                    transition(FeatureState.NeedsUserAction(UserActionReason.MEDIA_PROJECTION_CONSENT, stopReason))
                }
            }
        }

        if (attachResult.isFailure) {
            foregroundController.demoteFromMediaProjection("attach_failed")
            val msg = attachResult.exceptionOrNull()?.message ?: "getMediaProjection failed"
            transition(FeatureState.Error(msg))
            return
        }

        val session = mutex.withLock { activeSession }
        if (session != null) {
            startStreamingInternal(
                params = AudioParams(DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS, AudioParams.CODEC_PCM16),
                session = session,
                trigger = trigger
            )
        } else {
            logBuffer.i(TAG, "MediaProjection attached while disconnected; waiting for session")
        }
    }

    private suspend fun startStreamingInternal(params: AudioParams, session: Session, trigger: String) {
        mutex.withLock {
            activeSession = session
            if (captureJob?.isActive == true) {
                return
            }

            if (!mediaProjectionBackend.hasRecordAudioPermission()) {
                logBuffer.w(TAG, "Cannot start PhoneAudio ($trigger): RECORD_AUDIO permission not granted")
                transition(FeatureState.NeedsUserAction(UserActionReason.PERMISSION, "RECORD_AUDIO permission not granted"))
                return
            }

            if (!mediaProjectionBackend.hasActiveProjection()) {
                logBuffer.w(TAG, "Cannot start PhoneAudio ($trigger): no active MediaProjection -> NeedsUserAction(MEDIA_PROJECTION_CONSENT)")
                transition(
                    FeatureState.NeedsUserAction(
                        UserActionReason.MEDIA_PROJECTION_CONSENT,
                        MediaProjectionCaptureBackend.CONSENT_REASON
                    )
                )
                return
            }

            val backend = captureBackends[MediaProjectionCaptureBackend.ID] ?: mediaProjectionBackend
            if (!backend.isAvailable()) {
                val msg = "RECORD_AUDIO permission or MediaProjection missing"
                logBuffer.w(TAG, "Cannot start PhoneAudio ($trigger): $msg")
                transition(FeatureState.NeedsUserAction(UserActionReason.PERMISSION, msg))
                return
            }

            transition(FeatureState.Starting)
            val promoteResult = foregroundController.promoteToMediaProjection(trigger)
            if (promoteResult.isFailure) {
                val err = promoteResult.exceptionOrNull()
                val detail = "${err?.javaClass?.simpleName}: ${err?.message}"
                logBuffer.e(TAG, "FGS mediaProjection promotion failed: $detail", err)
                val isForegroundRestriction = err is SecurityException ||
                    err?.javaClass?.simpleName == "ForegroundServiceStartNotAllowedException"
                if (isForegroundRestriction) {
                    transition(FeatureState.NeedsUserAction(UserActionReason.START_FROM_FOREGROUND, detail))
                } else {
                    transition(FeatureState.Error(detail))
                }
                return
            }

            framesSentThisSec.set(0L)
            totalFramesSent.set(0L)
            txWireBytesThisSec.set(0L)
            lastCodecTag = Pcm16AudioCodec.CODEC_ID
            lastRmsDbfs = -96.0
            val codec = opusCodec ?: OpusAudioCodec.createForStereoAudio().also { opusCodec = it }
            codec.reset()

            transition(FeatureState.Active)
            logBuffer.i(
                TAG,
                "PhoneAudio streaming started: ${params.sampleRate}Hz ch=${params.channels} trigger=$trigger"
            )

            captureJob = scope.launch {
                try {
                    backend.startCapture(params.sampleRate, params.channels).collect { pcmFrame ->
                        lastRmsDbfs = computeRmsDbfs(pcmFrame)
                        val currentSession = activeSession ?: return@collect
                        val useOpus = currentSession.peerCaps.contains(OpusAudioCodec.CODEC_ID)
                        val payload = if (useOpus) codec.encodePcmBytes(pcmFrame) else pcmFrame
                        val kind = if (useOpus) FrameKinds.AUDIO_OPUS else FrameKinds.DEFAULT
                        lastCodecTag = if (useOpus) OpusAudioCodec.CODEC_ID else Pcm16AudioCodec.CODEC_ID
                        txWireBytesThisSec.addAndGet(payload.size.toLong())

                        val frame = Frame(
                            channel = Channels.PHONE_AUDIO,
                            kind = kind,
                            flags = 0,
                            timestampUs = System.nanoTime() / 1_000L,
                            payload = payload
                        )
                        currentSession.sendFrame(frame)
                        framesSentThisSec.incrementAndGet()
                        totalFramesSent.incrementAndGet()
                    }
                } catch (_: CancellationException) {
                    // normal stop
                } catch (t: Throwable) {
                    logBuffer.e(TAG, "PhoneAudio capture loop failed", t)
                    transition(FeatureState.Error(t.message ?: "PhoneAudio capture failed"))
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
                    val rms = lastRmsDbfs
                    val bar = formatLevelBar(rms)
                    val xport = if (activeSession?.isUdpActive == true) "udp" else "tcp"
                    logBuffer.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "PhoneAudio(tx %s/%s %.1fkbps): fps=%d total=%d rms=%.1fdBFS %s",
                            lastCodecTag,
                            xport,
                            kbps,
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

    private suspend fun stopStreamingInternal(
        reason: String,
        releaseProjection: Boolean,
        demoteFgs: Boolean = true,
    ) {
        mutex.withLock {
            val wasActive = captureJob != null || _state.value != FeatureState.Off
            statsJob?.cancel()
            statsJob = null
            captureJob?.cancel()
            captureJob = null
            if (releaseProjection) {
                activeSession = null
                runCatching { mediaProjectionBackend.stopCapture() }
            } else {
                activeSession = null
            }
            if (demoteFgs) {
                foregroundController.demoteFromMediaProjection(reason)
            }
            if (wasActive) {
                transition(FeatureState.Off)
                logBuffer.i(TAG, "PhoneAudio streaming stopped (reason=$reason, totalFrames=${totalFramesSent.get()})")
            }
        }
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
            val sample = ((hi shl 8) or lo).toShort().toInt()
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
        private const val TAG = "PhoneAudioFeature"
    }
}
