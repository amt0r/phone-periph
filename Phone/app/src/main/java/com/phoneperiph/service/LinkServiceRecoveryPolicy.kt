package com.phoneperiph.service

enum class StartCommandAction {
    EXPLICIT_STOP,
    RECOVER_SYSTEM_RESTART,
    STOP_UNWANTED_RESTART,
    NORMAL_START
}

/**
 * Pure lifecycle decision helper for [LinkService] restarts after OS kills (such as OxygenOS o-kill(40)).
 */
object LinkServiceRecoveryPolicy {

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
}
