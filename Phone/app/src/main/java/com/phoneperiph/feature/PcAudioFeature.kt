package com.phoneperiph.feature

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import com.phoneperiph.audio.OpusAudioCodec
import com.phoneperiph.audio.PcAudioJitterBuffer
import com.phoneperiph.audio.Pcm16AudioCodec
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.FrameKinds
import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.protocol.SettingsDocument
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

/**
 * Phone-side PC audio playback feature (channel 2: PC audio -> Phone speaker).
 * Plays 48 kHz stereo PCM16 frames via [AudioTrack] (USAGE_MEDIA, CONTENT_TYPE_MUSIC,
 * PERFORMANCE_MODE_LOW_LATENCY) backed by [PcAudioJitterBuffer] (60 ms target, 250 ms max,
 * 2 s sustained drift control). Does NOT request audio focus.
 */
@Singleton
class PcAudioFeature @Inject constructor(
    private val logBuffer: LogBuffer
) : Feature {

    override val id: String = ID

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    @Volatile private var currentFrameDurationMs: Int = SettingsDocument.DEFAULT_AUDIO_FRAME_DURATION_MS
    @Volatile private var currentJitterTargetMs: Int = SettingsDocument.DEFAULT_JITTER_TARGET_MS
    @Volatile private var jitterBuffer: PcAudioJitterBuffer = createJitterBuffer(
        frameDurationMs = DEFAULT_FRAME_DURATION_MS,
        targetMs = SettingsDocument.DEFAULT_JITTER_TARGET_MS
    )

    private val _state = MutableStateFlow<FeatureState>(FeatureState.Off)
    override val state: StateFlow<FeatureState> = _state.asStateFlow()

    @Volatile private var activeSession: Session? = null
    private var audioRxJob: Job? = null
    private var statsJob: Job? = null
    private var playbackThread: Thread? = null
    private val playbackRunning = AtomicBoolean(false)
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var opusCodec: OpusAudioCodec? = null
    private val rxWireBytesThisSec = AtomicLong(0L)
    @Volatile private var lastCodecTag: String = Pcm16AudioCodec.CODEC_ID

    suspend fun updateAudioSettings(frameDurationMs: Int, jitterTargetMs: Int) {
        val normalizedFrameMs = SettingsDocument.normalizeFrameDurationMs(frameDurationMs)
        val clampedJitterMs = jitterTargetMs.coerceIn(
            SettingsDocument.MIN_JITTER_TARGET_MS,
            SettingsDocument.MAX_JITTER_TARGET_MS
        )

        var restartPlayback = false
        var trackToRelease: AudioTrack? = null
        var threadToJoin: Thread? = null

        mutex.withLock {
            val frameChanged = currentFrameDurationMs != normalizedFrameMs
            val jitterChanged = currentJitterTargetMs != clampedJitterMs
            if (!frameChanged && !jitterChanged) return

            currentFrameDurationMs = normalizedFrameMs
            currentJitterTargetMs = clampedJitterMs

            if (!frameChanged) {
                jitterBuffer.reconfigure(clampedJitterMs, computeMaxJitterMs(clampedJitterMs, normalizedFrameMs))
                logBuffer.i(TAG, "PcAudio jitter target reconfigured live: ${clampedJitterMs}ms")
                return
            }

            if (playbackRunning.get()) {
                restartPlayback = true
                playbackRunning.set(false)
                statsJob?.cancel()
                statsJob = null
                threadToJoin = playbackThread
                playbackThread = null
                trackToRelease = audioTrack
                audioTrack = null
            } else {
                jitterBuffer = createJitterBuffer(normalizedFrameMs, clampedJitterMs)
                opusCodec = null
            }
        }

        if (restartPlayback) {
            releaseTrackAndJoinThread(trackToRelease, threadToJoin)
            mutex.withLock {
                jitterBuffer = createJitterBuffer(normalizedFrameMs, clampedJitterMs)
                opusCodec = null
                if (activeSession != null && !playbackRunning.get()) {
                    startPlaybackLocked(trigger = "frame_duration:${normalizedFrameMs}ms")
                }
            }
        }
    }

    override suspend fun start(session: Session) {
        mutex.withLock {
            audioRxJob?.cancel()
            activeSession = session
            audioRxJob = scope.launch { listenAudioLoop(session) }
            startPlaybackLocked(trigger = "orchestrator")
        }
    }

    override suspend fun migrateSession(session: Session) {
        mutex.withLock {
            audioRxJob?.cancel()
            activeSession = session
            audioRxJob = scope.launch { listenAudioLoop(session) }
            if (!playbackRunning.get()) {
                startPlaybackLocked(trigger = "migrate")
            } else {
                logBuffer.i(TAG, "PcAudioFeature migrated seamlessly to session=${session.sessionId}")
            }
        }
    }

    override suspend fun stop() {
        stopPlaybackInternal(reason = "orchestrator_stop")
    }

    private suspend fun listenAudioLoop(session: Session) {
        var lastFrameNs = 0L
        try {
            session.incomingFrames(Channels.PC_AUDIO).collect { frame ->
                if (!playbackRunning.get()) return@collect
                if (frame.kind != FrameKinds.DEFAULT && frame.kind != FrameKinds.AUDIO_OPUS) return@collect

                val nowNs = System.nanoTime()
                if (lastFrameNs > 0L) {
                    val gapMs = (nowNs - lastFrameNs) / 1_000_000L
                    if (gapMs > 80L) {
                        logBuffer.i(TAG, "PcAudio rx gap detected: ${gapMs}ms")
                    }
                }
                lastFrameNs = nowNs

                val jb = jitterBuffer
                val isGap = (frame.flags and ProtocolConstants.FLAG_GAP_OR_SILENCE) != 0 &&
                    frame.payload.isEmpty()
                if (isGap) {
                    jb.enqueue(null)
                } else if (frame.kind == FrameKinds.AUDIO_OPUS) {
                    val codec = opusCodec ?: return@collect
                    runCatching { codec.decodeToPcmBytes(frame.payload) }
                        .onSuccess { pcm ->
                            if (pcm.size == jb.frameBytes) {
                                rxWireBytesThisSec.addAndGet(frame.payload.size.toLong())
                                lastCodecTag = OpusAudioCodec.CODEC_ID
                                jb.enqueue(pcm)
                            }
                        }
                } else {
                    if (frame.payload.size == jb.frameBytes) {
                        rxWireBytesThisSec.addAndGet(frame.payload.size.toLong())
                        lastCodecTag = Pcm16AudioCodec.CODEC_ID
                        jb.enqueue(frame.payload)
                    }
                }
            }
        } catch (_: CancellationException) {
            // normal
        } catch (t: Throwable) {
            logBuffer.e(TAG, "PcAudioFeature audio receive loop error", t)
        }
    }

    private fun startPlaybackLocked(trigger: String) {
        if (playbackRunning.get()) {
            return
        }

        val frameMs = currentFrameDurationMs
        val jb = jitterBuffer
        val frameBytes = jb.frameBytes

        transition(FeatureState.Starting)
        jb.reset()
        rxWireBytesThisSec.set(0L)
        lastCodecTag = Pcm16AudioCodec.CODEC_ID
        val existingCodec = opusCodec
        val codec = if (existingCodec != null && existingCodec.frameDurationMs == frameMs) {
            existingCodec.also { it.reset() }
        } else {
            OpusAudioCodec.createForStereoAudio(frameDurationMs = frameMs).also { opusCodec = it }
        }
        codec.reset()

        val track = try {
            createLowLatencyAudioTrack(frameBytes)
        } catch (t: Throwable) {
            logBuffer.e(TAG, "Failed to create AudioTrack ($trigger)", t)
            transition(FeatureState.Error(t.message ?: "AudioTrack init failed"))
            return
        }

        audioTrack = track
        playbackRunning.set(true)
        track.play()

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val outBuf = ByteArray(frameBytes)
            try {
                while (playbackRunning.get() && !Thread.currentThread().isInterrupted) {
                    jb.dequeue(outBuf)
                    val written = track.write(outBuf, 0, frameBytes, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        if (playbackRunning.get()) {
                            logBuffer.w(TAG, "AudioTrack.write returned error=$written")
                        }
                        break
                    }
                }
            } catch (t: Throwable) {
                if (playbackRunning.get()) {
                    logBuffer.e(TAG, "PcAudio playback thread failed", t)
                }
            }
        }, "PcAudio-Track")
        thread.start()
        playbackThread = thread

        statsJob?.cancel()
        statsJob = scope.launch {
            while (isActive && playbackRunning.get()) {
                delay(1000L)
                if (!playbackRunning.get()) break
                val s = jitterBuffer.getStats()
                val wireBytes = rxWireBytesThisSec.getAndSet(0L)
                val kbps = wireBytes * 8.0 / 1000.0
                val xport = if (activeSession?.isUdpActive == true) "udp" else "tcp"
                logBuffer.i(
                    TAG,
                    String.format(
                        Locale.US,
                        "PcAudio jitter (%s/%s %.1fkbps %dms): depth=%dms (%df) rx=%d played=%d underruns=%d drops=%d (ovf=%d drift=%d rep=%d) drift=%dppm",
                        lastCodecTag,
                        xport,
                        kbps,
                        currentFrameDurationMs,
                        s.depthMs,
                        s.depthFrames,
                        s.framesReceived,
                        s.framesPlayed,
                        s.underruns,
                        s.droppedFrames,
                        s.overruns,
                        s.driftDrops,
                        s.driftRepeats,
                        s.driftPpm
                    )
                )
            }
        }

        transition(FeatureState.Active)
        logBuffer.i(
            TAG,
            "PcAudio playback started (trigger=$trigger, frameMs=$frameMs, targetJb=${currentJitterTargetMs}ms, perfMode=${track.performanceMode}, bufFrames=${track.bufferSizeInFrames})"
        )
    }

    private suspend fun stopPlaybackInternal(reason: String) {
        var threadToJoin: Thread? = null
        var trackToRelease: AudioTrack? = null
        val wasActive: Boolean
        mutex.withLock {
            audioRxJob?.cancel()
            audioRxJob = null
            activeSession = null
            wasActive = playbackRunning.getAndSet(false) || audioTrack != null || _state.value != FeatureState.Off
            statsJob?.cancel()
            statsJob = null
            threadToJoin = playbackThread
            playbackThread = null
            trackToRelease = audioTrack
            audioTrack = null
        }

        releaseTrackAndJoinThread(trackToRelease, threadToJoin)

        jitterBuffer.reset()
        if (wasActive) {
            transition(FeatureState.Off)
            logBuffer.i(TAG, "PcAudio playback stopped (reason=$reason)")
        }
    }

    private fun releaseTrackAndJoinThread(trackToRelease: AudioTrack?, threadToJoin: Thread?) {
        trackToRelease?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
        }
        threadToJoin?.interrupt()
        threadToJoin?.let { t ->
            runCatching { t.join(500L) }
        }
        trackToRelease?.let { track ->
            runCatching { track.release() }
        }
    }

    private fun createLowLatencyAudioTrack(frameBytes: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = max(minBuf, frameBytes * 3)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    private fun transition(next: FeatureState) {
        val prev = _state.value
        if (prev == next) return
        _state.value = next
        logBuffer.i(TAG, "Feature '$id' state: $prev -> $next")
    }

    companion object {
        const val ID = "pcAudio"
        const val SAMPLE_RATE = 48_000
        const val CHANNELS_COUNT = 2
        const val DEFAULT_FRAME_DURATION_MS = ProtocolConstants.AUDIO_FRAME_DURATION_MS
        const val FRAME_BYTES = (SAMPLE_RATE * DEFAULT_FRAME_DURATION_MS / 1000) * CHANNELS_COUNT * 2 // 3840 bytes
        private const val TAG = "PcAudioFeature"

        fun computeFrameBytes(frameDurationMs: Int): Int =
            (SAMPLE_RATE * frameDurationMs / 1000) * CHANNELS_COUNT * 2

        fun computeMaxJitterMs(targetMs: Int, frameDurationMs: Int): Int =
            maxOf(250, targetMs + maxOf(100, frameDurationMs * 4))

        private fun createJitterBuffer(frameDurationMs: Int, targetMs: Int): PcAudioJitterBuffer =
            PcAudioJitterBuffer(
                frameBytes = computeFrameBytes(frameDurationMs),
                frameDurationMs = frameDurationMs,
                targetMs = targetMs,
                maxMs = computeMaxJitterMs(targetMs, frameDurationMs)
            )
    }
}
