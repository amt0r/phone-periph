package com.phoneperiph.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.phoneperiph.data.LinkConfigRepository
import com.phoneperiph.data.LocalAppConfig
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.feature.AirMouseDebugState
import com.phoneperiph.feature.AxisMapping
import com.phoneperiph.feature.FeatureOrchestrator
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.KeyboardFeature
import com.phoneperiph.feature.KeyboardModifier
import com.phoneperiph.feature.KeyboardTxStats
import com.phoneperiph.feature.MicAudioSource
import com.phoneperiph.feature.ModifierState
import com.phoneperiph.feature.MouseFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason
import com.phoneperiph.protocol.PairingPayload
import com.phoneperiph.protocol.SettingsDocument
import com.phoneperiph.protocol.SettingsPreset
import com.phoneperiph.service.LinkService
import com.phoneperiph.service.LinkServiceStatus
import com.phoneperiph.service.LinkServiceStatusHolder
import com.phoneperiph.transport.LocalNetworkInterface
import com.phoneperiph.transport.NetworkInterfaceEnumerator
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class PermissionSummary(
    val recordAudioGranted: Boolean = false,
    val postNotificationsGranted: Boolean = true,
    val overlayPermissionGranted: Boolean = false,
)

data class MainUiState(
    val host: String = "",
    val secret: String = "",
    val pairingConfig: LocalAppConfig = LocalAppConfig(),
    val pairingMessage: String? = null,
    val serviceStatus: LinkServiceStatus = LinkServiceStatus(),
    val featureStates: Map<String, FeatureState> = emptyMap(),
    val remoteFeatureStates: Map<String, FeatureState> = emptyMap(),
    val settings: SettingsDocument = SettingsDocument.default(),
    val permissionSummary: PermissionSummary = PermissionSummary(),
    val localInterfaces: List<LocalNetworkInterface> = emptyList(),
    val logLines: List<String> = emptyList(),
    val autoStartOnBoot: Boolean = false,
)

