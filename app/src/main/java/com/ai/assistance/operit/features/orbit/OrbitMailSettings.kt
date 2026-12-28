package com.ai.assistance.operit.features.orbit

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * How the user wants their mail: what the mail page's settings hold besides the reminders, which are
 * [OrbitMailWatch]'s. Orbit's own mail follows the sender and the signatures too.
 */
internal object OrbitMailSettings {
    private const val PREFS = "orbit_mail_settings"
    const val MAX_SIGNATURE = 500
    /** How long a mail can be taken back after sending, in seconds. */
    val UNDO_SECONDS = listOf(5, 10, 20, 30)

    private val version = MutableStateFlow(0)
    /** Changes with every setting here. */
    val changes: StateFlow<Int> = version.asStateFlow()

    /** Whom new mail comes from: a mailbox, and one of its aliases or null for its own address. */
    data class Sender(val box: String, val alias: String?)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun put(context: Context, key: String, value: Any?) {
        prefs(context).edit().apply {
            when (value) {
                null -> remove(key)
                is String -> putString(key, value)
                is Int -> putInt(key, value)
                is Boolean -> putBoolean(key, value)
                else -> error("Not a setting: $key")
            }
        }.apply()
        version.value++
    }

    /** The sender the user chose, or null when it is left to the app. */
    fun sender(context: Context, orbitId: String): Sender? =
        prefs(context).getString("from|$orbitId", null)?.split('\n')?.let { Sender(it[0], it.getOrNull(1)?.ifEmpty { null }) }

    fun setSender(context: Context, orbitId: String, sender: Sender?) =
        put(context, "from|$orbitId", sender?.let { it.box + "\n" + it.alias.orEmpty() })

    /** The chosen sender among [boxes], an alias only while its mailbox still has it; null when none was chosen or it is gone. */
    fun senderIn(context: Context, orbitId: String, boxes: List<OrbitPostbox>): Pair<OrbitPostbox, String?>? {
        val chosen = sender(context, orbitId) ?: return null
        val box = boxes.firstOrNull { it.id == chosen.box } ?: return null
        return box to chosen.alias?.takeIf { box.sendsFrom(it) }
    }

    fun undoSeconds(context: Context, orbitId: String): Int =
        prefs(context).getInt("undo|$orbitId", UNDO_SECONDS.first()).let { if (it in UNDO_SECONDS) it else UNDO_SECONDS.first() }

    fun setUndoSeconds(context: Context, orbitId: String, seconds: Int) = put(context, "undo|$orbitId", seconds)

    /** Whether pictures on the web load by themselves; the sender may then learn the mail was opened. */
    fun loadsPictures(context: Context, orbitId: String): Boolean = prefs(context).getBoolean("pictures|$orbitId", false)

    fun setLoadsPictures(context: Context, orbitId: String, on: Boolean) = put(context, "pictures|$orbitId", on)

    /** Whether a mail that is opened counts as read. */
    fun marksRead(context: Context, orbitId: String): Boolean = prefs(context).getBoolean("read|$orbitId", true)

    fun setMarksRead(context: Context, orbitId: String, on: Boolean) = put(context, "read|$orbitId", on)

    /** What goes under mail written in the mailbox [box], or null. */
    fun signature(context: Context, orbitId: String, box: String): String? =
        prefs(context).getString("sign|$orbitId|$box", null)?.ifBlank { null }

    fun setSignature(context: Context, orbitId: String, box: String, text: String) =
        put(context, "sign|$orbitId|$box", text.trim().take(MAX_SIGNATURE).ifEmpty { null })

    /** [body] with [signature] under it. */
    fun signed(body: String, signature: String?): String = when {
        signature.isNullOrBlank() -> body
        body.isBlank() -> signature
        else -> body.trimEnd() + "\n\n" + signature
    }

    /** The mailbox was disconnected: what was set for it goes. */
    fun boxRemoved(context: Context, orbitId: String, box: String) {
        if (sender(context, orbitId)?.box == box) setSender(context, orbitId, null)
        put(context, "sign|$orbitId|$box", null)
    }

    /** The Orbit is being deleted: its settings go. */
    fun forget(context: Context, orbitId: String) {
        val prefs = prefs(context)
        prefs.edit().apply { prefs.all.keys.filter { it.substringAfter('|').substringBefore('|') == orbitId }.forEach { remove(it) } }.apply()
    }
}
