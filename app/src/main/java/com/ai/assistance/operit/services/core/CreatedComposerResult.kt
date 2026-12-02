package com.ai.assistance.operit.services.core

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** A failed first display can still own a committed conversation and its unsent input. */
internal class FirstComposerChat(
    private val openingGeneration: Long,
    private val onReady: (String) -> Unit,
    private val onUnavailable: (String?) -> Unit,
) {
    private var createdId: String? = null
    private var dispatched = false

    suspend fun persist(create: suspend () -> String) {
        // Capture Room's result even when the creating surface closes during the insert.
        withContext(NonCancellable) { createdId = create() }
    }

    fun dispatch(currentGeneration: Long) {
        if (currentGeneration != openingGeneration) return
        onReady(checkNotNull(createdId))
        dispatched = true
    }

    fun finish() {
        if (!dispatched) onUnavailable(createdId)
    }
}

internal data class CreatedChatSelection(
    val created: String,
    val previousRuntime: String?,
    val previousPersisted: String?,
) {
    fun stillOpening(selected: String?, opening: String?): Boolean =
        selected == previousRuntime && opening == created

    fun canPublish(persisted: String?, selected: String?, opening: String?): Boolean =
        persisted == previousPersisted && stillOpening(selected, opening)
}

/** Null while the first selection is loading, false once another selection supersedes it. */
internal fun createdComposerResult(
    created: String, previous: String?, selected: String?, displayed: String?, opening: String?, failed: String?,
): Boolean? = when {
    failed == created || (opening != null && opening != created) -> false
    selected == created -> if (displayed == created) true else null
    selected == previous && opening == created -> null
    else -> false
}
