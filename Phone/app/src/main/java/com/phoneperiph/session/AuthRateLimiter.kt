package com.phoneperiph.session

import java.util.concurrent.ConcurrentHashMap

/**
 * Simple per-IP sliding-window rate limiter for failed authentication attempts.
 */
class AuthRateLimiter(
    private val maxFailures: Int = 3,
    private val windowMs: Long = 60_000L,
    private val blockDurationMs: Long = 15_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val failures = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val blockedUntil = ConcurrentHashMap<String, Long>()

    fun isBlocked(remoteKey: String): Boolean {
        val until = blockedUntil[remoteKey] ?: return false
        val now = nowMs()
        if (now >= until) {
            blockedUntil.remove(remoteKey, until)
            return false
        }
        return true
    }

    fun recordFailure(remoteKey: String): Boolean {
        val now = nowMs()
        val queue = failures.computeIfAbsent(remoteKey) { ArrayDeque() }
        synchronized(queue) {
            queue.addLast(now)
            val cutoff = now - windowMs
            while (queue.isNotEmpty() && queue.first() < cutoff) {
                queue.removeFirst()
            }
            if (queue.size >= maxFailures) {
                blockedUntil[remoteKey] = now + blockDurationMs
                queue.clear()
                return true
            }
        }
        return false
    }

    fun recordSuccess(remoteKey: String) {
        failures.remove(remoteKey)
        blockedUntil.remove(remoteKey)
    }
}
