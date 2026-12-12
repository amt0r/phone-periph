package com.phoneperiph.service

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.feature.MicFeature
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Transparent trampoline activity used as the Android 14/15/16 fallback when a background
 * notification action cannot directly promote [LinkService] to a while-in-use FGS type.
 * Starting this activity from the notification PendingIntent grants a foreground window so
 * [LinkService] can retry starting the feature, then immediately finishes.
 */
@AndroidEntryPoint
class MicTrampolineActivity : ComponentActivity() {

    @Inject lateinit var logBuffer: LogBuffer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val reason = intent?.getStringExtra(LinkService.EXTRA_START_REASON) ?: "notification_trampoline"
        val featureId = intent?.getStringExtra(LinkService.EXTRA_USER_ACTION_FEATURE) ?: MicFeature.ID
        logBuffer.i(TAG, "MicTrampolineActivity launched (feature=$featureId reason=$reason); retrying via LinkService")
        try {
            ContextCompat.startForegroundService(
                this,
                LinkService.createRetryFeatureIntent(this, featureId = featureId, reason = reason)
            )
        } catch (t: Throwable) {
            logBuffer.e(TAG, "MicTrampolineActivity failed retrying feature=$featureId", t)
        }
        finish()
    }

    companion object {
        private const val TAG = "MicTrampolineActivity"
    }
}
