package com.ai.assistance.operit.services.core

enum class ChatSelectionMode {
    FOLLOW_GLOBAL,
    LOCAL_ONLY
}

internal fun chatWindowReady(selected: String?, displayed: String?, opening: String?, resolved: Boolean?): Boolean =
    resolved != null && (opening == null || opening == selected) && selected == displayed && (selected != null || resolved)
