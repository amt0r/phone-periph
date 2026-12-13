package com.phoneperiph.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.KeyboardFeature
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.MouseFeature
import com.phoneperiph.feature.PcAudioFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason
import com.phoneperiph.session.SessionState
import com.phoneperiph.ui.theme.LocalStatusColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: MainUiState,
    onStartService: () -> Unit,
    onStopService: () -> Unit,
    onToggleAudioFeature: (String, Boolean) -> Unit,
    onResolveUserAction: (String, UserActionReason) -> Unit,
    onOpenAirMouse: () -> Unit,
    onOpenKeyboard: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val isConnected = state.isConnected
    val connectedSession = state.serviceStatus.sessionState as? SessionState.Authenticated
    val pcName = connectedSession?.peerName?.ifBlank { null }
        ?: state.pairingConfig.pcName.ifBlank { "My PC" }

    val micStatus = FeatureStatusMapper.resolveAudioFeature(
        featureId = MicFeature.ID,
        enabled = state.settings.micEnabled,
        connected = isConnected,
        localState = state.featureStates[MicFeature.ID] ?: FeatureState.Off,
        remoteState = state.remoteFeatureStates[MicFeature.ID] ?: FeatureState.Off,
        hasRecordAudioPermission = state.permissionSummary.recordAudioGranted,
    )
    val pcAudioStatus = FeatureStatusMapper.resolveAudioFeature(
        featureId = PcAudioFeature.ID,
        enabled = state.settings.pcAudioEnabled,
        connected = isConnected,
        localState = state.featureStates[PcAudioFeature.ID] ?: FeatureState.Off,
        remoteState = state.remoteFeatureStates[PcAudioFeature.ID] ?: FeatureState.Off,
        hasRecordAudioPermission = state.permissionSummary.recordAudioGranted,
    )
    val phoneAudioStatus = FeatureStatusMapper.resolveAudioFeature(
        featureId = PhoneAudioFeature.ID,
        enabled = state.settings.phoneAudioEnabled,
        connected = isConnected,
        localState = state.featureStates[PhoneAudioFeature.ID] ?: FeatureState.Off,
        remoteState = state.remoteFeatureStates[PhoneAudioFeature.ID] ?: FeatureState.Off,
        hasRecordAudioPermission = state.permissionSummary.recordAudioGranted,
    )

    val mouseStatus = FeatureStatusMapper.resolveInputControlStatus(
        connected = isConnected,
        localState = state.featureStates[MouseFeature.ID] ?: FeatureState.Off,
        remoteState = state.remoteFeatureStates[MouseFeature.ID] ?: FeatureState.Off,
    )
    val keyboardStatus = FeatureStatusMapper.resolveInputControlStatus(
        connected = isConnected,
        localState = state.featureStates[KeyboardFeature.ID] ?: FeatureState.Off,
        remoteState = state.remoteFeatureStates[KeyboardFeature.ID] ?: FeatureState.Off,
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "PhonePeriph",
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Settings",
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
            ConnectionHeroCard(
                pcName = pcName,
                serviceRunning = state.serviceStatus.running,
                isConnected = isConnected,
                connectionMode = state.serviceStatus.connectionMode,
                activeTransport = state.serviceStatus.activeTransport,
                onConnect = onStartService,
                onDisconnect = onStopService,
            )

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Audio",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )

                AudioFeatureCard(
                    icon = Icons.Rounded.Mic,
                    title = "Phone Microphone",
                    subtitle = "Use your phone mic on your PC",
                    checked = state.settings.micEnabled,
                    status = micStatus,
                    onCheckedChange = { onToggleAudioFeature(MicFeature.ID, it) },
                    onResolveAction = { reason -> onResolveUserAction(MicFeature.ID, reason) },
                )

                AudioFeatureCard(
                    icon = Icons.Rounded.Headphones,
                    title = "PC Audio",
                    subtitle = "Listen to your PC on this phone",
                    checked = state.settings.pcAudioEnabled,
                    status = pcAudioStatus,
                    onCheckedChange = { onToggleAudioFeature(PcAudioFeature.ID, it) },
                    onResolveAction = { reason -> onResolveUserAction(PcAudioFeature.ID, reason) },
                )

                AudioFeatureCard(
                    icon = Icons.Rounded.Cast,
                    title = "Phone Audio",
                    subtitle = "Play phone media on PC speakers",
                    checked = state.settings.phoneAudioEnabled,
                    status = phoneAudioStatus,
                    onCheckedChange = { onToggleAudioFeature(PhoneAudioFeature.ID, it) },
                    onResolveAction = { reason -> onResolveUserAction(PhoneAudioFeature.ID, reason) },
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Input Controls",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    InputControlCard(
                        icon = Icons.Rounded.Mouse,
                        title = "Air Mouse",
                        subtitle = "Gyroscope cursor",
                        status = mouseStatus,
                        onClick = onOpenAirMouse,
                        modifier = Modifier.weight(1f),
                    )
                    InputControlCard(
                        icon = Icons.Rounded.Keyboard,
                        title = "Keyboard",
                        subtitle = "Type & shortcuts",
                        status = keyboardStatus,
                        onClick = onOpenKeyboard,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ConnectionHeroCard(
    pcName: String,
    serviceRunning: Boolean,
    isConnected: Boolean,
    connectionMode: String,
    activeTransport: String?,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val statusColors = LocalStatusColors.current
    val isBusy = serviceRunning && !isConnected && connectionMode.startsWith("PC busy")

    val targetContainer = when {
        isConnected -> statusColors.activeContainer.copy(alpha = 0.65f)
        isBusy -> statusColors.warningContainer.copy(alpha = 0.7f)
        serviceRunning -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }
    val containerColor by animateColorAsState(targetContainer, label = "heroContainer")

    val (statusLabel, statusTone) = when {
        isConnected -> "Connected" to FeatureStatusTone.ACTIVE
        isBusy -> connectionMode to FeatureStatusTone.WARNING
        serviceRunning -> "Connecting..." to FeatureStatusTone.INFO
        else -> "Disconnected" to FeatureStatusTone.NEUTRAL
    }

    val isUsb = activeTransport?.contains("usb", ignoreCase = true) == true

    ElevatedCard(
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.elevatedCardColors(containerColor = containerColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.size(50.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Computer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(12.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = pcName,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatusPill(text = statusLabel, tone = statusTone)
                        if (isConnected && activeTransport != null) {
                            Surface(
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                                shape = RoundedCornerShape(50),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = if (isUsb) Icons.Rounded.Usb else Icons.Rounded.Wifi,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = if (isUsb) "USB" else "Wi-Fi",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (serviceRunning) {
                FilledTonalButton(
                    onClick = onDisconnect,
                    shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(vertical = 13.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Disconnect", fontWeight = FontWeight.SemiBold)
                }
            } else {
                Button(
                    onClick = onConnect,
                    shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(vertical = 13.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Connect", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun AudioFeatureCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    status: FeatureDisplayStatus,
    onCheckedChange: (Boolean) -> Unit,
    onResolveAction: (UserActionReason) -> Unit,
) {
    val statusColors = LocalStatusColors.current
    val cardColor = when (status.tone) {
        FeatureStatusTone.ACTIVE -> MaterialTheme.colorScheme.surfaceContainerLow
        FeatureStatusTone.WARNING -> statusColors.warningContainer.copy(alpha = 0.35f)
        FeatureStatusTone.ERROR -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = cardColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(
                    color = if (checked) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    contentColor = if (checked) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.padding(10.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    StatusPill(text = status.badgeText, tone = status.tone)
                }

                Switch(
                    checked = checked,
                    onCheckedChange = onCheckedChange,
                )
            }

            AnimatedVisibility(visible = status.detailHint != null || status.actionReason != null) {
                val actionReason = status.actionReason
                val isError = status.tone == FeatureStatusTone.ERROR
                Surface(
                    color = if (isError) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = status.detailHint.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isError) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (actionReason != null) {
                            val label = when (actionReason) {
                                UserActionReason.PERMISSION -> "Grant"
                                UserActionReason.MEDIA_PROJECTION_CONSENT -> "Allow Cast"
                                UserActionReason.START_FROM_FOREGROUND -> "Start"
                            }
                            Button(
                                onClick = { onResolveAction(actionReason) },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Text(label, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InputControlCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    status: FeatureDisplayStatus,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ElevatedCard(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.size(44.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.padding(10.dp),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            StatusPill(text = status.badgeText, tone = status.tone)
        }
    }
}
