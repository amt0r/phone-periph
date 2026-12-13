package com.phoneperiph.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.phoneperiph.feature.AirMouseDebugState
import com.phoneperiph.feature.AxisMapping
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.GyroAxis
import com.phoneperiph.protocol.MouseEvent
import java.util.Locale
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AirMouseScreen(
    connected: Boolean,
    localState: FeatureState,
    remoteState: FeatureState,
    startLatencyMs: Double?,
    rttMs: Double?,
    debugState: AirMouseDebugState,
    onScreenStart: () -> Unit,
    onScreenStop: () -> Unit,
    onBack: () -> Unit,
    onHoldToMoveChange: (Boolean) -> Unit,
    onLeftButtonChange: (Boolean) -> Unit,
    onRightButtonChange: (Boolean) -> Unit,
    onScrollDelta: (Int) -> Unit,
    onMappingChange: (AxisMapping) -> Unit,
    onSensitivityChange: (Double) -> Unit,
    onDeadzoneChange: (Double) -> Unit,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val context = LocalContext.current
    val currentOnStart by rememberUpdatedState(onScreenStart)
    val currentOnStop by rememberUpdatedState(onScreenStop)
    val currentHoldChange by rememberUpdatedState(onHoldToMoveChange)
    val currentLeftChange by rememberUpdatedState(onLeftButtonChange)
    val currentRightChange by rememberUpdatedState(onRightButtonChange)

    DisposableEffect(lifecycleOwner, view) {
        var active = false
        val activity = context.findActivity()

        fun activate() {
            if (active) return
            active = true
            view.keepScreenOn = true
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            currentOnStart()
        }

        fun deactivate() {
            if (!active) return
            active = false
            currentHoldChange(false)
            currentLeftChange(false)
            currentRightChange(false)
            view.keepScreenOn = false
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            currentOnStop()
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> activate()
                Lifecycle.Event.ON_STOP -> deactivate()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            activate()
        }

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            deactivate()
        }
    }

    BackHandler(onBack = onBack)

    var showCalibration by remember { mutableStateOf(false) }
    val leftDown = (debugState.buttonsMask and MouseEvent.BUTTON_LEFT) != 0
    val rightDown = (debugState.buttonsMask and MouseEvent.BUTTON_RIGHT) != 0
    val status = FeatureStatusMapper.resolveInputControlStatus(connected, localState, remoteState)

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("Air Mouse", fontWeight = FontWeight.SemiBold)
                        StatusPill(text = status.badgeText, tone = status.tone)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                actions = {
                    IconToggleButton(
                        checked = showCalibration,
                        onCheckedChange = { showCalibration = it },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = "Calibration & diagnostics",
                            tint = if (showCalibration) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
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
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AnimatedVisibility(visible = showCalibration) {
                AirMouseCalibrationPanel(
                    startLatencyMs = startLatencyMs,
                    rttMs = rttMs,
                    debugState = debugState,
                    onMappingChange = onMappingChange,
                    onSensitivityChange = onSensitivityChange,
                    onDeadzoneChange = onDeadzoneChange
                )
            }

            // Main touch area (Hold-to-Move) + Scroll Strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val touchBg by animateColorAsState(
                    targetValue = if (debugState.isMoving) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    label = "touchPadBg"
                )
                val borderColor by animateColorAsState(
                    targetValue = if (debugState.isMoving) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
                    label = "touchPadBorder"
                )
                Box(
                    modifier = Modifier
                        .weight(0.76f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(24.dp))
                        .background(touchBg)
                        .border(2.dp, borderColor, RoundedCornerShape(24.dp))
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                var pressed = false
                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val nowPressed = event.changes.any { it.pressed }
                                        if (nowPressed != pressed) {
                                            pressed = nowPressed
                                            currentHoldChange(nowPressed)
                                        }
                                        event.changes.forEach { it.consume() }
                                    }
                                } finally {
                                    if (pressed) {
                                        currentHoldChange(false)
                                    }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(16.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.TouchApp,
                            contentDescription = null,
                            tint = if (debugState.isMoving) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(38.dp),
                        )
                        Text(
                            text = if (debugState.isMoving) "Moving Cursor" else "Hold to Move",
                            style = MaterialTheme.typography.titleLarge,
                            color = if (debugState.isMoving) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                        Text(
                            text = if (debugState.isMoving) "Tilt or point your phone" else "Press and hold here, then move your phone",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (debugState.isMoving) {
                                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(0.24f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(24.dp))
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(24.dp))
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                var rem = 0f
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val active = event.changes.firstOrNull { it.pressed }
                                    if (active != null && active.previousPressed) {
                                        val dyPx = active.position.y - active.previousPosition.y
                                        rem += (-dyPx * 1.5f)
                                        val delta = rem.toInt()
                                        if (delta != 0) {
                                            rem -= delta
                                            onScrollDelta(delta)
                                        }
                                    } else if (event.changes.none { it.pressed }) {
                                        rem = 0f
                                    }
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowUp,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        Text(
                            text = "SCROLL",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }

            // Left / Right mouse buttons (raw press/release)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(96.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                HoldButtonSurface(
                    label = "Left Click",
                    isDown = leftDown,
                    onDownChanged = currentLeftChange,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
                HoldButtonSurface(
                    label = "Right Click",
                    isDown = rightDown,
                    onDownChanged = currentRightChange,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
            }
        }
    }
}

