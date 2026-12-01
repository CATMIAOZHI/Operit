package com.ai.assistance.operit.data.model

/**
 * Data class to store information about an attachment This represents a file or content that can be
 * attached to a chat message
 */
data class AttachmentInfo(
        val filePath: String,
        val fileName: String,
        val mimeType: String,
        val fileSize: Long,
        val content: String = "", // Field to store inline content
        /**
         * One of an Orbit's own files, quoted in place: [filePath] is the file itself, not a copy,
         * so taking it out of the input box must never delete it.
         */
        val orbitReference: Boolean = false,
        /** Draft-only provenance for the floating window's screen-selection control. */
        @Transient internal val isScreenSelection: Boolean = false,
        /** Draft-only provenance for the fullscreen window's capture toggles. */
        @Transient internal val capture: AttachmentCapture? = null,
)

/** What a fullscreen capture toggle took when the message was sent. */
enum class AttachmentCapture { SCREEN, NOTIFICATIONS, LOCATION }
