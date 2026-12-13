package com.phoneperiph

import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.PcAudioFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason
import com.phoneperiph.service.QuickStartPolicy
import com.phoneperiph.service.QuickStartPrefsSnapshot
import com.phoneperiph.service.TileLaunchMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickStartPolicyTest {

    @Test
    fun `planTileStart uses direct background service when unpaired even if features enabled`() {
        val plan = QuickStartPolicy.planTileStart(
            QuickStartPrefsSnapshot(
                paired = false,
                micEnabled = true,
                phoneAudioEnabled = true,
            )
        )
        assertEquals(TileLaunchMode.DIRECT_BACKGROUND_SERVICE, plan.mode)
        assertFalse(plan.prewarmMic)
        assertFalse(plan.requestPhoneAudio)
    }

    @Test
    fun `planTileStart uses QuickStartActivity without mic prewarm when paired and audio toggles off`() {
        val plan = QuickStartPolicy.planTileStart(
            QuickStartPrefsSnapshot(
                paired = true,
                micEnabled = false,
                phoneAudioEnabled = false,
            )
        )
        assertEquals(TileLaunchMode.QUICK_START_ACTIVITY, plan.mode)
        assertFalse(plan.prewarmMic)
        assertFalse(plan.requestPhoneAudio)
    }

    @Test
    fun `planTileStart uses QuickStartActivity with mic prewarm when mic enabled`() {
        val plan = QuickStartPolicy.planTileStart(
            QuickStartPrefsSnapshot(
                paired = true,
                micEnabled = true,
                phoneAudioEnabled = false,
            )
        )
        assertEquals(TileLaunchMode.QUICK_START_ACTIVITY, plan.mode)
        assertTrue(plan.prewarmMic)
        assertFalse(plan.requestPhoneAudio)
    }

    @Test
    fun `planTileStart uses QuickStartActivity with MediaProjection when phoneAudio enabled`() {
        val plan = QuickStartPolicy.planTileStart(
            QuickStartPrefsSnapshot(
                paired = true,
                micEnabled = false,
                phoneAudioEnabled = true,
            )
        )
        assertEquals(TileLaunchMode.QUICK_START_ACTIVITY, plan.mode)
        assertFalse(plan.prewarmMic)
        assertTrue(plan.requestPhoneAudio)
    }

    @Test
    fun `planTileStart enables both mic prewarm and MediaProjection when all features enabled`() {
        val plan = QuickStartPolicy.planTileStart(
            QuickStartPrefsSnapshot(
                paired = true,
                micEnabled = true,
                phoneAudioEnabled = true,
            )
        )
        assertEquals(TileLaunchMode.QUICK_START_ACTIVITY, plan.mode)
        assertTrue(plan.prewarmMic)
        assertTrue(plan.requestPhoneAudio)
    }

    @Test
    fun `consolidateNeedsUserActions suppresses while quickStartActive`() {
        val states = mapOf(
            MicFeature.ID to FeatureState.NeedsUserAction(UserActionReason.START_FROM_FOREGROUND),
            PhoneAudioFeature.ID to FeatureState.NeedsUserAction(UserActionReason.MEDIA_PROJECTION_CONSENT),
        )
        assertNull(QuickStartPolicy.consolidateNeedsUserActions(states, quickStartActive = true))
    }

    @Test
    fun `consolidateNeedsUserActions suppresses while mainActivityResumed`() {
        val states = mapOf(
            MicFeature.ID to FeatureState.NeedsUserAction(UserActionReason.START_FROM_FOREGROUND),
            PhoneAudioFeature.ID to FeatureState.NeedsUserAction(UserActionReason.MEDIA_PROJECTION_CONSENT),
        )
        assertNull(
            QuickStartPolicy.consolidateNeedsUserActions(
                states = states,
                quickStartActive = false,
                mainActivityResumed = true,
            )
        )
    }

    @Test
    fun `consolidateNeedsUserActions returns null when no feature needs user action`() {
        val states = mapOf(
            MicFeature.ID to FeatureState.Active,
            PcAudioFeature.ID to FeatureState.Active,
            PhoneAudioFeature.ID to FeatureState.Off,
        )
        assertNull(QuickStartPolicy.consolidateNeedsUserActions(states, quickStartActive = false))
    }

    @Test
    fun `consolidateNeedsUserActions combines mic foreground and phoneAudio cast into single prompt`() {
        val states = mapOf(
            MicFeature.ID to FeatureState.NeedsUserAction(UserActionReason.START_FROM_FOREGROUND),
            PcAudioFeature.ID to FeatureState.Active,
            PhoneAudioFeature.ID to FeatureState.NeedsUserAction(UserActionReason.MEDIA_PROJECTION_CONSENT),
        )
        val result = QuickStartPolicy.consolidateNeedsUserActions(states, quickStartActive = false)
        assertNotNull(result)
        assertEquals("Enable Mic & Cast", result!!.buttonLabel)
        assertTrue(result.needMicForeground)
        assertTrue(result.needMediaProjection)
        assertFalse(result.needPermission)
        assertEquals(listOf(MicFeature.ID, PhoneAudioFeature.ID), result.targetFeatureIds)
    }

    @Test
    fun `consolidateNeedsUserActions handles single mic foreground or single cast consent or permission`() {
        val micOnly = QuickStartPolicy.consolidateNeedsUserActions(
            mapOf(MicFeature.ID to FeatureState.NeedsUserAction(UserActionReason.START_FROM_FOREGROUND)),
            quickStartActive = false,
        )
        assertEquals("Start Mic", micOnly?.buttonLabel)
        assertTrue(micOnly?.needMicForeground == true)
        assertFalse(micOnly?.needMediaProjection == true)

        val castOnly = QuickStartPolicy.consolidateNeedsUserActions(
            mapOf(PhoneAudioFeature.ID to FeatureState.NeedsUserAction(UserActionReason.MEDIA_PROJECTION_CONSENT)),
            quickStartActive = false,
        )
        assertEquals("Grant Cast Consent", castOnly?.buttonLabel)
        assertFalse(castOnly?.needMicForeground == true)
        assertTrue(castOnly?.needMediaProjection == true)

        val permOnly = QuickStartPolicy.consolidateNeedsUserActions(
            mapOf(MicFeature.ID to FeatureState.NeedsUserAction(UserActionReason.PERMISSION)),
            quickStartActive = false,
        )
        assertEquals("Grant Permission", permOnly?.buttonLabel)
        assertTrue(permOnly?.needPermission == true)
    }
}
