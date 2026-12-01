package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.core.tools.OrbitConnectorPackages
import com.ai.assistance.operit.ui.permissions.PermissionLevel
import com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitServiceConnectorsTest {
    @Test
    fun catalogSearchFindsAllNewConnectors() {
        assertEquals(7, OrbitConnectorCatalog.all.size)
        assertEquals("imap", OrbitConnectorCatalog.search("qq邮箱").first().id)
        assertEquals("github", OrbitConnectorCatalog.search("github").first().id)
        assertEquals("webdav", OrbitConnectorCatalog.search("坚果云").first().id)
        assertEquals("cloudflare", OrbitConnectorCatalog.search("cloudflare").first().id)
        assertEquals("notion", OrbitConnectorCatalog.search("notion").first().id)
    }

    @Test
    fun allServiceConnectorToolsEnforceReadVsConfirmEachRules() {
        val builtIn: (String) -> Boolean = { false }
        val readTools = listOf(
            "orbit_imap:mail",
            "orbit_github:github",
            "orbit_webdav:webdav",
            "orbit_cloudflare:cloudflare",
            "orbit_notion:notion",
        )
        val actTools = listOf(
            "orbit_imap:mail_send",
            "orbit_github:github_act",
            "orbit_webdav:webdav_write",
            "orbit_cloudflare:cloudflare_act",
            "orbit_notion:notion_write",
        )
        for (tool in readTools) {
            assertNotNull(tool, OrbitConnectorPackages.alias(tool))
            assertTrue(tool, OrbitConnectorPackages.isReadTool(tool))
            assertFalse(tool, OrbitConnectorSend.isSendTool(tool))
            assertFalse(tool, OrbitConnectorSend.confirmsEach(tool))
            assertEquals(tool, PermissionLevel.ALLOW, orbitDefaultPermissionLevel(tool, false, builtIn))
        }
        for (tool in actTools) {
            assertNotNull(tool, OrbitConnectorPackages.alias(tool))
            assertFalse(tool, OrbitConnectorPackages.isReadTool(tool))
            assertTrue(tool, OrbitConnectorSend.isSendTool(tool))
            assertTrue(tool, OrbitConnectorSend.confirmsEach(tool))
            // Even under full access, every connector write/send action requires per-card confirmation.
            assertEquals(tool, PermissionLevel.ASK, orbitDefaultPermissionLevel(tool, true, builtIn))
        }
    }

    @Test
    fun imapIdRoundTripAndConfigValidation() {
        val encoded = OrbitImapBox.encodeId("INBOX/工作", 42819L)
        val (folder, uid) = OrbitImapBox.decodeId(encoded)
        assertEquals("INBOX/工作", folder)
        assertEquals(42819L, uid)

        val cfg = OrbitImapBox.ServerConfig.validated(
            "user@qq.com", "", "imap.qq.com", 993, true, "smtp.qq.com", 465, true
        )
        assertEquals("user@qq.com", cfg.username)
        assertTrue(runCatching {
            OrbitImapBox.ServerConfig.validated("not-an-email", "", "imap.qq.com", 993, true, "smtp.qq.com", 465, true)
        }.isFailure)
        assertTrue(runCatching {
            OrbitImapBox.ServerConfig.validated("a@b.com", "", "bad host", 993, true, "smtp.qq.com", 465, true)
        }.isFailure)

        assertEquals("GB18030", OrbitImapBox.charsetOf("text/plain; charset=gb2312").name())
        assertEquals("UTF-8", OrbitImapBox.charsetOf("text/plain; charset=nonexistent-cs").name())
    }

    @Test
    fun githubRepoValidation() {
        assertEquals("CATMIAOZHI" to "Orbit", OrbitGitHubBox.validateRepo("CATMIAOZHI/Orbit"))
        assertEquals("CATMIAOZHI" to "Orbit", OrbitGitHubBox.validateRepo("https://github.com/CATMIAOZHI/Orbit.git"))
        assertTrue(runCatching { OrbitGitHubBox.validateRepo("../secret/repo") }.isFailure)
        assertTrue(runCatching { OrbitGitHubBox.validateRepo("onlyowner") }.isFailure)
        assertTrue(runCatching { OrbitGitHubBox.validateRepo("a/b/c") }.isFailure)
    }

    @Test
    fun webDavUrlPathAndMultistatusSafety() {
        val base = OrbitWebDavBox.validateBaseUrl("https://dav.jianguoyun.com/dav")
        assertEquals("https://dav.jianguoyun.com/dav/", base.toString())
        assertEquals("http://192.168.1.10:5244/dav/", OrbitWebDavBox.validateBaseUrl("http://192.168.1.10:5244/dav").toString())
        assertEquals("http://100.88.1.2:8080/dav/", OrbitWebDavBox.validateBaseUrl("http://100.88.1.2:8080/dav").toString())
        // Public HTTP and embedded credentials must be rejected.
        assertTrue(runCatching { OrbitWebDavBox.validateBaseUrl("http://dav.example.com/dav/") }.isFailure)
        // Spoofed public domains containing private-IP-looking numeric labels must be rejected!
        assertTrue(runCatching { OrbitWebDavBox.validateBaseUrl("http://192.168.1.1.evil.com/dav/") }.isFailure)
        assertTrue(runCatching { OrbitWebDavBox.validateBaseUrl("http://10.0.0.1.attacker.net/dav/") }.isFailure)
        assertTrue(runCatching { OrbitWebDavBox.validateBaseUrl("http://nas.local/dav/") }.isFailure)
        assertTrue(runCatching { OrbitWebDavBox.validateBaseUrl("https://user:pass@dav.example.com/dav/") }.isFailure)

        val (rel, url) = OrbitWebDavBox.resolveUrl(base, "/notes/hello world.md")
        assertEquals("/notes/hello world.md", rel)
        assertTrue(url.toString().startsWith("https://dav.jianguoyun.com/dav/notes/"))
        assertTrue(runCatching { OrbitWebDavBox.resolveUrl(base, "/../etc/passwd") }.isFailure)

        // Direct child href filtering: rejects self, nested grandchildren, and cross-origin hrefs.
        assertEquals("笔记", OrbitWebDavBox.directChildSegment(base, "/dav/%E7%AC%94%E8%AE%B0/"))
        assertEquals("report.txt", OrbitWebDavBox.directChildSegment(base, "/dav/report.txt"))
        assertEquals(null, OrbitWebDavBox.directChildSegment(base, "/dav/"))
        assertEquals(null, OrbitWebDavBox.directChildSegment(base, "/dav/a/b.txt"))
        assertEquals(null, OrbitWebDavBox.directChildSegment(base, "/dav/a%2Fb.txt"))
        assertEquals(null, OrbitWebDavBox.directChildSegment(base, "/dav/a%5Cb.txt"))
        assertEquals(null, OrbitWebDavBox.directChildSegment(base, "/dav/report.txt%20"))
        assertEquals(null, OrbitWebDavBox.directChildSegment(base, "/dav//report.txt"))
        assertEquals(null, OrbitWebDavBox.directChildSegment(base, "https://other.example.com/dav/file.txt"))

        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/</d:href>
                <d:propstat>
                  <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/%E7%AC%94%E8%AE%B0/</d:href>
                <d:propstat>
                  <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/report.txt</d:href>
                <d:propstat>
                  <d:prop>
                    <d:displayname>report.txt</d:displayname>
                    <d:getcontentlength>1234</d:getcontentlength>
                    <d:resourcetype/>
                  </d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val entries = OrbitWebDavBox.parseMultistatus(xml)
        assertEquals(3, entries.size)
        assertTrue(entries[1].isDir)
        assertEquals("笔记", entries[1].name)
        assertFalse(entries[2].isDir)
        assertEquals(1234L, entries[2].size)

        // Streaming SAX parser caps at 500 responses and marks truncated=true.
        val bigXml = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">""")
            repeat(505) { i ->
                append("<d:response><d:href>/dav/file-$i.txt</d:href></d:response>")
            }
            append("</d:multistatus>")
        }
        val bigRes = OrbitWebDavBox.parseMultistatusResult(bigXml)
        assertEquals(500, bigRes.entries.size)
        assertTrue(bigRes.truncated)

        // DOCTYPE declarations must be rejected (XXE / entity-expansion protection).
        val dtdXml = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY x "y">]><d:multistatus xmlns:d="DAV:"/>"""
        assertTrue(runCatching { OrbitWebDavBox.parseMultistatusResult(dtdXml) }.isFailure)

        // Overlong href (>4096 chars) is dropped instead of truncated to another path.
        val hugeHrefXml = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/${"a".repeat(5000)}</d:href></d:response></d:multistatus>"""
        assertEquals(0, OrbitWebDavBox.parseMultistatus(hugeHrefXml).size)
    }

    @Test
    fun notionIdAndBlockConversion() {
        assertEquals("12345678-1234-1234-1234-1234567890ab",
            OrbitNotionBox.validateId("12345678-1234-1234-1234-1234567890ab", "page_id"))
        assertEquals("123456781234123412341234567890ab",
            OrbitNotionBox.validateId("https://www.notion.so/My-Page-123456781234123412341234567890ab", "page_id"))
        assertTrue(runCatching { OrbitNotionBox.validateId("../bad", "page_id") }.isFailure)

        val blocks = OrbitNotionBox.textToBlocks("# Title\n- item 1\n- [x] done\nhello")
        assertEquals(4, blocks.length())
        val list = (0 until blocks.length()).map { blocks.getJSONObject(it) }
        val rendered = OrbitNotionBox.renderBlocks(list)
        // Convert rich_text text.content -> plain_text for rendering verification.
        val readable = list.map { b ->
            val copy = JSONObject(b.toString())
            val type = copy.optString("type")
            val arr = copy.optJSONObject(type)?.optJSONArray("rich_text") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val rt = arr.getJSONObject(i)
                rt.put("plain_text", rt.optJSONObject("text")?.optString("content").orEmpty())
            }
            copy
        }
        val text = OrbitNotionBox.renderBlocks(readable)
        assertTrue(text.contains("# Title"))
        assertTrue(text.contains("- item 1"))
        assertTrue(text.contains("- [x] done"))
        assertTrue(text.contains("hello"))
        assertTrue(rendered.contains("# "))

        // Long lines are split losslessly into multiple rich_text segments instead of truncated.
        val longLine = "a".repeat(2500)
        val longBlocks = OrbitNotionBox.textToBlocks(longLine)
        assertEquals(1, longBlocks.length())
        val rich = longBlocks.getJSONObject(0).getJSONObject("paragraph").getJSONArray("rich_text")
        assertEquals(2, rich.length())
        assertEquals(1800, rich.getJSONObject(0).getJSONObject("text").getString("content").length)
        assertEquals(700, rich.getJSONObject(1).getJSONObject("text").getString("content").length)

        // Splitting across a surrogate pair (emoji straddling char index 1799..1800) must not corrupt UTF-16.
        val emojiBoundary = "x".repeat(1799) + "😀" + "y".repeat(10)
        val emojiRich = OrbitNotionBox.textToBlocks(emojiBoundary)
            .getJSONObject(0).getJSONObject("paragraph").getJSONArray("rich_text")
        assertEquals(2, emojiRich.length())
        val part1 = emojiRich.getJSONObject(0).getJSONObject("text").getString("content")
        val part2 = emojiRich.getJSONObject(1).getJSONObject("text").getString("content")
        assertEquals(1799, part1.length)
        assertTrue(part2.startsWith("😀"))
        assertEquals(emojiBoundary, part1 + part2)

        // Over 80 blocks is rejected upfront instead of silently dropped.
        val tooMany = (1..85).joinToString("\n") { "line $it" }
        assertTrue(runCatching { OrbitNotionBox.textToBlocks(tooMany) }.isFailure)
    }
}
