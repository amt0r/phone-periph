package com.phoneperiph

import com.phoneperiph.service.LinkService
import com.phoneperiph.service.LinkServiceRecoveryPolicy
import com.phoneperiph.service.StartCommandAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkServiceRecoveryPolicyTest {

    @Test
    fun `classifyStartCommand handles explicit stop, null-intent restarts, and normal starts`() {
        assertEquals(
            StartCommandAction.EXPLICIT_STOP,
            LinkServiceRecoveryPolicy.classifyStartCommand(
                action = LinkService.ACTION_STOP,
                hasIntent = true,
                serviceDesired = true
            )
        )
        assertEquals(
            StartCommandAction.EXPLICIT_STOP,
            LinkServiceRecoveryPolicy.classifyStartCommand(
                action = LinkService.ACTION_STOP,
                hasIntent = true,
                serviceDesired = false
            )
        )
        assertEquals(
            StartCommandAction.RECOVER_SYSTEM_RESTART,
            LinkServiceRecoveryPolicy.classifyStartCommand(
                action = null,
                hasIntent = false,
                serviceDesired = true
            )
        )
        assertEquals(
            StartCommandAction.STOP_UNWANTED_RESTART,
            LinkServiceRecoveryPolicy.classifyStartCommand(
                action = null,
                hasIntent = false,
                serviceDesired = false
            )
        )
        assertEquals(
            StartCommandAction.NORMAL_START,
            LinkServiceRecoveryPolicy.classifyStartCommand(
                action = LinkService.ACTION_START,
                hasIntent = true,
                serviceDesired = false
            )
        )
        assertEquals(
            StartCommandAction.NORMAL_START,
            LinkServiceRecoveryPolicy.classifyStartCommand(
                action = null,
                hasIntent = true,
                serviceDesired = false
            )
        )
    }

    @Test
    fun `shouldRecoverFromOnCreateFallback only recovers when desired and not started or destroyed`() {
        assertTrue(
            LinkServiceRecoveryPolicy.shouldRecoverFromOnCreateFallback(
                started = false,
                destroyed = false,
                serviceDesired = true
            )
        )
        assertFalse(
            LinkServiceRecoveryPolicy.shouldRecoverFromOnCreateFallback(
                started = true,
                destroyed = false,
                serviceDesired = true
            )
        )
        assertFalse(
            LinkServiceRecoveryPolicy.shouldRecoverFromOnCreateFallback(
                started = false,
                destroyed = true,
                serviceDesired = true
            )
        )
        assertFalse(
            LinkServiceRecoveryPolicy.shouldRecoverFromOnCreateFallback(
                started = false,
                destroyed = false,
                serviceDesired = false
            )
        )
    }
}
