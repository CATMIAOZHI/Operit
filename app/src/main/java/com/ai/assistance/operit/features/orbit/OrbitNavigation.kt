package com.ai.assistance.operit.features.orbit

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Asks the Orbit page to show one of its chats: a tapped report notification or something shared
 * to Orbit. In memory only; the page takes the request once it is on screen.
 */
internal object OrbitNavigation {
    private val pending = MutableStateFlow<String?>(null)
    val pendingChat: StateFlow<String?> = pending

    fun openChat(chatId: String) { pending.value = chatId }

    fun consume(chatId: String) { pending.compareAndSet(chatId, null) }

    /**
     * The mail page of [orbitId], opened on one mail when its mailbox and id are given ([inInbox]: it lies in
     * the inbox), or on the [draft] with that id.
     */
    data class Mail(val orbitId: String, val box: String? = null, val id: String? = null, val draft: String? = null, val inInbox: Boolean = false)

    private val mail = MutableStateFlow<Mail?>(null)
    val pendingMail: StateFlow<Mail?> = mail

    fun openMail(request: Mail) { mail.value = request }

    fun consume(request: Mail) { mail.compareAndSet(request, null) }

    /** [path] in [orbitId]'s own folder, shown under System files; a folder's ends with "/", and "/" is the whole of it. */
    data class SystemFile(val orbitId: String, val path: String)

    private val systemFile = MutableStateFlow<SystemFile?>(null)
    val pendingSystemFile: StateFlow<SystemFile?> = systemFile

    fun openSystemFile(request: SystemFile) { systemFile.value = request }

    fun consume(request: SystemFile) { systemFile.compareAndSet(request, null) }
}
