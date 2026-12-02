package com.ai.assistance.operit.services.core

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.util.stream.Stream
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/** Keep active handles across page eviction without retaining message bodies or completed streams. */
internal class TranscriptLiveStreams {
    private class Entry(message: ChatMessage, stream: Stream<String>) {
        val handle = WeakReference(stream)
        val preview = message.isVariantPreview
        val selected = message.selectedVariantIndex
        val count = message.variantCount
    }
    private val entries = ConcurrentHashMap<Pair<String, Long>, Entry>()
    fun isEmpty() = entries.isEmpty()

    fun update(chatId: String, message: ChatMessage) {
        val key = chatId to message.timestamp
        val stream = message.contentStream
        if (stream == null) {
            entries.remove(key)
        } else if (entries[key]?.handle?.get() !== stream) {
            entries.entries.removeAll { it.value.handle.get() == null }
            entries[key] = Entry(message, stream)
        }
    }

    fun finishVariant(chatId: String, timestamp: Long, expected: Stream<String>) {
        val key = chatId to timestamp
        entries[key]?.takeIf { it.preview && it.handle.get() === expected }?.let { entries.remove(key, it) }
    }

    fun restore(chatId: String, stored: ChatMessage): ChatMessage {
        val entry = entries[chatId to stored.timestamp] ?: return stored
        val stream = entry.handle.get() ?: return stored
        if (stored.contentStream === stream) return stored
        return if (entry.preview) stored.copy(content = "", contentStream = stream, isVariantPreview = true,
            selectedVariantIndex = entry.selected, variantCount = entry.count)
        else stored.copy(contentStream = stream)
    }
}

internal fun ChatMessage.isPreviewOf(timestamp: Long, stream: Stream<String>) =
    this.timestamp == timestamp && isVariantPreview && contentStream === stream
