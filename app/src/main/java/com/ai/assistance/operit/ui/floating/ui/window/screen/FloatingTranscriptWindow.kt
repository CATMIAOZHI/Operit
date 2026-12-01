package com.ai.assistance.operit.ui.floating.ui.window.screen

internal fun floatingTranscriptReady(selected: String?, displayed: String?, opening: String?, resolved: Boolean?): Boolean =
    com.ai.assistance.operit.services.core.chatWindowReady(selected, displayed, opening, resolved)

// Bundle-saveable item keys distinguish stored rows from loading controls and pending sends.
internal data class FloatingMessageKey(val chatId: String?, val sender: String, val timestamp: Long) : java.io.Serializable

internal fun floatingViewportRange(chatId: String, keys: Sequence<Any>): LongRange? {
    var low = Long.MAX_VALUE
    var high = Long.MIN_VALUE
    for (key in keys) {
        if (key is FloatingMessageKey && key.chatId == chatId) {
            low = minOf(low, key.timestamp)
            high = maxOf(high, key.timestamp)
        }
    }
    return if (low <= high) low..high else null
}
