package com.phoneperiph.service

import android.annotation.SuppressLint
import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.phoneperiph.data.LogBuffer
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Bound automatically by Android's [android.companion.CompanionDeviceManager] whenever the
 * associated PC comes into BLE advertising range (or connects over Bluetooth).
 *
 * Uses the CDM background-FGS exemption (`REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND`)
 * to wake [LinkService] (`connectedDevice` base type) with zero taps when the PC turns on.
 */
@RequiresApi(Build.VERSION_CODES.S)
@AndroidEntryPoint
class PhonePeriphCompanionService : CompanionDeviceService() {

    @Inject lateinit var logBuffer: LogBuffer
    @Inject lateinit var statusHolder: LinkServiceStatusHolder
    @Inject lateinit var companionPresenceManager: CompanionPresenceManager

    @Volatile private var lastModernWakeElapsedMs: Long = 0L

    @SuppressLint("NewApi")
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        super.onDevicePresenceEvent(event)
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED,
            DevicePresenceEvent.EVENT_BT_CONNECTED -> {
                lastModernWakeElapsedMs = SystemClock.elapsedRealtime()
                val label = if (event.event == DevicePresenceEvent.EVENT_BLE_APPEARED) {
                    "EVENT_BLE_APPEARED"
                } else {
                    "EVENT_BT_CONNECTED"
                }
                handlePcAppeared(source = label, associationId = event.associationId)
            }

            DevicePresenceEvent.EVENT_BLE_DISAPPEARED,
            DevicePresenceEvent.EVENT_BT_DISCONNECTED -> {
                val label = if (event.event == DevicePresenceEvent.EVENT_BLE_DISAPPEARED) {
                    "EVENT_BLE_DISAPPEARED"
                } else {
                    "EVENT_BT_DISCONNECTED"
                }
                logBuffer.i(TAG, "CDM presence event: $label (assocId=${event.associationId})")
                companionPresenceManager.recordPresenceEvent("$label (id=${event.associationId})")
            }

            else -> {
                logBuffer.d(TAG, "CDM presence event=${event.event} assocId=${event.associationId}")
            }
        }
    }

    @Deprecated("Deprecated in API 36; kept for Android 13-15")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        if (Build.VERSION.SDK_INT >= 36 &&
            (SystemClock.elapsedRealtime() - lastModernWakeElapsedMs) < 2_000L
        ) {
            return
        }
        val assocId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) associationInfo.id else -1
        handlePcAppeared(source = "onDeviceAppeared", associationId = assocId)
    }

    @Deprecated("Deprecated in API 36; kept for Android 13-15")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        if (Build.VERSION.SDK_INT >= 36) return
        val assocId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) associationInfo.id else -1
        logBuffer.i(TAG, "CDM legacy onDeviceDisappeared (assocId=$assocId)")
        companionPresenceManager.recordPresenceEvent("disappeared (id=$assocId)")
    }

    private fun handlePcAppeared(source: String, associationId: Int) {
        logBuffer.i(TAG, "CDM PC appeared ($source, assocId=$associationId)")
        companionPresenceManager.recordPresenceEvent("$source (id=$associationId)")

        val snapshot = LinkService.readQuickStartSnapshot(this)
        if (!snapshot.paired) {
            logBuffer.i(TAG, "Ignoring CDM wake ($source): device is not QR-paired")
            return
        }

        if (statusHolder.status.value.running) {
            logBuffer.d(TAG, "CDM wake ($source): LinkService already running; nudging reconnect")
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    LinkService.createReconnectNowIntent(this, reason = "companion_ble")
                )
            }
            return
        }

        try {
            ContextCompat.startForegroundService(
                this,
                LinkService.createStartIntent(
                    context = this,
                    reason = "companion_ble_appeared",
                    prewarmMic = false,
                )
            )
            PhonePeriphTileService.requestUpdate(this)
            logBuffer.i(TAG, "CDM wake ($source): started LinkService(connectedDevice) automatically")
        } catch (t: Throwable) {
            logBuffer.e(TAG, "CDM wake ($source): startForegroundService(LinkService) failed", t)
        }
    }

    companion object {
        private const val TAG = "CompanionService"
    }
}
