package com.phoneperiph.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.phoneperiph.R
import com.phoneperiph.ui.theme.LocalStatusColors

@Composable
fun StatusPill(
    text: String,
    tone: FeatureStatusTone,
    modifier: Modifier = Modifier,
    showDot: Boolean = true,
) {
    val statusColors = LocalStatusColors.current
    val targetBg: Color
    val targetFg: Color
    val dotColor: Color
    when (tone) {
        FeatureStatusTone.ACTIVE -> {
            targetBg = statusColors.activeContainer
            targetFg = statusColors.onActiveContainer
            dotColor = statusColors.activeAccent
        }
        FeatureStatusTone.INFO -> {
            targetBg = MaterialTheme.colorScheme.primaryContainer
            targetFg = MaterialTheme.colorScheme.onPrimaryContainer
            dotColor = MaterialTheme.colorScheme.primary
        }
        FeatureStatusTone.WARNING -> {
            targetBg = statusColors.warningContainer
            targetFg = statusColors.onWarningContainer
            dotColor = statusColors.warningAccent
        }
        FeatureStatusTone.ERROR -> {
            targetBg = MaterialTheme.colorScheme.errorContainer
            targetFg = MaterialTheme.colorScheme.onErrorContainer
            dotColor = MaterialTheme.colorScheme.error
        }
        FeatureStatusTone.NEUTRAL -> {
            targetBg = MaterialTheme.colorScheme.surfaceContainerHighest
            targetFg = MaterialTheme.colorScheme.onSurfaceVariant
            dotColor = MaterialTheme.colorScheme.outline
        }
    }
    val bg by animateColorAsState(targetBg, label = "pillBg")
    val fg by animateColorAsState(targetFg, label = "pillFg")

    Surface(
        color = bg,
        contentColor = fg,
        shape = CircleShape,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showDot) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun AppBrandEmblem(
    size: Dp = 72.dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.28f))
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        Color(0xFF16325B),
                        Color(0xFF0E5A76),
                        Color(0xFF0D7A84),
                    )
                )
            ),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = R.drawable.ic_notification_phoneperiph),
            contentDescription = "PhonePeriph",
            colorFilter = ColorFilter.tint(Color.White),
            modifier = Modifier.size(size * 0.56f),
        )
    }
}

@Composable
fun PastePairingUriDialog(
    value: String,
    onValueChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Paste Pairing URI") },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                label = { Text("phoneperiph://pair?...") },
                singleLine = false,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = value.trim().isNotEmpty(),
            ) {
                Text("Pair")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
