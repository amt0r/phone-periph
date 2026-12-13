package com.phoneperiph.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.phoneperiph.data.LogBuffer
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Starts [LinkService] on [Intent.ACTION_BOOT_COMPLETED] and logs the exact OS behavior
 * on Android 16 (API 36) / OxygenOS for spike S7.
 */
@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {

    @Inject lateinit var logBuffer: LogBuffer
    @Inject lateinit var companionPresenceManager: CompanionPresenceManager

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED) return

        companionPresenceManager.refreshAndEnsureObserving()

        if (!LinkService.isAutoStartOnBootEnabled(context)) {
            logBuffer.i(TAG, "BOOT_COMPLETED ignored (start-on-boot option is disabled)")
            PhonePeriphTileService.requestUpdate(context)
            return
        }

        logBuffer.i(
            TAG,
            "BOOT_COMPLETED received on SDK=${Build.VERSION.SDK_INT} (${Build.MODEL}); attempting startForegroundService(connectedDevice)"
        )

        try {
            ContextCompat.startForegroundService(
                context,
                LinkService.createStartIntent(context, reason = "boot_completed")
            )
            logBuffer.i(TAG, "BOOT_COMPLETED -> startForegroundService(LinkService) call succeeded")
        } catch (t: Throwable) {
            logBuffer.e(TAG, "BOOT_COMPLETED -> startForegroundService(LinkService) blocked/failed", t)
        } finally {
            PhonePeriphTileService.requestUpdate(context)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
