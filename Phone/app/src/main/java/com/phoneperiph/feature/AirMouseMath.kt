package com.phoneperiph.feature

import com.phoneperiph.protocol.MouseEvent
import kotlin.math.hypot

enum class GyroAxis {
    X,
    Y,
    Z
}

/**
 * Maps phone gyroscope axes (rad/s in device sensor coordinates) onto PC pointer axes.
 * Default (-Z -> +X, -X -> +Y) matches holding the phone upright in portrait like a laser pointer.
 */
data class AxisMapping(
    val xAxis: GyroAxis = GyroAxis.Z,
    val xInvert: Boolean = true,
    val yAxis: GyroAxis = GyroAxis.X,
    val yInvert: Boolean = true,
    val invertScroll: Boolean = false
) {
    fun sampleAxis(axis: GyroAxis, gx: Float, gy: Float, gz: Float): Double = when (axis) {
        GyroAxis.X -> gx.toDouble()
        GyroAxis.Y -> gy.toDouble()
        GyroAxis.Z -> gz.toDouble()
    }

    fun mapRates(gx: Float, gy: Float, gz: Float): Pair<Double, Double> {
        val mx = sampleAxis(xAxis, gx, gy, gz) * (if (xInvert) -1.0 else 1.0)
        val my = sampleAxis(yAxis, gx, gy, gz) * (if (yInvert) -1.0 else 1.0)
        return mx to my
    }

    fun formatCompact(): String {
        val sx = (if (xInvert) "-" else "+") + xAxis.name
        val sy = (if (yInvert) "-" else "+") + yAxis.name
        val sc = if (invertScroll) "inv" else "std"
        return "X=$sx Y=$sy Scroll=$sc"
    }

    companion object {
        val YAW_PORTRAIT = AxisMapping(
            xAxis = GyroAxis.Z,
            xInvert = true,
            yAxis = GyroAxis.X,
            yInvert = true
        )

        val ROLL_TILT = AxisMapping(
            xAxis = GyroAxis.Y,
            xInvert = false,
            yAxis = GyroAxis.X,
            yInvert = true
        )
    }
}

/**
 * Integrates gyroscope angular rate into relative integer pixel deltas while carrying fractional
 * sub-pixel remainders across samples and applying a radial deadzone.
 */
class AirMouseIntegrator(
    private val basePixelsPerRadian: Double = BASE_PIXELS_PER_RADIAN
) {
    data class StepResult(
        val dx: Int,
        val dy: Int,
        val mappedRateX: Double,
        val mappedRateY: Double
    )

    private var remX: Double = 0.0
    private var remY: Double = 0.0
    private var lastTimestampNs: Long = 0L

    fun processSample(
        gx: Float,
        gy: Float,
        gz: Float,
        timestampNs: Long,
        moving: Boolean,
        sensitivity: Double,
        deadzone: Double,
        mapping: AxisMapping
    ): StepResult {
        val (mappedRateX, mappedRateY) = mapping.mapRates(gx, gy, gz)

        if (lastTimestampNs == 0L || timestampNs <= lastTimestampNs) {
            lastTimestampNs = timestampNs
            if (!moving) {
                remX = 0.0
                remY = 0.0
            }
            return StepResult(0, 0, mappedRateX, mappedRateY)
        }

        val dt = ((timestampNs - lastTimestampNs) / 1_000_000_000.0).coerceIn(0.0, 0.1)
        lastTimestampNs = timestampNs

        if (!moving) {
            remX = 0.0
            remY = 0.0
            return StepResult(0, 0, mappedRateX, mappedRateY)
        }

        val mag = hypot(mappedRateX, mappedRateY)
        val effX: Double
        val effY: Double
        if (deadzone > 0.0) {
            if (mag <= deadzone || mag == 0.0) {
                effX = 0.0
                effY = 0.0
            } else {
                val scale = (mag - deadzone) / mag
                effX = mappedRateX * scale
                effY = mappedRateY * scale
            }
        } else {
            effX = mappedRateX
            effY = mappedRateY
        }

        val scalePx = dt * sensitivity.coerceAtLeast(0.0) * basePixelsPerRadian
        remX += effX * scalePx
        remY += effY * scalePx

        val dx = remX.toInt()
        val dy = remY.toInt()
        remX -= dx
        remY -= dy

        return StepResult(dx, dy, mappedRateX, mappedRateY)
    }

    fun reset() {
        remX = 0.0
        remY = 0.0
        lastTimestampNs = 0L
    }

    companion object {
        const val BASE_PIXELS_PER_RADIAN = 1000.0
    }
}

