package com.phoneperiph.feature

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import com.phoneperiph.audio.PcAudioJitterBuffer
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.AudioParams
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.ControlJson
import com.phoneperiph.protocol.ControlMessage
import com.phoneperiph.protocol.Frame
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
import java.util.concurrent.atomic.AtomicBoolean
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
    private var controlJob: Job? = null
    private var audioRxJob: Job? = null
    private var statsJob: Job? = null
    private var playbackThread: Thread? = null
    private val playbackRunning = AtomicBoolean(false)
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var suppressIncomingUntilMs: Long = 0L

    override suspend fun start(session: Session) {
        mutex.withLock {
            controlJob?.cancel()
            audioRxJob?.cancel()
            activeSession = session
            controlJob = scope.launch { listenControlLoop(session) }
            audioRxJob = scope.launch { listenAudioLoop(session) }
            logBuffer.i(TAG, "PcAudioFeature attached to session=${session.sessionId}")
        }
    }

    override suspend fun stop() {
        stopPlaybackInternal(reason = "session_stopped", notifyPeer = false)
        mutex.withLock {
            controlJob?.cancel()
            audioRxJob?.cancel()
            controlJob = null
            audioRxJob = null
            activeSession = null
        }
    }

    suspend fun startLocal(trigger: String = "local_button") {
        val session = mutex.withLock { activeSession }
        if (session == null) {
            logBuffer.w(TAG, "Cannot start PC audio ($trigger): no active session")
            return
        }
        suppressIncomingUntilMs = 0L
        val params = AudioParams(SAMPLE_RATE, CHANNELS_COUNT, AudioParams.CODEC_PCM16)
        sendControl(session, ControlMessage.StartFeature(ID, params.toJsonObject()))
        startPlaybackInternal(trigger)
    }

    suspend fun stopLocal(trigger: String = "local_button") {
        suppressIncomingUntilMs = System.currentTimeMillis() + 500L
        val session = mutex.withLock { activeSession }
        stopPlaybackInternal(reason = trigger, notifyPeer = false)
        if (session != null) {
            sendControl(session, ControlMessage.StopFeature(ID))
        }
    }

    private suspend fun listenControlLoop(session: Session) {
        try {
            session.incomingFrames(Channels.CONTROL).collect { frame ->
                if (frame.kind != 0) return@collect
                val msg = runCatching { ControlJson.decode(frame.payload) }.getOrNull() ?: return@collect
                when (msg) {
                    is ControlMessage.StartFeature -> {
                        if (msg.feature == ID) {
                            suppressIncomingUntilMs = 0L
                            startPlaybackInternal(trigger = "remote_StartFeature")
                        }
                    }
                    is ControlMessage.StopFeature -> {
                        if (msg.feature == ID) {
                            suppressIncomingUntilMs = System.currentTimeMillis() + 500L
                            stopPlaybackInternal(reason = "remote_StopFeature", notifyPeer = true)
                        }
                    }
                    else -> Unit
                }
            }
        } catch (_: CancellationException) {
            // normal
        } catch (t: Throwable) {
            logBuffer.e(TAG, "PcAudioFeature control loop error", t)
        }
    }

    private suspend fun listenAudioLoop(session: Session) {
        var lastFrameNs = 0L
        try {
            session.incomingFrames(Channels.PC_AUDIO).collect { frame ->
                if (frame.kind != 0) return@collect
                if (System.currentTimeMillis() < suppressIncomingUntilMs) return@collect

                val nowNs = System.nanoTime()
                if (lastFrameNs > 0L && playbackRunning.get()) {
                    val gapMs = (nowNs - lastFrameNs) / 1_000_000L
                    if (gapMs > 80L) {
                        logBuffer.i(TAG, "PcAudio rx gap detected: ${gapMs}ms")
                    }
                }
                lastFrameNs = nowNs

                if (!playbackRunning.get()) {
                    startPlaybackInternal(trigger = "incoming_frame")
                }

                val isGap = (frame.flags and ProtocolConstants.FLAG_GAP_OR_SILENCE) != 0 &&
                    frame.payload.isEmpty()
                if (isGap) {
                    jitterBuffer.enqueue(null)
                } else {
                    jitterBuffer.enqueue(frame.payload)
                }
            }
        } catch (_: CancellationException) {
            // normal
        } catch (t: Throwable) {
            logBuffer.e(TAG, "PcAudioFeature audio receive loop error", t)
        }
    }

    private suspend fun startPlaybackInternal(trigger: String) {
        mutex.withLock {
            if (playbackRunning.get()) {
                return
            }

            transition(FeatureState.Starting)
            jitterBuffer.reset()

            val track = try {
                createLowLatencyAudioTrack()
            } catch (t: Throwable) {
                logBuffer.e(TAG, "Failed to create AudioTrack ($trigger)", t)
                transition(FeatureState.Error(t.message ?: "AudioTrack init failed"))
                sendFeatureState("error", t.message)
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
                    logBuffer.i(
                        TAG,
                        "PcAudio jitter: depth=${s.depthMs}ms (${s.depthFrames}f) " +
                            "rx=${s.framesReceived} played=${s.framesPlayed} " +
                            "underruns=${s.underruns} drops=${s.droppedFrames} " +
                            "(ovf=${s.overruns} drift=${s.driftDrops} rep=${s.driftRepeats}) " +
                            "drift=${s.driftPpm}ppm"
                    )
                }
            }

            transition(FeatureState.Active)
            sendFeatureState("running", "48kHz stereo low-latency")
            logBuffer.i(
                TAG,
                "PcAudio playback started (trigger=$trigger, perfMode=${track.performanceMode}, bufFrames=${track.bufferSizeInFrames})"
            )
        }
    }

    private suspend fun stopPlaybackInternal(reason: String, notifyPeer: Boolean) {
        var threadToJoin: Thread? = null
        var trackToRelease: AudioTrack? = null
        mutex.withLock {
            if (!playbackRunning.getAndSet(false) && audioTrack == null) {
                return
            }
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
        transition(FeatureState.Off)
        if (notifyPeer) {
            sendFeatureState("stopped", reason)
        }
        logBuffer.i(TAG, "PcAudio playback stopped (reason=$reason)")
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

    private fun sendFeatureState(state: String, detail: String?) {
        val session = activeSession ?: return
        scope.launch {
            sendControl(session, ControlMessage.FeatureState(ID, state, detail))
        }
    }

    private suspend fun sendControl(session: Session, msg: ControlMessage) {
        val payload = ControlJson.encode(msg)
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
        const val ID = "pcAudio"
        const val SAMPLE_RATE = 48_000
        const val CHANNELS_COUNT = 2
        const val FRAME_DURATION_MS = ProtocolConstants.AUDIO_FRAME_DURATION_MS
        const val FRAME_BYTES = (SAMPLE_RATE * FRAME_DURATION_MS / 1000) * CHANNELS_COUNT * 2 // 3840 bytes
        private const val TAG = "PcAudioFeature"
    }
}
