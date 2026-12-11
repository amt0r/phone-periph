package com.phoneperiph.service

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import com.phoneperiph.data.LogBuffer
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Transparent trampoline activity used as the Android 14/15/16 fallback when a background
 * notification action cannot directly promote [LinkService] to `FOREGROUND_SERVICE_TYPE_MICROPHONE`.
 * Starting this activity from the notification PendingIntent grants a foreground window so
 * [LinkService] can enter `microphone` FGS type, then immediately finishes.
 */
@AndroidEntryPoint
class MicTrampolineActivity : ComponentActivity() {

    @Inject lateinit var logBuffer: LogBuffer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val reason = intent?.getStringExtra(LinkService.EXTRA_START_REASON) ?: "notification_trampoline"
        logBuffer.i(TAG, "MicTrampolineActivity launched (reason=$reason); starting LinkService mic")
        try {
            ContextCompat.startForegroundService(
                this,
                LinkService.createStartMicIntent(this, reason = reason)
            )
        } catch (t: Throwable) {
            logBuffer.e(TAG, "MicTrampolineActivity failed starting LinkService mic", t)
        }
        finish()
    }

    companion object {
        private const val TAG = "MicTrampolineActivity"
    }
}