@Composable
private fun HoldButtonSurface(
    label: String,
    isDown: Boolean,
    onDownChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val bg by animateColorAsState(
        targetValue = if (isDown) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
        label = "btnBg"
    )
    val fg by animateColorAsState(
        targetValue = if (isDown) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        label = "btnFg"
    )
    val border by animateColorAsState(
        targetValue = if (isDown) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        label = "btnBorder"
    )
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(bg)
            .border(1.5.dp, border, RoundedCornerShape(20.dp))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    var down = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val nowDown = event.changes.any { it.pressed }
                            if (nowDown != down) {
                                down = nowDown
                                onDownChanged(nowDown)
                            }
                            event.changes.forEach { it.consume() }
                        }
                    } finally {
                        if (down) {
                            onDownChanged(false)
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = fg,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun AirMouseCalibrationPanel(
    startLatencyMs: Double?,
    rttMs: Double?,
    debugState: AirMouseDebugState,
    onMappingChange: (AxisMapping) -> Unit,
    onSensitivityChange: (Double) -> Unit,
    onDeadzoneChange: (Double) -> Unit
) {
    val mapping = debugState.mapping
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val latStr = startLatencyMs?.let { String.format(Locale.US, "%.0fms", it) } ?: "--"
            val rttStr = rttMs?.let { String.format(Locale.US, "%.0fms", it) } ?: "--"
            Text(
                text = "Gyro ${debugState.gyroHz}Hz • ${debugState.txPps} pps • start=$latStr • rtt=$rttStr",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            AxisSelectorRow(
                label = "X <-",
                selectedAxis = mapping.xAxis,
                inverted = mapping.xInvert,
                onSelectAxis = { axis -> onMappingChange(mapping.copy(xAxis = axis)) },
                onToggleInvert = { onMappingChange(mapping.copy(xInvert = !mapping.xInvert)) }
            )
            AxisSelectorRow(
                label = "Y <-",
                selectedAxis = mapping.yAxis,
                inverted = mapping.yInvert,
                onSelectAxis = { axis -> onMappingChange(mapping.copy(yAxis = axis)) },
                onToggleInvert = { onMappingChange(mapping.copy(yInvert = !mapping.yInvert)) }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { onMappingChange(AxisMapping.YAW_PORTRAIT.copy(invertScroll = mapping.invertScroll)) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("Yaw", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = { onMappingChange(AxisMapping.ROLL_TILT.copy(invertScroll = mapping.invertScroll)) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("Roll", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = { onMappingChange(mapping.copy(invertScroll = !mapping.invertScroll)) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text(if (mapping.invertScroll) "Scroll: Inv" else "Scroll: Std", fontSize = 11.sp)
                }
                Spacer(modifier = Modifier.weight(1f))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CompactDecimalField(
                    label = "Sensitivity",
                    value = debugState.sensitivity,
                    onCommit = onSensitivityChange,
                    modifier = Modifier.weight(1f)
                )
                CompactDecimalField(
                    label = "Deadzone",
                    value = debugState.deadzone,
                    onCommit = onDeadzoneChange,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun AxisSelectorRow(
    label: String,
    selectedAxis: GyroAxis,
    inverted: Boolean,
    onSelectAxis: (GyroAxis) -> Unit,
    onToggleInvert: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp
        )
        for (axis in GyroAxis.entries) {
            val selected = axis == selectedAxis
            if (selected) {
                Button(
                    onClick = { onSelectAxis(axis) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text(axis.name, fontSize = 11.sp)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelectAxis(axis) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text(axis.name, fontSize = 11.sp)
                }
            }
        }
        val invColors = if (inverted) {
            ButtonDefaults.buttonColors()
        } else {
            ButtonDefaults.outlinedButtonColors()
        }
        Button(
            onClick = onToggleInvert,
            colors = invColors,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            modifier = Modifier.height(32.dp)
        ) {
            Text(if (inverted) "Inv: On" else "Inv: Off", fontSize = 11.sp)
        }
    }
}

@Composable
private fun CompactDecimalField(
    label: String,
    value: Double,
    onCommit: (Double) -> Unit,
    modifier: Modifier = Modifier
) {
    var text by remember { mutableStateOf(formatCompactDouble(value)) }

    LaunchedEffect(value) {
        val currentParsed = text.toDoubleOrNull()
        if (currentParsed == null || abs(currentParsed - value) > 1e-4) {
            text = formatCompactDouble(value)
        }
    }

    OutlinedTextField(
        value = text,
        onValueChange = { next ->
            text = next
            val parsed = next.toDoubleOrNull()
            if (parsed != null && !next.endsWith(".") && abs(parsed - value) > 1e-4) {
                onCommit(parsed)
            }
        },
        label = { Text(label, fontSize = 11.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier
    )
}

private fun formatCompactDouble(value: Double): String =
    String.format(Locale.US, "%.3f", value).trimEnd('0').trimEnd('.')

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
