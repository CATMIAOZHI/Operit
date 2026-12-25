package com.ai.assistance.operit.ui.common.markdown

// How many character cells text takes in a monospace code block, one visible symbol at a time.

private const val EDITOR_TAB_SPACES = 4
private const val ZERO_WIDTH_JOINER = 0x200D
private const val COMBINING_KEYCAP = 0x20E3

private fun editorCellWidth(codePoint: Int): Int {
    if (codePoint == '\t'.code) {
        return EDITOR_TAB_SPACES
    }
    return if (isWideEditorCodePoint(codePoint) || isEmojiLikeCodePoint(codePoint)) 2 else 1
}

private fun editorCodeUnitLength(
    text: CharSequence,
    offset: Int,
    limit: Int = text.length
): Int {
    val safeLimit = limit.coerceIn(0, text.length)
    val safeOffset = offset.coerceIn(0, safeLimit)
    if (safeOffset >= safeLimit) {
        return 0
    }
    val current = text[safeOffset]
    return if (
        Character.isHighSurrogate(current) &&
            safeOffset + 1 < safeLimit &&
            Character.isLowSurrogate(text[safeOffset + 1])
    ) {
        2
    } else {
        1
    }
}

private fun editorNextCharacterOffset(
    text: CharSequence,
    offset: Int,
    limit: Int = text.length
): Int {
    val safeLimit = limit.coerceIn(0, text.length)
    val safeOffset = offset.coerceIn(0, safeLimit)
    return (safeOffset + editorCodeUnitLength(text, safeOffset, safeLimit)).coerceAtMost(safeLimit)
}

internal fun editorNextSymbolOffset(
    text: CharSequence,
    offset: Int,
    limit: Int = text.length
): Int {
    val safeLimit = limit.coerceIn(0, text.length)
    val safeOffset = offset.coerceIn(0, safeLimit)
    if (safeOffset >= safeLimit) {
        return safeLimit
    }

    val firstChar = text[safeOffset]
    if (firstChar == '\n' || firstChar == '\t') {
        return (safeOffset + 1).coerceAtMost(safeLimit)
    }

    val firstCodePoint = Character.codePointAt(text, safeOffset)
    var end = editorNextCharacterOffset(text, safeOffset, safeLimit)

    if (isRegionalIndicator(firstCodePoint) && end < safeLimit) {
        val nextCodePoint = Character.codePointAt(text, end)
        if (isRegionalIndicator(nextCodePoint)) {
            end = (end + Character.charCount(nextCodePoint)).coerceAtMost(safeLimit)
        }
    }

    while (end < safeLimit) {
        val codePoint = Character.codePointAt(text, end)
        when {
            codePoint == ZERO_WIDTH_JOINER -> {
                end = (end + Character.charCount(codePoint)).coerceAtMost(safeLimit)
                if (end < safeLimit) {
                    end = editorNextCharacterOffset(text, end, safeLimit)
                }
            }

            isVariationSelector(codePoint) ||
                isEmojiModifier(codePoint) ||
                isCombiningMark(codePoint) ||
                codePoint == COMBINING_KEYCAP -> {
                end = (end + Character.charCount(codePoint)).coerceAtMost(safeLimit)
            }

            else -> return end
        }
    }

    return end
}

internal fun editorCellWidth(
    text: CharSequence,
    offset: Int,
    limit: Int = text.length
): Int {
    val safeLimit = limit.coerceIn(0, text.length)
    val safeOffset = offset.coerceIn(0, safeLimit)
    if (safeOffset >= safeLimit) {
        return 0
    }
    if (text[safeOffset] == '\t') {
        return EDITOR_TAB_SPACES
    }

    val firstCodePoint = Character.codePointAt(text, safeOffset)
    if (editorCellWidth(firstCodePoint) >= 2) {
        return 2
    }

    val end = editorNextSymbolOffset(text, safeOffset, safeLimit)
    var index = editorNextCharacterOffset(text, safeOffset, safeLimit)
    while (index < end) {
        val codePoint = Character.codePointAt(text, index)
        if (
            isEmojiLikeCodePoint(codePoint) ||
                isEmojiModifier(codePoint) ||
                isRegionalIndicator(codePoint) ||
                isVariationSelector(codePoint) ||
                codePoint == ZERO_WIDTH_JOINER ||
                codePoint == COMBINING_KEYCAP
        ) {
            return 2
        }
        index += Character.charCount(codePoint)
    }

    return 1
}

private fun isWideEditorCodePoint(codePoint: Int): Boolean {
    return when {
        codePoint in 0x4E00..0x9FFF -> true
        codePoint in 0x3400..0x4DBF -> true
        codePoint in 0x20000..0x2A6DF -> true
        codePoint in 0x2A700..0x2B73F -> true
        codePoint in 0x2B740..0x2B81F -> true
        codePoint in 0x2B820..0x2CEAF -> true
        codePoint in 0x3040..0x309F -> true
        codePoint in 0x30A0..0x30FF -> true
        codePoint in 0xAC00..0xD7AF -> true
        codePoint in 0xFF00..0xFFEF -> true
        codePoint in 0x3000..0x303F -> true
        else -> false
    }
}

private fun isEmojiLikeCodePoint(codePoint: Int): Boolean {
    return when {
        codePoint in 0x1F000..0x1FAFF -> true
        codePoint in 0x2600..0x27BF -> true
        else -> false
    }
}

private fun isEmojiModifier(codePoint: Int): Boolean {
    return codePoint in 0x1F3FB..0x1F3FF
}

private fun isRegionalIndicator(codePoint: Int): Boolean {
    return codePoint in 0x1F1E6..0x1F1FF
}

private fun isVariationSelector(codePoint: Int): Boolean {
    return codePoint in 0xFE00..0xFE0F || codePoint in 0xE0100..0xE01EF
}

private fun isCombiningMark(codePoint: Int): Boolean {
    return when (Character.getType(codePoint)) {
        Character.NON_SPACING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt() -> true
        else -> false
    }
}
