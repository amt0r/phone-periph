package com.phoneperiph.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.KeyboardModifier
import com.phoneperiph.feature.KeyboardTxStats
import com.phoneperiph.feature.ModifierState
import com.phoneperiph.feature.WindowsVirtualKeys

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeyboardScreen(
    connected: Boolean,
    localState: FeatureState,
    remoteState: FeatureState,
    modifiers: ModifierState,
    @Suppress("UNUSED_PARAMETER") txStats: KeyboardTxStats,
    onScreenStart: () -> Unit,
    onScreenStop: () -> Unit,
    onBack: () -> Unit,
    onToggleModifier: (KeyboardModifier) -> Unit,
    onSpecialKey: (Int) -> Unit,
    onTextDiff: (String, String) -> Boolean,
    onEmptyBackspace: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val view = LocalView.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val currentOnStart by rememberUpdatedState(onScreenStart)
    val currentOnStop by rememberUpdatedState(onScreenStop)
    val currentTextDiff by rememberUpdatedState(onTextDiff)
    val currentEmptyBackspace by rememberUpdatedState(onEmptyBackspace)
    val currentSpecialKey by rememberUpdatedState(onSpecialKey)
    val editTextRef = remember { arrayOfNulls<RemoteInputEditText>(1) }

    val hideIme: () -> Unit = {
        val editText = editTextRef[0]
        editText?.clearFocus()
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        val imm = context.getSystemService(InputMethodManager::class.java)
        val token = editText?.windowToken ?: view.windowToken
        if (token != null) {
            imm?.hideSoftInputFromWindow(token, 0)
        }
    }

    val handleBack: () -> Unit = {
        hideIme()
        onBack()
    }

    DisposableEffect(lifecycleOwner) {
        var active = false

        fun activate() {
            if (active) return
            active = true
            currentOnStart()
        }

        fun deactivate() {
            if (!active) return
            active = false
            hideIme()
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

    BackHandler(onBack = handleBack)

    val status = FeatureStatusMapper.resolveInputControlStatus(connected, localState, remoteState)
    val textColorArgb = MaterialTheme.colorScheme.onSurface.toArgb()
    val hintColorArgb = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val bgColorArgb = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
    val strokeColorArgb = MaterialTheme.colorScheme.outlineVariant.toArgb()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("Keyboard", fontWeight = FontWeight.SemiBold)
                        StatusPill(text = status.badgeText, tone = status.tone)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = handleBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { editTextRef[0]?.clearLocalBuffer() }) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteSweep,
                            contentDescription = "Clear buffer",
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
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Sticky modifier toggles combined with next key
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                for (mod in KeyboardModifier.entries) {
                    val active = modifiers.isActive(mod)
                    FilterChip(
                        selected = active,
                        onClick = { onToggleModifier(mod) },
                        label = {
                            Text(
                                text = "${mod.label}+",
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Direct standalone modifier key taps
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (mod in KeyboardModifier.entries) {
                    SpecialKeyButton(
                        label = mod.label,
                        vk = mod.vk,
                        onSpecialKey = onSpecialKey,
                        tonal = false,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Special keys Row 1
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SpecialKeyButton("Esc", WindowsVirtualKeys.VK_ESCAPE, onSpecialKey, tonal = true, modifier = Modifier.weight(1f))
                SpecialKeyButton("Tab", WindowsVirtualKeys.VK_TAB, onSpecialKey, tonal = true, modifier = Modifier.weight(1f))
                SpecialKeyButton("Enter", WindowsVirtualKeys.VK_RETURN, onSpecialKey, tonal = true, modifier = Modifier.weight(1f))
                SpecialKeyButton("Bksp", WindowsVirtualKeys.VK_BACK, onSpecialKey, tonal = true, modifier = Modifier.weight(1f))
                SpecialKeyButton("Del", WindowsVirtualKeys.VK_DELETE, onSpecialKey, tonal = true, modifier = Modifier.weight(1f))
            }

            // Special keys Row 2 (Arrows)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SpecialKeyButton("←", WindowsVirtualKeys.VK_LEFT, onSpecialKey, tonal = false, modifier = Modifier.weight(1f))
                SpecialKeyButton("↑", WindowsVirtualKeys.VK_UP, onSpecialKey, tonal = false, modifier = Modifier.weight(1f))
                SpecialKeyButton("↓", WindowsVirtualKeys.VK_DOWN, onSpecialKey, tonal = false, modifier = Modifier.weight(1f))
                SpecialKeyButton("→", WindowsVirtualKeys.VK_RIGHT, onSpecialKey, tonal = false, modifier = Modifier.weight(1f))
            }

            // Live EditText sending diffs + capturing Backspace/Enter on empty input
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                factory = { ctx ->
                    RemoteInputEditText(ctx).apply {
                        editTextRef[0] = this
                        applyThemeColors(textColorArgb, hintColorArgb, bgColorArgb, strokeColorArgb)
                        onDiffCallback = { prev, next -> currentTextDiff(prev, next) }
                        onEmptyBackspaceCallback = { count -> currentEmptyBackspace(count) }
                        onEnterKeyCallback = { currentSpecialKey(WindowsVirtualKeys.VK_RETURN) }
                        requestFocus()
                    }
                },
                update = { view ->
                    editTextRef[0] = view
                    view.applyThemeColors(textColorArgb, hintColorArgb, bgColorArgb, strokeColorArgb)
                    view.onDiffCallback = { prev, next -> currentTextDiff(prev, next) }
                    view.onEmptyBackspaceCallback = { count -> currentEmptyBackspace(count) }
                    view.onEnterKeyCallback = { currentSpecialKey(WindowsVirtualKeys.VK_RETURN) }
                },
                onRelease = { view ->
                    hideIme()
                    if (editTextRef[0] === view) {
                        editTextRef[0] = null
                    }
                }
            )
        }
    }
}

@Composable
private fun SpecialKeyButton(
    label: String,
    vk: Int,
    onSpecialKey: (Int) -> Unit,
    tonal: Boolean,
    modifier: Modifier = Modifier
) {
    if (tonal) {
        FilledTonalButton(
            onClick = { onSpecialKey(vk) },
            shape = RoundedCornerShape(14.dp),
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            modifier = modifier.height(42.dp)
        ) {
            Text(label, fontSize = 12.sp, maxLines = 1)
        }
    } else {
        OutlinedButton(
            onClick = { onSpecialKey(vk) },
            shape = RoundedCornerShape(14.dp),
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            modifier = modifier.height(42.dp)
        ) {
            Text(label, fontSize = 12.sp, maxLines = 1)
        }
    }
}

private class RemoteInputEditText(context: Context) : EditText(context) {
    var onDiffCallback: (String, String) -> Boolean = { _, _ -> false }
    var onEmptyBackspaceCallback: (Int) -> Unit = {}
    var onEnterKeyCallback: () -> Unit = {}

    private var lastText: String = ""
    private var suppressWatcher: Boolean = false

    init {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        gravity = Gravity.TOP or Gravity.START
        hint = "Tap here and type to send text, emoji, or shortcuts to your PC"
        textSize = 15f
        val pad = (16 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
        setSingleLine(false)
        isFocusableInTouchMode = true

        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                if (suppressWatcher) return
                val next = s?.toString().orEmpty()
                if (next == lastText) return

                val consumedModifier = onDiffCallback(lastText, next)
                if (consumedModifier) {
                    suppressWatcher = true
                    lastText = ""
                    setText("")
                    suppressWatcher = false
                    return
                }

                if (next.length > MAX_BUFFER_LEN && (next.endsWith(" ") || next.endsWith("\n"))) {
                    val tail = next.takeLast(TRIM_TAIL_LEN)
                    suppressWatcher = true
                    lastText = tail
                    setText(tail)
                    setSelection(tail.length)
                    suppressWatcher = false
                    return
                }

                lastText = next
            }
        })
    }

    fun applyThemeColors(textColor: Int, hintColor: Int, bgColor: Int, strokeColor: Int) {
        setTextColor(textColor)
        setHintTextColor(hintColor)
        val density = resources.displayMetrics.density
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = 20f * density
            setStroke((1f * density).toInt().coerceAtLeast(1), strokeColor)
        }
    }

    fun clearLocalBuffer() {
        suppressWatcher = true
        lastText = ""
        setText("")
        suppressWatcher = false
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, true) {
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (text.isNullOrEmpty() && beforeLength > 0) {
                    onEmptyBackspaceCallback(beforeLength)
                    return true
                }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.keyCode == KeyEvent.KEYCODE_DEL && text.isNullOrEmpty()) {
                        onEmptyBackspaceCallback(1)
                        return true
                    }
                    if (event.keyCode == KeyEvent.KEYCODE_ENTER) {
                        onEnterKeyCallback()
                        return true
                    }
                }
                return super.sendKeyEvent(event)
            }
        }
    }

    companion object {
        private const val MAX_BUFFER_LEN = 120
        private const val TRIM_TAIL_LEN = 16
    }
}
