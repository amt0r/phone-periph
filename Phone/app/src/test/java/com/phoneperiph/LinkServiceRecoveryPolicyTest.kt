package com.phoneperiph

import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.service.LinkService
import com.phoneperiph.service.LinkServiceRecoveryPolicy
import com.phoneperiph.service.LinkServiceStatus
import com.phoneperiph.service.StartCommandAction
import com.phoneperiph.service.TileUiState
import com.phoneperiph.service.resolveTileUiState
import com.phoneperiph.session.SessionState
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

    @Test
    fun `shouldAutoStopOnSessionClose detects pc_shutdown and agent_stopped only`() {
        assertTrue(LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose("peer_bye:pc_shutdown"))
        assertTrue(LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose("peer_bye:agent_stopped"))
        assertTrue(LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose(ProtocolConstants.BYE_REASON_PC_SHUTDOWN))

        assertFalse(LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose("peer_bye:switched_to_other_device"))
        assertFalse(LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose("peer_bye:migrated_to_usb"))
        assertFalse(LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose("ping_timeout"))
        assertFalse(LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose("eof"))
        assertFalse(LinkServiceRecoveryPolicy.shouldAutoStopOnSessionClose(null))
    }

    @Test
    fun `hasExceededDisconnectedTimeout checks elapsed threshold accurately`() {
        assertFalse(LinkServiceRecoveryPolicy.hasExceededDisconnectedTimeout(null, 500_000L))
        assertFalse(LinkServiceRecoveryPolicy.hasExceededDisconnectedTimeout(10_000L, 189_999L))
        assertTrue(LinkServiceRecoveryPolicy.hasExceededDisconnectedTimeout(10_000L, 190_000L))
        assertTrue(LinkServiceRecoveryPolicy.hasExceededDisconnectedTimeout(10_000L, 250_000L))
    }

    @Test
    fun `resolveTileUiState maps service and session states`() {
        assertEquals(
            TileUiState(active = false, subtitle = "Off"),
            resolveTileUiState(LinkServiceStatus(running = false))
        )
        assertEquals(
            TileUiState(active = true, subtitle = "Connecting..."),
            resolveTileUiState(LinkServiceStatus(running = true, connectionMode = "Reverse TLS"))
        )
        assertEquals(
            TileUiState(active = true, subtitle = "Scan QR"),
            resolveTileUiState(LinkServiceStatus(running = true, connectionMode = "Unpaired (scan QR)"))
        )
        assertEquals(
            TileUiState(active = true, subtitle = "PC busy"),
            resolveTileUiState(LinkServiceStatus(running = true, connectionMode = "PC busy (Pixel 8)"))
        )
        assertEquals(
            TileUiState(active = true, subtitle = "AMT0R"),
            resolveTileUiState(
                LinkServiceStatus(
                    running = true,
                    sessionState = SessionState.Authenticated(peerDeviceId = "pc-1", peerName = "AMT0R")
                )
            )
        )
    }
}
