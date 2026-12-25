package com.ai.assistance.operit.pet

import kotlinx.coroutines.flow.MutableStateFlow

/** When the pet steps aside: while the voice window shows its ball, or is kept hidden. */
enum class FloatingPetEntryMode { NONE, HIDDEN, VOICE_BALL }

object FloatingPetEntry {
    val mode = MutableStateFlow(FloatingPetEntryMode.NONE)

    /** Conversation the voice window currently shows; the pet's bubble follows it. */
    val chatId = MutableStateFlow<String?>(null)
}
