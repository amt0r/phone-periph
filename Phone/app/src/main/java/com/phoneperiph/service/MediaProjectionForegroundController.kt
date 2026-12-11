package com.phoneperiph.service

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bridge allowing [com.phoneperiph.feature.PhoneAudioFeature] to request foreground-service type
 * promotion (`mediaProjection`) and demotion on the active [LinkService] without holding a direct
 * Service reference.
 */
@Singleton
class MediaProjectionForegroundController @Inject constructor() {

    interface Host {
        fun promoteToMediaProjection(reason: String): Result<Unit>
        fun demoteFromMediaProjection(reason: String)
    }

    @Volatile
    private var host: Host? = null

    fun attach(host: Host) {
        this.host = host
    }

    fun detach(host: Host) {
        if (this.host === host) {
            this.host = null
        }
    }

    fun promoteToMediaProjection(reason: String): Result<Unit> {
        val current = host
            ?: return Result.failure(IllegalStateException("LinkService is not running"))
        return current.promoteToMediaProjection(reason)
    }

    fun demoteFromMediaProjection(reason: String) {
        host?.demoteFromMediaProjection(reason)
    }
}