@HiltViewModel
class MainViewModel @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val repository: LinkConfigRepository,
    private val logBuffer: LogBuffer,
    private val serviceStatusHolder: LinkServiceStatusHolder,
    private val featureOrchestrator: FeatureOrchestrator,
    private val phoneAudioFeature: PhoneAudioFeature,
    private val mouseFeature: MouseFeature,
    private val keyboardFeature: KeyboardFeature
) : ViewModel() {

    val mouseDebugState: StateFlow<AirMouseDebugState> = mouseFeature.debugState
    val keyboardModifiers: StateFlow<ModifierState> = keyboardFeature.modifiers
    val keyboardTxStats: StateFlow<KeyboardTxStats> = keyboardFeature.txStats
    val onDemandStartLatencyMs: StateFlow<Map<String, Double>> = featureOrchestrator.onDemandStartLatencyMs

    private val hostInput = MutableStateFlow("")
    private val secretInput = MutableStateFlow("")
    private val pairingMessage = MutableStateFlow<String?>(null)
    private val permissionSummary = MutableStateFlow(readPermissions())
    private val localInterfaces = MutableStateFlow(NetworkInterfaceEnumerator.listUpIpv4Interfaces())
    private val autoStartOnBootInput = MutableStateFlow(LinkService.isAutoStartOnBootEnabled(appContext))

    private var persistJob: Job? = null

    val uiState: StateFlow<MainUiState> = combine(
        hostInput,
        secretInput,
        repository.observeLocalAppConfig(),
        pairingMessage,
        serviceStatusHolder.status,
        featureOrchestrator.localStates,
        featureOrchestrator.remoteStates,
        featureOrchestrator.settings,
        permissionSummary,
        localInterfaces,
        logBuffer.lines,
        autoStartOnBootInput,
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val status = values[4] as LinkServiceStatus
        @Suppress("UNCHECKED_CAST")
        val fallbackIfaces = values[9] as List<LocalNetworkInterface>
        @Suppress("UNCHECKED_CAST")
        MainUiState(
            host = values[0] as String,
            secret = values[1] as String,
            pairingConfig = values[2] as LocalAppConfig,
            pairingMessage = values[3] as String?,
            serviceStatus = status,
            featureStates = values[5] as Map<String, FeatureState>,
            remoteFeatureStates = values[6] as Map<String, FeatureState>,
            settings = values[7] as SettingsDocument,
            permissionSummary = values[8] as PermissionSummary,
            localInterfaces = status.localInterfaces.ifEmpty { fallbackIfaces },
            logLines = values[10] as List<String>,
            autoStartOnBoot = values[11] as Boolean,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(
            permissionSummary = permissionSummary.value,
            localInterfaces = localInterfaces.value,
            logLines = logBuffer.lines.value,
            autoStartOnBoot = autoStartOnBootInput.value,
        )
    )

    init {
        viewModelScope.launch {
            featureOrchestrator.initialize()
            val saved = repository.getDefaultDevice()
            val cfg = repository.getLocalAppConfig()
            LinkService.savePairedFlag(
                appContext,
                !saved?.secret.isNullOrBlank() && cfg.pinnedCertFingerprint.isNotBlank()
            )
            if (saved != null) {
                hostInput.value = saved.lastEndpoint.orEmpty()
                secretInput.value = saved.secret
                logBuffer.i(
                    TAG,
                    "Loaded Room config: host='${hostInput.value.ifBlank { "<empty>" }}' secretLen=${secretInput.value.length}"
                )
            } else {
                logBuffer.i(TAG, "No saved PairedDevice in Room yet")
            }
            refreshPermissions(logResult = true)
        }
    }

    fun onHostChange(newValue: String) {
        hostInput.value = newValue
        schedulePersist()
    }

    fun onSecretChange(newValue: String) {
        secretInput.value = newValue
        schedulePersist()
    }

    fun onPairingUriScanned(rawUri: String) {
        val payload = try {
            PairingPayload.parse(rawUri)
        } catch (t: Throwable) {
            val msg = "Invalid QR/pairing URI: ${t.message}"
            pairingMessage.value = msg
            logBuffer.w(TAG, msg)
            return
        }

        viewModelScope.launch {
            persistJob?.cancel()
            repository.savePairingPayload(payload)
            LinkService.savePairedFlag(appContext, true)
            hostInput.value = payload.host
            secretInput.value = payload.secretBase64
            pairingMessage.value = "Paired with ${payload.deviceName} (pin=${payload.normalizedFingerprint.take(12)})"
            logBuffer.i(
                TAG,
                "QR pairing applied: pc='${payload.deviceName}' hosts=${payload.allCandidateHosts}:${payload.port} " +
                    "pin=${payload.normalizedFingerprint.take(12)}..."
            )
            runCatching {
                ContextCompat.startForegroundService(
                    appContext,
                    LinkService.createReconnectNowIntent(appContext, reason = "qr_paired")
                )
            }.onFailure { t ->
                logBuffer.e(TAG, "Failed starting/signalling LinkService after pairing", t)
            }
        }
    }

    fun onQrScanError(detail: String) {
        val msg = "QR scan failed: $detail"
        pairingMessage.value = msg
        logBuffer.w(TAG, msg)
    }

    fun onQrScanCancelled() {
        logBuffer.i(TAG, "QR scan cancelled")
    }

    fun clearPairing() {
        viewModelScope.launch {
            persistJob?.cancel()
            repository.clearPairing()
            LinkService.savePairedFlag(appContext, false)
            hostInput.value = ""
            secretInput.value = ""
            pairingMessage.value = "Pairing cleared"
            if (serviceStatusHolder.status.value.running) {
                runCatching {
                    ContextCompat.startForegroundService(
                        appContext,
                        LinkService.createReconnectNowIntent(appContext, reason = "pairing_cleared")
                    )
                }
            }
        }
    }

    fun refreshPermissions(logResult: Boolean = false) {
        val summary = readPermissions()
        permissionSummary.value = summary
        if (logResult) {
            logBuffer.i(
                TAG,
                "Permissions: RECORD_AUDIO=${summary.recordAudioGranted}, POST_NOTIFICATIONS=${summary.postNotificationsGranted}"
            )
        }
    }

    fun onPermissionsResult(results: Map<String, Boolean>) {
        results.forEach { (perm, granted) ->
            logBuffer.i(TAG, "Permission result: $perm -> granted=$granted")
        }
        refreshPermissions(logResult = false)
        if (results[Manifest.permission.RECORD_AUDIO] == true || readPermissions().recordAudioGranted) {
            viewModelScope.launch {
                featureOrchestrator.retryNeedsUserAction(UserActionReason.PERMISSION, "permission_granted")
            }
        }
    }

    fun startService() {
        viewModelScope.launch {
            persistJob?.cancel()
            repository.saveHostAndSecret(hostInput.value.trim(), secretInput.value)
            val prewarmMic = featureOrchestrator.settings.value.micEnabled &&
                readPermissions().recordAudioGranted
            logBuffer.i(TAG, "User tapped Start service (prewarmMic=$prewarmMic)")
            try {
                ContextCompat.startForegroundService(
                    appContext,
                    LinkService.createStartIntent(appContext, reason = "user", prewarmMic = prewarmMic)
                )
            } catch (t: Throwable) {
                logBuffer.e(TAG, "Failed to start LinkService", t)
            }
        }
    }

    fun stopService() {
        logBuffer.i(TAG, "User tapped Stop service")
        LinkService.markExplicitStop(appContext)
        appContext.stopService(LinkService.createStopIntent(appContext))
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        autoStartOnBootInput.value = enabled
        LinkService.setAutoStartOnBootEnabled(appContext, enabled)
        logBuffer.i(TAG, "Start on phone boot -> $enabled")
        viewModelScope.launch {
            repository.setAutoStartOnBoot(enabled)
        }
    }

    fun setFeatureEnabled(featureId: String, enabled: Boolean) {
        logBuffer.i(TAG, "UI toggle feature '$featureId' -> enabled=$enabled")
        viewModelScope.launch {
            featureOrchestrator.setFeatureEnabled(featureId, enabled)
        }
    }

    fun toggleMicAudioSource() {
        val current = MicAudioSource.fromWireName(featureOrchestrator.settings.value.micSource)
        val next = if (current == MicAudioSource.MIC) {
            MicAudioSource.VOICE_COMMUNICATION
        } else {
            MicAudioSource.MIC
        }
        viewModelScope.launch {
            featureOrchestrator.setMicSource(next)
        }
    }

    fun setMicGain(gain: Double) {
        viewModelScope.launch {
            featureOrchestrator.setMicGain(gain)
        }
    }

    fun setMouseSensitivity(sensitivity: Double) {
        viewModelScope.launch {
            featureOrchestrator.setMouseSensitivity(sensitivity)
        }
    }

    fun setMouseDeadzone(deadzone: Double) {
        viewModelScope.launch {
            featureOrchestrator.setMouseDeadzone(deadzone)
        }
    }

    fun setAudioCodec(codec: String) {
        viewModelScope.launch {
            featureOrchestrator.setAudioCodec(codec)
        }
    }

    fun setAudioFrameDurationMs(frameDurationMs: Int) {
        viewModelScope.launch {
            featureOrchestrator.setAudioFrameDurationMs(frameDurationMs)
        }
    }

    fun setMicBitrateKbps(bitrateKbps: Int) {
        viewModelScope.launch {
            featureOrchestrator.setMicBitrateKbps(bitrateKbps)
        }
    }

    fun setAudioBitrateKbps(bitrateKbps: Int) {
        viewModelScope.launch {
            featureOrchestrator.setAudioBitrateKbps(bitrateKbps)
        }
    }

    fun setOpusComplexity(complexity: Int) {
        viewModelScope.launch {
            featureOrchestrator.setOpusComplexity(complexity)
        }
    }

    fun setOpusFec(enabled: Boolean) {
        viewModelScope.launch {
            featureOrchestrator.setOpusFec(enabled)
        }
    }

    fun setJitterTargetMs(targetMs: Int) {
        viewModelScope.launch {
            featureOrchestrator.setJitterTargetMs(targetMs)
        }
    }

    fun setPreferUdpMedia(preferUdp: Boolean) {
        viewModelScope.launch {
            featureOrchestrator.setPreferUdpMedia(preferUdp)
        }
    }

    fun setMousePollIntervalMs(pollIntervalMs: Int) {
        viewModelScope.launch {
            featureOrchestrator.setMousePollIntervalMs(pollIntervalMs)
        }
    }

    fun applySettingsPreset(preset: SettingsPreset) {
        viewModelScope.launch {
            featureOrchestrator.applyPreset(preset)
        }
    }

    fun onMouseScreenStart() {
        logBuffer.i(TAG, "AirMouseScreen entered (onStart)")
        viewModelScope.launch {
            featureOrchestrator.onScreenFeatureStarted(MouseFeature.ID)
        }
    }

    fun onMouseScreenStop() {
        logBuffer.i(TAG, "AirMouseScreen exited (onStop)")
        viewModelScope.launch {
            featureOrchestrator.onScreenFeatureStopped(MouseFeature.ID)
        }
    }

    fun onKeyboardScreenStart() {
        logBuffer.i(TAG, "KeyboardScreen entered (onStart)")
        viewModelScope.launch {
            featureOrchestrator.onScreenFeatureStarted(KeyboardFeature.ID)
        }
    }

    fun onKeyboardScreenStop() {
        logBuffer.i(TAG, "KeyboardScreen exited (onStop)")
        viewModelScope.launch {
            featureOrchestrator.onScreenFeatureStopped(KeyboardFeature.ID)
        }
    }

    fun setMouseHoldToMove(pressed: Boolean) = mouseFeature.setHoldToMove(pressed)

    fun setMouseButton(buttonBit: Int, pressed: Boolean) = mouseFeature.setButton(buttonBit, pressed)

    fun addMouseScroll(wheelDelta: Int) = mouseFeature.addScrollDelta(wheelDelta)

    fun updateMouseAxisMapping(mapping: AxisMapping) = mouseFeature.updateMapping(mapping)

    fun toggleKeyboardModifier(mod: KeyboardModifier) = keyboardFeature.toggleModifier(mod)

    fun onKeyboardTextDiff(previous: String, current: String): Boolean =
        keyboardFeature.onTextDiff(previous, current)

    fun onKeyboardSpecialKey(vk: Int) = keyboardFeature.onSpecialKey(vk)

    fun onKeyboardBackspace(count: Int) = keyboardFeature.onBackspace(count)

    fun retryFeatureFromForeground(featureId: String) {
        logBuffer.i(TAG, "Retrying feature '$featureId' from foreground UI")
        try {
            ContextCompat.startForegroundService(
                appContext,
                LinkService.createRetryFeatureIntent(appContext, featureId = featureId, reason = "ui_action_button")
            )
        } catch (t: Throwable) {
            logBuffer.e(TAG, "Failed foreground retry for '$featureId'", t)
        }
    }

    fun logMediaProjectionBlockedNoMicPermission(trigger: String) {
        logBuffer.w(TAG, "Skipping MediaProjection prompt ($trigger): grant RECORD_AUDIO permission first")
    }

    fun onMediaProjectionConsentRequested(trigger: String) {
        logBuffer.i(TAG, "Launching MediaProjection consent dialog (trigger=$trigger)")
    }

    fun onMediaProjectionConsentResult(resultCode: Int, data: Intent?) {
        if (resultCode == Activity.RESULT_OK && data != null) {
            logBuffer.i(TAG, "MediaProjection consent GRANTED; delivering to LinkService")
            try {
                ContextCompat.startForegroundService(
                    appContext,
                    LinkService.createMediaProjectionConsentIntent(
                        context = appContext,
                        resultCode = resultCode,
                        data = data,
                        reason = "consent_dialog"
                    )
                )
            } catch (t: Throwable) {
                logBuffer.e(TAG, "Failed delivering MediaProjection consent to LinkService", t)
            }
        } else {
            logBuffer.w(TAG, "MediaProjection consent DENIED or cancelled (resultCode=$resultCode)")
        }
    }

    fun refreshNetworkInterfaces() {
        val ifaces = NetworkInterfaceEnumerator.listUpIpv4Interfaces()
        localInterfaces.value = ifaces
        serviceStatusHolder.update { it.copy(localInterfaces = ifaces) }
        logBuffer.i(
            TAG,
            "Refreshed local IPv4 interfaces: ${ifaces.joinToString { "${it.name}=${it.ipv4Address}" }.ifEmpty { "none" }}"
        )
    }

    fun logBatterySettingsAction(actionDesc: String) {
        logBuffer.i(TAG, "Opening battery settings ($actionDesc)")
    }

    fun logBatterySettingsError(t: Throwable) {
        logBuffer.e(TAG, "Failed opening battery settings", t)
    }

    fun hasActiveMediaProjection(): Boolean = phoneAudioFeature.hasActiveProjection()

    fun setMainActivityResumed(resumed: Boolean) {
        serviceStatusHolder.setMainActivityResumed(resumed)
    }

    private fun schedulePersist() {
        persistJob?.cancel()
        persistJob = viewModelScope.launch {
            delay(200)
            repository.saveHostAndSecret(hostInput.value.trim(), secretInput.value)
        }
    }

    private fun readPermissions(): PermissionSummary {
        val mic = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val overlay = Settings.canDrawOverlays(appContext)
        return PermissionSummary(
            recordAudioGranted = mic,
            postNotificationsGranted = notif,
            overlayPermissionGranted = overlay,
        )
    }

    companion object {
        private const val TAG = "UI"
    }
}
