package com.phoneperiph.service

import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.KeyboardFeature
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.MouseFeature
import com.phoneperiph.feature.PcAudioFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.session.SessionState

data class OngoingNotificationModel(
    val title: String,
    val text: String,
    val subText: String?,
    val connected: Boolean,
)

/**
 * Formats the persistent [LinkService] notification into concise, user-friendly English text
 * without exposing internal FGS/protocol jargon.
 */
object OngoingNotificationFormatter {

    fun format(
        status: LinkServiceStatus,
        pairedPcName: String,
        featureStates: Map<String, FeatureState>,
    ): OngoingNotificationModel {
        val displayPcName = when (val sess = status.sessionState) {
            is SessionState.Authenticated -> sess.peerName.ifBlank { pairedPcName.ifBlank { "PC" } }
            else -> pairedPcName.ifBlank { "PC" }
        }

        val isConnected = status.sessionState is SessionState.Authenticated
        if (isConnected) {
            val lowerTransport = status.activeTransport?.lowercase().orEmpty()
            val transportBadge = when {
                "usb" in lowerTransport -> "USB"
                "wifi" in lowerTransport || "lan" in lowerTransport -> "Wi-Fi"
                else -> null
            }

            val activeLabels = buildList {
                if (featureStates[MicFeature.ID] is FeatureState.Active) add("Mic")
                if (featureStates[PcAudioFeature.ID] is FeatureState.Active) add("PC Audio")
                if (featureStates[PhoneAudioFeature.ID] is FeatureState.Active) add("Phone Audio")
                if (featureStates[MouseFeature.ID] is FeatureState.Active) add("Air Mouse")
                if (featureStates[KeyboardFeature.ID] is FeatureState.Active) add("Keyboard")
            }

            val pendingCount = featureStates.values.count { it is FeatureState.NeedsUserAction }
            val body = when {
                activeLabels.isNotEmpty() && pendingCount > 0 ->
                    "Active: ${activeLabels.joinToString(", ")} • Action needed"
                activeLabels.isNotEmpty() ->
                    "Active: ${activeLabels.joinToString(", ")}"
                pendingCount > 0 ->
                    "Action needed to start audio"
                else ->
                    "Connected • No active features"
            }

            return OngoingNotificationModel(
                title = "Connected to $displayPcName",
                text = body,
                subText = transportBadge,
                connected = true,
            )
        }

        if (status.connectionMode.startsWith("Unpaired")) {
            return OngoingNotificationModel(
                title = "PhonePeriph",
                text = "Open app to scan your PC QR code",
                subText = null,
                connected = false,
            )
        }

        if (status.connectionMode.startsWith("PC busy")) {
            return OngoingNotificationModel(
                title = "$displayPcName is busy",
                text = "Standby • Another phone is currently connected",
                subText = "Standby",
                connected = false,
            )
        }

        val connectingTitle = if (pairedPcName.isNotBlank()) {
            "Connecting to $displayPcName..."
        } else {
            "Searching for PC..."
        }
        return OngoingNotificationModel(
            title = connectingTitle,
            text = "Looking over Wi-Fi and USB • Auto-stops after 3 min",
            subText = null,
            connected = false,
        )
    }
}
