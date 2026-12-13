package com.phoneperiph.audio

import kotlin.math.min
import kotlin.math.roundToLong

data class PcAudioJitterStats(
    val depthFrames: Int,
    val depthMs: Int,
    val framesReceived: Long,
    val framesPlayed: Long,
    val underruns: Long,
    val overruns: Long,
    val droppedFrames: Long,
    val driftDrops: Long,
    val driftRepeats: Long,
    val driftPpm: Long
)

/**
 * Jitter buffer for PC -> Phone audio (48 kHz stereo PCM16, 20 ms frames = 3840 bytes).
 *
 * - Target depth: 60 ms (3 frames), Max depth: 250 ms (12 frames = 240 ms).
 * - Underrun => writes silence and re-primes to target depth.
 * - Overflow => drops oldest frame.
 * - Drift control:
 *   - If depth stays above target + 40 ms (> 100 ms) for 2 s, drops one frame.
 *   - If depth stays below target - 30 ms (< 30 ms) for 2 s, repeats one frame.
 */
class PcAudioJitterBuffer(
    val frameBytes: Int = 3840,
    val frameDurationMs: Int = 20,
    targetMs: Int = 60,
    maxMs: Int = 250,
    private val driftHoldMs: Int = 2000
) {
    var targetFrames: Int = computeTargetFrames(targetMs, frameDurationMs)
        private set
    var maxFrames: Int = computeMaxFrames(maxMs, frameDurationMs, targetFrames)
        private set
    private var highThresholdMs: Int = targetMs + 40
    private var lowThresholdMs: Int = maxOf(0, targetMs - 30)

    private val lock = Any()
    private val queue = ArrayDeque<ByteArray>()
    private val lastPlayedFrame = ByteArray(frameBytes)
    private var priming: Boolean = targetFrames > 0

    private var framesReceived: Long = 0
    private var framesPlayed: Long = 0
    private var underruns: Long = 0
    private var overruns: Long = 0
    private var droppedFrames: Long = 0
    private var driftDrops: Long = 0
    private var driftRepeats: Long = 0

    private var aboveMs: Int = 0
    private var belowMs: Int = 0
    private var anchorReceived: Long = 0
    private var playbackTicks: Long = 0

    init {
        require(frameBytes > 0) { "frameBytes must be > 0" }
        require(frameDurationMs > 0) { "frameDurationMs must be > 0" }
        require(targetMs >= 0) { "targetMs must be >= 0" }
        require(maxMs >= frameDurationMs) { "maxMs must be >= frameDurationMs" }
    }

    fun reconfigure(targetMs: Int, maxMs: Int) {
        require(targetMs >= 0) { "targetMs must be >= 0" }
        require(maxMs >= frameDurationMs) { "maxMs must be >= frameDurationMs" }
        val nextTargetFrames = computeTargetFrames(targetMs, frameDurationMs)
        val nextMaxFrames = computeMaxFrames(maxMs, frameDurationMs, nextTargetFrames)
        synchronized(lock) {
            targetFrames = nextTargetFrames
            maxFrames = nextMaxFrames
            highThresholdMs = targetMs + 40
            lowThresholdMs = maxOf(0, targetMs - 30)
            aboveMs = 0
            belowMs = 0
            while (queue.size > maxFrames) {
                queue.removeFirst()
                overruns++
                droppedFrames++
            }
            if (targetFrames == 0) {
                priming = false
            }
        }
    }

    companion object {
        private fun computeTargetFrames(targetMs: Int, frameDurationMs: Int): Int =
            if (targetMs <= 0) 0 else maxOf(1, targetMs / frameDurationMs)

        private fun computeMaxFrames(maxMs: Int, frameDurationMs: Int, targetFrames: Int): Int =
            maxOf(maxOf(1, targetFrames), maxMs / frameDurationMs)
    }

    /**
     * Enqueues a 20 ms PCM16 frame (or null/empty for a gap-marker silence frame).
     */
    fun enqueue(frame: ByteArray?) {
        val copy = ByteArray(frameBytes)
        if (frame != null && frame.isNotEmpty()) {
            val toCopy = min(frame.size, frameBytes)
            System.arraycopy(frame, 0, copy, 0, toCopy)
        }

        synchronized(lock) {
            while (queue.size >= maxFrames) {
                queue.removeFirst()
                overruns++
                droppedFrames++
            }
            queue.addLast(copy)
            framesReceived++
        }
    }

    /**
     * Dequeues the next 20 ms frame into [destination], applying priming, underrun silence,
     * and 2 s sustained drift control. Returns true if real/repeated audio was written, false if silence.
     */
    fun dequeue(destination: ByteArray): Boolean {
        require(destination.size >= frameBytes) { "destination must be at least $frameBytes bytes" }

        synchronized(lock) {
            if (priming) {
                if (queue.size < targetFrames) {
                    destination.fill(0, 0, frameBytes)
                    return false
                }
                priming = false
                aboveMs = 0
                belowMs = 0
                anchorReceived = framesReceived
                playbackTicks = 0
            }

            if (queue.isEmpty()) {
                underruns++
                priming = targetFrames > 0
                aboveMs = 0
                belowMs = 0
                destination.fill(0, 0, frameBytes)
                return false
            }

            playbackTicks++
            val depthMs = queue.size * frameDurationMs

            if (depthMs > highThresholdMs) {
                aboveMs += frameDurationMs
                belowMs = 0
                if (aboveMs >= driftHoldMs && queue.size > 1) {
                    queue.removeFirst()
                    driftDrops++
                    droppedFrames++
                    aboveMs = 0
                }
            } else if (depthMs < lowThresholdMs) {
                belowMs += frameDurationMs
                aboveMs = 0
                if (belowMs >= driftHoldMs) {
                    System.arraycopy(lastPlayedFrame, 0, destination, 0, frameBytes)
                    framesPlayed++
                    driftRepeats++
                    belowMs = 0
                    return true
                }
            } else {
                aboveMs = 0
                belowMs = 0
            }

            val frame = queue.removeFirst()
            System.arraycopy(frame, 0, destination, 0, frameBytes)
            System.arraycopy(frame, 0, lastPlayedFrame, 0, frameBytes)
            framesPlayed++
            return true
        }
    }

    fun reset() {
        synchronized(lock) {
            queue.clear()
            lastPlayedFrame.fill(0)
            priming = targetFrames > 0
            aboveMs = 0
            belowMs = 0
            anchorReceived = framesReceived
            playbackTicks = 0
        }
    }

    fun getStats(): PcAudioJitterStats {
        synchronized(lock) {
            val depth = queue.size
            val ppm = if (playbackTicks >= 50) {
                val arrivedSinceAnchor = (framesReceived - anchorReceived).toDouble()
                (((arrivedSinceAnchor - playbackTicks.toDouble()) / playbackTicks.toDouble()) * 1_000_000.0).roundToLong()
            } else {
                0L
            }
            return PcAudioJitterStats(
                depthFrames = depth,
                depthMs = depth * frameDurationMs,
                framesReceived = framesReceived,
                framesPlayed = framesPlayed,
                underruns = underruns,
                overruns = overruns,
                droppedFrames = droppedFrames,
                driftDrops = driftDrops,
                driftRepeats = driftRepeats,
                driftPpm = ppm
            )
        }
    }
}
