package com.phoneperiph

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.service.LinkService
import com.phoneperiph.session.RttStats
import com.phoneperiph.session.SessionState
import com.phoneperiph.ui.MainUiState
import com.phoneperiph.ui.MainViewModel
import com.phoneperiph.ui.theme.PhonePeriphTheme
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private var pendingMediaProjectionPrompt by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleProjectionPromptIntent(intent)
        enableEdgeToEdge()
        setContent {
            PhonePeriphTheme {
                MainScreen(
                    pendingProjectionPrompt = pendingMediaProjectionPrompt,
                    onConsumeProjectionPrompt = { pendingMediaProjectionPrompt = false }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleProjectionPromptIntent(intent)
    }

    private fun handleProjectionPromptIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(LinkService.EXTRA_REQUEST_MEDIA_PROJECTION, false) == true) {
            pendingMediaProjectionPrompt = true
            intent.removeExtra(LinkService.EXTRA_REQUEST_MEDIA_PROJECTION)
        }
    }
}

@Composable
private fun MainScreen(
    pendingProjectionPrompt: Boolean,
    onConsumeProjectionPrompt: () -> Unit,
    viewModel: MainViewModel = viewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var mediaProjectionPromptInFlight by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        viewModel.onPermissionsResult(results)
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        mediaProjectionPromptInFlight = false
        viewModel.onMediaProjectionConsentResult(result.resultCode, result.data)
    }

    val launchMediaProjectionConsent: (String) -> Unit = { trigger ->
        if (!state.permissionSummary.recordAudioGranted) {
            viewModel.logMediaProjectionBlockedNoMicPermission(trigger)
            if (trigger == "activity_button" || trigger == "notification_action") {
                val perms = buildList {
                    add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.toTypedArray()
                permissionLauncher.launch(perms)
            }
        } else if (!mediaProjectionPromptInFlight) {
            mediaProjectionPromptInFlight = true
            viewModel.onMediaProjectionConsentRequested(trigger)
            val mgr = context.getSystemService(MediaProjectionManager::class.java)
            if (mgr != null) {
                val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                } else {
                    mgr.createScreenCaptureIntent()
                }
                mediaProjectionLauncher.launch(captureIntent)
            } else {
                mediaProjectionPromptInFlight = false
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.phoneAudioConsentRequests.collect { trigger ->
            launchMediaProjectionConsent(trigger)
        }
    }

    LaunchedEffect(pendingProjectionPrompt) {
        if (pendingProjectionPrompt) {
            onConsumeProjectionPrompt()
            launchMediaProjectionConsent("notification_action")
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        MainContent(
            state = state,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(12.dp),
            onHostChange = viewModel::onHostChange,
            onSecretChange = viewModel::onSecretChange,
            onGrantPermissions = {
                val perms = buildList {
                    add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.toTypedArray()
                permissionLauncher.launch(perms)
            },
            onStartService = viewModel::startService,
            onStopService = viewModel::stopService,
            onStartMic = viewModel::startMic,
            onStopMic = viewModel::stopMic,
            onToggleMicSource = viewModel::toggleMicAudioSource,
            onStartPcAudio = viewModel::startPcAudio,
            onStopPcAudio = viewModel::stopPcAudio,
            onStartPhoneAudio = { launchMediaProjectionConsent("activity_button") },
            onStopPhoneAudio = viewModel::stopPhoneAudio,
            onRefreshInterfaces = viewModel::refreshNetworkInterfaces,
            onOpenBatterySettings = {
                val appInfoIntent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

                val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

                runCatching {
                    viewModel.logBatterySettingsAction("ACTION_APPLICATION_DETAILS_SETTINGS")
                    context.startActivity(appInfoIntent)
                }.recoverCatching {
                    viewModel.logBatterySettingsAction("ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS")
                    context.startActivity(fallbackIntent)
                }.onFailure { err ->
                    viewModel.logBatterySettingsError(err)
                }
            }
        )
    }
}

@Composable
private fun MainContent(
    state: MainUiState,
    modifier: Modifier = Modifier,
    onHostChange: (String) -> Unit,
    onSecretChange: (String) -> Unit,
    onGrantPermissions: () -> Unit,
    onStartService: () -> Unit,
    onStopService: () -> Unit,
    onStartMic: () -> Unit,
    onStopMic: () -> Unit,
    onToggleMicSource: () -> Unit,
    onStartPcAudio: () -> Unit,
    onStopPcAudio: () -> Unit,
    onStartPhoneAudio: () -> Unit,
    onStopPhoneAudio: () -> Unit,
    onRefreshInterfaces: () -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    val featuresSummary = if (state.featureStates.isEmpty()) {
        "none"
    } else {
        state.featureStates.entries.joinToString(", ") { (k, v) -> "$k=${formatFeatureState(v)}" }
    }

    val sessionSummary = formatSessionState(state.serviceStatus.sessionState, state.serviceStatus.peerEndpoint)
    val rttSummary = formatRttStats(state.serviceStatus.rttStats)
    val ifaceSummary = if (state.localInterfaces.isEmpty()) {
        "none"
    } else {
        state.localInterfaces.joinToString(", ") { iface ->
            val tag = if (iface.isUsbTether) " [USB]" else ""
            "${iface.name}: ${iface.ipv4Address}$tag"
        }
    }

    val statusText = buildString {
        append(if (state.serviceStatus.running) "Service: RUNNING" else "Service: STOPPED")
        state.serviceStatus.listeningPort?.let { append(" (:$it)") }
        append(" | FGS: ${state.serviceStatus.fgsType}")
        append(" | Uptime: ${state.serviceStatus.uptimeSeconds}s")
        append("\n")
        append("Session: $sessionSummary")
        state.serviceStatus.activeTransport?.let { append(" | Transport: $it") }
        append("\n")
        append("mDNS: ${state.serviceStatus.mdnsServiceName ?: "inactive"} | RTT(60s): $rttSummary")
        append("\n")
        append("IPs: $ifaceSummary")
        append("\n")
        append("WifiLock: ${state.serviceStatus.wifiLockHeld} | WakeLock: ${state.serviceStatus.wakeLockHeld}")
        append(" | Features: $featuresSummary")
        append("\n")
        append("Mic=${state.permissionSummary.recordAudioGranted}")
        append(" | Notif=${state.permissionSummary.postNotificationsGranted}")
        append(" | BatOptIgnored=${state.serviceStatus.ignoringBatteryOptimizations}")
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp
            ),
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(8.dp)
        )

        OutlinedTextField(
            value = state.host,
            onValueChange = onHostChange,
            label = { Text("Host") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = state.secret,
            onValueChange = onSecretChange,
            label = { Text("Secret") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onGrantPermissions,
                modifier = Modifier.weight(1f)
            ) {
                Text("Grant permissions")
            }
            OutlinedButton(
                onClick = onOpenBatterySettings,
                modifier = Modifier.weight(1f)
            ) {
                Text("Open battery settings")
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onStartService,
                modifier = Modifier.weight(1f)
            ) {
                Text("Start service")
            }
            OutlinedButton(
                onClick = onStopService,
                modifier = Modifier.weight(1f)
            ) {
                Text("Stop service")
            }
            OutlinedButton(
                onClick = onRefreshInterfaces
            ) {
                Text("Refresh IPs")
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onStartMic,
                modifier = Modifier.weight(1f)
            ) {
                Text("Start Mic")
            }
            OutlinedButton(
                onClick = onStopMic,
                modifier = Modifier.weight(1f)
            ) {
                Text("Stop Mic")
            }
            OutlinedButton(
                onClick = onToggleMicSource
            ) {
                Text(if (state.micAudioSource.name == "MIC") "Src: MIC" else "Src: VOICE_COMM")
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onStartPcAudio,
                modifier = Modifier.weight(1f)
            ) {
                Text("Start PC Audio")
            }
            OutlinedButton(
                onClick = onStopPcAudio,
                modifier = Modifier.weight(1f)
            ) {
                Text("Stop PC Audio")
            }
        }

        val phoneAudioNeedsConsent = state.featureStates[PhoneAudioFeature.ID] is FeatureState.NeedsUserAction
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onStartPhoneAudio,
                modifier = Modifier.weight(1f)
            ) {
                Text(if (phoneAudioNeedsConsent) "Grant & Cast Phone Audio" else "Start Phone Audio")
            }
            OutlinedButton(
                onClick = onStopPhoneAudio,
                modifier = Modifier.weight(1f)
            ) {
                Text("Stop Phone Audio")
            }
        }

        HorizontalDivider()

        Text(
            text = "Log (${state.logLines.size}/2000)",
            style = MaterialTheme.typography.labelMedium
        )

        val listState = rememberLazyListState()
        LaunchedEffect(state.logLines.size) {
            if (state.logLines.isNotEmpty()) {
                listState.scrollToItem(state.logLines.lastIndex)
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .padding(6.dp)
        ) {
            itemsIndexed(state.logLines) { _, line ->
                Text(
                    text = line,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.padding(vertical = 1.dp)
                )
            }
        }
    }
}

private fun formatFeatureState(state: FeatureState): String = when (state) {
    FeatureState.Off -> "Off"
    FeatureState.Starting -> "Starting"
    FeatureState.Active -> "Active"
    is FeatureState.NeedsUserAction -> "NeedsUserAction(${state.reason})"
    is FeatureState.Error -> "Error(${state.msg})"
}

private fun formatSessionState(state: SessionState, peerEndpoint: String?): String = when (state) {
    SessionState.Idle -> "Idle"
    SessionState.Handshaking -> "Handshaking"
    is SessionState.Authenticated -> {
        val ep = peerEndpoint?.let { " @$it" } ?: ""
        "Authenticated(${state.peerName}$ep)"
    }
    is SessionState.Closed -> "Closed(${state.reason})"
}

private fun formatRttStats(stats: RttStats): String {
    if (stats.sampleCount60s == 0) return "no samples"
    return String.format(
        Locale.US,
        "last=%.1fms ewma=%.1fms p50=%.1fms p95=%.1fms (n=%d)",
        stats.lastMs ?: 0.0,
        stats.ewmaMs ?: 0.0,
        stats.p50Ms ?: 0.0,
        stats.p95Ms ?: 0.0,
        stats.sampleCount60s
    )
}
