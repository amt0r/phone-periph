package com.phoneperiph.service

import android.annotation.SuppressLint
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.ProtocolConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteOrder
import java.util.UUID
import java.util.regex.Pattern
import javax.inject.Inject
import javax.inject.Singleton

data class CompanionPresenceUiState(
    val supported: Boolean = false,
    val associated: Boolean = false,
    val associationId: Int? = null,
    val deviceLabel: String? = null,
    val observing: Boolean = false,
    val lastEvent: String? = null,
)

/**
 * Manages [CompanionDeviceManager] BLE association and background presence observation for the
 * paired PC so Android automatically wakes [LinkService] when the PC begins advertising
 * [ProtocolConstants.BLE_PRESENCE_SERVICE_UUID].
 */
@Singleton
class CompanionPresenceManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val logBuffer: LogBuffer,
) {
    private val _state = MutableStateFlow(
        CompanionPresenceUiState(supported = isSupported())
    )
    val state: StateFlow<CompanionPresenceUiState> = _state.asStateFlow()

    fun isSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)
    }

    fun getManager(): CompanionDeviceManager? =
        context.getSystemService(CompanionDeviceManager::class.java)

    fun buildBleAssociationRequest(pairedPcName: String? = null): AssociationRequest {
        val scanFilter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString(ProtocolConstants.BLE_PRESENCE_SERVICE_UUID)))
            .build()
        val bleFilter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(scanFilter)
            .setRenameFromBytes("PC-", "", 0, 1, ByteOrder.BIG_ENDIAN)
            .build()
        val builder = AssociationRequest.Builder()
            .addDeviceFilter(bleFilter)
            .setSingleDevice(false)
        val trimmedName = pairedPcName?.trim()
        if (!trimmedName.isNullOrEmpty()) {
            val btFilter = BluetoothDeviceFilter.Builder()
                .setNamePattern(Pattern.compile(Pattern.quote(trimmedName), Pattern.CASE_INSENSITIVE))
                .build()
            builder.addDeviceFilter(btFilter)
        }
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    fun refreshAndEnsureObserving() {
        if (!isSupported()) {
            _state.value = CompanionPresenceUiState(supported = false)
            return
        }
        val cdm = getManager()
        if (cdm == null) {
            _state.value = CompanionPresenceUiState(supported = false)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val associations = runCatching { cdm.myAssociations }.getOrDefault(emptyList())
            if (associations.isEmpty()) {
                _state.value = CompanionPresenceUiState(
                    supported = true,
                    associated = false,
                    observing = false,
                    lastEvent = _state.value.lastEvent,
                )
                return
            }

            var anyObserving = false
            for (assoc in associations) {
                val ok = startObservingAssociation(cdm, assoc)
                if (ok) anyObserving = true
            }

            val primary = associations.first()
            val label = primary.displayName?.toString()?.takeIf { it.isNotBlank() }
                ?: primary.deviceMacAddress?.toString()
                ?: "id=${primary.id}"
            _state.value = _state.value.copy(
                supported = true,
                associated = true,
                associationId = primary.id,
                deviceLabel = label,
                observing = anyObserving,
            )
        } else {
            @Suppress("DEPRECATION")
            val macs = runCatching { cdm.associations }.getOrDefault(emptyList())
            if (macs.isEmpty()) {
                _state.value = CompanionPresenceUiState(supported = true, associated = false)
                return
            }
            var anyObserving = false
            for (mac in macs) {
                val ok = runCatching {
                    @Suppress("DEPRECATION")
                    cdm.startObservingDevicePresence(mac)
                    true
                }.onFailure { t ->
                    logBuffer.w(TAG, "startObservingDevicePresence($mac) failed: ${t.message}")
                }.getOrDefault(false)
                if (ok) anyObserving = true
            }
            _state.value = _state.value.copy(
                supported = true,
                associated = true,
                associationId = null,
                deviceLabel = macs.first(),
                observing = anyObserving,
            )
        }
    }

    fun onAssociationCreated(associationInfo: AssociationInfo?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && associationInfo != null) {
            logBuffer.i(
                TAG,
                "CDM association created: id=${associationInfo.id} name='${associationInfo.displayName}' mac=${associationInfo.deviceMacAddress}"
            )
        } else {
            logBuffer.i(TAG, "CDM association created")
        }
        refreshAndEnsureObserving()
    }

    fun recordPresenceEvent(eventSummary: String) {
        _state.value = _state.value.copy(lastEvent = eventSummary)
    }

    @SuppressLint("MissingPermission")
    fun disassociateAll() {
        if (!isSupported()) return
        val cdm = getManager() ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val associations = runCatching { cdm.myAssociations }.getOrDefault(emptyList())
            for (assoc in associations) {
                if (Build.VERSION.SDK_INT >= 36) {
                    runCatching {
                        val req = ObservingDevicePresenceRequest.Builder()
                            .setAssociationId(assoc.id)
                            .build()
                        cdm.stopObservingDevicePresence(req)
                    }
                } else {
                    val mac = assoc.deviceMacAddress?.toString()
                    if (!mac.isNullOrBlank()) {
                        @Suppress("DEPRECATION")
                        runCatching { cdm.stopObservingDevicePresence(mac) }
                    }
                }
                runCatching { cdm.disassociate(assoc.id) }
                    .onFailure { t -> logBuffer.w(TAG, "disassociate(${assoc.id}) failed: ${t.message}") }
            }
        } else {
            @Suppress("DEPRECATION")
            val macs = runCatching { cdm.associations }.getOrDefault(emptyList())
            for (mac in macs) {
                @Suppress("DEPRECATION")
                runCatching { cdm.stopObservingDevicePresence(mac) }
                @Suppress("DEPRECATION")
                runCatching { cdm.disassociate(mac) }
            }
        }
        logBuffer.i(TAG, "Cleared all CDM BLE associations")
        refreshAndEnsureObserving()
    }

    @SuppressLint("NewApi", "MissingPermission")
    private fun startObservingAssociation(
        cdm: CompanionDeviceManager,
        assoc: AssociationInfo,
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                val request = ObservingDevicePresenceRequest.Builder()
                    .setAssociationId(assoc.id)
                    .build()
                cdm.startObservingDevicePresence(request)
                logBuffer.i(
                    TAG,
                    "Observing BLE presence (API 36+) for assocId=${assoc.id} mac=${assoc.deviceMacAddress}"
                )
                true
            }.onFailure { t ->
                logBuffer.w(TAG, "startObservingDevicePresence(assocId=${assoc.id}) failed: ${t.message}")
            }.getOrDefault(false)
        } else {
            val mac = assoc.deviceMacAddress?.toString()
            if (mac.isNullOrBlank()) {
                logBuffer.w(TAG, "Cannot observe presence: association id=${assoc.id} has no MAC")
                false
            } else {
                runCatching {
                    @Suppress("DEPRECATION")
                    cdm.startObservingDevicePresence(mac)
                    logBuffer.i(TAG, "Observing BLE presence (legacy) for mac=$mac (assocId=${assoc.id})")
                    true
                }.onFailure { t ->
                    logBuffer.w(TAG, "startObservingDevicePresence($mac) failed: ${t.message}")
                }.getOrDefault(false)
            }
        }
    }

    companion object {
        private const val TAG = "CompanionPresence"
    }
}
