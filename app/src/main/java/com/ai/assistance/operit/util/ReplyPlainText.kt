package com.ai.assistance.operit.util

import com.ai.assistance.operit.util.markdown.InlineDirectives
import com.ai.assistance.operit.util.markdown.MarkdownProcessorType
import com.ai.assistance.operit.util.stream.Stream
import com.ai.assistance.operit.util.stream.stream
import com.ai.assistance.operit.util.streamnative.nativeMarkdownSplitByBlock

/** A reply as words only, for reading aloud, notifications and other apps. */
object ReplyPlainText {
    private val FENCED_CODE_BLOCK_REGEX = Regex("```[^\\r\\n`]*[\\r\\n]?[\\s\\S]*?```")
    private val UNCLOSED_FENCED_CODE_BLOCK_REGEX = Regex("```[^\\r\\n`]*[\\r\\n]?[\\s\\S]*$")

    /** The reply being written, without code and tool blocks, for reading aloud as it comes. */
    fun forSpeech(sourceStream: Stream<String>): Stream<Char> = stream {
        var lastCharWasNewline = true

        suspend fun emitText(text: String) {
            text.forEach { char ->
                val isCurrentCharNewline = char == '\n'
                if (isCurrentCharNewline) {
                    if (!lastCharWasNewline) {
                        emit('\n')
                        lastCharWasNewline = true
                    }
                } else if (char.isWhitespace() && lastCharWasNewline) {
                    Unit
                } else {
                    emit(char)
                    lastCharWasNewline = false
                }
            }
        }

        sourceStream.nativeMarkdownSplitByBlock().collect { blockGroup ->
            val blockType = blockGroup.tag ?: MarkdownProcessorType.PLAIN_TEXT
            when (blockType) {
                MarkdownProcessorType.XML_BLOCK,
                MarkdownProcessorType.CODE_BLOCK -> {
                    blockGroup.stream.collect { }
                    if (!lastCharWasNewline) {
                        emit('\n')
                        lastCharWasNewline = true
                    }
                }

                else -> {
                    blockGroup.stream.collect { piece ->
                        emitText(piece)
                    }
                }
            }
        }
    }

    /** The reply without its thinking and tool blocks; a text with no block stays as it is. */
    private fun withoutXmlBlocks(content: String): String {
        if (content.isBlank()) return ""
        val blocks = StructuredAssistantContentParser.parse(content)
        if (blocks.isEmpty()) return content
        return blocks
            .filter { it.kind == StructuredAssistantContentParser.BlockKind.TEXT }
            .joinToString("") { it.rawContent }
    }

    /** The words meant for the reader, Markdown included, without thinking and tool blocks. */
    fun visible(content: String): String =
        ChatUtils.removeThinkingContent(
            ChatUtils.stripGeminiThoughtSignatureMeta(
                withoutXmlBlocks(content)
            )
        ).trim()

    /** 清理内容中的状态标签、XML 标签和 Markdown 标记，只保留纯文本 */
    fun clean(content: String): String {
        return InlineDirectives.toPlainText(visible(content))
            .replace(FENCED_CODE_BLOCK_REGEX, " ")
            .replace(UNCLOSED_FENCED_CODE_BLOCK_REGEX, " ")
            // 移除状态标签
            .replace(ChatMarkupRegex.statusTag, "")
            .replace(ChatMarkupRegex.statusSelfClosingTag, "")
            // 移除工具标签
            .replace(ChatMarkupRegex.toolTag, "")
            .replace(ChatMarkupRegex.toolSelfClosingTag, "")
            // 移除工具结果标签
            .replace(ChatMarkupRegex.toolResultTag, "")
            .replace(ChatMarkupRegex.toolResultSelfClosingTag, "")
            // 移除emotion标签（旧消息里可能还有）
            .replace(ChatMarkupRegex.emotionTag, "")

            // --- 新增：移除Markdown相关标记 ---
            // 1. 移除图片和链接，保留替代文本或链接文本
            .replace(Regex("!?\\[(.*?)\\]\\(.*?\\)"), "$1")
            // 2. 移除标题标记
            .replace(Regex("^#+\\s*", RegexOption.MULTILINE), "")
            // 3. 移除引用标记
            .replace(Regex("^>\\s*", RegexOption.MULTILINE), "")
            // 4. 移除列表标记
            .replace(Regex("^[\\*\\-\\+]\\s+", RegexOption.MULTILINE), "")
            .replace(Regex("^\\d+\\.\\s+", RegexOption.MULTILINE), "")
            // 5. 移除代码块标记
            .replace(Regex("```[a-zA-Z]*\\n?|\\n?```"), "")
            // 6. 移除加粗、斜体、删除线 (注意顺序和互斥)
            .replace(Regex("(\\*\\*\\*|___)(.+?)\\1"), "$2") // 加粗斜体
            .replace(Regex("(\\*\\*|__(?!MD_ENTITY__))(.+?)\\1"), "$2") // 加粗 (避免匹配占位符)
            .replace(Regex("(\\*|_)(.+?)\\1"), "$2")        // 斜体
            .replace(Regex("~~(.+?)~~"), "$1")              // 删除线
            // 7. 移除行内代码
            .replace(Regex("`(.+?)`"), "$1")
            // 8. 移除水平线
            .replace(Regex("^[-_*]{3,}\\s*$", RegexOption.MULTILINE), "")
            // --- Markdown移除结束 ---

            // 移除其他常见的XML标签
            .replace(ChatMarkupRegex.anyXmlTag, "")
            // 清理多余的空白
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
