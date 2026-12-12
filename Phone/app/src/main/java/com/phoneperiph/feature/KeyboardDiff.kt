package com.phoneperiph.feature

import com.phoneperiph.protocol.KeyboardEvent

object WindowsVirtualKeys {
    const val VK_BACK = 0x08
    const val VK_TAB = 0x09
    const val VK_RETURN = 0x0D
    const val VK_SHIFT = 0x10
    const val VK_CONTROL = 0x11
    const val VK_MENU = 0x12
    const val VK_ESCAPE = 0x1B
    const val VK_SPACE = 0x20
    const val VK_LEFT = 0x25
    const val VK_UP = 0x26
    const val VK_RIGHT = 0x27
    const val VK_DOWN = 0x28
    const val VK_DELETE = 0x2E
    const val VK_LWIN = 0x5B

    fun charToVirtualKey(ch: Char): Int? = when (ch) {
        in 'a'..'z' -> ch.uppercaseChar().code
        in 'A'..'Z' -> ch.code
        in '0'..'9' -> ch.code
        ' ' -> VK_SPACE
        '-' -> 0xBD
        '=' -> 0xBB
        '[' -> 0xDB
        ']' -> 0xDD
        '\\' -> 0xDC
        ';' -> 0xBA
        '\'' -> 0xDE
        ',' -> 0xBC
        '.' -> 0xBE
        '/' -> 0xBF
        '`' -> 0xC0
        else -> null
    }
}

enum class KeyboardModifier(val vk: Int, val label: String) {
    CTRL(WindowsVirtualKeys.VK_CONTROL, "Ctrl"),
    SHIFT(WindowsVirtualKeys.VK_SHIFT, "Shift"),
    ALT(WindowsVirtualKeys.VK_MENU, "Alt"),
    WIN(WindowsVirtualKeys.VK_LWIN, "Win")
}

data class ModifierState(
    val ctrl: Boolean = false,
    val shift: Boolean = false,
    val alt: Boolean = false,
    val win: Boolean = false
) {
    val anyActive: Boolean
        get() = ctrl || shift || alt || win

    val hasNonShift: Boolean
        get() = ctrl || alt || win

    fun activeVirtualKeys(): List<Int> = buildList(4) {
        if (ctrl) add(KeyboardModifier.CTRL.vk)
        if (shift) add(KeyboardModifier.SHIFT.vk)
        if (alt) add(KeyboardModifier.ALT.vk)
        if (win) add(KeyboardModifier.WIN.vk)
    }

    fun toggle(mod: KeyboardModifier): ModifierState = when (mod) {
        KeyboardModifier.CTRL -> copy(ctrl = !ctrl)
        KeyboardModifier.SHIFT -> copy(shift = !shift)
        KeyboardModifier.ALT -> copy(alt = !alt)
        KeyboardModifier.WIN -> copy(win = !win)
    }

    fun isActive(mod: KeyboardModifier): Boolean = when (mod) {
        KeyboardModifier.CTRL -> ctrl
        KeyboardModifier.SHIFT -> shift
        KeyboardModifier.ALT -> alt
        KeyboardModifier.WIN -> win
    }
}

data class TextDiffResult(
    val backspaces: Int,
    val insertedText: String
)

object TextDiffEngine {
    /**
     * Computes the minimal suffix diff between [previous] and [current] suitable for live remote typing.
     * Surrogate pairs are never split across prefix boundaries, and deleting a supplementary character
     * (such as an emoji) yields 1 Backspace instead of 2.
     */
    fun diff(previous: String, current: String): TextDiffResult {
        val minLen = minOf(previous.length, current.length)
        var prefix = 0
        while (prefix < minLen && previous[prefix] == current[prefix]) {
            prefix++
        }
        if (prefix > 0 && previous[prefix - 1].isHighSurrogate()) {
            prefix--
        }

        val deletedCodePoints = if (prefix < previous.length) {
            Character.codePointCount(previous, prefix, previous.length)
        } else {
            0
        }
        val inserted = current.substring(prefix)
        return TextDiffResult(backspaces = deletedCodePoints, insertedText = inserted)
    }

    /**
     * Converts a [TextDiffResult] and pending [modifiers] into wire [KeyboardEvent]s.
     * Returns the ordered event list plus whether the pending modifiers were consumed.
     */
    fun buildEventsForDiff(
        diff: TextDiffResult,
        modifiers: ModifierState
    ): Pair<List<KeyboardEvent>, Boolean> {
        val events = ArrayList<KeyboardEvent>(diff.backspaces * 2 + 6)
        repeat(diff.backspaces) {
            events.add(KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_BACK))
            events.add(KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_BACK))
        }

        val inserted = diff.insertedText
        if (inserted.isEmpty()) {
            return events to false
        }

        var modifiersConsumed = false
        if (modifiers.anyActive && inserted.length == 1) {
            val ch = inserted[0]
            if (ch == '\n') {
                events.addAll(buildEventsForSpecialKey(WindowsVirtualKeys.VK_RETURN, modifiers))
                modifiersConsumed = true
            } else if (modifiers.hasNonShift) {
                val vk = WindowsVirtualKeys.charToVirtualKey(ch)
                if (vk != null) {
                    events.addAll(buildEventsForSpecialKey(vk, modifiers))
                } else {
                    events.add(KeyboardEvent.Text(inserted))
                }
                modifiersConsumed = true
            } else {
                // Only Shift is active: emit uppercase text when applicable.
                events.add(KeyboardEvent.Text(inserted.uppercase()))
                modifiersConsumed = true
            }
        } else {
            appendTextWithNewlines(events, inserted)
        }

        return events to modifiersConsumed
    }

    fun buildEventsForSpecialKey(vk: Int, modifiers: ModifierState): List<KeyboardEvent> {
        val modVks = modifiers.activeVirtualKeys().filter { it != vk }
        val events = ArrayList<KeyboardEvent>(modVks.size * 2 + 2)
        for (modVk in modVks) {
            events.add(KeyboardEvent.KeyDown(modVk))
        }
        events.add(KeyboardEvent.KeyDown(vk))
        events.add(KeyboardEvent.KeyUp(vk))
        for (i in modVks.lastIndex downTo 0) {
            events.add(KeyboardEvent.KeyUp(modVks[i]))
        }
        return events
    }

    private fun appendTextWithNewlines(events: MutableList<KeyboardEvent>, text: String) {
        var segStart = 0
        for (i in text.indices) {
            if (text[i] == '\n') {
                if (i > segStart) {
                    events.add(KeyboardEvent.Text(text.substring(segStart, i)))
                }
                events.add(KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_RETURN))
                events.add(KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_RETURN))
                segStart = i + 1
            }
        }
        if (segStart < text.length) {
            events.add(KeyboardEvent.Text(text.substring(segStart)))
        }
    }
}
