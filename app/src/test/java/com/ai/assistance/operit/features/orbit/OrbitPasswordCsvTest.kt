package com.ai.assistance.operit.features.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitPasswordCsvTest {
    @Test fun `reads a Chrome export with quotes, commas and line breaks`() {
        val csv = "\uFEFFname,url,username,password,note\r\n" +
            "GitHub,https://github.com/login,me@x.com,\"p,a\"\"ss\",\"two\nlines\"\r\n" +
            "App,android://hash@com.example/,u,pw,\r\n" +
            "Empty,https://e.com,u,,\r\n"
        val parsed = OrbitPasswordCsv.parse(csv)
        assertEquals(1, parsed.logins.size)
        assertEquals(OrbitVault.UserLogin("https://github.com/login", "me@x.com", "p,a\"ss", "two\nlines"), parsed.logins[0])
        // The app login and the one without a password are counted as skipped before the user confirms.
        assertEquals(2, parsed.skipped)
    }

    @Test fun `reads Bitwarden logins only and 1Password`() {
        val bitwarden = "folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp\n" +
            ",,login,GitHub,codes,,,https://github.com,me,secret,\n" +
            ",,card,Visa,,,,,,,\n"
        val bw = OrbitPasswordCsv.parse(bitwarden)
        assertEquals(listOf(OrbitVault.UserLogin("https://github.com", "me", "secret", "codes")), bw.logins)
        assertEquals(1, bw.skipped)
        val onePassword = "Title,Url,Username,Password,OTPAuth,Favorite,Archived,Tags,Notes\nX,https://www.x.com,a,b,,,,,\n"
        assertEquals(listOf(OrbitVault.UserLogin("https://www.x.com", "a", "b")), OrbitPasswordCsv.parse(onePassword).logins)
    }

    @Test fun `a file without the columns is not a password export`() {
        assertThrows(OrbitPasswordCsv.NotPasswords::class.java) { OrbitPasswordCsv.parse("a,b\n1,2\n") }
    }

    @Test fun `a note too long is left out without its password`() {
        val parsed = OrbitPasswordCsv.parse("name,url,username,password,note\nA,https://a.com,u,pw,${"x".repeat(OrbitVault.MAX_NOTE + 1)}\n")
        assertEquals(listOf(OrbitVault.UserLogin("https://a.com", "u", "pw")), parsed.logins)
        assertEquals(1, parsed.longNotes)
    }

    @Test fun `a quote left open or misplaced refuses the file`() {
        assertThrows(OrbitPasswordCsv.NotPasswords::class.java) {
            OrbitPasswordCsv.parse("name,url,username,password\nA,https://a.com,u,\"open\nB,https://b.com,v,w\n")
        }
        assertThrows(OrbitPasswordCsv.NotPasswords::class.java) {
            OrbitPasswordCsv.parse("name,url,username,password\nA,https://a.com,u,\"pw\"x\n")
        }
    }

    @Test fun `logins are kept under their host`() {
        assertEquals("github.com", OrbitVault.loginSite("https://www.GitHub.com/login?x=1"))
        assertEquals("github.com", OrbitVault.loginSite("github.com"))
        assertEquals("example.org", OrbitVault.loginSite("http://example.org"))
        assertNull(OrbitVault.loginSite("ftp://example.org"))
        assertNull(OrbitVault.loginSite("localhost"))
    }

    @Test fun `only the user's own logins need their permission`() {
        val login = OrbitVault.Entry("a", OrbitVault.LOGIN, "x.com", "u", "p", emptyList(), "", 0)
        assertTrue(OrbitVault.usableByOrbit(login))
        assertFalse(OrbitVault.usableByOrbit(login.copy(source = OrbitVault.SOURCE_USER)))
        assertTrue(OrbitVault.usableByOrbit(login.copy(source = OrbitVault.SOURCE_USER, orbitAllowed = true)))
    }

    @Test fun `two-step keys added by hand need permission, those from Orbit's card do not`() {
        fun old(card: Long) = OrbitVault.fromJson(
            """{"entries":[{"id":"a","kind":"totp","site":"GitHub","secret":"JBSWY3DPEHPK3PXP","card":$card}]}""").single()
        // Saved before the source was kept: only a card tells them apart.
        assertFalse(OrbitVault.usableByOrbit(old(0)))
        assertTrue(OrbitVault.usableByOrbit(old(5)))
        assertTrue(OrbitVault.usableByOrbit(old(0).copy(orbitAllowed = true)))
        // A restored backup drops the card number; the kept source still tells them apart.
        fun again(e: OrbitVault.Entry) = OrbitVault.fromJson(OrbitVault.toJson(listOf(e))).single()
        assertTrue(OrbitVault.usableByOrbit(again(old(5).copy(card = 0))))
        assertFalse(OrbitVault.usableByOrbit(again(old(0))))
    }
}
