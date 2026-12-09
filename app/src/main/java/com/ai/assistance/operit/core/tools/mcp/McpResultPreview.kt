package com.ai.assistance.operit.core.tools.mcp

import java.io.File
import java.io.IOException

/** The remote work already succeeded; a local cache failure only affects access to the remainder. */
internal fun mcpResultPreview(result: String, limit: Int, save: () -> File): String {
    val preview = result.take(limit).trimEnd()
    val file = try {
        save()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
    val omitted = result.length - limit
    if (file == null) return "$preview\n\n[Tool succeeded. Full result could not be saved; $omitted characters omitted.]"
    return "$preview\n\n[Result too long. Full MCP result saved to file: ${file.absolutePath}]\n[Original result length: ${result.length} chars, inline preview omitted $omitted chars]\nUse read_file_part or grep_code to inspect the saved file."
}
