package com.ai.assistance.operit.core.tools.defaultTool.standard

import org.junit.Assert.assertEquals
import org.junit.Test

class WebVisitContentTest {
    @Test fun preservesLongMarkdownLinkOrderAndTrailingNewlines() {
        val title = "Example\n---METADATA---\n---CONTENT---"
        val body = "  text\n\n".repeat(200_000) + "---CONTENT---\n\n"
        val extracted = ExtractedWebData(
            title, "resolved", "# $title\n\n---METADATA---\nauthor: First: Last\n\n---CONTENT---\n$body",
            listOf(ExtractedWebData.LinkInfo("two", "B"), ExtractedWebData.LinkInfo("one", "A")),
            imageLinks = listOf("image")
        )
        val visit = extracted.asVisit("requested", includeImageLinks = true)
        assertEquals("requested", visit.url)
        assertEquals("Example", visit.title)
        assertEquals(mapOf("author" to "First: Last"), visit.metadata)
        assertEquals(body, visit.content)
        assertEquals(listOf("two", "one"), visit.links.map { it.url })
        assertEquals(listOf("image"), visit.imageLinks)
    }

    @Test fun emptyBodyAndMetadataRemainEmpty() {
        val extracted = ExtractedWebData("Title", "url", "# Title\n\n---METADATA---\n\n---CONTENT---\n")
        val visit = extracted.asVisit("url", includeImageLinks = false)
        assertEquals("", visit.content)
        assertEquals(emptyMap<String, String>(), visit.metadata)
    }
}
