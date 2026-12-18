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
}
