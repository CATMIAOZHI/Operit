package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserDownloadRefererTest {
    @Test
    fun sameSiteKeepsPathAndQueryButNotFragmentOrUser() {
        assertEquals(
            "https://a.com/p/x?q=1",
            downloadReferer("https://user:pw@a.com/p/x?q=1#secret", "https://a.com/file.zip"),
        )
    }

    @Test
    fun defaultPortCountsAsTheSameSite() {
        assertEquals("https://a.com/p?q=1", downloadReferer("https://a.com/p?q=1", "https://a.com:443/f"))
        assertEquals("http://a.com/p", downloadReferer("http://a.com:80/p", "http://a.com/f"))
    }

    @Test
    fun otherSiteGetsOnlyTheOrigin() {
        assertEquals("https://a.com/", downloadReferer("https://a.com/private?token=1", "https://cdn.b.com/f"))
    }

    @Test
    fun httpsToHttpSendsNothing() {
        assertNull(downloadReferer("https://a.com/p", "http://a.com/f"))
    }

    @Test
    fun redirectToAnotherSiteDropsCookiesAndNarrowsReferer() {
        val headers = mapOf("Cookie" to "sid=1", "Referer" to "https://a.com/p?q=1", "User-Agent" to "UA")
        val hop = browserRedirectHeaders("https://a.com/f", headers, "https://cdn.b.com/f")
        assertFalse(hop.containsKey("Cookie"))
        assertEquals("https://a.com/", hop["Referer"])
        assertEquals("UA", hop["User-Agent"])
    }

    @Test
    fun redirectOnTheSameSiteKeepsCookies() {
        val headers = mapOf("Cookie" to "sid=1", "Referer" to "https://a.com/p?q=1")
        val hop = browserRedirectHeaders("https://a.com/f", headers, "https://a.com/g")
        assertEquals("sid=1", hop["Cookie"])
        assertEquals("https://a.com/p?q=1", hop["Referer"])
    }

    @Test
    fun redirectToHttpDropsReferer() {
        val headers = mapOf("Referer" to "https://a.com/p")
        assertNull(browserRedirectHeaders("https://a.com/f", headers, "http://a.com/f")["Referer"])
    }
}
