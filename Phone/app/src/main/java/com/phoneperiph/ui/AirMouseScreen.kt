package com.phoneperiph.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import com.phoneperiph.feature.formatFeatureStateShort
import com.phoneperiph.protocol.MouseEvent
import java.util.Locale
import kotlin.math.abs

@Composable
fun AirMouseScreen(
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

    var showDebug by remember { mutableStateOf(true) }
    val leftDown = (debugState.buttonsMask and MouseEvent.BUTTON_LEFT) != 0
    val rightDown = (debugState.buttonsMask and MouseEvent.BUTTON_RIGHT) != 0

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onBack,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text("Back", fontSize = 12.sp)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("Air Mouse", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                val latStr = startLatencyMs?.let { String.format(Locale.US, "start=%.0fms", it) } ?: "start=--"
                val rttStr = rttMs?.let { String.format(Locale.US, "rtt=%.0fms", it) } ?: "rtt=--"
                Text(
                    text = "L:${formatFeatureStateShort(localState)} | R:${formatFeatureStateShort(remoteState)} | $latStr | $rttStr",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    lineHeight = 12.sp
                )
            }
            OutlinedButton(
                onClick = { showDebug = !showDebug },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(if (showDebug) "Hide Debug" else "Debug", fontSize = 11.sp)
            }
        }

        if (showDebug) {
            AirMouseDebugPanel(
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
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val touchBg = if (debugState.isMoving) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
            Box(
                modifier = Modifier
                    .weight(0.76f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(12.dp))
                    .background(touchBg)
                    .border(2.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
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
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (debugState.isMoving) "MOVING CURSOR" else "HOLD TO MOVE",
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp
                    )
                    Text(
                        text = "${debugState.gyroHz} Hz | ${debugState.txPps} pps",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }
            }

            Box(
                modifier = Modifier
                    .weight(0.24f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .border(2.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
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
                Text(
                    text = "SCROLL\n▲\n▼",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp
                )
            }
        }

        // Left / Right mouse buttons (raw press/release)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(104.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HoldButtonSurface(
                label = if (leftDown) "LEFT (DOWN)" else "LEFT",
                isDown = leftDown,
                onDownChanged = currentLeftChange,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
            HoldButtonSurface(
                label = if (rightDown) "RIGHT (DOWN)" else "RIGHT",
                isDown = rightDown,
                onDownChanged = currentRightChange,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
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
    val bg = if (isDown) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (isDown) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(2.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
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
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp
        )
    }
}

@Composable
private fun AirMouseDebugPanel(
    debugState: AirMouseDebugState,
    onMappingChange: (AxisMapping) -> Unit,
    onSensitivityChange: (Double) -> Unit,
    onDeadzoneChange: (Double) -> Unit
) {
    val mapping = debugState.mapping
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(8.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = String.format(
                Locale.US,
                "Raw(rad/s): gx=%+.3f gy=%+.3f gz=%+.3f | Map: mx=%+.3f my=%+.3f",
                debugState.rawGx,
                debugState.rawGy,
                debugState.rawGz,
                debugState.mappedX,
                debugState.mappedY
            ),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            lineHeight = 12.sp
        )
        Text(
            text = "Sensor: ${debugState.sensorName} | minDelay=${debugState.sensorMinDelayUs}us | ${mapping.formatCompact()}",
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            lineHeight = 12.sp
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
                modifier = Modifier.height(30.dp)
            ) {
                Text("Yaw (-Z,-X)", fontSize = 10.sp)
            }
            OutlinedButton(
                onClick = { onMappingChange(AxisMapping.ROLL_TILT.copy(invertScroll = mapping.invertScroll)) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(30.dp)
            ) {
                Text("Roll (+Y,-X)", fontSize = 10.sp)
            }
            OutlinedButton(
                onClick = { onMappingChange(mapping.copy(invertScroll = !mapping.invertScroll)) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(30.dp)
            ) {
                Text(if (mapping.invertScroll) "Scroll:Inv" else "Scroll:Std", fontSize = 10.sp)
            }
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
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp
        )
        for (axis in GyroAxis.entries) {
            val selected = axis == selectedAxis
            if (selected) {
                Button(
                    onClick = { onSelectAxis(axis) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp)
                ) {
                    Text(axis.name, fontSize = 11.sp)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelectAxis(axis) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp)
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
            modifier = Modifier.height(30.dp)
        ) {
            Text(if (inverted) "Inv:ON" else "Inv:OFF", fontSize = 10.sp)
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
        label = { Text(label, fontSize = 10.sp) },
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
