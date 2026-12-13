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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.phoneperiph.feature.FeatureOrchestrator
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.KeyboardFeature
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.MouseFeature
import com.phoneperiph.feature.PcAudioFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason
import com.phoneperiph.feature.formatFeatureStateShort
import com.phoneperiph.protocol.AudioParams
import com.phoneperiph.protocol.MouseEvent
import com.phoneperiph.protocol.SettingsDocument
import com.phoneperiph.protocol.SettingsPreset
import com.phoneperiph.service.LinkService
import com.phoneperiph.session.RttStats
import com.phoneperiph.session.SessionState
import com.phoneperiph.ui.AirMouseScreen
import com.phoneperiph.ui.KeyboardScreen
import com.phoneperiph.ui.MainUiState
import com.phoneperiph.ui.MainViewModel
import com.phoneperiph.ui.theme.PhonePeriphTheme
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
import kotlin.math.abs

private data class PendingUserActionIntent(
    val featureId: String,
    val reason: UserActionReason
)

private enum class AppScreen {
    HOME,
    AIR_MOUSE,
    KEYBOARD
}

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private var pendingMediaProjectionPrompt by mutableStateOf(false)
    private var pendingUserAction by mutableStateOf<PendingUserActionIntent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
        enableEdgeToEdge()
        setContent {
            PhonePeriphTheme {
                MainScreen(
                    pendingProjectionPrompt = pendingMediaProjectionPrompt,
                    onConsumeProjectionPrompt = { pendingMediaProjectionPrompt = false },
                    pendingUserAction = pendingUserAction,
                    onConsumeUserAction = { pendingUserAction = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(LinkService.EXTRA_REQUEST_MEDIA_PROJECTION, false)) {
            pendingMediaProjectionPrompt = true
            intent.removeExtra(LinkService.EXTRA_REQUEST_MEDIA_PROJECTION)
        }
        val actionFeature = intent.getStringExtra(LinkService.EXTRA_USER_ACTION_FEATURE)
        val actionReasonRaw = intent.getStringExtra(LinkService.EXTRA_USER_ACTION_REASON)
        if (!actionFeature.isNullOrBlank() && !actionReasonRaw.isNullOrBlank()) {
            val parsedReason = runCatching { UserActionReason.valueOf(actionReasonRaw) }.getOrNull()
            if (parsedReason != null) {
                pendingUserAction = PendingUserActionIntent(actionFeature, parsedReason)
            }
            intent.removeExtra(LinkService.EXTRA_USER_ACTION_FEATURE)
            intent.removeExtra(LinkService.EXTRA_USER_ACTION_REASON)
        }
    }
}

@Composable
private fun MainScreen(
    pendingProjectionPrompt: Boolean,
    onConsumeProjectionPrompt: () -> Unit,
    pendingUserAction: PendingUserActionIntent?,
    onConsumeUserAction: () -> Unit,
    viewModel: MainViewModel = viewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val mouseDebugState by viewModel.mouseDebugState.collectAsStateWithLifecycle()
    val keyboardModifiers by viewModel.keyboardModifiers.collectAsStateWithLifecycle()
    val keyboardTxStats by viewModel.keyboardTxStats.collectAsStateWithLifecycle()
    val onDemandLatencies by viewModel.onDemandStartLatencyMs.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var currentScreen by remember { mutableStateOf(AppScreen.HOME) }
    var mediaProjectionPromptInFlight by remember { mutableStateOf(false) }
    var autoPromptedConsentForCurrentNeeds by remember { mutableStateOf(false) }
    var autoRetriedMicForCurrentNeeds by remember { mutableStateOf(false) }
    var showPasteUriDialog by remember { mutableStateOf(false) }
    var pasteUriText by remember { mutableStateOf("") }
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsStateWithLifecycle()

    val startQrScan: () -> Unit = {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        val scanner = GmsBarcodeScanning.getClient(context, options)
        scanner.startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue
                if (!raw.isNullOrBlank()) {
                    viewModel.onPairingUriScanned(raw)
                } else {
                    viewModel.onQrScanError("Empty QR payload")
                }
            }
            .addOnCanceledListener {
                viewModel.onQrScanCancelled()
            }
            .addOnFailureListener { err ->
                viewModel.onQrScanError(err.localizedMessage ?: err.javaClass.simpleName)
            }
    }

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

    val launchPermissionsPrompt: () -> Unit = {
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        permissionLauncher.launch(perms)
    }

    val launchMediaProjectionConsent: (String) -> Unit = { trigger ->
        if (!state.permissionSummary.recordAudioGranted) {
            viewModel.logMediaProjectionBlockedNoMicPermission(trigger)
            launchPermissionsPrompt()
        } else if (!mediaProjectionPromptInFlight) {
            mediaProjectionPromptInFlight = true
            autoPromptedConsentForCurrentNeeds = true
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

    val handleUserAction: (String, UserActionReason) -> Unit = { featureId, reason ->
        when (reason) {
            UserActionReason.PERMISSION -> launchPermissionsPrompt()
            UserActionReason.MEDIA_PROJECTION_CONSENT -> launchMediaProjectionConsent("ui_action_button")
            UserActionReason.START_FROM_FOREGROUND -> viewModel.retryFeatureFromForeground(featureId)
        }
    }

    LaunchedEffect(pendingProjectionPrompt) {
        if (pendingProjectionPrompt) {
            onConsumeProjectionPrompt()
            launchMediaProjectionConsent("notification_action")
        }
    }

    LaunchedEffect(pendingUserAction) {
        val action = pendingUserAction ?: return@LaunchedEffect
        onConsumeUserAction()
        handleUserAction(action.featureId, action.reason)
    }

    val micNeedsFg = (state.featureStates[MicFeature.ID] as? FeatureState.NeedsUserAction)?.reason ==
        UserActionReason.START_FROM_FOREGROUND
    val phoneAudioNeedsConsent =
        (state.featureStates[PhoneAudioFeature.ID] as? FeatureState.NeedsUserAction)?.reason ==
            UserActionReason.MEDIA_PROJECTION_CONSENT

    LaunchedEffect(micNeedsFg) {
        if (!micNeedsFg) {
            autoRetriedMicForCurrentNeeds = false
        }
    }

    LaunchedEffect(phoneAudioNeedsConsent) {
        if (!phoneAudioNeedsConsent) {
            autoPromptedConsentForCurrentNeeds = false
        }
    }

    LaunchedEffect(lifecycleState) {
        val visible = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
        viewModel.setMainActivityResumed(visible)
        if (lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) {
            viewModel.refreshPermissions()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.setMainActivityResumed(false)
        }
    }

    LaunchedEffect(
        lifecycleState,
        state.serviceStatus.quickStartActive,
        micNeedsFg,
        phoneAudioNeedsConsent,
        mediaProjectionPromptInFlight,
    ) {
        if (!lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
        if (state.serviceStatus.quickStartActive) return@LaunchedEffect

        if (micNeedsFg && !autoRetriedMicForCurrentNeeds) {
            autoRetriedMicForCurrentNeeds = true
            viewModel.retryFeatureFromForeground(MicFeature.ID)
        }
        if (phoneAudioNeedsConsent &&
            !autoPromptedConsentForCurrentNeeds &&
            !mediaProjectionPromptInFlight
        ) {
            autoPromptedConsentForCurrentNeeds = true
            launchMediaProjectionConsent("foreground_auto")
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        when (currentScreen) {
            AppScreen.HOME -> {
                MainContent(
                    state = state,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(12.dp),
                    onHostChange = viewModel::onHostChange,
                    onSecretChange = viewModel::onSecretChange,
                    onGrantPermissions = launchPermissionsPrompt,
                    onStartService = {
                        viewModel.startService()
                        val needMicOrCast = state.settings.micEnabled || state.settings.phoneAudioEnabled
                        if (needMicOrCast && !state.permissionSummary.recordAudioGranted) {
                            launchPermissionsPrompt()
                        } else if (state.settings.phoneAudioEnabled && !viewModel.hasActiveMediaProjection()) {
                            launchMediaProjectionConsent("start_service")
                        }
                    },
                    onStopService = viewModel::stopService,
                    onAutoStartOnBootChange = viewModel::setAutoStartOnBoot,
                    onSetFeatureEnabled = viewModel::setFeatureEnabled,
                    onToggleMicSource = viewModel::toggleMicAudioSource,
                    onMicGainChange = viewModel::setMicGain,
                    onMouseSensitivityChange = viewModel::setMouseSensitivity,
                    onMouseDeadzoneChange = viewModel::setMouseDeadzone,
                    onApplyPreset = viewModel::applySettingsPreset,
                    onAudioCodecChange = viewModel::setAudioCodec,
                    onAudioFrameDurationChange = viewModel::setAudioFrameDurationMs,
                    onMicBitrateChange = viewModel::setMicBitrateKbps,
                    onAudioBitrateChange = viewModel::setAudioBitrateKbps,
                    onOpusComplexityChange = viewModel::setOpusComplexity,
                    onOpusFecChange = viewModel::setOpusFec,
                    onJitterTargetChange = viewModel::setJitterTargetMs,
                    onPreferUdpMediaChange = viewModel::setPreferUdpMedia,
                    onMousePollIntervalChange = viewModel::setMousePollIntervalMs,
                    onOpenAirMouse = { currentScreen = AppScreen.AIR_MOUSE },
                    onOpenKeyboard = { currentScreen = AppScreen.KEYBOARD },
                    onResolveUserAction = handleUserAction,
                    onRefreshInterfaces = viewModel::refreshNetworkInterfaces,
                    onOpenOverlaySettings = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(intent) }
                            .onFailure { err -> viewModel.logBatterySettingsError(err) }
                    },
                    onScanQr = startQrScan,
                    onOpenPasteUri = {
                        pasteUriText = ""
                        showPasteUriDialog = true
                    },
                    onClearPairing = viewModel::clearPairing,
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
            AppScreen.AIR_MOUSE -> {
                AirMouseScreen(
                    localState = state.featureStates[MouseFeature.ID] ?: FeatureState.Off,
                    remoteState = state.remoteFeatureStates[MouseFeature.ID] ?: FeatureState.Off,
                    startLatencyMs = onDemandLatencies[MouseFeature.ID],
                    rttMs = state.serviceStatus.rttStats.lastMs,
                    debugState = mouseDebugState,
                    onScreenStart = viewModel::onMouseScreenStart,
                    onScreenStop = viewModel::onMouseScreenStop,
                    onBack = { currentScreen = AppScreen.HOME },
                    onHoldToMoveChange = viewModel::setMouseHoldToMove,
                    onLeftButtonChange = { down -> viewModel.setMouseButton(MouseEvent.BUTTON_LEFT, down) },
                    onRightButtonChange = { down -> viewModel.setMouseButton(MouseEvent.BUTTON_RIGHT, down) },
                    onScrollDelta = viewModel::addMouseScroll,
                    onMappingChange = viewModel::updateMouseAxisMapping,
                    onSensitivityChange = viewModel::setMouseSensitivity,
                    onDeadzoneChange = viewModel::setMouseDeadzone,
                    modifier = Modifier.padding(innerPadding)
                )
            }
            AppScreen.KEYBOARD -> {
                KeyboardScreen(
                    localState = state.featureStates[KeyboardFeature.ID] ?: FeatureState.Off,
                    remoteState = state.remoteFeatureStates[KeyboardFeature.ID] ?: FeatureState.Off,
                    startLatencyMs = onDemandLatencies[KeyboardFeature.ID],
                    rttMs = state.serviceStatus.rttStats.lastMs,
                    modifiers = keyboardModifiers,
                    txStats = keyboardTxStats,
                    onScreenStart = viewModel::onKeyboardScreenStart,
                    onScreenStop = viewModel::onKeyboardScreenStop,
                    onBack = { currentScreen = AppScreen.HOME },
                    onToggleModifier = viewModel::toggleKeyboardModifier,
                    onSpecialKey = viewModel::onKeyboardSpecialKey,
                    onTextDiff = viewModel::onKeyboardTextDiff,
                    onEmptyBackspace = viewModel::onKeyboardBackspace,
                    modifier = Modifier.padding(innerPadding)
                )
            }
        }
    }

    if (showPasteUriDialog) {
        AlertDialog(
            onDismissRequest = { showPasteUriDialog = false },
            title = { Text("Paste Pairing URI") },
            text = {
                OutlinedTextField(
                    value = pasteUriText,
                    onValueChange = { pasteUriText = it },
                    label = { Text("phoneperiph://pair?...") },
                    singleLine = false,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = pasteUriText.trim()
                        showPasteUriDialog = false
                        if (trimmed.isNotEmpty()) {
                            viewModel.onPairingUriScanned(trimmed)
                        }
                    }
                ) {
                    Text("Pair")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPasteUriDialog = false }) {
                    Text("Cancel")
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
    onAutoStartOnBootChange: (Boolean) -> Unit,
    onSetFeatureEnabled: (String, Boolean) -> Unit,
    onToggleMicSource: () -> Unit,
    onMicGainChange: (Double) -> Unit,
    onMouseSensitivityChange: (Double) -> Unit,
    onMouseDeadzoneChange: (Double) -> Unit,
    onApplyPreset: (SettingsPreset) -> Unit,
    onAudioCodecChange: (String) -> Unit,
    onAudioFrameDurationChange: (Int) -> Unit,
    onMicBitrateChange: (Int) -> Unit,
    onAudioBitrateChange: (Int) -> Unit,
    onOpusComplexityChange: (Int) -> Unit,
    onOpusFecChange: (Boolean) -> Unit,
    onJitterTargetChange: (Int) -> Unit,
    onPreferUdpMediaChange: (Boolean) -> Unit,
    onMousePollIntervalChange: (Int) -> Unit,
    onOpenAirMouse: () -> Unit,
    onOpenKeyboard: () -> Unit,
    onResolveUserAction: (String, UserActionReason) -> Unit,
    onRefreshInterfaces: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onScanQr: () -> Unit,
    onOpenPasteUri: () -> Unit,
    onClearPairing: () -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    val featuresSummary = if (state.featureStates.isEmpty()) {
        "none"
    } else {
        state.featureStates.entries.sortedBy { it.key }.joinToString(", ") { (k, v) ->
            "$k=${formatFeatureStateShort(v)}"
        }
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

    val settings = state.settings
    val shortUpdatedBy = settings.updatedBy.ifBlank { "none" }.take(12)
    val pinShort = state.serviceStatus.pinnedFingerprintShort
        ?: state.pairingConfig.pinnedCertFingerprint.takeIf { it.isNotBlank() }?.take(12)
        ?: "none"
    val modeLabel = if (state.serviceStatus.running) {
        state.serviceStatus.connectionMode
    } else if (state.pairingConfig.pinnedCertFingerprint.isNotBlank()) {
        "Paired (${state.pairingConfig.pcName.ifBlank { "PC" }})"
    } else {
        "Unpaired"
    }
    val audioSummary = if (settings.audioCodec == AudioParams.CODEC_OPUS) {
        "opus ${settings.audioFrameDurationMs}ms ${settings.micBitrateKbps}/${settings.audioBitrateKbps}kbps c${settings.opusComplexity} fec=${if (settings.opusFec) "on" else "off"}"
    } else {
        "pcm16 ${settings.audioFrameDurationMs}ms"
    }
    val statusText = buildString {
        append(if (state.serviceStatus.running) "Service: RUNNING" else "Service: STOPPED")
        state.serviceStatus.listeningPort?.let { append(" (:$it)") }
        append(" | Mode: $modeLabel")
        append(" | FGS: ${state.serviceStatus.fgsType}")
        append(" | Uptime: ${state.serviceStatus.uptimeSeconds}s")
        append("\n")
        append("Session: $sessionSummary")
        state.serviceStatus.activeTransport?.let { append(" | Transport: $it") }
        append("\n")
        append("TLS: ${state.serviceStatus.tlsProtocol ?: "none"} (pin=$pinShort)")
        append(" | UDP: ${if (state.serviceStatus.udpActive) "ready" else "off"}")
        append(" | RTT(60s): $rttSummary")
        append("\n")
        append("Audio: $audioSummary | JB=${settings.jitterTargetMs}ms | Media=${if (settings.transportPreferUdpMedia) "UDP" else "TCP"} | Mouse=${settings.mousePollIntervalMs}ms")
        append("\n")
        append("IPs: $ifaceSummary")
        append("\n")
        append("Settings v${settings.version} (by $shortUpdatedBy) | Features: $featuresSummary")
        append("\n")
        append("Mic=${state.permissionSummary.recordAudioGranted}")
        append(" | Notif=${state.permissionSummary.postNotificationsGranted}")
        append(" | Overlay=${state.permissionSummary.overlayPermissionGranted}")
        append(" | BatOptIgnored=${state.serviceStatus.ignoringBatteryOptimizations}")
    }

    var qualityPanelExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.58f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 14.sp
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(6.dp)
            )

            // NeedsUserAction banners with the exact same action button as high-priority notifications
            for (featureId in FeatureOrchestrator.MANAGED_FEATURES) {
                val actionState = state.featureStates[featureId] as? FeatureState.NeedsUserAction ?: continue
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.errorContainer)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "$featureId: ${actionState.reason.name}",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = { onResolveUserAction(featureId, actionState.reason) }) {
                        Text(LinkService.userActionButtonLabel(actionState.reason), fontSize = 12.sp)
                    }
                }
            }

            // Three audio feature toggles + local/remote state
            FeatureToggleRow(
                label = "Mic",
                enabled = settings.micEnabled,
                localState = state.featureStates[MicFeature.ID] ?: FeatureState.Off,
                remoteState = state.remoteFeatureStates[MicFeature.ID] ?: FeatureState.Off,
                onCheckedChange = { onSetFeatureEnabled(MicFeature.ID, it) },
                trailing = {
                    OutlinedButton(onClick = onToggleMicSource) {
                        Text(if (settings.micSource == "MIC") "MIC" else "V_COMM", fontSize = 11.sp)
                    }
                    NumericSettingField(
                        label = "Gain",
                        value = settings.micGain,
                        onValueCommit = onMicGainChange,
                        modifier = Modifier.width(86.dp)
                    )
                }
            )

            FeatureToggleRow(
                label = "PC Audio",
                enabled = settings.pcAudioEnabled,
                localState = state.featureStates[PcAudioFeature.ID] ?: FeatureState.Off,
                remoteState = state.remoteFeatureStates[PcAudioFeature.ID] ?: FeatureState.Off,
                onCheckedChange = { onSetFeatureEnabled(PcAudioFeature.ID, it) }
            )

            FeatureToggleRow(
                label = "Phone Audio",
                enabled = settings.phoneAudioEnabled,
                localState = state.featureStates[PhoneAudioFeature.ID] ?: FeatureState.Off,
                remoteState = state.remoteFeatureStates[PhoneAudioFeature.ID] ?: FeatureState.Off,
                onCheckedChange = { onSetFeatureEnabled(PhoneAudioFeature.ID, it) }
            )

            // HID Screens (auto-start mouse/keyboard feature via screen lifecycle)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onOpenAirMouse,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Air Mouse", fontSize = 13.sp)
                }
                Button(
                    onClick = onOpenKeyboard,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Keyboard", fontSize = 13.sp)
                }
            }

            // Mouse numeric fields
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                NumericSettingField(
                    label = "Mouse Sensitivity",
                    value = settings.mouseSensitivity,
                    onValueCommit = onMouseSensitivityChange,
                    modifier = Modifier.weight(1f)
                )
                NumericSettingField(
                    label = "Mouse Deadzone",
                    value = settings.mouseDeadzone,
                    onValueCommit = onMouseDeadzoneChange,
                    modifier = Modifier.weight(1f)
                )
            }

            // Collapsible Quality & Latency Settings panel (synced with PC)
            QualityAndLatencySection(
                settings = settings,
                expanded = qualityPanelExpanded,
                onToggleExpand = { qualityPanelExpanded = !qualityPanelExpanded },
                onApplyPreset = onApplyPreset,
                onAudioCodecChange = onAudioCodecChange,
                onAudioFrameDurationChange = onAudioFrameDurationChange,
                onMicBitrateChange = onMicBitrateChange,
                onAudioBitrateChange = onAudioBitrateChange,
                onOpusComplexityChange = onOpusComplexityChange,
                onOpusFecChange = onOpusFecChange,
                onJitterTargetChange = onJitterTargetChange,
                onPreferUdpMediaChange = onPreferUdpMediaChange,
                onMousePollIntervalChange = onMousePollIntervalChange
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = state.host,
                    onValueChange = onHostChange,
                    label = { Text("Host") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = state.secret,
                    onValueChange = onSecretChange,
                    label = { Text("Secret") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onGrantPermissions,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Permissions", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = onOpenOverlaySettings,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Overlay", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = onOpenBatterySettings,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Battery", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = onRefreshInterfaces,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("IPs", fontSize = 11.sp)
                }
            }

            // QR Pairing + Paste URI + Clear Pairing
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onScanQr,
                    modifier = Modifier.weight(1.4f)
                ) {
                    Text("Scan QR to Pair", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = onOpenPasteUri,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Paste URI", fontSize = 12.sp)
                }
                if (state.pairingConfig.pinnedCertFingerprint.isNotBlank()) {
                    OutlinedButton(
                        onClick = onClearPairing,
                        modifier = Modifier.weight(0.9f)
                    ) {
                        Text("Unpair", fontSize = 12.sp)
                    }
                }
            }

            state.pairingMessage?.let { msg ->
                Text(
                    text = msg,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Switch(
                    checked = state.autoStartOnBoot,
                    onCheckedChange = onAutoStartOnBootChange
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "Start on phone boot", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                    Text(
                        text = "Off by default; use Quick Settings tile for 1-tap connect",
                        fontSize = 10.sp,
                        lineHeight = 12.sp
                    )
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
                .weight(0.42f)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QualityAndLatencySection(
    settings: SettingsDocument,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onApplyPreset: (SettingsPreset) -> Unit,
    onAudioCodecChange: (String) -> Unit,
    onAudioFrameDurationChange: (Int) -> Unit,
    onMicBitrateChange: (Int) -> Unit,
    onAudioBitrateChange: (Int) -> Unit,
    onOpusComplexityChange: (Int) -> Unit,
    onOpusFecChange: (Boolean) -> Unit,
    onJitterTargetChange: (Int) -> Unit,
    onPreferUdpMediaChange: (Boolean) -> Unit,
    onMousePollIntervalChange: (Int) -> Unit,
) {
    val isOpus = settings.audioCodec == AudioParams.CODEC_OPUS
    val summary = "${settings.audioCodec} ${settings.audioFrameDurationMs}ms | JB=${settings.jitterTargetMs}ms | ${if (settings.transportPreferUdpMedia) "UDP" else "TCP"} | Mouse=${settings.mousePollIntervalMs}ms"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Quality & Latency Settings",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                Text(
                    text = summary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    lineHeight = 12.sp
                )
            }
            TextButton(onClick = onToggleExpand) {
                Text(if (expanded) "Hide" else "Tune", fontSize = 12.sp)
            }
        }

        if (expanded) {
            Text(text = "Presets", fontSize = 11.sp, fontWeight = FontWeight.Medium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CompactChoiceButton(
                    label = "Low Lat",
                    selected = false,
                    onClick = { onApplyPreset(SettingsPreset.LOW_LATENCY) },
                    modifier = Modifier.weight(1f)
                )
                CompactChoiceButton(
                    label = "Balanced",
                    selected = false,
                    onClick = { onApplyPreset(SettingsPreset.BALANCED) },
                    modifier = Modifier.weight(1f)
                )
                CompactChoiceButton(
                    label = "HQ",
                    selected = false,
                    onClick = { onApplyPreset(SettingsPreset.HIGH_QUALITY) },
                    modifier = Modifier.weight(1f)
                )
                CompactChoiceButton(
                    label = "PCM16",
                    selected = false,
                    onClick = { onApplyPreset(SettingsPreset.LOSSLESS_PCM16) },
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "Codec:", fontSize = 11.sp, modifier = Modifier.width(48.dp))
                CompactChoiceButton(
                    label = "Opus",
                    selected = isOpus,
                    onClick = { onAudioCodecChange(AudioParams.CODEC_OPUS) },
                    modifier = Modifier.weight(1f)
                )
                CompactChoiceButton(
                    label = "PCM16",
                    selected = !isOpus,
                    onClick = { onAudioCodecChange(AudioParams.CODEC_PCM16) },
                    modifier = Modifier.weight(1f)
                )
                Text(text = "Media:", fontSize = 11.sp)
                CompactChoiceButton(
                    label = "UDP",
                    selected = settings.transportPreferUdpMedia,
                    onClick = { onPreferUdpMediaChange(true) },
                    modifier = Modifier.weight(0.9f)
                )
                CompactChoiceButton(
                    label = "TCP",
                    selected = !settings.transportPreferUdpMedia,
                    onClick = { onPreferUdpMediaChange(false) },
                    modifier = Modifier.weight(0.9f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "Frame:", fontSize = 11.sp, modifier = Modifier.width(48.dp))
                for (ms in listOf(10, 20, 40)) {
                    CompactChoiceButton(
                        label = "${ms}ms",
                        selected = settings.audioFrameDurationMs == ms,
                        onClick = { onAudioFrameDurationChange(ms) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "Mouse:", fontSize = 11.sp, modifier = Modifier.width(48.dp))
                for (ms in listOf(4, 8, 16)) {
                    CompactChoiceButton(
                        label = "${ms}ms",
                        selected = settings.mousePollIntervalMs == ms,
                        onClick = { onMousePollIntervalChange(ms) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            if (isOpus) {
                Text(text = "Mic Bitrate (kbps)", fontSize = 11.sp, fontWeight = FontWeight.Medium)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for (kbps in listOf(24, 32, 48, 64, 96, 128)) {
                        CompactChoiceButton(
                            label = "$kbps",
                            selected = settings.micBitrateKbps == kbps,
                            onClick = { onMicBitrateChange(kbps) }
                        )
                    }
                }

                Text(text = "Stereo Audio Bitrate (kbps)", fontSize = 11.sp, fontWeight = FontWeight.Medium)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for (kbps in listOf(64, 96, 128, 192, 256)) {
                        CompactChoiceButton(
                            label = "$kbps",
                            selected = settings.audioBitrateKbps == kbps,
                            onClick = { onAudioBitrateChange(kbps) }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Jitter: ${settings.jitterTargetMs}ms",
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = {
                        onJitterTargetChange((settings.jitterTargetMs - 10).coerceAtLeast(SettingsDocument.MIN_JITTER_TARGET_MS))
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) {
                    Text("-10", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = {
                        onJitterTargetChange((settings.jitterTargetMs + 10).coerceAtMost(SettingsDocument.MAX_JITTER_TARGET_MS))
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) {
                    Text("+10", fontSize = 11.sp)
                }
            }

            if (isOpus) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Opus Complexity: ${settings.opusComplexity}",
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            onOpusComplexityChange((settings.opusComplexity - 1).coerceAtLeast(SettingsDocument.MIN_OPUS_COMPLEXITY))
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) {
                        Text("-1", fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            onOpusComplexityChange((settings.opusComplexity + 1).coerceAtMost(SettingsDocument.MAX_OPUS_COMPLEXITY))
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) {
                        Text("+1", fontSize = 11.sp)
                    }
                    Text(text = "FEC", fontSize = 11.sp)
                    Switch(
                        checked = settings.opusFec,
                        onCheckedChange = onOpusFecChange
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactChoiceButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (selected) {
        Button(
            onClick = onClick,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = modifier
        ) {
            Text(label, fontSize = 11.sp, maxLines = 1)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = modifier
        ) {
            Text(label, fontSize = 11.sp, maxLines = 1)
        }
    }
}

@Composable
private fun FeatureToggleRow(
    label: String,
    enabled: Boolean,
    localState: FeatureState,
    remoteState: FeatureState,
    onCheckedChange: (Boolean) -> Unit,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Switch(
            checked = enabled,
            onCheckedChange = onCheckedChange
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, fontWeight = FontWeight.Medium, fontSize = 13.sp)
            Text(
                text = "L:${formatFeatureStateShort(localState)} | R:${formatFeatureStateShort(remoteState)}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                lineHeight = 12.sp
            )
        }
        trailing?.invoke()
    }
}

@Composable
private fun NumericSettingField(
    label: String,
    value: Double,
    onValueCommit: (Double) -> Unit,
    modifier: Modifier = Modifier
) {
    var text by remember { mutableStateOf(formatDoubleCompact(value)) }

    LaunchedEffect(value) {
        val currentParsed = text.toDoubleOrNull()
        if (currentParsed == null || abs(currentParsed - value) > 1e-4) {
            text = formatDoubleCompact(value)
        }
    }

    OutlinedTextField(
        value = text,
        onValueChange = { next ->
            text = next
            val parsed = next.toDoubleOrNull()
            if (parsed != null && !next.endsWith(".") && abs(parsed - value) > 1e-4) {
                onValueCommit(parsed)
            }
        },
        label = { Text(label, fontSize = 11.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier
    )
}

private fun formatDoubleCompact(value: Double): String {
    val formatted = String.format(Locale.US, "%.3f", value)
    return formatted.trimEnd('0').trimEnd('.')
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
