package com.phoneperiph

import com.phoneperiph.audio.PcAudioJitterBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PcAudioJitterBufferTest {

    @Test
    fun primesTo60ms_andWritesSilenceOnUnderrun() {
        val jb = PcAudioJitterBuffer(frameBytes = 16, frameDurationMs = 20, targetMs = 60, maxMs = 250)
        val out = ByteArray(16)

        // Enqueue 2 frames (40 ms < 60 ms target): still priming -> silence.
        jb.enqueue(ByteArray(16) { 1 })
        jb.enqueue(ByteArray(16) { 2 })
        assertFalse(jb.dequeue(out))
        assertTrue(out.all { it == 0.toByte() })

        // Enqueue 3rd frame (60 ms): primed -> plays 1st frame.
        jb.enqueue(ByteArray(16) { 3 })
        assertTrue(jb.dequeue(out))
        assertEquals(1.toByte(), out[0])
        assertTrue(jb.dequeue(out))
        assertEquals(2.toByte(), out[0])
        assertTrue(jb.dequeue(out))
        assertEquals(3.toByte(), out[0])

        // Next dequeue is empty -> underrun silence.
        assertFalse(jb.dequeue(out))
        assertTrue(out.all { it == 0.toByte() })
        assertEquals(1L, jb.getStats().underruns)
    }

    @Test
    fun overflowAboveMaxDropsOldest() {
        val jb = PcAudioJitterBuffer(frameBytes = 16, frameDurationMs = 20, targetMs = 60, maxMs = 250)
        // maxFrames = 250 / 20 = 12. Enqueue 14 frames -> 2 dropped.
        for (i in 1..14) {
            jb.enqueue(ByteArray(16) { i.toByte() })
        }

        val stats = jb.getStats()
        assertEquals(12, stats.depthFrames)
        assertEquals(2L, stats.overruns)
        assertEquals(2L, stats.droppedFrames)

        val out = ByteArray(16)
        assertTrue(jb.dequeue(out))
        assertEquals(3.toByte(), out[0]) // frames 1 and 2 were dropped
    }

    @Test
    fun driftControlDropsOneFrameAfter2sAboveTargetPlus40ms() {
        val jb = PcAudioJitterBuffer(frameBytes = 16, frameDurationMs = 20, targetMs = 60, maxMs = 250)
        val out = ByteArray(16)

        // Prime to 6 frames (120 ms > 60 + 40 = 100 ms).
        for (i in 1..6) {
            jb.enqueue(ByteArray(16) { i.toByte() })
        }

        // Run 100 ticks (100 * 20 ms = 2000 ms) keeping depth at 6 frames (120 ms).
        for (tick in 1..100) {
            assertTrue(jb.dequeue(out))
            jb.enqueue(ByteArray(16) { (tick + 6).toByte() })
        }

        val stats = jb.getStats()
        assertEquals(1L, stats.driftDrops)
        assertEquals(0L, stats.driftRepeats)
        // Depth dropped by 1 (from 6 down to 5 after enqueue, or 5 frames).
        assertEquals(5, stats.depthFrames)
    }

    @Test
    fun driftControlRepeatsOneFrameAfter2sBelowTargetMinus30ms() {
        val jb = PcAudioJitterBuffer(frameBytes = 16, frameDurationMs = 20, targetMs = 60, maxMs = 250)
        val out = ByteArray(16)

        // Prime with 3 frames, then drain 2 so depth sits at 1 frame (20 ms < 60 - 30 = 30 ms).
        jb.enqueue(ByteArray(16) { 10 })
        jb.enqueue(ByteArray(16) { 11 })
        jb.enqueue(ByteArray(16) { 12 })
        assertTrue(jb.dequeue(out)) // depth -> 2
        assertTrue(jb.dequeue(out)) // depth -> 1 (20 ms)

        // Run 100 ticks (2000 ms) keeping depth at 1 frame before dequeue.
        for (tick in 1..100) {
            assertTrue(jb.dequeue(out))
            jb.enqueue(ByteArray(16) { 20 })
        }

        val stats = jb.getStats()
        assertEquals(1L, stats.driftRepeats)
        assertEquals(0L, stats.driftDrops)
        // Repeating a frame avoided consuming from queue on tick 100, so depth grew from 1 to 2.
        assertEquals(2, stats.depthFrames)
    }

    @Test
    fun reconfigure_trimsExcessFramesWhenMaxLoweredAndUpdatesTarget() {
        val jb = PcAudioJitterBuffer(frameBytes = 16, frameDurationMs = 20, targetMs = 60, maxMs = 250)
        for (i in 1..10) {
            jb.enqueue(ByteArray(16) { i.toByte() })
        }
        assertEquals(10, jb.getStats().depthFrames)

        jb.reconfigure(targetMs = 20, maxMs = 100)
        assertEquals(1, jb.targetFrames)
        assertEquals(5, jb.maxFrames)
        val stats = jb.getStats()
        assertEquals(5, stats.depthFrames)
        assertEquals(5L, stats.overruns)

        val out = ByteArray(16)
        assertTrue(jb.dequeue(out))
        assertEquals(6.toByte(), out[0]) // frames 1..5 were trimmed

        jb.reconfigure(targetMs = 120, maxMs = 280)
        assertEquals(6, jb.targetFrames)
        assertEquals(14, jb.maxFrames)
    }
}
