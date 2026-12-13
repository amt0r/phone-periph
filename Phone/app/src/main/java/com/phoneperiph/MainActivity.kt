package com.phoneperiph

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.KeyboardFeature
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.MouseFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason
import com.phoneperiph.protocol.MouseEvent
import com.phoneperiph.service.LinkService
import com.phoneperiph.service.PhonePeriphTileService
import com.phoneperiph.ui.AirMouseScreen
import com.phoneperiph.ui.HomeScreen
import com.phoneperiph.ui.KeyboardScreen
import com.phoneperiph.ui.LogsScreen
import com.phoneperiph.ui.MainViewModel
import com.phoneperiph.ui.OnboardingScreen
import com.phoneperiph.ui.PairingScreen
import com.phoneperiph.ui.PastePairingUriDialog
import com.phoneperiph.ui.SettingsScreen
import com.phoneperiph.ui.theme.PhonePeriphTheme
import dagger.hilt.android.AndroidEntryPoint

private data class PendingUserActionIntent(
    val featureId: String,
    val reason: UserActionReason
)

private enum class AppScreen {
    MAIN,
    SETTINGS,
    LOGS,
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
                PhonePeriphRoot(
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
private fun PhonePeriphRoot(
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
    val activity = context as? Activity

    var currentScreen by remember { mutableStateOf(AppScreen.MAIN) }
    var mediaProjectionPromptInFlight by remember { mutableStateOf(false) }
    var autoPromptedConsentForCurrentNeeds by remember { mutableStateOf(false) }
    var autoRetriedMicForCurrentNeeds by remember { mutableStateOf(false) }
    var showPasteUriDialog by remember { mutableStateOf(false) }
    var pasteUriText by remember { mutableStateOf("") }
    var showAppSettingsDialogFor by remember { mutableStateOf<String?>(null) }
    var tileAddedThisSession by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsStateWithLifecycle()

    val startQrScan: () -> Unit = {
        viewModel.clearPairingMessage()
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

    val openAppSettings: () -> Unit = {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { err -> viewModel.logBatterySettingsError(err) }
    }

    val requestSingleOrAllPermissions: (Boolean, Boolean) -> Unit = { wantMic, wantNotif ->
        val permsToRequest = ArrayList<String>()
        var permanentlyDeniedLabel: String? = null

        if (wantMic && !state.permissionSummary.recordAudioGranted) {
            val blocked = state.permissionSummary.micPermissionRequestedBefore &&
                activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
            if (blocked) {
                permanentlyDeniedLabel = "Microphone"
            } else {
                permsToRequest.add(Manifest.permission.RECORD_AUDIO)
            }
        }

        if (wantNotif &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !state.permissionSummary.postNotificationsGranted
        ) {
            val blocked = state.permissionSummary.notifPermissionRequestedBefore &&
                activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)
            if (blocked && permanentlyDeniedLabel == null) {
                permanentlyDeniedLabel = "Notifications"
            } else if (!blocked) {
                permsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permsToRequest.isNotEmpty()) {
            permissionLauncher.launch(permsToRequest.toTypedArray())
        } else if (permanentlyDeniedLabel != null) {
            showAppSettingsDialogFor = permanentlyDeniedLabel
        }
    }

    val launchAllMissingPermissions: () -> Unit = {
        requestSingleOrAllPermissions(true, true)
    }

    val launchMediaProjectionConsent: (String) -> Unit = { trigger ->
        if (!state.permissionSummary.recordAudioGranted) {
            viewModel.logMediaProjectionBlockedNoMicPermission(trigger)
            requestSingleOrAllPermissions(true, false)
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
            UserActionReason.PERMISSION -> requestSingleOrAllPermissions(true, false)
            UserActionReason.MEDIA_PROJECTION_CONSENT -> launchMediaProjectionConsent("ui_action_button")
            UserActionReason.START_FROM_FOREGROUND -> viewModel.retryFeatureFromForeground(featureId)
        }
    }

    val requestAddQuickSettingsTile: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = context.getSystemService(StatusBarManager::class.java)
            sbm?.requestAddTileService(
                ComponentName(context, PhonePeriphTileService::class.java),
                context.getString(R.string.qs_tile_label),
                Icon.createWithResource(context, R.drawable.ic_qs_phoneperiph),
                context.mainExecutor
            ) { resultCode ->
                if (resultCode == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                    resultCode == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                ) {
                    tileAddedThisSession = true
                }
            }
        }
    }

    val openOverlaySettings: () -> Unit = {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { err -> viewModel.logBatterySettingsError(err) }
    }

    val openBatterySettings: () -> Unit = {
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
        if (!micNeedsFg) autoRetriedMicForCurrentNeeds = false
    }

    LaunchedEffect(phoneAudioNeedsConsent) {
        if (!phoneAudioNeedsConsent) autoPromptedConsentForCurrentNeeds = false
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

    if (currentScreen == AppScreen.SETTINGS) {
        BackHandler { currentScreen = AppScreen.MAIN }
    } else if (currentScreen == AppScreen.LOGS) {
        BackHandler { currentScreen = AppScreen.SETTINGS }
    }

    when (currentScreen) {
        AppScreen.MAIN -> {
            if (!state.initialConfigLoaded) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (!state.onboardingCompleted && !state.isPaired) {
                OnboardingScreen(
                    permissions = state.permissionSummary,
                    tileAddedThisSession = tileAddedThisSession,
                    onRequestNotifications = { requestSingleOrAllPermissions(false, true) },
                    onRequestMicrophone = { requestSingleOrAllPermissions(true, false) },
                    onRequestAddTile = requestAddQuickSettingsTile,
                    onOpenBatterySettings = openBatterySettings,
                    onContinue = viewModel::completeOnboarding,
                )
            } else if (!state.isPaired) {
                PairingScreen(
                    pairingMessage = state.pairingMessage,
                    onScanQr = startQrScan,
                    onOpenPasteUri = {
                        pasteUriText = ""
                        showPasteUriDialog = true
                    },
                    onOpenSettings = { currentScreen = AppScreen.SETTINGS },
                )
            } else {
                HomeScreen(
                    state = state,
                    onStartService = {
                        viewModel.startService()
                        val needMicOrCast = state.settings.micEnabled || state.settings.phoneAudioEnabled
                        if (needMicOrCast && !state.permissionSummary.recordAudioGranted) {
                            requestSingleOrAllPermissions(true, false)
                        } else if (state.settings.phoneAudioEnabled && !viewModel.hasActiveMediaProjection()) {
                            launchMediaProjectionConsent("start_service")
                        }
                    },
                    onStopService = viewModel::stopService,
                    onToggleAudioFeature = { featureId, enabled ->
                        viewModel.setFeatureEnabled(featureId, enabled)
                        if (enabled && (featureId == MicFeature.ID || featureId == PhoneAudioFeature.ID)) {
                            if (!state.permissionSummary.recordAudioGranted) {
                                requestSingleOrAllPermissions(true, false)
                            } else if (featureId == PhoneAudioFeature.ID &&
                                state.isConnected &&
                                !viewModel.hasActiveMediaProjection()
                            ) {
                                launchMediaProjectionConsent("toggle_phone_audio")
                            }
                        }
                    },
                    onResolveUserAction = handleUserAction,
                    onOpenAirMouse = { currentScreen = AppScreen.AIR_MOUSE },
                    onOpenKeyboard = { currentScreen = AppScreen.KEYBOARD },
                    onOpenSettings = { currentScreen = AppScreen.SETTINGS },
                )
            }
        }

        AppScreen.SETTINGS -> {
            SettingsScreen(
                state = state,
                onBack = { currentScreen = AppScreen.MAIN },
                onOpenLogs = { currentScreen = AppScreen.LOGS },
                onScanQr = startQrScan,
                onOpenPasteUri = {
                    pasteUriText = ""
                    showPasteUriDialog = true
                },
                onClearPairing = {
                    viewModel.clearPairing()
                    currentScreen = AppScreen.MAIN
                },
                onAutoStartOnBootChange = viewModel::setAutoStartOnBoot,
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
                onRequestPermissions = launchAllMissingPermissions,
                onOpenOverlaySettings = openOverlaySettings,
                onOpenBatterySettings = openBatterySettings,
                onRequestAddTile = requestAddQuickSettingsTile,
                onRefreshInterfaces = viewModel::refreshNetworkInterfaces,
                onHostChange = viewModel::onHostChange,
                onSecretChange = viewModel::onSecretChange,
            )
        }

        AppScreen.LOGS -> {
            LogsScreen(
                logLines = state.logLines,
                onCopyAll = viewModel::getFormattedLogsText,
                onBack = { currentScreen = AppScreen.SETTINGS },
            )
        }

        AppScreen.AIR_MOUSE -> {
            AirMouseScreen(
                connected = state.isConnected,
                localState = state.featureStates[MouseFeature.ID] ?: FeatureState.Off,
                remoteState = state.remoteFeatureStates[MouseFeature.ID] ?: FeatureState.Off,
                startLatencyMs = onDemandLatencies[MouseFeature.ID],
                rttMs = state.serviceStatus.rttStats.lastMs,
                debugState = mouseDebugState,
                onScreenStart = viewModel::onMouseScreenStart,
                onScreenStop = viewModel::onMouseScreenStop,
                onBack = { currentScreen = AppScreen.MAIN },
                onHoldToMoveChange = viewModel::setMouseHoldToMove,
                onLeftButtonChange = { down -> viewModel.setMouseButton(MouseEvent.BUTTON_LEFT, down) },
                onRightButtonChange = { down -> viewModel.setMouseButton(MouseEvent.BUTTON_RIGHT, down) },
                onScrollDelta = viewModel::addMouseScroll,
                onMappingChange = viewModel::updateMouseAxisMapping,
                onSensitivityChange = viewModel::setMouseSensitivity,
                onDeadzoneChange = viewModel::setMouseDeadzone,
            )
        }

        AppScreen.KEYBOARD -> {
            KeyboardScreen(
                connected = state.isConnected,
                localState = state.featureStates[KeyboardFeature.ID] ?: FeatureState.Off,
                remoteState = state.remoteFeatureStates[KeyboardFeature.ID] ?: FeatureState.Off,
                modifiers = keyboardModifiers,
                txStats = keyboardTxStats,
                onScreenStart = viewModel::onKeyboardScreenStart,
                onScreenStop = viewModel::onKeyboardScreenStop,
                onBack = { currentScreen = AppScreen.MAIN },
                onToggleModifier = viewModel::toggleKeyboardModifier,
                onSpecialKey = viewModel::onKeyboardSpecialKey,
                onTextDiff = viewModel::onKeyboardTextDiff,
                onEmptyBackspace = viewModel::onKeyboardBackspace,
            )
        }
    }

    if (showPasteUriDialog) {
        PastePairingUriDialog(
            value = pasteUriText,
            onValueChange = { pasteUriText = it },
            onConfirm = {
                val trimmed = pasteUriText.trim()
                showPasteUriDialog = false
                if (trimmed.isNotEmpty()) {
                    viewModel.onPairingUriScanned(trimmed)
                }
            },
            onDismiss = { showPasteUriDialog = false },
        )
    }

    showAppSettingsDialogFor?.let { permName ->
        AlertDialog(
            onDismissRequest = { showAppSettingsDialogFor = null },
            title = { Text("$permName permission required") },
            text = {
                Text(
                    "Android blocked the permission prompt because it was previously denied. " +
                        "Open App Settings and allow $permName to enable this feature."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showAppSettingsDialogFor = null
                        openAppSettings()
                    }
                ) {
                    Text("Open Settings")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAppSettingsDialogFor = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}
