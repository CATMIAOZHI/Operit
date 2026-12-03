package com.ai.assistance.operit.features.orbit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

class OrbitVaultRedactTest {
    private fun referenceForms(secrets: Collection<String>): List<String> =
        secrets.filter { it.isNotEmpty() }.flatMap { secret ->
            listOfNotNull(
                secret,
                runCatching { java.net.URLEncoder.encode(secret, "UTF-8") }.getOrNull(),
                runCatching { java.net.URLEncoder.encode(secret, "UTF-8").replace("+", "%20") }.getOrNull(),
                OrbitVaultBroker.encodePathSegment(secret),
                secret.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;"),
                org.json.JSONObject.quote(secret).let { it.substring(1, it.length - 1) },
                secret.trim().replace(Regex("\\s+"), " "),
            ).filter { it.length >= minOf(4, secret.length) && it.isNotEmpty() }
        }.distinct().sortedByDescending { it.length }

    private fun referenceRedactText(text: String, secrets: Collection<String>, maxChars: Int = Int.MAX_VALUE): String {
        val forms = referenceForms(secrets)
        val input = text.take(minOf(text.length.toLong(), maxChars.toLong() + (forms.firstOrNull()?.length ?: 0)).toInt())
        return forms.fold(input) { acc, s -> acc.replace(s, "••••") }.take(maxChars)
    }

    private fun referenceRedactBytes(bytes: ByteArray, secrets: Collection<String>, maxSize: Int = Int.MAX_VALUE): ByteArray {
        val mask = "••••".toByteArray(Charsets.UTF_8)
        return referenceForms(secrets).map { it.toByteArray(Charsets.UTF_8) }
            .fold(bytes) { acc, needle -> OrbitVaultRedactor.replaceBytes(acc, needle, mask, maxSize) }
    }

    @Test
    fun masksEveryCopyOfTheKeyInBytes() {
        val secret = "sk-test_ABC+123"
        val body = "{\"token\":\"$secret\",\"again\":\"$secret\",\"url\":\"sk-test_ABC%2B123\"}".toByteArray()
        val masked = String(OrbitVault.redact(body, listOf(secret)))
        assertFalse(masked.contains("ABC"))
        assertEquals(3, Regex("••••").findAll(masked).count())
    }

    @Test
    fun leavesBytesWithoutTheKeyUntouched() {
        val body = byteArrayOf(0, 1, 2, -1, 115, 107)
        assertArrayEquals(body, OrbitVault.redact(body, listOf("sk-secret")))
    }

    @Test(expected = OrbitVault.TooLarge::class)
    fun stopsWhenMaskingAShortKeyWouldGrowPastTheLimit() {
        OrbitVault.redact(ByteArray(1000) { 'a'.code.toByte() }, listOf("a"), maxSize = 2000)
    }

    @Test
    fun multiSecretRedactionMatchesReferenceExactly() {
        val secrets = listOf(
            "sk-live-alpha-1234567890",
            "sk-live-alpha",
            "tok+with spaces & <tags> \"quotes\" 'single'",
            "path/seg?a=1&b=2",
            "中文密钥-2026!",
            "unicode\u00A0space-key",
            "••••-chained",
            "line1\n  line2\tline3",
            "",
        ) + (1..25).map { "extra-secret-key-number-$it-xyz" }

        val cleanText = "normal terminal output with no credentials at all ".repeat(200)
        assertSame(cleanText, OrbitVault.redact(cleanText, secrets))

        val dirtyText = buildString {
            append("start ")
            append("sk-live-alpha-1234567890 ")
            append("sk-live-alpha ")
            append("tok%2Bwith%20spaces%20%26%20%3Ctags%3E%20%22quotes%22%20%27single%27 ")
            append("tok+with spaces &amp; &lt;tags&gt; &quot;quotes&quot; &#39;single&#39; ")
            append("中文密钥-2026! ")
            append("unicode space-key ")
            append("line1 line2 line3 ")
            append("extra-secret-key-number-17-xyz ")
            append("••••-chained ")
            append("end")
        }
        assertEquals(referenceRedactText(dirtyText, secrets), OrbitVault.redact(dirtyText, secrets))
        assertEquals(referenceRedactText(dirtyText, secrets, maxChars = 40), OrbitVault.redact(dirtyText, secrets, maxChars = 40))
        assertEquals("", OrbitVault.redact(dirtyText, secrets, maxChars = 0))

        val cleanBytes = cleanText.toByteArray(Charsets.UTF_8)
        assertSame(cleanBytes, OrbitVault.redact(cleanBytes, secrets))

        val dirtyBytes = dirtyText.toByteArray(Charsets.UTF_8)
        assertArrayEquals(referenceRedactBytes(dirtyBytes, secrets), OrbitVault.redact(dirtyBytes, secrets))
    }

    @Test
    fun chainedMaskRedactionMatchesReferenceForTextAndBytes() {
        // "prefixabcd" (len 10) runs before "••••tail" (len 8); replacing it produces "••••tail",
        // which must then be masked in a second pass so only one mask remains.
        val secrets = listOf("prefixabcd", "••••tail", "other-1", "other-2", "other-3")
        val text = "start prefixabcdtail end"
        assertEquals("start •••• end", OrbitVault.redact(text, secrets))
        assertEquals(referenceRedactText(text, secrets), OrbitVault.redact(text, secrets))
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertEquals("start •••• end", String(OrbitVault.redact(bytes, secrets), Charsets.UTF_8))
        assertArrayEquals(referenceRedactBytes(bytes, secrets), OrbitVault.redact(bytes, secrets))
    }

    @Test
    fun oversizedSecretSetFallsBackCleanlyWithoutBuildingAutomaton() {
        val secrets = (1..20).map { "k$it-" + "a".repeat(2500) }
        val input = "head " + secrets[12] + " tail"
        assertEquals("head •••• tail", OrbitVault.redact(input, secrets))
        assertEquals("head •••• tail", String(OrbitVault.redact(input.toByteArray(Charsets.UTF_8), secrets), Charsets.UTF_8))
    }
}
