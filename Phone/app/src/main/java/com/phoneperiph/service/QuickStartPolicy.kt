package com.phoneperiph.service

import com.phoneperiph.feature.FeatureOrchestrator
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason

data class QuickStartPrefsSnapshot(
    val paired: Boolean,
    val micEnabled: Boolean,
    val phoneAudioEnabled: Boolean,
)

enum class TileLaunchMode {
    DIRECT_BACKGROUND_SERVICE,
    QUICK_START_ACTIVITY,
}

data class TileLaunchPlan(
    val mode: TileLaunchMode,
    val prewarmMic: Boolean,
    val requestPhoneAudio: Boolean,
)

data class ConsolidatedActionNotification(
    val title: String,
    val text: String,
    val buttonLabel: String,
    val needPermission: Boolean,
    val needMicForeground: Boolean,
    val needMediaProjection: Boolean,
    val targetFeatureIds: List<String>,
)

/**
 * Pure decision policy for choosing between 1-tap background service start vs. transparent
 * [QuickStartActivity] launch from the Quick Settings tile, and for consolidating pending
 * [FeatureState.NeedsUserAction] prompts into a single notification.
 */
object QuickStartPolicy {

    fun planTileStart(snapshot: QuickStartPrefsSnapshot): TileLaunchPlan {
        if (!snapshot.paired) {
            return TileLaunchPlan(
                mode = TileLaunchMode.DIRECT_BACKGROUND_SERVICE,
                prewarmMic = false,
                requestPhoneAudio = false,
            )
        }
        // Always start paired sessions via the 1-frame transparent QuickStartActivity so Android 16
        // latches PROC_STATE_TOP (allowWiu:12) on LinkService, enabling 0-click PC mic toggles later.
        return TileLaunchPlan(
            mode = TileLaunchMode.QUICK_START_ACTIVITY,
            prewarmMic = snapshot.micEnabled,
            requestPhoneAudio = snapshot.phoneAudioEnabled,
        )
    }

    fun consolidateNeedsUserActions(
        states: Map<String, FeatureState>,
        quickStartActive: Boolean,
        mainActivityResumed: Boolean = false,
    ): ConsolidatedActionNotification? {
        if (quickStartActive || mainActivityResumed) return null

        var needPermission = false
        var needMicForeground = false
        var needMediaProjection = false
        val targetFeatureIds = ArrayList<String>()

        for (featureId in FeatureOrchestrator.MANAGED_FEATURES) {
            val action = states[featureId] as? FeatureState.NeedsUserAction ?: continue
            targetFeatureIds.add(featureId)
            when (action.reason) {
                UserActionReason.PERMISSION -> needPermission = true
                UserActionReason.START_FROM_FOREGROUND -> needMicForeground = true
                UserActionReason.MEDIA_PROJECTION_CONSENT -> needMediaProjection = true
            }
        }

        if (targetFeatureIds.isEmpty()) return null

        val castPending = needMediaProjection || (needPermission && PhoneAudioFeature.ID in targetFeatureIds && targetFeatureIds.size == 1 && !needMicForeground)

        val (title, text, buttonLabel) = when {
            (needMicForeground || needPermission) && needMediaProjection -> Triple(
                "Permission needed",
                "Tap to allow Microphone and Phone Audio sharing.",
                "Enable Mic & Cast"
            )
            needMediaProjection -> Triple(
                "Allow Phone Audio sharing",
                "Tap to share your phone's audio with your PC.",
                "Grant Cast Consent"
            )
            needMicForeground -> Triple(
                "Microphone activation needed",
                "Tap to start streaming your phone microphone.",
                "Start Mic"
            )
            else -> Triple(
                "Microphone permission needed",
                "Allow microphone access to stream audio to your PC.",
                "Grant Permission"
            )
        }

        return ConsolidatedActionNotification(
            title = title,
            text = text,
            buttonLabel = buttonLabel,
            needPermission = needPermission,
            needMicForeground = needMicForeground || (needPermission && !castPending),
            needMediaProjection = needMediaProjection,
            targetFeatureIds = targetFeatureIds,
        )
    }
}
