package com.phoneperiph.session

import kotlin.math.ceil

data class RttStats(
    val lastMs: Double? = null,
    val ewmaMs: Double? = null,
    val p50Ms: Double? = null,
    val p95Ms: Double? = null,
    val avgMs: Double? = null,
    val sampleCount60s: Int = 0
)

/**
 * Tracks round-trip time samples over a sliding 60-second window plus session-wide average.
 */
class RttTracker(
    private val windowMs: Long = 60_000L,
    private val ewmaAlpha: Double = 0.2,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class Sample(val timestampMs: Long, val rttMs: Double)

    private val lock = Any()
    private val window = ArrayDeque<Sample>()
    private var ewma: Double? = null
    private var totalSum = 0.0
    private var totalCount = 0L

    fun recordSample(rttMs: Double): RttStats {
        synchronized(lock) {
            val now = nowMs()
            val clamped = rttMs.coerceAtLeast(0.0)
            window.addLast(Sample(now, clamped))
            val cutoff = now - windowMs
            while (window.isNotEmpty() && window.first().timestampMs < cutoff) {
                window.removeFirst()
            }

            ewma = ewma?.let { prev -> ewmaAlpha * clamped + (1.0 - ewmaAlpha) * prev } ?: clamped
            totalSum += clamped
            totalCount += 1L

            val sorted = window.map { it.rttMs }.sorted()
            return RttStats(
                lastMs = clamped,
                ewmaMs = ewma,
                p50Ms = percentile(sorted, 0.50),
                p95Ms = percentile(sorted, 0.95),
                avgMs = if (totalCount > 0L) totalSum / totalCount else null,
                sampleCount60s = sorted.size
            )
        }
    }

    fun snapshot(): RttStats {
        synchronized(lock) {
            val now = nowMs()
            val cutoff = now - windowMs
            while (window.isNotEmpty() && window.first().timestampMs < cutoff) {
                window.removeFirst()
            }
            val sorted = window.map { it.rttMs }.sorted()
            return RttStats(
                lastMs = window.lastOrNull()?.rttMs,
                ewmaMs = ewma,
                p50Ms = percentile(sorted, 0.50),
                p95Ms = percentile(sorted, 0.95),
                avgMs = if (totalCount > 0L) totalSum / totalCount else null,
                sampleCount60s = sorted.size
            )
        }
    }

    private fun percentile(sorted: List<Double>, p: Double): Double? {
        if (sorted.isEmpty()) return null
        val index = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)
        return sorted[index]
    }
}
