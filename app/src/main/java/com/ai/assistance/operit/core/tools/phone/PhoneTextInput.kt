package com.ai.assistance.operit.core.tools.phone

import android.content.Context
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.ai.assistance.operit.core.tools.agent.ShowerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Types into the focused text field, never through the clipboard (the user's copied text stays as it was). */
internal object PhoneTextInput {
    const val NO_FIELD = "No text field is focused, so nothing was typed. Tap the text field first, then type."
    const val CANNOT_TYPE = "This text field does not take text set directly, and the text has characters a keyboard " +
        "cannot type key by key (such as Chinese), so nothing was typed. Ask the user to type it (they can take over), " +
        "or use another field or way."
    const val NOT_SENT = "Typing could not be sent; part of the text may have been typed. Observe again."
    const val BAD_DISPLAY = "The display must be a display number, so nothing was typed."

    /** The Shower connection that sets text on the main display for shell typing. */
    private const val MAIN = "orbit_main_text_input"

    /**
     * Replaces the focused field's text on display [key] with [text]: set directly, or, where the
     * field refuses that, typed key by key (only characters a keyboard has). [ready] runs before
     * every change to the field (each key too); it throws to stop there. Null when typed, else why not.
     */
    suspend fun type(key: String, text: String, ready: () -> Unit = {}): String? {
        ready()
        when (ShowerController.setFocusedText(key, text)) {
            1 -> return null
            0 -> return NO_FIELD
        }
        // Refused, or this server cannot set text: key by key.
        val keys = keys(text) ?: return CANNOT_TYPE
        ready()
        if (!ShowerController.keyWithMeta(key, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)) return NOT_SENT
        delay(80)
        ready()
        if (!ShowerController.key(key, KeyEvent.KEYCODE_DEL)) return NOT_SENT
        for ((code, meta) in keys) {
            ready()
            val sent = if (meta == 0) ShowerController.key(key, code) else ShowerController.keyWithMeta(key, code, meta)
            if (!sent) return NOT_SENT
        }
        return null
    }

    /**
     * The same through shell commands, for [display] (null or "0": the main display). On the main
     * display the text is set directly through Shower when it runs; otherwise, or where the field
     * refuses that, it is typed with `input text` (only characters a keyboard has). [shell] runs one
     * command and says whether it went. Null when typed, else why not.
     */
    suspend fun typeByShell(context: Context, display: String?, text: String, shell: suspend (String) -> Boolean): String? {
        // Only a plain number goes into the shell command.
        val number = if (display.isNullOrBlank()) 0 else display.trim().toIntOrNull()?.takeIf { it >= 0 } ?: return BAD_DISPLAY
        val main = number == 0
        if (main) {
            val prepared = try {
                ShowerController.prepareMainDisplay(MAIN, context)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (prepared) when (ShowerController.setFocusedText(MAIN, text)) {
                1 -> return null
                0 -> return NO_FIELD
            }
        }
        if (keys(text) == null) return CANNOT_TYPE
        val d = if (main) "" else "-d $number "
        if (!shell("input ${d}keyevent KEYCODE_CLEAR")) return NOT_SENT
        delay(300)
        // `input text` turns every "%s" into a space, so a literal "%s" goes as "%" then "s".
        val parts = text.split("%s")
        for ((i, part) in parts.withIndex()) {
            if (i > 0 && (!shell("input ${d}text ${quote("%")}") || !shell("input ${d}text s"))) return NOT_SENT
            for (line in part.split('\n').withIndex()) {
                if (line.index > 0 && !shell("input ${d}keyevent KEYCODE_ENTER")) return NOT_SENT
                if (line.value.isNotEmpty() && !shell("input ${d}text ${quote(line.value.replace(" ", "%s"))}")) return NOT_SENT
            }
        }
        return null
    }

    /** One shell word: single-quoted, with any single quote closed, escaped and reopened. */
    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** The key presses (key code, meta state) that type [text]; null when a keyboard cannot type it all. */
    private fun keys(text: String): List<Pair<Int, Int>>? {
        if (text.isEmpty()) return emptyList()
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray()) ?: return null
        return events.filter { it.action == KeyEvent.ACTION_DOWN && !KeyEvent.isModifierKey(it.keyCode) }
            .map { it.keyCode to it.metaState }
    }
}
