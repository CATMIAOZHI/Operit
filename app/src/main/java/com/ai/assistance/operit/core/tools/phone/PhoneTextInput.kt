package com.ai.assistance.operit.core.tools.phone

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.ai.assistance.operit.core.tools.agent.ShowerController
import com.ai.assistance.showerclient.ShowerBinderRegistry
import com.ai.assistance.showerclient.ShowerController.Companion.FIELD_UNSEEN
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Types into the focused text field, never through the clipboard (the user's copied text stays as it was). */
internal object PhoneTextInput {
    const val NO_FIELD = "No focused text field could be found, so nothing was typed. Observe: if the field is not " +
        "focused, tap it once and type again; if it already looks focused, do not repeat this, use another way."
    const val CANNOT_TYPE = "Text cannot be set directly here, and this text cannot be typed key by key (it has " +
        "characters a keyboard cannot type such as Chinese, line breaks or tabs, or it is too long), so nothing was " +
        "typed. Do not retry it as it is; use another way, and ask the user only if there is none."
    const val NOT_SENT = "Typing could not be sent; part of the text may have been typed. Observe again."
    /** The keys went out, but a web page that hides its fields cannot be asked what arrived. */
    const val UNSEEN = "A web page has the focus but shows no text field to accessibility, so the text was sent as key presses " +
        "to wherever its cursor is, after clearing that line. Whether it arrived is not known: check on a screenshot. " +
        "Type it again only if the field is still empty there."
    const val BAD_DISPLAY = "The display must be a display number, so nothing was typed."
    /** Typed, but this Android version cannot select all, so the old text may still be there. */
    const val UNCONFIRMED = "The text was sent, but this Android version cannot surely clear the field first, so old " +
        "text may still be there. Observe before going on."

    /** The Shower connection that sets text on the main display for shell typing. */
    private const val MAIN = "orbit_main_text_input"
    /** After Shower failed to come up for the main display, shell typing does without it for this long. */
    private const val MAIN_RETRY_MS = 60_000L
    /** Longer text is not typed key by key (each key is a round trip to the app). */
    private const val MAX_KEYED = 300
    /** Shell commands joined with && into one run, up to about this many characters. */
    private const val MAX_BATCH = 1_500

    @Volatile private var mainFailedAt = 0L

    /**
     * Replaces the focused field's text on display [key] with [text]: set directly, or, where the
     * field refuses that, typed key by key (only characters a keyboard has). [ready] runs before
     * every change to the field (each key too); it throws to stop there. Null when typed, [UNSEEN] when
     * only sent, else why not.
     */
    suspend fun type(key: String, text: String, ready: () -> Unit = {}): String? {
        ready()
        when (ShowerController.setFocusedText(key, text)) {
            1 -> return null
            0 -> return NO_FIELD
            FIELD_UNSEEN -> return typeUnseen(key, text, ready)
        }
        // Refused, or this server cannot set text: key by key.
        val keys = keys(text) ?: return CANNOT_TYPE
        ready()
        if (!ShowerController.keyWithMeta(key, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)) return NOT_SENT
        delay(80)
        val going = begun(ready)
        going()
        if (!ShowerController.key(key, KeyEvent.KEYCODE_DEL)) return NOT_SENT
        return if (press(key, keys, going)) null else NOT_SENT
    }

    private suspend fun typeUnseen(key: String, text: String, ready: () -> Unit): String {
        val keys = keys(text) ?: return CANNOT_TYPE
        // Only the cursor's own line: should no field have it after all, "select all" would take in the whole page.
        ready()
        if (!ShowerController.key(key, KeyEvent.KEYCODE_MOVE_END)) return NOT_SENT
        val going = begun(ready)
        going()
        if (!ShowerController.keyWithMeta(key, KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)) return NOT_SENT
        going()
        if (!ShowerController.key(key, KeyEvent.KEYCODE_DEL)) return NOT_SENT
        return if (press(key, keys, going)) UNSEEN else NOT_SENT
    }

    /** [ready] once keys have gone out: stopped from then on, the text counts as tried, and the field may be half changed. */
    internal fun begun(ready: () -> Unit): () -> Unit = {
        try {
            ready()
        } catch (cut: PhoneActionsCut) {
            throw IllegalStateException("${cut.message} It stopped while typing: the field may be cleared or hold part of the text.", cut)
        }
    }

    private suspend fun press(key: String, keys: List<Pair<Int, Int>>, ready: () -> Unit): Boolean = keys.all { (code, meta) ->
        ready()
        if (meta == 0) ShowerController.key(key, code) else ShowerController.keyWithMeta(key, code, meta)
    }

    /** What became of text the user typed or pasted. */
    enum class Put { DONE, FAILED, NOT_FOR_PASSWORD }

    /**
     * Puts [text] the user typed for display [key] in at its cursor, as a keyboard there would: key by
     * key where keys can write it, else in one piece. That may take the clipboard, so it is not done for
     * a password ([secret]: known to be one). [ready] runs before each key; it throws to stop there.
     */
    suspend fun insert(key: String, text: String, secret: Boolean, ready: () -> Unit): Put {
        val keys = keys(text)
        if (keys != null) return if (press(key, keys, ready)) Put.DONE else Put.FAILED
        if (secret) return Put.NOT_FOR_PASSWORD
        ready()
        return when (ShowerController.insertText(key, text)) {
            1 -> Put.DONE
            -1 -> Put.NOT_FOR_PASSWORD
            else -> Put.FAILED
        }
    }

    /** Puts what the clipboard holds in at the cursor of display [key]; [text]: the words of it, if it has any. */
    suspend fun paste(key: String, text: String?, ready: () -> Unit): Put {
        // Keys always arrive; pasting, the app has to be let at the clipboard first.
        val keys = text?.let(::keys)
        ready()
        val sent = if (keys.isNullOrEmpty()) ShowerController.key(key, KeyEvent.KEYCODE_PASTE) else press(key, keys, ready)
        return if (sent) Put.DONE else Put.FAILED
    }

    /**
     * The same through shell commands, for [display] (null: the main display, as `input` picks it).
     * On the main display the text is set directly through Shower when it runs; otherwise, or where
     * the field refuses that, it is typed with `input text` (only characters a keyboard has). [shell]
     * runs one command and says whether it went. Null when typed, [UNCONFIRMED] when typed but the
     * old text may remain, else why not.
     */
    suspend fun typeByShell(context: Context, display: String?, text: String, shell: suspend (String) -> Boolean): String? {
        // Only a plain number goes into the shell command.
        val number = if (display.isNullOrBlank()) 0 else display.trim().toIntOrNull()?.takeIf { it >= 0 } ?: return BAD_DISPLAY
        // Shower sets text only from Android 11; before that it always says it cannot.
        if (number == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) when (setOnMain(context, text)) {
            1 -> return null
            0 -> return NO_FIELD
        }
        if (keys(text) == null) return CANNOT_TYPE
        // A display asked for by number, 0 included, is named; otherwise `input` picks the focused one.
        val d = if (display.isNullOrBlank()) "" else "-d $number "
        // Select all and delete where `input` can press keys together (Android 12); older versions only
        // have CLEAR, which many fields ignore.
        val canSelectAll = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val clear = if (canSelectAll) {
            listOf("input ${d}keycombination KEYCODE_CTRL_LEFT KEYCODE_A", "input ${d}keyevent KEYCODE_DEL")
        } else listOf("input ${d}keyevent KEYCODE_CLEAR")
        if (!run(clear, shell)) return NOT_SENT
        delay(300)
        // `input text` turns every "%s" into a space, so a literal "%s" goes as "%" then "s".
        val typing = mutableListOf<String>()
        for ((i, part) in text.split("%s").withIndex()) {
            if (i > 0) typing += listOf("input ${d}text ${quote("%")}", "input ${d}text s")
            if (part.isNotEmpty()) typing += "input ${d}text ${quote(part.replace(" ", "%s"))}"
        }
        return when {
            !run(typing, shell) -> NOT_SENT
            canSelectAll -> null
            else -> UNCONFIRMED
        }
    }

    /** Sets [text] on the main display through Shower: 1 set, 0 no field focused, null when Shower cannot. */
    private suspend fun setOnMain(context: Context, text: String): Int? {
        // A connection already on the main display is used as it is; only a missing or dead one is
        // set up again (a live one that cannot set text would not do better after that).
        if (ShowerController.getDisplayId(MAIN) == 0) {
            ShowerController.setFocusedText(MAIN, text)?.let { return it.takeIf { r -> r >= 0 } }
            if (ShowerBinderRegistry.hasAliveService()) return null
        }
        if (SystemClock.uptimeMillis() - mainFailedAt < MAIN_RETRY_MS && mainFailedAt != 0L) return null
        val prepared = try {
            ShowerController.prepareMainDisplay(MAIN, context)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!prepared) {
            mainFailedAt = SystemClock.uptimeMillis()
            return null
        }
        mainFailedAt = 0L
        return ShowerController.setFocusedText(MAIN, text)?.takeIf { it >= 0 }
    }

    /** Runs [commands] in order, a few joined with && per shell run, stopping at the first that fails. */
    private suspend fun run(commands: List<String>, shell: suspend (String) -> Boolean): Boolean {
        val batch = StringBuilder()
        for (command in commands) {
            if (batch.isNotEmpty() && batch.length + command.length + 4 > MAX_BATCH) {
                if (!shell(batch.toString())) return false
                batch.clear()
            }
            if (batch.isNotEmpty()) batch.append(" && ")
            batch.append(command)
        }
        return batch.isEmpty() || shell(batch.toString())
    }

    /** One shell word: single-quoted, with any single quote closed, escaped and reopened. */
    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /**
     * The key presses (key code, meta state) that type [text]; null when a keyboard cannot type it
     * all, or it should not be typed key by key: a line break or tab would press Enter or Tab (send a
     * message, run a search, move to another field) and the rest would land elsewhere.
     */
    internal fun keys(text: String): List<Pair<Int, Int>>? {
        if (text.isEmpty()) return emptyList()
        if (text.length > MAX_KEYED || text.any { it == '\n' || it == '\r' || it == '\t' }) return null
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray()) ?: return null
        return events.filter { it.action == KeyEvent.ACTION_DOWN && !KeyEvent.isModifierKey(it.keyCode) }
            .map { it.keyCode to it.metaState }
    }
}
