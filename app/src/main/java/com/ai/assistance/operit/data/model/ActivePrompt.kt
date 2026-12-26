package com.ai.assistance.operit.data.model

/** Who the app's chats speak as: the active role card. */
sealed interface ActivePrompt {
    val id: String

    data class CharacterCard(override val id: String) : ActivePrompt
}
