package com.phoneperiph.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.phoneperiph.data.LinkConfigRepository
import com.phoneperiph.data.LogBuffer
import android.app.Activity
import android.content.Intent
import com.phoneperiph.feature.FeatureRegistry
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.MicAudioSource
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.PcAudioFeature
import com.phoneperiph.feature.PhoneAudioFeature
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
    val postNotificationsGranted: Boolean = true
)

data class MainUiState(
    val host: String = "",
    val secret: String = "",
    val serviceStatus: LinkServiceStatus = LinkServiceStatus(),
    val featureStates: Map<String, FeatureState> = emptyMap(),
    val permissionSummary: PermissionSummary = PermissionSummary(),
    val localInterfaces: List<LocalNetworkInterface> = emptyList(),
    val micAudioSource: MicAudioSource = MicAudioSource.MIC,
    val logLines: List<String> = emptyList()
)

@HiltViewModel
class MainViewModel @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val repository: LinkConfigRepository,
    private val logBuffer: LogBuffer,
    private val serviceStatusHolder: LinkServiceStatusHolder,
    private val featureRegistry: FeatureRegistry,
    private val micFeature: MicFeature,
    private val pcAudioFeature: PcAudioFeature,
    private val phoneAudioFeature: PhoneAudioFeature
) : ViewModel() {

    private val hostInput = MutableStateFlow("")
    private val secretInput = MutableStateFlow("")
    private val permissionSummary = MutableStateFlow(readPermissions())
    private val localInterfaces = MutableStateFlow(NetworkInterfaceEnumerator.listUpIpv4Interfaces())

    val phoneAudioConsentRequests = phoneAudioFeature.consentRequests

    private var persistJob: Job? = null

    val uiState: StateFlow<MainUiState> = combine(
        hostInput,
        secretInput,
        serviceStatusHolder.status,
        featureRegistry.states,
        permissionSummary,
        localInterfaces,
        micFeature.audioSource,
        logBuffer.lines
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val status = values[2] as LinkServiceStatus
        val fallbackIfaces = values[5] as List<LocalNetworkInterface>
        MainUiState(
            host = values[0] as String,
            secret = values[1] as String,
            serviceStatus = status,
            featureStates = values[3] as Map<String, FeatureState>,
            permissionSummary = values[4] as PermissionSummary,
            localInterfaces = status.localInterfaces.ifEmpty { fallbackIfaces },
            micAudioSource = values[6] as MicAudioSource,
            logLines = values[7] as List<String>
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(
            permissionSummary = permissionSummary.value,
            localInterfaces = localInterfaces.value,
            logLines = logBuffer.lines.value
        )
    )

    init {
        viewModelScope.launch {
            val saved = repository.getDefaultDevice()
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
    }

    fun startService() {
        viewModelScope.launch {
            persistJob?.cancel()
            repository.saveHostAndSecret(hostInput.value.trim(), secretInput.value)
            logBuffer.i(TAG, "User tapped Start service")
            try {
                ContextCompat.startForegroundService(
                    appContext,
                    LinkService.createStartIntent(appContext, reason = "user")
                )
            } catch (t: Throwable) {
                logBuffer.e(TAG, "Failed to start LinkService", t)
            }
        }
    }

    fun stopService() {
        logBuffer.i(TAG, "User tapped Stop service")
        appContext.stopService(LinkService.createStopIntent(appContext))
    }

    fun startMic() {
        logBuffer.i(TAG, "User tapped Start Mic (activity_button)")
        try {
            ContextCompat.startForegroundService(
                appContext,
                LinkService.createStartMicIntent(appContext, reason = "activity_button")
            )
        } catch (t: Throwable) {
            logBuffer.e(TAG, "Failed to start Mic via LinkService", t)
        }
    }

    fun stopMic() {
        logBuffer.i(TAG, "User tapped Stop Mic")
        viewModelScope.launch {
            micFeature.stopLocal(trigger = "activity_button")
        }
    }

    fun toggleMicAudioSource() {
        val next = if (micFeature.audioSource.value == MicAudioSource.MIC) {
            MicAudioSource.VOICE_COMMUNICATION
        } else {
            MicAudioSource.MIC
        }
        micFeature.setAudioSource(next)
    }

    fun startPcAudio() {
        logBuffer.i(TAG, "User tapped Start PC Audio")
        viewModelScope.launch {
            pcAudioFeature.startLocal(trigger = "activity_button")
        }
    }

    fun stopPcAudio() {
        logBuffer.i(TAG, "User tapped Stop PC Audio")
        viewModelScope.launch {
            pcAudioFeature.stopLocal(trigger = "activity_button")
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
            logBuffer.i(TAG, "MediaProjection consent GRANTED; starting LinkService with mediaProjection FGS")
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

    fun stopPhoneAudio() {
        logBuffer.i(TAG, "User tapped Stop Phone Audio")
        viewModelScope.launch {
            phoneAudioFeature.stopLocal(trigger = "activity_button")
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
        return PermissionSummary(
            recordAudioGranted = mic,
            postNotificationsGranted = notif
        )
    }

    companion object {
        private const val TAG = "UI"
    }
}
