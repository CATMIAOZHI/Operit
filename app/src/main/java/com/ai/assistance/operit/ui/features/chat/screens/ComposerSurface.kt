package com.ai.assistance.operit.ui.features.chat.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/** A host such as Orbit can keep the chat composed behind another page. */
internal val LocalComposerRouteVisible = compositionLocalOf<(String?) -> Boolean> { { true } }
internal val LocalOrbitDeveloperMode = compositionLocalOf { false }
/** Where the chat tells its host how high its input box is, in pixels, so what floats over it can stay clear. */
internal val LocalComposerHeight = compositionLocalOf<MutableIntState?> { null }

internal class ComposerSurface(private val visible: () -> Boolean) : () -> Boolean {
    @Volatile private var closed = false
    override fun invoke(): Boolean = !closed && visible()
    fun close() { closed = true }
}

@Composable
internal fun rememberComposerSurface(owner: Any, overrideId: String?, writablePage: Boolean, chatId: String?): () -> Boolean {
    val visible = rememberUpdatedState(LocalComposerRouteVisible.current)
    val currentRoute = com.ai.assistance.operit.ui.main.LocalActiveRouteId.current
    val routeId = currentRoute?.invoke()
    val page = remember(owner, overrideId, writablePage, routeId) {
        ComposerSurface { writablePage && currentRoute?.invoke() == routeId && visible.value(overrideId) }
    }
    DisposableEffect(page) { onDispose(page::close) }
    val selection = remember(page, chatId) { ComposerSurface(page) }
    DisposableEffect(selection) { onDispose(selection::close) }
    // Opening the chat created by the first send changes null into a real ID on the same page.
    return if (chatId == null) page else selection
}
