package com.phoneperiph

import com.phoneperiph.feature.KeyboardModifier
import com.phoneperiph.feature.ModifierState
import com.phoneperiph.feature.TextDiffEngine
import com.phoneperiph.feature.WindowsVirtualKeys
import com.phoneperiph.protocol.KeyboardEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardDiffTest {

    @Test
    fun diff_handlesInsertionDeletionAutocorrectAndEmojiSurrogateDeletion() {
        // Simple insertion
        val ins = TextDiffEngine.diff("hel", "hello")
        assertEquals(0, ins.backspaces)
        assertEquals("lo", ins.insertedText)

        // Autocorrect / mid-word replacement
        val repl = TextDiffEngine.diff("teh", "the")
        assertEquals(2, repl.backspaces)
        assertEquals("he", repl.insertedText)

        // Deleting an emoji surrogate pair yields 1 Backspace, not 2 UTF-16 code units
        val emojiDel = TextDiffEngine.diff("hi 😀", "hi ")
        assertEquals(1, emojiDel.backspaces)
        assertEquals("", emojiDel.insertedText)

        // Replacing one emoji with another never splits surrogate pairs
        val emojiSwap = TextDiffEngine.diff("😀", "😎")
        assertEquals(1, emojiSwap.backspaces)
        assertEquals("😎", emojiSwap.insertedText)
    }

    @Test
    fun buildEventsForDiff_emitsTextNewlinesBackspacesAndModifierChords() {
        val diff = TextDiffEngine.diff("ab", "a\nc")
        val (events, consumed) = TextDiffEngine.buildEventsForDiff(diff, ModifierState())
        assertFalse(consumed)
        assertEquals(
            listOf(
                KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_BACK),
                KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_BACK),
                KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_RETURN),
                KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_RETURN),
                KeyboardEvent.Text("c")
            ),
            events
        )

        // Ctrl+c shortcut emits VK_CONTROL down, 'C' down/up, VK_CONTROL up
        val chordDiff = TextDiffEngine.diff("", "c")
        val (chordEvents, chordConsumed) = TextDiffEngine.buildEventsForDiff(
            chordDiff,
            ModifierState(ctrl = true)
        )
        assertTrue(chordConsumed)
        assertEquals(
            listOf(
                KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_CONTROL),
                KeyboardEvent.KeyDown('C'.code),
                KeyboardEvent.KeyUp('C'.code),
                KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_CONTROL)
            ),
            chordEvents
        )
    }

    @Test
    fun buildEventsForSpecialKey_wrapsActiveModifiersInNestedOrder() {
        val mods = ModifierState()
            .toggle(KeyboardModifier.CTRL)
            .toggle(KeyboardModifier.SHIFT)
        val events = TextDiffEngine.buildEventsForSpecialKey(WindowsVirtualKeys.VK_ESCAPE, mods)
        assertEquals(
            listOf(
                KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_CONTROL),
                KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_SHIFT),
                KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_ESCAPE),
                KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_ESCAPE),
                KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_SHIFT),
                KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_CONTROL)
            ),
            events
        )
    }

    @Test
    fun buildEventsForSpecialKey_supportsStandaloneModifierTapAndDeduplicatesSameModifier() {
        // Standalone Win key tap
        val winTap = TextDiffEngine.buildEventsForSpecialKey(WindowsVirtualKeys.VK_LWIN, ModifierState())
        assertEquals(
            listOf(
                KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_LWIN),
                KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_LWIN)
            ),
            winTap
        )

        // Tapping Win while Win+ is already armed must not duplicate KeyDown/KeyUp
        val winDedup = TextDiffEngine.buildEventsForSpecialKey(
            WindowsVirtualKeys.VK_LWIN,
            ModifierState(win = true)
        )
        assertEquals(winTap, winDedup)

        // Combining Alt+ with Shift tap (e.g. switch Windows keyboard layout)
        val altShift = TextDiffEngine.buildEventsForSpecialKey(
            WindowsVirtualKeys.VK_SHIFT,
            ModifierState(alt = true)
        )
        assertEquals(
            listOf(
                KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_MENU),
                KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_SHIFT),
                KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_SHIFT),
                KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_MENU)
            ),
            altShift
        )
    }
}