/**
 * Coalesces high-frequency mouse motion/scroll/button changes to at most one packet per 8 ms
 * on channel 4 while preserving rapid button down/up transitions in order.
 */
class MousePacketCoalescer(
    minIntervalNs: Long = DEFAULT_MIN_INTERVAL_NS
) {
    @Volatile
    private var minIntervalNs: Long = minIntervalNs
    private var pendingDx: Int = 0
    private var pendingDy: Int = 0
    private var pendingWheel: Int = 0
    private var currentButtonsMask: Int = 0
    private var lastSentButtonsMask: Int = 0
    private val pendingButtonMasks = ArrayDeque<Int>()
    private var lastSentNs: Long = 0L

    @Synchronized
    fun setMinIntervalMs(intervalMs: Int) {
        val clamped = intervalMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        minIntervalNs = clamped * 1_000_000L
    }

    @Synchronized
    fun addMotion(dx: Int, dy: Int) {
        pendingDx += dx
        pendingDy += dy
    }

    @Synchronized
    fun addWheel(wheel: Int) {
        pendingWheel += wheel
    }

    @Synchronized
    fun setButtonsMask(mask: Int) {
        val masked = mask and BUTTON_MASK_VALID
        val lastQueued = pendingButtonMasks.lastOrNull() ?: lastSentButtonsMask
        currentButtonsMask = masked
        if (masked != lastQueued) {
            if (pendingButtonMasks.size >= MAX_QUEUED_BUTTON_EVENTS) {
                pendingButtonMasks.removeFirst()
            }
            pendingButtonMasks.addLast(masked)
        }
    }

    @Synchronized
    fun hasPending(): Boolean =
        pendingDx != 0 || pendingDy != 0 || pendingWheel != 0 || pendingButtonMasks.isNotEmpty()

    @Synchronized
    fun nextWaitMs(nowNs: Long): Long {
        if (!hasPending()) return -1L
        if (lastSentNs == 0L) return 0L
        val elapsed = nowNs - lastSentNs
        val remNs = minIntervalNs - elapsed
        return if (remNs <= 0L) 0L else (remNs + 999_999L) / 1_000_000L
    }

    @Synchronized
    fun pollReady(nowNs: Long): MouseEvent? {
        if (!hasPending()) return null
        if (lastSentNs != 0L && (nowNs - lastSentNs) < minIntervalNs) return null

        val mask = if (pendingButtonMasks.isNotEmpty()) {
            pendingButtonMasks.removeFirst().also { lastSentButtonsMask = it }
        } else {
            lastSentButtonsMask
        }

        val dx = pendingDx.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        val dy = pendingDy.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        val wheel = pendingWheel.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

        pendingDx = 0
        pendingDy = 0
        pendingWheel = 0
        lastSentNs = nowNs

        return MouseEvent(dx = dx, dy = dy, wheel = wheel, buttonsMask = mask)
    }

    @Synchronized
    fun reset() {
        pendingDx = 0
        pendingDy = 0
        pendingWheel = 0
        currentButtonsMask = 0
        lastSentButtonsMask = 0
        pendingButtonMasks.clear()
        lastSentNs = 0L
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_NS = 8_000_000L
        const val MIN_INTERVAL_MS = 4
        const val MAX_INTERVAL_MS = 32
        private const val BUTTON_MASK_VALID =
            MouseEvent.BUTTON_LEFT or MouseEvent.BUTTON_RIGHT or MouseEvent.BUTTON_MIDDLE
        private const val MAX_QUEUED_BUTTON_EVENTS = 16
    }
}
