package com.ai.assistance.operit.core.tools.mcp

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class McpResultPreviewTest {
    @Test fun `full disk preserves already successful output and no false file path`() {
        val result = mcpResultPreview("abcdef", 3) { throw IOException("disk full") }
        assertTrue(result.startsWith("abc\n"))
        assertTrue(result.contains("could not be saved"))
        assertFalse(result.contains("read_file"))
    }
}
