package com.phoneperiph

import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.PcAudioFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason
import com.phoneperiph.service.LinkServiceStatus
import com.phoneperiph.service.OngoingNotificationFormatter
import com.phoneperiph.session.SessionState
import com.phoneperiph.ui.FeatureStatusMapper
import com.phoneperiph.ui.FeatureStatusTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiStatusAndNotificationTest {

    @Test
    fun `ongoing notification formats connected USB session with active features`() {
        val status = LinkServiceStatus(
            running = true,
            sessionState = SessionState.Authenticated("pc-1", "Workstation"),
            activeTransport = "USB tether (rndis0, tls-usb)",
        )
        val states = mapOf(
            MicFeature.ID to FeatureState.Active,
            PcAudioFeature.ID to FeatureState.Off,
            PhoneAudioFeature.ID to FeatureState.Active,
        )

        val model = OngoingNotificationFormatter.format(status, pairedPcName = "Fallback", featureStates = states)

        assertTrue(model.connected)
        assertEquals("Connected to Workstation", model.title)
        assertEquals("USB", model.subText)
        assertEquals("Active: Mic, Phone Audio", model.text)
    }

    @Test
    fun `ongoing notification formats unpaired and busy states cleanly`() {
        val unpaired = OngoingNotificationFormatter.format(
            LinkServiceStatus(running = true, connectionMode = "Unpaired (scan QR)"),
            pairedPcName = "",
            featureStates = emptyMap(),
        )
        assertFalse(unpaired.connected)
        assertEquals("PhonePeriph", unpaired.title)
        assertNull(unpaired.subText)

        val busy = OngoingNotificationFormatter.format(
            LinkServiceStatus(running = true, connectionMode = "PC busy (Pixel 9)"),
            pairedPcName = "Home PC",
            featureStates = emptyMap(),
        )
        assertFalse(busy.connected)
        assertEquals("Home PC is busy", busy.title)
        assertEquals("Standby", busy.subText)
    }

    @Test
    fun `feature status mapper distinguishes Off Enabled Working and NeedsPermission`() {
        val off = FeatureStatusMapper.resolveAudioFeature(
            featureId = MicFeature.ID,
            enabled = false,
            connected = true,
            localState = FeatureState.Off,
            remoteState = FeatureState.Off,
            hasRecordAudioPermission = true,
        )
        assertEquals("Off", off.badgeText)
        assertEquals(FeatureStatusTone.NEUTRAL, off.tone)

        val enabledWaiting = FeatureStatusMapper.resolveAudioFeature(
            featureId = PcAudioFeature.ID,
            enabled = true,
            connected = false,
            localState = FeatureState.Off,
            remoteState = FeatureState.Off,
            hasRecordAudioPermission = false,
        )
        assertEquals("Enabled", enabledWaiting.badgeText)
        assertEquals(FeatureStatusTone.INFO, enabledWaiting.tone)

        val working = FeatureStatusMapper.resolveAudioFeature(
            featureId = PcAudioFeature.ID,
            enabled = true,
            connected = true,
            localState = FeatureState.Active,
            remoteState = FeatureState.Active,
            hasRecordAudioPermission = true,
        )
        assertEquals("Working", working.badgeText)
        assertEquals(FeatureStatusTone.ACTIVE, working.tone)

        val needsPerm = FeatureStatusMapper.resolveAudioFeature(
            featureId = MicFeature.ID,
            enabled = true,
            connected = true,
            localState = FeatureState.NeedsUserAction(UserActionReason.PERMISSION),
            remoteState = FeatureState.Off,
            hasRecordAudioPermission = false,
        )
        assertEquals("Permission needed", needsPerm.badgeText)
        assertEquals(FeatureStatusTone.WARNING, needsPerm.tone)
        assertEquals(UserActionReason.PERMISSION, needsPerm.actionReason)
    }
}
