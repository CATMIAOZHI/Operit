package com.ai.assistance.operit.ui.floating

enum class FloatingMode {
    WINDOW,
    BALL,
    VOICE_BALL,
    FULLSCREEN,
    RESULT_DISPLAY,
    SCREEN_OCR;

    val available: Boolean
        get() = CHAT_WINDOWS_ENABLED || (this != WINDOW && this != BALL)

    companion object {
        const val CHAT_WINDOWS_ENABLED = false

        internal fun canStart(requested: FloatingMode?, restoring: FloatingMode? = null): Boolean =
            (requested ?: restoring ?: WINDOW).available
    }
}
