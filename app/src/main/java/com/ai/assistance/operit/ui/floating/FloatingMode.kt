package com.ai.assistance.operit.ui.floating

enum class FloatingMode {
    VOICE_BALL,
    FULLSCREEN,
    RESULT_DISPLAY,
    SCREEN_OCR;

    companion object {
        /** Null for a missing or unknown name, such as the removed chat window's in old settings. */
        internal fun named(name: String?): FloatingMode? = entries.firstOrNull { it.name == name }
    }
}
