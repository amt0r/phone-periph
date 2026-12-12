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
    private val jitterBuffer = PcAudioJitterBuffer(
        frameBytes = FRAME_BYTES,
        frameDurationMs = FRAME_DURATION_MS,
        targetMs = 60,
        maxMs = 250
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

                val isGap = (frame.flags and ProtocolConstants.FLAG_GAP_OR_SILENCE) != 0 &&
                    frame.payload.isEmpty()
                if (isGap) {
                    jitterBuffer.enqueue(null)
                } else if (frame.kind == FrameKinds.AUDIO_OPUS) {
                    val codec = opusCodec ?: return@collect
                    runCatching { codec.decodeToPcmBytes(frame.payload) }
                        .onSuccess { pcm ->
                            rxWireBytesThisSec.addAndGet(frame.payload.size.toLong())
                            lastCodecTag = OpusAudioCodec.CODEC_ID
                            jitterBuffer.enqueue(pcm)
                        }
                } else {
                    rxWireBytesThisSec.addAndGet(frame.payload.size.toLong())
                    lastCodecTag = Pcm16AudioCodec.CODEC_ID
                    jitterBuffer.enqueue(frame.payload)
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

        transition(FeatureState.Starting)
        jitterBuffer.reset()
        rxWireBytesThisSec.set(0L)
        lastCodecTag = Pcm16AudioCodec.CODEC_ID
        val codec = opusCodec ?: OpusAudioCodec.createForStereoAudio().also { opusCodec = it }
        codec.reset()

        val track = try {
            createLowLatencyAudioTrack()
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
            val outBuf = ByteArray(FRAME_BYTES)
            try {
                while (playbackRunning.get() && !Thread.currentThread().isInterrupted) {
                    jitterBuffer.dequeue(outBuf)
                    val written = track.write(outBuf, 0, FRAME_BYTES, AudioTrack.WRITE_BLOCKING)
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
                        "PcAudio jitter (%s/%s %.1fkbps): depth=%dms (%df) rx=%d played=%d underruns=%d drops=%d (ovf=%d drift=%d rep=%d) drift=%dppm",
                        lastCodecTag,
                        xport,
                        kbps,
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
            "PcAudio playback started (trigger=$trigger, perfMode=${track.performanceMode}, bufFrames=${track.bufferSizeInFrames})"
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

        jitterBuffer.reset()
        if (wasActive) {
            transition(FeatureState.Off)
            logBuffer.i(TAG, "PcAudio playback stopped (reason=$reason)")
        }
    }

    private fun createLowLatencyAudioTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = max(minBuf, FRAME_BYTES * 3)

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
        const val FRAME_DURATION_MS = ProtocolConstants.AUDIO_FRAME_DURATION_MS
        const val FRAME_BYTES = (SAMPLE_RATE * FRAME_DURATION_MS / 1000) * CHANNELS_COUNT * 2 // 3840 bytes
        private const val TAG = "PcAudioFeature"
    }
}
