package com.phoneperiph.ui

import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason

enum class FeatureStatusTone {
    NEUTRAL,
    INFO,
    ACTIVE,
    WARNING,
    ERROR,
}

data class FeatureDisplayStatus(
    val badgeText: String,
    val tone: FeatureStatusTone,
    val detailHint: String? = null,
    val actionReason: UserActionReason? = null,
)

object FeatureStatusMapper {

    fun resolveAudioFeature(
        featureId: String,
        enabled: Boolean,
        connected: Boolean,
        localState: FeatureState,
        remoteState: FeatureState,
        hasRecordAudioPermission: Boolean,
    ): FeatureDisplayStatus {
        val requiresRecordAudio = featureId == MicFeature.ID || featureId == PhoneAudioFeature.ID

        if (localState is FeatureState.Error) {
            return FeatureDisplayStatus(
                badgeText = "Error",
                tone = FeatureStatusTone.ERROR,
                detailHint = localState.msg,
            )
        }
        if (remoteState is FeatureState.Error) {
            return FeatureDisplayStatus(
                badgeText = "PC error",
                tone = FeatureStatusTone.ERROR,
                detailHint = remoteState.msg,
            )
        }

        if (localState is FeatureState.NeedsUserAction) {
            return when (localState.reason) {
                UserActionReason.PERMISSION -> FeatureDisplayStatus(
                    badgeText = "Permission needed",
                    tone = FeatureStatusTone.WARNING,
                    detailHint = "Microphone permission is required for this feature.",
                    actionReason = UserActionReason.PERMISSION,
                )
                UserActionReason.MEDIA_PROJECTION_CONSENT -> FeatureDisplayStatus(
                    badgeText = "Consent needed",
                    tone = FeatureStatusTone.WARNING,
                    detailHint = "Android requires screen/audio cast permission per session.",
                    actionReason = UserActionReason.MEDIA_PROJECTION_CONSENT,
                )
                UserActionReason.START_FROM_FOREGROUND -> FeatureDisplayStatus(
                    badgeText = "Action needed",
                    tone = FeatureStatusTone.WARNING,
                    detailHint = "Tap Start to activate microphone in foreground.",
                    actionReason = UserActionReason.START_FROM_FOREGROUND,
                )
            }
        }

        if (enabled && requiresRecordAudio && !hasRecordAudioPermission) {
            return FeatureDisplayStatus(
                badgeText = "Permission needed",
                tone = FeatureStatusTone.WARNING,
                detailHint = "Microphone permission is required to stream audio.",
                actionReason = UserActionReason.PERMISSION,
            )
        }

        if (!enabled) {
            val missingPermHint = if (requiresRecordAudio && !hasRecordAudioPermission) {
                "Requires Microphone permission when enabled"
            } else {
                null
            }
            return FeatureDisplayStatus(
                badgeText = "Off",
                tone = FeatureStatusTone.NEUTRAL,
                detailHint = missingPermHint,
            )
        }

        if (!connected) {
            return FeatureDisplayStatus(
                badgeText = "Enabled",
                tone = FeatureStatusTone.INFO,
                detailHint = "Will start automatically once connected to PC.",
            )
        }

        return when {
            localState is FeatureState.Active && remoteState is FeatureState.Active -> FeatureDisplayStatus(
                badgeText = "Working",
                tone = FeatureStatusTone.ACTIVE,
            )
            localState is FeatureState.Starting || remoteState is FeatureState.Starting -> FeatureDisplayStatus(
                badgeText = "Starting...",
                tone = FeatureStatusTone.INFO,
            )
            localState is FeatureState.Active -> FeatureDisplayStatus(
                badgeText = "Working",
                tone = FeatureStatusTone.ACTIVE,
            )
            else -> FeatureDisplayStatus(
                badgeText = "Enabled",
                tone = FeatureStatusTone.INFO,
            )
        }
    }

    fun resolveInputControlStatus(
        connected: Boolean,
        localState: FeatureState,
        remoteState: FeatureState,
    ): FeatureDisplayStatus {
        return when {
            !connected -> FeatureDisplayStatus("Connect PC", FeatureStatusTone.NEUTRAL)
            localState is FeatureState.Active && remoteState is FeatureState.Active ->
                FeatureDisplayStatus("Working", FeatureStatusTone.ACTIVE)
            localState is FeatureState.Starting ->
                FeatureDisplayStatus("Starting...", FeatureStatusTone.INFO)
            localState is FeatureState.Error ->
                FeatureDisplayStatus("Error", FeatureStatusTone.ERROR, localState.msg)
            else -> FeatureDisplayStatus("Ready", FeatureStatusTone.INFO)
        }
    }
}
