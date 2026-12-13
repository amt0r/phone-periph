package com.phoneperiph.ui

import android.os.Build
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.phoneperiph.ui.theme.LocalStatusColors

@Composable
fun OnboardingScreen(
    permissions: PermissionSummary,
    tileAddedThisSession: Boolean,
    onRequestNotifications: () -> Unit,
    onRequestMicrophone: () -> Unit,
    onRequestAddTile: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onContinue: () -> Unit,
) {
    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    AppBrandEmblem(size = 72.dp)
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "Welcome to PhonePeriph",
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Use your phone as a wireless microphone, speaker, mouse, and keyboard for your PC.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "Quick setup",
                    style = MaterialTheme.typography.titleMedium,
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    OnboardingPermissionCard(
                        icon = Icons.Rounded.Notifications,
                        title = "Notifications",
                        description = "Keeps background connection alive and lets you control audio from the shade.",
                        badgeText = if (permissions.postNotificationsGranted) "Allowed" else "Recommended",
                        granted = permissions.postNotificationsGranted,
                        actionLabel = "Allow",
                        onAction = onRequestNotifications,
                    )
                }

                OnboardingPermissionCard(
                    icon = Icons.Rounded.Mic,
                    title = "Microphone",
                    description = "Required to stream your phone microphone or share phone audio to your PC.",
                    badgeText = if (permissions.recordAudioGranted) "Allowed" else "Needed for audio",
                    granted = permissions.recordAudioGranted,
                    actionLabel = "Allow",
                    onAction = onRequestMicrophone,
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    OnboardingPermissionCard(
                        icon = Icons.Rounded.DashboardCustomize,
                        title = "Quick Settings Tile",
                        description = "Connect or disconnect in 1 tap from Android Quick Settings without opening the app.",
                        badgeText = if (tileAddedThisSession) "Added" else "Optional",
                        granted = tileAddedThisSession,
                        actionLabel = "Add Tile",
                        onAction = onRequestAddTile,
                    )
                }

                OnboardingPermissionCard(
                    icon = Icons.Rounded.BatteryChargingFull,
                    title = "Background Battery",
                    description = "Allow unrestricted background usage so Android doesn't pause audio while the screen is off.",
                    badgeText = if (permissions.ignoringBatteryOptimizations) "Unrestricted" else "Optional",
                    granted = permissions.ignoringBatteryOptimizations,
                    actionLabel = "Configure",
                    onAction = onOpenBatterySettings,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Button(
                    onClick = onContinue,
                    shape = RoundedCornerShape(28.dp),
                    contentPadding = PaddingValues(vertical = 16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Continue to Pairing",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                TextButton(onClick = onContinue) {
                    Text("Set up later")
                }
            }
        }
    }
}

@Composable
private fun OnboardingPermissionCard(
    icon: ImageVector,
    title: String,
    description: String,
    badgeText: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    val statusColors = LocalStatusColors.current
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = if (granted) statusColors.activeContainer else MaterialTheme.colorScheme.secondaryContainer,
                contentColor = if (granted) statusColors.activeAccent else MaterialTheme.colorScheme.onSecondaryContainer,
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
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    StatusPill(
                        text = badgeText,
                        tone = if (granted) FeatureStatusTone.ACTIVE else FeatureStatusTone.NEUTRAL,
                        showDot = false,
                    )
                }
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (granted) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "Allowed",
                    tint = statusColors.activeAccent,
                    modifier = Modifier.size(26.dp),
                )
            } else {
                FilledTonalButton(
                    onClick = onAction,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}
