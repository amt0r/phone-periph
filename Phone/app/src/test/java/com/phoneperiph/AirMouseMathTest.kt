package com.phoneperiph

import com.phoneperiph.feature.AirMouseIntegrator
import com.phoneperiph.feature.AxisMapping
import com.phoneperiph.feature.GyroAxis
import com.phoneperiph.feature.MousePacketCoalescer
import com.phoneperiph.protocol.MouseEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirMouseMathTest {

    @Test
    fun integrator_appliesSensitivityDeadzoneAndCarriesFractionalRemainder() {
        val integrator = AirMouseIntegrator(basePixelsPerRadian = 1000.0)
        val mapping = AxisMapping(xAxis = GyroAxis.Z, xInvert = false, yAxis = GyroAxis.X, yInvert = false)

        // First sample establishes timestamp baseline -> 0 delta
        val s0 = integrator.processSample(
            gx = 0f,
            gy = 0f,
            gz = 0.1f,
            timestampNs = 1_000_000_000L,
            moving = true,
            sensitivity = 1.0,
            deadzone = 0.0,
            mapping = mapping
        )
        assertEquals(0, s0.dx)
        assertEquals(0, s0.dy)

        // 5 ms at 0.09 rad/s with sens=1.0 -> 0.45 px -> 0 emitted, 0.45 carried
        val s1 = integrator.processSample(
            gx = 0f,
            gy = 0f,
            gz = 0.09f,
            timestampNs = 1_005_000_000L,
            moving = true,
            sensitivity = 1.0,
            deadzone = 0.0,
            mapping = mapping
        )
        assertEquals(0, s1.dx)

        // Another 5 ms at 0.09 rad/s -> 0.45 + 0.45 = 0.90 px -> still 0
        val s2 = integrator.processSample(
            gx = 0f,
            gy = 0f,
            gz = 0.09f,
            timestampNs = 1_010_000_000L,
            moving = true,
            sensitivity = 1.0,
            deadzone = 0.0,
            mapping = mapping
        )
        assertEquals(0, s2.dx)

        // Another 5 ms at 0.09 rad/s -> 0.90 + 0.45 = 1.35 px -> dx=1, remainder 0.35 carried
        val s3 = integrator.processSample(
            gx = 0f,
            gy = 0f,
            gz = 0.09f,
            timestampNs = 1_015_000_000L,
            moving = true,
            sensitivity = 1.0,
            deadzone = 0.0,
            mapping = mapping
        )
        assertEquals(1, s3.dx)

        // Within deadzone (0.2 <= 0.5) -> 0 movement
        val sDead = integrator.processSample(
            gx = 0.2f,
            gy = 0f,
            gz = 0f,
            timestampNs = 1_025_000_000L,
            moving = true,
            sensitivity = 2.0,
            deadzone = 0.5,
            mapping = mapping
        )
        assertEquals(0, sDead.dx)
        assertEquals(0, sDead.dy)

        // Not moving -> zeroes output and discards remainder
        val sPaused = integrator.processSample(
            gx = 2.0f,
            gy = 0f,
            gz = 2.0f,
            timestampNs = 1_035_000_000L,
            moving = false,
            sensitivity = 2.0,
            deadzone = 0.0,
            mapping = mapping
        )
        assertEquals(0, sPaused.dx)
        assertEquals(0, sPaused.dy)
    }

    @Test
    fun integrator_axisMappingAndInversionWorkCorrectly() {
        val integrator = AirMouseIntegrator(basePixelsPerRadian = 1000.0)
        val mapping = AxisMapping(xAxis = GyroAxis.Y, xInvert = true, yAxis = GyroAxis.Z, yInvert = false)

        integrator.processSample(0f, 0f, 0f, 1_000_000_000L, true, 1.0, 0.0, mapping)
        val step = integrator.processSample(
            gx = 5.0f,
            gy = 1.0f,
            gz = -0.5f,
            timestampNs = 1_010_000_000L, // 10 ms
            moving = true,
            sensitivity = 1.0,
            deadzone = 0.0,
            mapping = mapping
        )
        // x = -gy * 0.01 * 1000 = -10, y = +gz * 0.01 * 1000 = -5
        assertEquals(-10, step.dx)
        assertEquals(-5, step.dy)
    }

    @Test
    fun coalescer_enforces8msLimitAndPreservesQuickButtonTransitions() {
        val coalescer = MousePacketCoalescer(minIntervalNs = 8_000_000L)

        coalescer.addMotion(5, -3)
        coalescer.addMotion(7, 1)
        coalescer.addWheel(120)
        val p1 = coalescer.pollReady(10_000_000L)
        assertNotNull(p1)
        assertEquals(12.toShort(), p1!!.dx)
        assertEquals((-2).toShort(), p1.dy)
        assertEquals(120.toShort(), p1.wheel)
        assertEquals(0, p1.buttonsMask)

        // Rapid motion + button down + button up within 3 ms (< 8 ms)
        coalescer.addMotion(3, 4)
        coalescer.setButtonsMask(MouseEvent.BUTTON_LEFT)
        coalescer.addMotion(2, 1)
        coalescer.setButtonsMask(0)

        assertNull(coalescer.pollReady(13_000_000L))
        assertTrue(coalescer.nextWaitMs(13_000_000L) in 1L..5L)

        // At 8 ms: first button transition (down) + coalesced motion arrives
        val p2 = coalescer.pollReady(18_000_000L)
        assertNotNull(p2)
        assertEquals(5.toShort(), p2!!.dx)
        assertEquals(5.toShort(), p2.dy)
        assertEquals(MouseEvent.BUTTON_LEFT, p2.buttonsMask)

        // Next 8 ms: button release arrives without being dropped
        val p3 = coalescer.pollReady(26_000_000L)
        assertNotNull(p3)
        assertEquals(0.toShort(), p3!!.dx)
        assertEquals(0.toShort(), p3.dy)
        assertEquals(0, p3.buttonsMask)
    }

    @Test
    fun coalescer_setMinIntervalMsUpdatesRateAndClampsBounds() {
        val coalescer = MousePacketCoalescer()
        coalescer.setMinIntervalMs(4)

        coalescer.addMotion(1, 2)
        assertNotNull(coalescer.pollReady(10_000_000L))

        coalescer.addMotion(3, 4)
        // 3 ms later (< 4 ms) -> not ready yet
        assertNull(coalescer.pollReady(13_000_000L))
        // 4 ms later -> ready!
        assertNotNull(coalescer.pollReady(14_000_000L))

        coalescer.setMinIntervalMs(16)
        coalescer.addMotion(5, 6)
        // 10 ms later (< 16 ms) -> not ready yet
        assertNull(coalescer.pollReady(24_000_000L))
        // 16 ms later -> ready!
        assertNotNull(coalescer.pollReady(30_000_000L))
    }
}
