package com.ai.assistance.operit.features.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OrbitSiteIconsTest {
    @Test
    fun websiteComesFromTheHostsThenTheNameThenAKnownService() {
        assertEquals("openai.com", OrbitSiteIcons.websiteOf("OpenAI", listOf("api.openai.com")))
        assertEquals("example.com.cn", OrbitSiteIcons.websiteOf("中转站", listOf("api.example.com.cn")))
        assertEquals("google.com", OrbitSiteIcons.websiteOf("Gemini", listOf("generativelanguage.googleapis.com")))
        // A relay's key named after the model maker belongs to the relay.
        assertEquals("relay.dev", OrbitSiteIcons.websiteOf("OpenAI", listOf("api.relay.dev:8443")))
        assertEquals("openai.com", OrbitSiteIcons.websiteOf("OpenAI.v2", listOf("api.openai.com")))
        assertEquals("openai.com", OrbitSiteIcons.websiteOf("OpenAI.production", emptyList()))
        assertEquals("tavily.com", OrbitSiteIcons.websiteOf("app.tavily.com", emptyList()))
        assertEquals("tavily.com", OrbitSiteIcons.websiteOf("Tavily 搜索", emptyList()))
        assertEquals("openrouter.ai", OrbitSiteIcons.websiteOf("OpenRouter", emptyList()))
        assertEquals("siliconflow.cn", OrbitSiteIcons.websiteOf("硅基流动", emptyList()))
    }

    @Test
    fun loginsAndTwoStepIssuersFindTheirWebsite() {
        assertEquals("github.com", OrbitSiteIcons.websiteOf("", listOf("gist.github.com")))
        assertEquals("aws.amazon.com", OrbitSiteIcons.websiteOf("Amazon Web Services", emptyList()))
        assertEquals("microsoft.com", OrbitSiteIcons.websiteOf("Microsoft", emptyList()))
        assertNull(OrbitSiteIcons.websiteOf("", listOf("192.168.1.1")))
        assertNull(OrbitSiteIcons.websiteOf("", listOf("github.local")))
    }

    @Test
    fun nothingPublicMeansNoWebsite() {
        assertNull(OrbitSiteIcons.websiteOf("我的服务", listOf("192.168.1.5", "nas.lan", "localhost", "[::1]")))
        assertNull(OrbitSiteIcons.websiteOf("Slackware", emptyList()))
        assertNull(OrbitSiteIcons.websiteOf("v1.0 key", emptyList()))
    }

    @Test
    fun iconLinksPreferTheSharpestPicture() {
        val page = """<html><head>
            <link rel="icon" href="/favicon.svg" type="image/svg+xml"/>
            <link rel="shortcut icon" href="/favicon.ico"/>
            <link rel="icon" href="/dark.png" sizes="512x512" media="(prefers-color-scheme: dark)"/>
            <link rel="mask-icon" href="/mask.png"/>
            <link rel="icon" href="http://plain.example.com/a.png" sizes="192x192"/>
            <link rel="apple-touch-icon" href="//cdn.example.com/touch.png"/>
        """.toByteArray()
        assertEquals(
            listOf("https://cdn.example.com/touch.png", "https://example.com/favicon.ico"),
            OrbitSiteIcons.iconLinks(page, "https://example.com/").map { it.toString() },
        )
    }
}