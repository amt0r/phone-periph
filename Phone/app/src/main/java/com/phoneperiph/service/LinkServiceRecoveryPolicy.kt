package com.phoneperiph.service

import com.phoneperiph.protocol.ProtocolConstants

enum class StartCommandAction {
    EXPLICIT_STOP,
    RECOVER_SYSTEM_RESTART,
    STOP_UNWANTED_RESTART,
    NORMAL_START
}

/**
 * Pure lifecycle decision helper for [LinkService] restarts after OS kills (such as OxygenOS o-kill(40))
 * and automatic shutdown when the PC exits or remains unreachable.
 */
object LinkServiceRecoveryPolicy {

    const val DEFAULT_DISCONNECTED_AUTO_STOP_MS: Long = 180_000L

    fun classifyStartCommand(
        action: String?,
        hasIntent: Boolean,
        serviceDesired: Boolean
    ): StartCommandAction {
        if (action == LinkService.ACTION_STOP) {
            return StartCommandAction.EXPLICIT_STOP
        }
        if (!hasIntent) {
            return if (serviceDesired) {
                StartCommandAction.RECOVER_SYSTEM_RESTART
            } else {
                StartCommandAction.STOP_UNWANTED_RESTART
            }
        }
        return StartCommandAction.NORMAL_START
    }

    fun shouldRecoverFromOnCreateFallback(
        started: Boolean,
        destroyed: Boolean,
        serviceDesired: Boolean
    ): Boolean = !started && !destroyed && serviceDesired

    fun shouldAutoStopOnSessionClose(closedReason: String?): Boolean {
        if (closedReason.isNullOrBlank()) return false
        val normalized = closedReason.removePrefix("peer_bye:")
        return ProtocolConstants.isPcShutdownByeReason(normalized)
    }

    fun hasExceededDisconnectedTimeout(
        disconnectedSinceMs: Long?,
        nowMs: Long,
        timeoutMs: Long = DEFAULT_DISCONNECTED_AUTO_STOP_MS
    ): Boolean = disconnectedSinceMs != null && (nowMs - disconnectedSinceMs) >= timeoutMs
}
