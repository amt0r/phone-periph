package com.phoneperiph.service

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.feature.FeatureOrchestrator
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Transparent, zero-animation foreground trampoline activity used on Android 14–16 to:
 * 1. Satisfy "while-in-use" foreground eligibility for `FOREGROUND_SERVICE_TYPE_MICROPHONE`
 *    pre-warming or promotion without opening [com.phoneperiph.MainActivity].
 * 2. Request `RECORD_AUDIO` (if missing) and system `MediaProjection` consent (`phoneAudio`)
 *    in a single sequential pass, then immediately finish back to whatever screen the user was on.
 *
 * Must NOT set `android:noHistory="true"` in the manifest because system consent dialogs pause
 * this activity while awaiting user confirmation.
 */
@AndroidEntryPoint
class QuickStartActivity : ComponentActivity() {

    @Inject lateinit var logBuffer: LogBuffer
    @Inject lateinit var statusHolder: LinkServiceStatusHolder
    @Inject lateinit var phoneAudioFeature: PhoneAudioFeature
    @Inject lateinit var featureOrchestrator: FeatureOrchestrator

    private var flowStarted = false
    private var permissionDeferred: CompletableDeferred<Boolean>? = null
    private var projectionDeferred: CompletableDeferred<ActivityResult>? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.RECORD_AUDIO] == true || hasRecordAudioPermission()
        permissionDeferred?.complete(granted)
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        projectionDeferred?.complete(result)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitionAnimations()
        if (flowStarted) return
        flowStarted = true

        lifecycleScope.launch {
            runQuickStartFlow(intent)
        }
    }

    override fun finish() {
        super.finish()
        disableTransitionAnimations()
    }

    private suspend fun runQuickStartFlow(launchIntent: Intent?) {
        val mode = launchIntent?.getStringExtra(EXTRA_MODE) ?: MODE_TILE_START
        val reason = launchIntent?.getStringExtra(EXTRA_START_REASON) ?: mode
        val extraStartService = launchIntent?.getBooleanExtra(EXTRA_START_SERVICE, false) == true
        val extraNeedMic = launchIntent?.getBooleanExtra(EXTRA_NEED_MIC, false) == true
        val extraNeedPhoneAudio = launchIntent?.getBooleanExtra(EXTRA_NEED_PHONE_AUDIO, false) == true

        statusHolder.setQuickStartActive(true)
        try {
            featureOrchestrator.initialize()
            val states = featureOrchestrator.localStates.value
            val micState = states[MicFeature.ID]
            val phoneAudioState = states[PhoneAudioFeature.ID]

            val needMic = when (mode) {
                MODE_ENABLE_MIC -> true
                MODE_RESOLVE_ACTIONS -> extraNeedMic || micState is FeatureState.NeedsUserAction
                else -> extraNeedMic
            }
            val needPhoneAudio = when (mode) {
                MODE_CAST_AUDIO -> true
                MODE_RESOLVE_ACTIONS -> extraNeedPhoneAudio || phoneAudioState is FeatureState.NeedsUserAction
                else -> extraNeedPhoneAudio
            }
            val shouldStartService = extraStartService || !statusHolder.status.value.running

            logBuffer.i(
                TAG,
                "QuickStartActivity started mode=$mode reason=$reason startService=$shouldStartService " +
                    "needMic=$needMic needPhoneAudio=$needPhoneAudio"
            )

            var hasAudioPerm = hasRecordAudioPermission()
            if ((needMic || needPhoneAudio) && !hasAudioPerm) {
                hasAudioPerm = requestAudioPermissions()
                logBuffer.i(TAG, "QuickStart permission result RECORD_AUDIO=$hasAudioPerm")
                if (hasAudioPerm) {
                    featureOrchestrator.retryNeedsUserAction(UserActionReason.PERMISSION, "quick_start_perm")
                }
            }

            if (shouldStartService || (needMic && hasAudioPerm)) {
                val prevAck = statusHolder.status.value.fgsAckSeq
                val prewarmMic = needMic && hasAudioPerm
                runCatching {
                    ContextCompat.startForegroundService(
                        this,
                        LinkService.createStartIntent(
                            context = this,
                            reason = reason,
                            prewarmMic = prewarmMic,
                        )
                    )
                }.onFailure { t ->
                    logBuffer.e(TAG, "QuickStart failed starting/promoting LinkService", t)
                }
                withTimeoutOrNull(1_500L) {
                    statusHolder.status.first { it.fgsAckSeq > prevAck }
                }
            }

            if (mode == MODE_ENABLE_MIC) {
                featureOrchestrator.setFeatureEnabled(MicFeature.ID, true)
            }

            if (needMic && hasAudioPerm) {
                val currentMicState = featureOrchestrator.localStates.value[MicFeature.ID]
                if (currentMicState is FeatureState.NeedsUserAction) {
                    runCatching {
                        ContextCompat.startForegroundService(
                            this,
                            LinkService.createRetryFeatureIntent(this, MicFeature.ID, reason = reason)
                        )
                    }.onFailure { t ->
                        logBuffer.e(TAG, "QuickStart failed retrying MicFeature", t)
                    }
                    withTimeoutOrNull(800L) {
                        featureOrchestrator.localStates.first {
                            it[MicFeature.ID] !is FeatureState.NeedsUserAction
                        }
                    }
                }
            }

            if (needPhoneAudio && hasAudioPerm && !phoneAudioFeature.hasActiveProjection()) {
                val consentResult = requestMediaProjectionConsent()
                if (consentResult != null &&
                    consentResult.resultCode == Activity.RESULT_OK &&
                    consentResult.data != null
                ) {
                    val prevProjAck = statusHolder.status.value.mediaProjectionAckSeq
                    runCatching {
                        ContextCompat.startForegroundService(
                            this,
                            LinkService.createMediaProjectionConsentIntent(
                                context = this,
                                resultCode = consentResult.resultCode,
                                data = consentResult.data!!,
                                reason = reason,
                            )
                        )
                    }.onFailure { t ->
                        logBuffer.e(TAG, "QuickStart failed delivering MediaProjection consent", t)
                    }
                    if (mode == MODE_CAST_AUDIO && !featureOrchestrator.settings.value.phoneAudioEnabled) {
                        featureOrchestrator.setFeatureEnabled(PhoneAudioFeature.ID, true)
                    }
                    withTimeoutOrNull(1_500L) {
                        statusHolder.status.first { it.mediaProjectionAckSeq > prevProjAck }
                    }
                } else {
                    logBuffer.w(
                        TAG,
                        "QuickStart MediaProjection consent cancelled/denied (resultCode=${consentResult?.resultCode})"
                    )
                }
            }
        } finally {
            statusHolder.setQuickStartActive(false)
            if (!isFinishing && !isDestroyed) {
                finish()
            }
        }
    }

    private suspend fun requestAudioPermissions(): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        permissionDeferred = deferred
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        permissionLauncher.launch(perms)
        return deferred.await()
    }

    private suspend fun requestMediaProjectionConsent(): ActivityResult? {
        val mgr = getSystemService(MediaProjectionManager::class.java) ?: return null
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        val deferred = CompletableDeferred<ActivityResult>()
        projectionDeferred = deferred
        logBuffer.i(TAG, "QuickStart launching MediaProjection consent dialog")
        mediaProjectionLauncher.launch(captureIntent)
        return deferred.await()
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun disableTransitionAnimations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val TAG = "QuickStartActivity"

        const val EXTRA_MODE = "quick_start_mode"
        const val EXTRA_START_SERVICE = "quick_start_service"
        const val EXTRA_NEED_MIC = "quick_start_need_mic"
        const val EXTRA_NEED_PHONE_AUDIO = "quick_start_need_phone_audio"
        const val EXTRA_START_REASON = "quick_start_reason"

        const val MODE_TILE_START = "tile_start"
        const val MODE_RESOLVE_ACTIONS = "resolve_actions"
        const val MODE_ENABLE_MIC = "enable_mic"
        const val MODE_CAST_AUDIO = "cast_audio"

        fun createTileStartIntent(
            context: Context,
            needMic: Boolean,
            needPhoneAudio: Boolean,
        ): Intent = Intent(context, QuickStartActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
            putExtra(EXTRA_MODE, MODE_TILE_START)
            putExtra(EXTRA_START_SERVICE, true)
            putExtra(EXTRA_NEED_MIC, needMic)
            putExtra(EXTRA_NEED_PHONE_AUDIO, needPhoneAudio)
            putExtra(EXTRA_START_REASON, "qs_tile")
        }

        fun createResolveActionsIntent(
            context: Context,
            needMic: Boolean,
            needPhoneAudio: Boolean,
            reason: String = "notification_consolidated_action",
        ): Intent = Intent(context, QuickStartActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
            putExtra(EXTRA_MODE, MODE_RESOLVE_ACTIONS)
            putExtra(EXTRA_START_SERVICE, false)
            putExtra(EXTRA_NEED_MIC, needMic)
            putExtra(EXTRA_NEED_PHONE_AUDIO, needPhoneAudio)
            putExtra(EXTRA_START_REASON, reason)
        }

        fun createEnableMicIntent(
            context: Context,
            reason: String = "notification_start_mic",
        ): Intent = Intent(context, QuickStartActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
            putExtra(EXTRA_MODE, MODE_ENABLE_MIC)
            putExtra(EXTRA_START_SERVICE, false)
            putExtra(EXTRA_NEED_MIC, true)
            putExtra(EXTRA_NEED_PHONE_AUDIO, false)
            putExtra(EXTRA_START_REASON, reason)
        }

        fun createCastAudioIntent(
            context: Context,
            reason: String = "notification_cast_audio",
        ): Intent = Intent(context, QuickStartActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
            putExtra(EXTRA_MODE, MODE_CAST_AUDIO)
            putExtra(EXTRA_START_SERVICE, false)
            putExtra(EXTRA_NEED_MIC, false)
            putExtra(EXTRA_NEED_PHONE_AUDIO, true)
            putExtra(EXTRA_START_REASON, reason)
        }
    }
}
