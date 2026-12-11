package com.phoneperiph.service

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bridge allowing [com.phoneperiph.feature.MicFeature] to request foreground-service type promotion
 * (`connectedDevice | microphone`) and demotion on the active [LinkService] without holding a direct
 * Service reference.
 */
@Singleton
class MicForegroundController @Inject constructor() {

    interface Host {
        fun promoteToMicrophone(reason: String): Result<Unit>
        fun demoteFromMicrophone(reason: String)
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

    fun promoteToMicrophone(reason: String): Result<Unit> {
        val current = host
            ?: return Result.failure(IllegalStateException("LinkService is not running"))
        return current.promoteToMicrophone(reason)
    }

    fun demoteFromMicrophone(reason: String) {
        host?.demoteFromMicrophone(reason)
    }
}
