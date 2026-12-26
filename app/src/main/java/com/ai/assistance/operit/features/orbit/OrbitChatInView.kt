package com.ai.assistance.operit.features.orbit

import androidx.lifecycle.Lifecycle
import java.util.concurrent.ConcurrentHashMap

/**
 * Which Orbit chat the user is reading right now. A message in it needs no notification; one in any
 * other chat does, also while another page of the app (the browser, the settings) is open.
 */
object OrbitChatInView {
    private class View(val chatId: String, val lifecycle: Lifecycle)

    private val views = ConcurrentHashMap<Any, View>()

    /** [owner] shows [chatId] with nothing over it, until [hide]; it counts only while [lifecycle] is resumed. */
    fun show(owner: Any, chatId: String, lifecycle: Lifecycle) {
        views[owner] = View(chatId, lifecycle)
    }

    fun hide(owner: Any) {
        views.remove(owner)
    }

    /**
     * Any thread. The lifecycle is read here and not kept from the last composition: a screen going to
     * the background may stop drawing before it can say it is gone.
     */
    fun isRead(chatId: String): Boolean =
        views.values.any { it.chatId == chatId && it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
}
