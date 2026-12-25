package com.ai.assistance.operit.data.preferences

import android.content.Context
import com.ai.assistance.operit.data.model.ActivePrompt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

class ActivePromptManager private constructor(context: Context) {

    private val characterCardManager = CharacterCardManager.getInstance(context)

    /** With no card picked (or a role group picked before those were removed), the default card is active. */
    val activePromptFlow: Flow<ActivePrompt> =
        characterCardManager.observeActiveCharacterCardId()
            .map { cardId ->
                ActivePrompt.CharacterCard(
                    cardId?.takeIf { it.isNotBlank() } ?: CharacterCardManager.DEFAULT_CHARACTER_CARD_ID
                )
            }
            .distinctUntilChanged()

    suspend fun getActivePrompt(): ActivePrompt = activePromptFlow.first()

    suspend fun setActivePrompt(prompt: ActivePrompt) {
        characterCardManager.setActiveCharacterCard(prompt.id)
    }

    suspend fun activateForChatBinding(characterCardName: String?) {
        val targetCard =
            characterCardName?.trim()?.takeIf { it.isNotBlank() }
                ?.let { characterCardManager.findCharacterCardByName(it) }
        setActivePrompt(
            ActivePrompt.CharacterCard(targetCard?.id ?: CharacterCardManager.DEFAULT_CHARACTER_CARD_ID)
        )
    }

    suspend fun resolveActiveCardIdForSend(): String = getActivePrompt().id

    companion object {
        @Volatile
        private var INSTANCE: ActivePromptManager? = null

        fun getInstance(context: Context): ActivePromptManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: ActivePromptManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
