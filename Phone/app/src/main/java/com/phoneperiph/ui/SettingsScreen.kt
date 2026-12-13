package com.phoneperiph.ui

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneperiph.feature.FeatureOrchestrator
import com.phoneperiph.feature.formatFeatureStateShort
import com.phoneperiph.protocol.AudioParams
import com.phoneperiph.protocol.SettingsDocument
import com.phoneperiph.protocol.SettingsPreset
import com.phoneperiph.session.RttStats
import com.phoneperiph.session.SessionState
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    onBack: () -> Unit,
    onOpenLogs: () -> Unit,
    onScanQr: () -> Unit,
    onOpenPasteUri: () -> Unit,
    onClearPairing: () -> Unit,
    onAutoStartOnBootChange: (Boolean) -> Unit,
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
    onRequestPermissions: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onRequestAddTile: () -> Unit,
    onRefreshInterfaces: () -> Unit,
    onHostChange: (String) -> Unit,
    onSecretChange: (String) -> Unit,
) {
    var showUnpairConfirm by remember { mutableStateOf(false) }
    var advancedQualityExpanded by remember { mutableStateOf(false) }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
    var manualHostExpanded by remember { mutableStateOf(false) }

    val settings = state.settings
    val isOpus = settings.audioCodec == AudioParams.CODEC_OPUS

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Connection & Pairing
            SettingsSectionCard(title = "Connection & Pairing") {
                if (state.isPaired) {
                    val pinShort = state.pairingConfig.pinnedCertFingerprint.take(12)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = state.pairingConfig.pcName.ifBlank { "Paired PC" },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Certificate pin: $pinShort...",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        StatusPill(text = "Paired", tone = FeatureStatusTone.ACTIVE)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onScanQr,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Re-pair")
                        }
                        OutlinedButton(
                            onClick = { showUnpairConfirm = true },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Unpair")
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onScanQr,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Scan QR")
                        }
                        OutlinedButton(
                            onClick = onOpenPasteUri,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Paste URI")
                        }
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Start on phone boot",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = "Keep off by default; use the Quick Settings tile for 1-tap connect",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.autoStartOnBoot,
                        onCheckedChange = onAutoStartOnBootChange,
                    )
                }
            }

            // 2. Quality & Latency (Synced with PC)
            SettingsSectionCard(title = "Audio Quality & Latency (Synced)") {
                Text(
                    text = "Quick presets",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val activePreset = detectActivePreset(settings)
                    PresetChip("Low Latency", activePreset == SettingsPreset.LOW_LATENCY) {
                        onApplyPreset(SettingsPreset.LOW_LATENCY)
                    }
                    PresetChip("Balanced", activePreset == SettingsPreset.BALANCED) {
                        onApplyPreset(SettingsPreset.BALANCED)
                    }
                    PresetChip("High Quality", activePreset == SettingsPreset.HIGH_QUALITY) {
                        onApplyPreset(SettingsPreset.HIGH_QUALITY)
                    }
                    PresetChip("Lossless PCM16", activePreset == SettingsPreset.LOSSLESS_PCM16) {
                        onApplyPreset(SettingsPreset.LOSSLESS_PCM16)
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { advancedQualityExpanded = !advancedQualityExpanded }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Advanced audio & network",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = "${settings.audioCodec.uppercase(Locale.US)} • ${settings.audioFrameDurationMs}ms • ${if (settings.transportPreferUdpMedia) "UDP" else "TCP"} • Jitter ${settings.jitterTargetMs}ms",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = if (advancedQualityExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                    )
                }

                AnimatedVisibility(visible = advancedQualityExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        HorizontalDivider()

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Codec", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(64.dp))
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f)) {
                                SegmentedButton(
                                    selected = isOpus,
                                    onClick = { onAudioCodecChange(AudioParams.CODEC_OPUS) },
                                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                                ) { Text("Opus") }
                                SegmentedButton(
                                    selected = !isOpus,
                                    onClick = { onAudioCodecChange(AudioParams.CODEC_PCM16) },
                                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                                ) { Text("PCM16") }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Media", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(64.dp))
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f)) {
                                SegmentedButton(
                                    selected = settings.transportPreferUdpMedia,
                                    onClick = { onPreferUdpMediaChange(true) },
                                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                                ) { Text("UDP") }
                                SegmentedButton(
                                    selected = !settings.transportPreferUdpMedia,
                                    onClick = { onPreferUdpMediaChange(false) },
                                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                                ) { Text("TCP") }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Frame", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(64.dp))
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f)) {
                                val frames = listOf(10, 20, 40)
                                frames.forEachIndexed { idx, ms ->
                                    SegmentedButton(
                                        selected = settings.audioFrameDurationMs == ms,
                                        onClick = { onAudioFrameDurationChange(ms) },
                                        shape = SegmentedButtonDefaults.itemShape(idx, frames.size),
                                    ) { Text("${ms}ms") }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Mouse", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(64.dp))
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f)) {
                                val polls = listOf(4, 8, 16)
                                polls.forEachIndexed { idx, ms ->
                                    SegmentedButton(
                                        selected = settings.mousePollIntervalMs == ms,
                                        onClick = { onMousePollIntervalChange(ms) },
                                        shape = SegmentedButtonDefaults.itemShape(idx, polls.size),
                                    ) { Text("${ms}ms") }
                                }
                            }
                        }

                        if (isOpus) {
                            Text("Mic bitrate (kbps)", style = MaterialTheme.typography.bodySmall)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (kbps in listOf(24, 32, 48, 64, 96, 128)) {
                                    FilterChip(
                                        selected = settings.micBitrateKbps == kbps,
                                        onClick = { onMicBitrateChange(kbps) },
                                        label = { Text("$kbps") },
                                    )
                                }
                            }

                            Text("Stereo audio bitrate (kbps)", style = MaterialTheme.typography.bodySmall)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (kbps in listOf(64, 96, 128, 192, 256)) {
                                    FilterChip(
                                        selected = settings.audioBitrateKbps == kbps,
                                        onClick = { onAudioBitrateChange(kbps) },
                                        label = { Text("$kbps") },
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("Opus Complexity: ${settings.opusComplexity}", style = MaterialTheme.typography.bodyMedium)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            onOpusComplexityChange((settings.opusComplexity - 1).coerceAtLeast(SettingsDocument.MIN_OPUS_COMPLEXITY))
                                        },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    ) { Text("-") }
                                    OutlinedButton(
                                        onClick = {
                                            onOpusComplexityChange((settings.opusComplexity + 1).coerceAtMost(SettingsDocument.MAX_OPUS_COMPLEXITY))
                                        },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    ) { Text("+") }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("Opus In-Band FEC", style = MaterialTheme.typography.bodyMedium)
                                Switch(
                                    checked = settings.opusFec,
                                    onCheckedChange = onOpusFecChange,
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Jitter buffer target: ${settings.jitterTargetMs} ms", style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        onJitterTargetChange((settings.jitterTargetMs - 10).coerceAtLeast(SettingsDocument.MIN_JITTER_TARGET_MS))
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) { Text("-10") }
                                OutlinedButton(
                                    onClick = {
                                        onJitterTargetChange((settings.jitterTargetMs + 10).coerceAtMost(SettingsDocument.MAX_JITTER_TARGET_MS))
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) { Text("+10") }
                            }
                        }
                    }
                }
            }

            // 3. Mic & Mouse Tuning
            SettingsSectionCard(title = "Audio & Input Tuning") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Mic input source", style = MaterialTheme.typography.bodyMedium)
                    SingleChoiceSegmentedButtonRow {
                        val isRawMic = settings.micSource == "MIC"
                        SegmentedButton(
                            selected = isRawMic,
                            onClick = { if (!isRawMic) onToggleMicSource() },
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                        ) { Text("Standard") }
                        SegmentedButton(
                            selected = !isRawMic,
                            onClick = { if (isRawMic) onToggleMicSource() },
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                        ) { Text("Voice") }
                    }
                }

                SliderSettingRow(
                    label = "Mic gain",
                    valueText = String.format(Locale.US, "%.1fx", settings.micGain),
                    value = settings.micGain.toFloat(),
                    valueRange = 0.2f..3.5f,
                    onValueCommit = { onMicGainChange((it * 10f).roundToInt() / 10.0) },
                )

                SliderSettingRow(
                    label = "Air Mouse sensitivity",
                    valueText = String.format(Locale.US, "%.2f", settings.mouseSensitivity),
                    value = settings.mouseSensitivity.toFloat(),
                    valueRange = 0.2f..6.0f,
                    onValueCommit = { onMouseSensitivityChange((it * 20f).roundToInt() / 20.0) },
                )

                SliderSettingRow(
                    label = "Air Mouse deadzone",
                    valueText = String.format(Locale.US, "%.3f", settings.mouseDeadzone),
                    value = settings.mouseDeadzone.toFloat(),
                    valueRange = 0.0f..0.25f,
                    onValueCommit = { onMouseDeadzoneChange((it * 200f).roundToInt() / 200.0) },
                )
            }

            // 4. Permissions & System
            SettingsSectionCard(title = "Permissions & System") {
                PermissionRow(
                    title = "Microphone",
                    granted = state.permissionSummary.recordAudioGranted,
                    actionLabel = "Grant",
                    onAction = onRequestPermissions,
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    PermissionRow(
                        title = "Notifications",
                        granted = state.permissionSummary.postNotificationsGranted,
                        actionLabel = "Grant",
                        onAction = onRequestPermissions,
                    )
                }
                PermissionRow(
                    title = "Overlay prompt (over other apps)",
                    granted = state.permissionSummary.overlayPermissionGranted,
                    actionLabel = "Configure",
                    onAction = onOpenOverlaySettings,
                )
                PermissionRow(
                    title = "Unrestricted background battery",
                    granted = state.permissionSummary.ignoringBatteryOptimizations,
                    actionLabel = "Configure",
                    onAction = onOpenBatterySettings,
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Quick Settings Tile", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "Add PhonePeriph toggle to Android Quick Settings",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(onClick = onRequestAddTile) {
                            Text("Add Tile")
                        }
                    }
                }
            }

            // 5. Diagnostics & Logs
            SettingsSectionCard(title = "Diagnostics & Logs") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenLogs)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Live Logs", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = "${state.logLines.size} / 2000 lines recorded",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null)
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { diagnosticsExpanded = !diagnosticsExpanded }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Connection telemetry & network info", style = MaterialTheme.typography.bodyLarge)
                    Icon(
                        imageVector = if (diagnosticsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                    )
                }

                AnimatedVisibility(visible = diagnosticsExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = buildDiagnosticsText(state),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(onClick = onRefreshInterfaces) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Refresh Network Interfaces")
                        }
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { manualHostExpanded = !manualHostExpanded }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Manual Host & Secret (Advanced)", style = MaterialTheme.typography.bodyLarge)
                    Icon(
                        imageVector = if (manualHostExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                    )
                }

                AnimatedVisibility(visible = manualHostExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = state.host,
                            onValueChange = onHostChange,
                            label = { Text("PC Host / IP") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = state.secret,
                            onValueChange = onSecretChange,
                            label = { Text("Shared Secret (Base64)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }

    if (showUnpairConfirm) {
        AlertDialog(
            onDismissRequest = { showUnpairConfirm = false },
            title = { Text("Unpair this PC?") },
            text = { Text("You will need to scan the QR code on your PC again to reconnect.") },
            confirmButton = {
                Button(
                    onClick = {
                        showUnpairConfirm = false
                        onClearPairing()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Unpair")
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnpairConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun PresetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
    )
}

@Composable
private fun SliderSettingRow(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueCommit: (Float) -> Unit,
) {
    var sliderPos by remember(value) { mutableFloatStateOf(value.coerceIn(valueRange.start, valueRange.endInclusive)) }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = valueText,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = sliderPos,
            onValueChange = { sliderPos = it },
            onValueChangeFinished = { onValueCommit(sliderPos) },
            valueRange = valueRange,
        )
    }
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            StatusPill(
                text = if (granted) "Allowed" else "Not granted",
                tone = if (granted) FeatureStatusTone.ACTIVE else FeatureStatusTone.WARNING,
            )
        }
        if (!granted) {
            OutlinedButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

private fun detectActivePreset(s: SettingsDocument): SettingsPreset? {
    return SettingsPreset.entries.firstOrNull { preset ->
        val p = SettingsDocument.default().withPreset("", preset)
        s.audioCodec == p.audioCodec &&
            s.audioFrameDurationMs == p.audioFrameDurationMs &&
            s.micBitrateKbps == p.micBitrateKbps &&
            s.audioBitrateKbps == p.audioBitrateKbps &&
            s.opusComplexity == p.opusComplexity &&
            s.opusFec == p.opusFec &&
            s.jitterTargetMs == p.jitterTargetMs &&
            s.transportPreferUdpMedia == p.transportPreferUdpMedia &&
            s.mousePollIntervalMs == p.mousePollIntervalMs
    }
}

private fun buildDiagnosticsText(state: MainUiState): String {
    val st = state.serviceStatus
    val sess = when (val s = st.sessionState) {
        SessionState.Idle -> "Idle"
        SessionState.Handshaking -> "Handshaking"
        is SessionState.Authenticated -> "Authenticated (${s.peerName} @ ${st.peerEndpoint ?: "?"})"
        is SessionState.Closed -> "Closed (${s.reason})"
    }
    val ifaces = state.localInterfaces.joinToString {
        "${it.name}=${it.ipv4Address}${if (it.isUsbTether) " [USB]" else ""}"
    }.ifBlank { "none" }
    val features = FeatureOrchestrator.MANAGED_FEATURES.joinToString { id ->
        val l = formatFeatureStateShort(state.featureStates[id] ?: com.phoneperiph.feature.FeatureState.Off)
        val r = formatFeatureStateShort(state.remoteFeatureStates[id] ?: com.phoneperiph.feature.FeatureState.Off)
        "$id(L:$l/R:$r)"
    }
    val rtt = formatRttStats(st.rttStats)
    return buildString {
        appendLine("Service: ${if (st.running) "RUNNING" else "STOPPED"} | FGS: ${st.fgsType} | Uptime: ${st.uptimeSeconds}s")
        appendLine("Session: $sess")
        appendLine("Transport: ${st.activeTransport ?: "none"} | TLS: ${st.tlsProtocol ?: "none"} | UDP: ${if (st.udpActive) "ready" else "off"}")
        appendLine("RTT(60s): $rtt")
        appendLine("IPs: $ifaces")
        appendLine("Features: $features")
        append("Settings v${state.settings.version} | WifiLock=${st.wifiLockHeld} | WakeLock=${st.wakeLockHeld}")
    }
}

private fun formatRttStats(stats: RttStats): String {
    if (stats.sampleCount60s == 0) return "no samples"
    return String.format(
        Locale.US,
        "last=%.1fms p50=%.1fms p95=%.1fms (n=%d)",
        stats.lastMs ?: 0.0,
        stats.p50Ms ?: 0.0,
        stats.p95Ms ?: 0.0,
        stats.sampleCount60s,
    )
}
