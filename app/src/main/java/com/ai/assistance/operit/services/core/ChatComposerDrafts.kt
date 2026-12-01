package com.ai.assistance.operit.services.core

import androidx.compose.ui.text.input.TextFieldValue
import java.util.concurrent.ConcurrentHashMap

internal class ChatComposerDrafts {
    private val drafts = ConcurrentHashMap<String, TextFieldValue>()
    @Volatile private var emptyDraft: TextFieldValue? = null

    fun get(chatId: String?): TextFieldValue? = if (chatId == null) emptyDraft else drafts[chatId]

    fun save(chatId: String?, value: TextFieldValue) {
        if (chatId == null) emptyDraft = value.takeIf { it.text.isNotEmpty() }
        else if (value.text.isEmpty()) drafts.remove(chatId)
        else drafts[chatId] = value
    }

    fun switch(previous: String?, selected: String?, visibleDraft: TextFieldValue, adoptEmpty: Boolean): TextFieldValue {
        save(previous, visibleDraft)
        if (adoptEmpty && previous == null && selected != null && get(selected) == null) {
            emptyDraft?.let { drafts[selected] = it }
            emptyDraft = null
        }
        return get(selected) ?: TextFieldValue("")
    }

    fun restoreFirstChatDraft(created: String, submitted: String) {
        if (submitted.isEmpty()) return
        val original = emptyDraft?.takeIf { it.text == submitted }
        val existing = get(created)
        if (existing == null) save(created, original ?: TextFieldValue(submitted))
        else if (existing.text != submitted && !existing.text.startsWith("$submitted\n\n")) {
            save(created, TextFieldValue("$submitted\n\n${existing.text}"))
        }
        if (original != null) emptyDraft = null
    }
}
