package com.ai.assistance.operit.features.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class OrbitTotpTest {
    private fun base32(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(alphabet[(buffer shr bits) and 31])
            }
        }
        if (bits > 0) out.append(alphabet[(buffer shl (5 - bits)) and 31])
        return out.toString()
    }

    /** RFC 6238 appendix B: the same codes every authenticator app makes. */
    @Test fun `rfc 6238 vectors`() {
        val sha1 = base32("12345678901234567890".toByteArray())
        val sha256 = base32("12345678901234567890123456789012".toByteArray())
        val sha512 = base32("1234567890123456789012345678901234567890123456789012345678901234".toByteArray())
        val cases = listOf(
            Triple(59L, "SHA1", "94287082"), Triple(1111111109L, "SHA1", "07081804"),
            Triple(1234567890L, "SHA1", "89005924"), Triple(2000000000L, "SHA1", "69279037"),
            Triple(59L, "SHA256", "46119246"), Triple(1111111109L, "SHA256", "68084774"),
            Triple(59L, "SHA512", "90693936"), Triple(1111111109L, "SHA512", "25091201"),
        )
        for ((time, algorithm, expected) in cases) {
            val key = when (algorithm) { "SHA1" -> sha1; "SHA256" -> sha256; else -> sha512 }
            assertEquals("$algorithm @ $time", expected, OrbitTotp.code(key, OrbitTotp.Params(algorithm, 8, 30), time * 1000))
        }
        assertEquals("287082", OrbitTotp.code(sha1, OrbitTotp.Params(), 59_000))
        assertEquals(1, OrbitTotp.secondsLeft(OrbitTotp.Params(), 59_000))
    }

    @Test fun `parses otpauth links and typed keys`() {
        val parsed = OrbitTotp.parse(
            "otpauth://totp/GitHub:cat%40example.com?secret=jbsw y3dp ehpk3pxp&issuer=GitHub&digits=8&period=60&algorithm=SHA256")
        assertEquals("JBSWY3DPEHPK3PXP", parsed.secret)
        assertEquals("GitHub", parsed.issuer)
        assertEquals("cat@example.com", parsed.account)
        assertEquals(OrbitTotp.Params("SHA256", 8, 60), parsed.params)
        // The label alone names the site when there is no issuer parameter.
        assertEquals("Example", OrbitTotp.parse("otpauth://totp/Example:me?secret=JBSWY3DPEHPK3PXP").issuer)
        assertEquals("JBSWY3DPEHPK3PXP", OrbitTotp.parse(" jbsw-y3dp ehpk-3pxp ").secret)
        assertNull(OrbitTotp.normalizeKey("not a key!"))
        assertNull(OrbitTotp.normalizeKey("ABCD"))
        assertEquals(OrbitTotp.Reason.NOT_TIME_BASED,
            assertThrows(OrbitTotp.Invalid::class.java) { OrbitTotp.parse("otpauth://hotp/x?secret=JBSWY3DPEHPK3PXP") }.reason)
        assertEquals(OrbitTotp.Reason.UNSUPPORTED,
            assertThrows(OrbitTotp.Invalid::class.java) { OrbitTotp.parse("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP&algorithm=MD5") }.reason)
        assertEquals("SHA1:6:30", OrbitTotp.decodeParams("garbage").encode())
        // A plus in the label stays a plus; spaces in the label are accepted.
        assertEquals("a+b@x.com", OrbitTotp.parse("otpauth://totp/My Site:a+b@x.com?secret=JBSWY3DPEHPK3PXP").account)
        // One character missing or extra cannot be a whole key; padding only at the end.
        assertNull(OrbitTotp.normalizeKey("JBSWY3DPEHPK3PXPA"))
        assertNull(OrbitTotp.normalizeKey("JBSWY3DP=EHPK3PXP"))
        assertEquals("JBSWY3DPEHPK3PXP", OrbitTotp.normalizeKey("JBSWY3DPEHPK3PXP"))
        assertEquals(false, OrbitTotp.keyChars("JBSW1"))
        assertEquals(OrbitTotp.Reason.BAD_LINK,
            assertThrows(OrbitTotp.Invalid::class.java) {
                OrbitTotp.parse("otpauth://totp/JBSWY3DPEHPK3PXP?secret=JBSWY3DPEHPK3PXP")
            }.reason)
        assertEquals(true, OrbitTotp.containsKey("JBSW-Y3DP-EHPK-3PXP", "JBSWY3DPEHPK3PXP"))
        assertEquals(OrbitTotp.Reason.UNSUPPORTED,
            assertThrows(OrbitTotp.Invalid::class.java) { OrbitTotp.parse("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP&digits=six") }.reason)
    }

    private fun varint(value: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var v = value
        while (true) {
            if (v and 0x7fL.inv() == 0L) { out.write(v.toInt()); return out.toByteArray() }
            out.write(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
    }
    private fun field(number: Int, bytes: ByteArray) = varint((number shl 3 or 2).toLong()) + varint(bytes.size.toLong()) + bytes
    private fun number(number: Int, value: Long) = varint((number shl 3).toLong()) + varint(value)

    /** A Google Authenticator export, built field by field as the app writes it. */
    @Test fun `authenticator export`() {
        val secret = "Hello!".toByteArray() + byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte())
        val totp = field(1, secret) + field(2, "Example:alice@google.com".toByteArray()) + field(3, "Example".toByteArray()) +
            number(4, 1) + number(5, 2) + number(6, 2)
        val hotp = field(1, secret) + field(2, "counter".toByteArray()) + number(6, 1)
        val noIssuer = field(1, secret) + field(2, "Site:bob".toByteArray()) + number(4, 2)
        val payload = field(1, totp) + field(1, hotp) + field(1, noIssuer) + number(2, 1) + number(3, 2) + number(4, 1) + number(5, -7)
        val link = "otpauth-migration://offline?data=" +
            java.net.URLEncoder.encode(java.util.Base64.getEncoder().encodeToString(payload), "UTF-8")
        val export = OrbitTotp.parseMigration(link)
        assertEquals(2, export.accounts.size)
        assertEquals(1, export.unsupported)
        assertEquals(1, export.batchIndex)
        assertEquals(2, export.batchSize)
        assertEquals(-7, export.batchId)
        assertEquals(OrbitTotp.Parsed("JBSWY3DPEHPK3PXP", "Example", "alice@google.com", OrbitTotp.Params("SHA1", 8, 30)),
            export.accounts[0])
        assertEquals(OrbitTotp.Parsed("JBSWY3DPEHPK3PXP", "Site", "bob", OrbitTotp.Params("SHA256", 6, 30)), export.accounts[1])
        // Plus signs left unescaped still read.
        assertEquals(2, OrbitTotp.parseMigration("otpauth-migration://offline?data=" +
            java.util.Base64.getEncoder().encodeToString(payload)).accounts.size)
        assertThrows(OrbitTotp.Invalid::class.java) { OrbitTotp.parseMigration("otpauth-migration://offline?data=AAAA%%") }
        assertThrows(OrbitTotp.Invalid::class.java) { OrbitTotp.parseMigration("otpauth-migration://offline") }
        assertEquals(true, OrbitTotp.holdsSecret(link))
    }

    @Test fun `base32 encode and sites`() {
        assertEquals("JBSWY3DPEHPK3PXP", OrbitTotp.base32Encode("Hello!".toByteArray() +
            byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte())))
        assertEquals(base32("12345678901234567890".toByteArray()), OrbitTotp.base32Encode("12345678901234567890".toByteArray()))
        assertEquals(listOf("github.com", "accounts.google.com"),
            OrbitTotp.siteHosts("https://www.github.com/login, accounts.google.com"))
        assertEquals(emptyList<String>(), OrbitTotp.siteHosts(""))
        assertNull(OrbitTotp.siteHosts("http://github.com"))
        assertNull(OrbitTotp.siteHosts("github"))
        assertNull(OrbitTotp.siteHosts("a.com b.com c.com d.com e.com f.com"))
    }

    @Test fun `copied keys are held back`() {
        val normalized = "MFRGGZDFMZTWQ2LKNNWG23TPOBYXE43U"
        assertEquals(false, OrbitTotp.holdsSecret(normalized))
        OrbitTotp.rememberCopied(normalized)
        assertEquals(true, OrbitTotp.holdsSecret(normalized.chunked(4).joinToString(" ").lowercase()))
        assertEquals(false, OrbitTotp.holdsSecret("note: $normalized\nsecond line"))
    }
}
