package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.util.ImagePoolManager
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.util.MediaBase64Limiter
import com.ai.assistance.operit.util.MediaPoolManager
import com.ai.assistance.operit.util.isSimplePoolCacheId

internal class MediaRequestBudget(
    private val images: Boolean,
    private val audio: Boolean = false,
    private val video: Boolean = false,
    private val toolImages: Boolean = false,
    private val toolRichInput: Boolean = false,
    private val gemini: Boolean = false,
    private val nativeGeminiTools: Boolean = gemini,
    private val signedImageBytes: (String) -> List<Long> = { emptyList() },
) {
    companion object {
        /** Additional user inputs consumed inside the same sampling/tool loop. */
        const val CONTINUATION = "operit.media.turnContinuation"
    }
    class Prepared(val owner: MediaRequestBudget, val history: List<PromptTurn>, val extraTokens: Int,
        val measuredHistory: List<PromptTurn> = history) : AbstractList<PromptTurn>() {
        override val size get() = history.size
        override fun get(index: Int) = history[index]
    }

    /** OpenCode #56983 uses 25/15 MiB of base64. Protect the current turn, including comparison photos. */
    fun prepare(
        history: List<PromptTurn>,
        imageSize: (String) -> Long? = ImagePoolManager::base64Length,
        clipSize: (String) -> Long? = MediaPoolManager::base64Length,
        sourceSize: (String) -> Long? = ImagePoolManager::sourceBase64Length,
    ): Prepared {
        if (!images && !audio && !video) return Prepared(this, history, 0)
        class Picture(val turn: Int, val id: String, val size: Long)
        val pictures = mutableListOf<Picture>()
        val dropped = mutableMapOf<Int, MutableSet<String>>()
        val userStart = history.indexOfLast { it.kind == PromptTurnKind.USER && it.metadata[CONTINUATION] != true }
        var tokens = 0L
        val clipsHistory = if (nativeGeminiTools && audio) limitGeminiAudioReplay(history, sizeOf = clipSize) else history
        for ((index, turn) in clipsHistory.withIndex()) {
            if (turn.kind == PromptTurnKind.SYSTEM) continue
            val result = turn.kind == PromptTurnKind.TOOL_RESULT
            val assistant = turn.kind == PromptTurnKind.ASSISTANT || turn.kind == PromptTurnKind.TOOL_CALL
            // Gemini replays its signed native response verbatim. Never rewrite a signed frame.
            if (gemini && assistant && turn.content.contains("<meta provider=\"gemini:content\"", ignoreCase = true)) {
                signedImageBytes(turn.content).forEach { size -> pictures.add(Picture(index, "", size)) }
                continue
            }
            if (!turn.content.contains("<link", ignoreCase = true)) continue
            val visible = when {
                assistant -> ChatMarkupRegex.toolTag.replace(ChatUtils.removeThinkingContent(turn.content), "")
                result && !toolImages -> ChatMarkupRegex.toolResultTag.replace(turn.content, "")
                else -> turn.content
            }
            var sidecars: Set<String>? = null
            if (images) for (tag in MediaLinkParser.extractImageLinkTags(visible)) {
                // Gemini never restores an arbitrary src from inside a tool's result.
                val size = imageSize(tag.id) ?: tag.sourcePath?.takeIf { isSimplePoolCacheId(tag.id) }?.takeIf {
                    if (!result || !nativeGeminiTools) true else {
                        val ids = sidecars ?: MediaLinkParser.extractImageLinkIds(
                            ChatMarkupRegex.toolResultTag.replace(turn.content, "")).toSet().also { sidecars = it }
                        tag.id in ids
                    }
                }?.let(sourceSize) ?: continue
                pictures.add(Picture(index, tag.id, size))
            }
            val richInput = turn.kind == PromptTurnKind.USER || turn.kind == PromptTurnKind.SUMMARY || (result && toolRichInput)
            if ((audio || video) && (richInput || gemini)) for (tag in MediaLinkParser.extractMediaLinkTags(visible)) {
                // #68645 estimates 650/500 base64 characters per audio/video token. Skip missing or
                // oversized clips that resolveMediaLink refuses. Never materialize the payload here.
                val unit = when {
                    audio && tag.type == "audio" -> 650
                    video && tag.type == "video" && (!result || toolRichInput) -> 500
                    else -> continue
                }
                val size = clipSize(tag.id) ?: continue
                if (size in 1..((MediaBase64Limiter.DEFAULT_MAX_DECODED_BYTES.toLong() + 2) / 3 * 4)) {
                    tokens += (size + unit - 1) / unit
                }
            }
        }
        val candidates = ArrayDeque<Picture>()
        var bytes = 0L
        var removed = 0
        val newestPicture = pictures.lastOrNull()?.turn
        val currentToolPicture = pictures.lastOrNull { it.turn >= userStart && history[it.turn].kind == PromptTurnKind.TOOL_RESULT }?.turn
        for (picture in pictures) {
            bytes += picture.size
            val protectedUser = picture.turn >= userStart && history[picture.turn].kind == PromptTurnKind.USER
            if (picture.id.isNotEmpty() && !protectedUser && picture.turn != newestPicture && picture.turn != currentToolPicture) {
                candidates.addLast(picture)
            }
            if (bytes <= (25L shl 20)) continue
            while (bytes > (15L shl 20) && candidates.isNotEmpty()) {
                val old = candidates.removeFirst()
                bytes -= old.size
                removed++
                dropped.getOrPut(old.turn) { mutableSetOf() }.add(old.id)
            }
        }
        // Below OpenCode's 1500/image estimate: with no size/detail billing metadata, a modest
        // allowance avoids triggering an early summary just because several thumbnails are attached.
        tokens += (pictures.size - removed) * 256L
        fun omitOldImages(turns: List<PromptTurn>) = if (dropped.isEmpty()) turns else turns.mapIndexed { index, turn ->
            dropped[index]?.let { turn.copy(content = MediaLinkParser.omitImages(turn.content, it)) } ?: turn
        }
        val measured = omitOldImages(clipsHistory)
        // Gemini already clips full replays after compiling tool roles. Keep its source for both
        // that path and server-side continuation, which checks the original history prefix.
        val sent = if (clipsHistory === history) measured else omitOldImages(history)
        return Prepared(this, sent, tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), measured)
    }
}
