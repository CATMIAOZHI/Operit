package com.ai.assistance.operit.features.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OrbitVaultMergeTest {
    private fun login(id: String, site: String, note: String = "", password: String = "pw") =
        OrbitVault.Entry(id, OrbitVault.LOGIN, site, "me", password, emptyList(), "", 1, source = OrbitVault.SOURCE_USER, note = note)

    private fun totp(id: String, name: String, secret: String = "JBSWY3DPEHPK3PXP", params: String = "SHA1:6:30") =
        OrbitVault.Entry(id, OrbitVault.TOTP, name, "me", secret, emptyList(), params, 1, source = OrbitVault.SOURCE_USER)

    private fun merge(current: List<OrbitVault.Entry>, incoming: List<OrbitVault.Entry>, backup: Boolean = false) =
        OrbitVault.Merge(current, incoming.takeIf { backup }).apply { incoming.forEach(::add) }

    @Test fun `only what is really new takes room`() {
        val full = (1 until OrbitVault.MAX_ENTRIES).map { login("$it", "s$it.example.org") }
        // Everything again, twice, and one more: that one just fits.
        val again = full.map { it.copy(id = "new") }
        val merged = merge(full, again + again + login("new", "last.example.org"))
        assertEquals(OrbitVault.MAX_ENTRIES, merged.all.size)
        assertEquals(1, merged.changed.size)
        assertEquals(2 * full.size, merged.same)
        val error = assertThrows(OrbitVault.VaultFull::class.java) {
            merge(full, again + login("new", "a.example.org") + login("new", "b.example.org"))
        }
        assertEquals(1, error.room)
    }

    @Test fun `every note is kept once`() {
        val merged = merge(listOf(login("a", "a.com"), login("b", "b.com", "mine")),
            listOf(login("new", "a.com", "codes"), login("new", "b.com", "theirs"), login("new", "b.com", "mine"),
                // Listed twice in one import with two notes: both are kept.
                login("new", "c.com", "one"), login("new", "c.com", "two"),
                // Another password at the same site is another login.
                login("new", "a.com", password = "other")))
        assertEquals(listOf("codes", "mine\n\ntheirs", "one\n\ntwo", ""), merged.all.map { it.note })
        assertEquals(4, merged.changed.size)
        assertEquals(0, merged.lostNotes)
        // The same import again changes nothing; part of a word is not that note.
        val again = merge(merged.all, listOf(login("new", "b.com", "theirs"), login("new", "a.com", "code")))
        assertEquals(listOf("codes\n\ncode", "mine\n\ntheirs"), again.all.take(2).map { it.note })
        assertEquals("mine\n\ntheirs", OrbitVault.joinNotes("mine\n\ntheirs", "theirs\n\nmine"))
        // Too long together: the one here stays, and the other is told about.
        val long = "x".repeat(OrbitVault.MAX_NOTE)
        val full = merge(merged.all, listOf(login("new", "b.com", long)))
        assertEquals("mine\n\ntheirs", full.all[1].note)
        assertEquals(1, full.lostNotes)
    }

    @Test fun `an app login confirmed by the user is not brought in again`() {
        val signer = List(32) { "AB" }.joinToString(":")
        val unsigned = login("new", "com.a").copy(appPackage = "com.a")
        val confirmed = unsigned.copy(id = "a", appSigners = listOf(signer))
        // The same export again only brings its note; the app stays confirmed.
        val merged = merge(listOf(confirmed), listOf(unsigned.copy(note = "codes")))
        assertEquals(listOf(confirmed.copy(note = "codes")), merged.all)
        // Another password for it is another login, still to be confirmed.
        assertEquals(2, merge(listOf(confirmed), listOf(unsigned.copy(secret = "other"))).all.size)
        // A vault that held both gets both back.
        val both = listOf(confirmed, unsigned.copy(id = "b"))
        assertEquals(both, merge(emptyList(), both, backup = true).all)
    }

    @Test fun `the file stops growing at its limit`() {
        val entries = listOf(login("a", "a.com", "备注😀\u0001"), login("b", "b.com"))
        val text = OrbitVault.toJson(entries)
        val size = text.toByteArray().size
        assertEquals(entries, OrbitVault.fromJson(text))
        assertEquals(text, OrbitVault.toJson(entries, size))
        assertThrows(OrbitVault.VaultTooBig::class.java) { OrbitVault.toJson(entries, size - 1) }
    }

    @Test fun `two-step keys that make other codes are all kept`() {
        val saved = totp("a", "GitHub")
        val merged = merge(listOf(saved), listOf(
            // The same key under any name is already here.
            totp("new", "github"), totp("new", "Work"),
            // The same secret with longer codes, and another secret: names in use are numbered.
            totp("new", "GitHub", params = "SHA1:8:30"), totp("new", "GITHUB", secret = "GEZDGNBVGY3TQOJQ")))
        assertEquals(listOf("GitHub", "GitHub (2)", "GITHUB (3)"), merged.all.map { it.site })
        assertEquals(listOf("SHA1:6:30", "SHA1:8:30", "SHA1:6:30"), merged.all.map { it.placement })
        assertEquals(2, merged.renamed)
        assertEquals(2, merged.same)
        assertEquals(saved, merged.all[0])
    }

    @Test fun `long names that differ only at their end are numbered apart`() {
        val base = "n".repeat(96)
        val here = (1..20).map { totp("$it", base + "%04d".format(it)) }
        val merged = merge(here, here.map { it.copy(id = "new", secret = "GEZDGNBVGY3TQOJQ", placement = "SHA1:6:${10 + it.id.toInt()}") })
        val names = merged.all.map { it.site }
        assertEquals(40, names.toSet().size)
        assertEquals(true, names.all { it.length <= OrbitTotp.MAX_NAME })
    }

    @Test fun `restoring a backup twice brings nothing new`() {
        // Two long names that are the same once cut for a number, both in use here, hold one key in the backup.
        val base = "n".repeat(96)
        val taken = listOf(totp("a", base + "aaaa", secret = "GEZDGNBVGY3TQOJQ"), totp("b", base + "bbbb", secret = "GEZDGNBVGY3TQOJQ"))
        val long = listOf(totp("a", base + "aaaa"), totp("b", base + "bbbb"))
        val both = merge(taken, long, backup = true).all
        assertEquals(4, both.size)
        assertEquals(both, merge(both, long, backup = true).all)

        // The backup holds one key under three names, one of them numbered by the user; here another key took one.
        val backup = listOf(totp("a", "GitHub"), totp("b", "Work"), totp("c", "GitHub (2)"))
        val here = listOf(totp("a", "GitHub", secret = "GEZDGNBVGY3TQOJQ"))
        for (order in listOf(backup, backup.reversed())) {
            val once = merge(here, order, backup = true)
            assertEquals(listOf("GitHub", "GitHub (2)", "GitHub (3)", "Work"), once.all.map { it.site }.sorted())
            val twice = merge(once.all, order, backup = true)
            assertEquals(once.all, twice.all)
            assertEquals(0, twice.changed.size)
        }
    }
}
