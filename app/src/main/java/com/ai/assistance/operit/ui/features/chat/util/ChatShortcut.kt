package com.ai.assistance.operit.ui.features.chat.util

enum class ChatShortcut(val command: String) {
    COMPACT("compact"), AUTO_COMPACT("autocompact"), CONTEXT("context"), MAX("max")
}

fun isOrbitCompactCommand(text: String, orbitDeveloperMode: Boolean): Boolean =
    orbitDeveloperMode && text.trim().equals("/compact", ignoreCase = true)

fun formatContextK(value: Float): String =
    java.math.BigDecimal(value.toString()).stripTrailingZeros().toPlainString()

/** What a model can read, given in K: 262.144 as "262K"; 976.5625 (a million tokens) and 1000 as "1M". */
fun formatModelWindow(valueK: Float): String =
    if (valueK < 950f) "${Math.round(valueK)}K"
    else java.math.BigDecimal(valueK.toString()).movePointLeft(3).setScale(1, java.math.RoundingMode.HALF_UP)
        .stripTrailingZeros().toPlainString() + "M"

/** Prefixes discover shortcuts. Only a full /compact in Orbit developer mode also runs on send. */
fun chatShortcutSuggestions(text: String): List<ChatShortcut> {
    if (!text.startsWith("/") || text.any { it == '\n' || it == '\r' }) return emptyList()
    val name = text.drop(1).substringBefore(' ').lowercase()
    if (name.any { !it.isLetter() }) return emptyList()
    return ChatShortcut.entries.filter { it.command.startsWith(name) }
}

fun chatShortcutArgument(text: String, shortcut: ChatShortcut): String =
    if (text.substringBefore(' ').equals("/${shortcut.command}", ignoreCase = true))
        text.substringAfter(' ', "").trim() else ""

fun parseContextK(text: String): Float? =
    Regex("""(?i)^(\d+(?:\.\d+)?)\s*k$""").matchEntire(text.trim())
        ?.groupValues?.get(1)?.toFloatOrNull()
        ?.takeIf { it.isFinite() && it > 0f && it <= 1_000_000f }

fun isValidShortcutArgument(shortcut: ChatShortcut, argument: String): Boolean =
    argument.isEmpty() || when (shortcut) {
        ChatShortcut.COMPACT -> false
        ChatShortcut.AUTO_COMPACT -> argument.equals("auto", true) || parseContextK(argument) != null
        ChatShortcut.CONTEXT -> parseContextK(argument) != null
        ChatShortcut.MAX -> argument.equals("on", true) || argument.equals("off", true)
    }
