package com.ai.assistance.operit.ui.floating

internal fun mergeFloatingDraftText(existing: String, addition: String): String {
    if (addition.isEmpty() || existing == addition || existing.endsWith("\n$addition")) return existing
    val separator = if (existing.isEmpty() || existing.endsWith('\n')) "" else "\n"
    val prefix = existing + separator
    return if (addition.startsWith(prefix)) addition else prefix + addition
}

internal fun retainFloatingVoiceDraft(target: FloatingComposerTarget, text: String) {
    FloatContext.retainDraft(target, text)
}
