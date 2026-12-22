package com.ai.assistance.operit.features.orbit.credentials

import com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants
import com.ai.assistance.operit.features.orbit.OrbitVault
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

class OrbitPagePasskeysTest {
    private fun entry(id: String, site: String = "example.com", savedAt: Long = 1, allowed: Boolean = false) =
        OrbitVault.Entry(id, OrbitVault.PASSKEY, site, "me", "key", emptyList(), "", savedAt, source = OrbitVault.SOURCE_USER,
            orbitAllowed = allowed, passkey = OrbitVault.Passkey("cred-$id", "user", "Me"))

    @Test fun `a page is only an https address, by origin or in full`() {
        assertEquals(OrbitPagePasskeys.Page("https://login.example.com", "login.example.com"),
            OrbitPagePasskeys.pageOf("https://Login.Example.com/a|b?x=https://evil.com#y"))
        assertEquals("https://example.com", OrbitPagePasskeys.pageOf("https://example.com:443")?.origin)
        assertEquals("https://example.com:8443", OrbitPagePasskeys.pageOf("https://example.com:8443/")?.origin)
        listOf(null, "", "null", "http://example.com", "https://", "https://example.com@evil.com/", "https://example.com\\.evil.com",
            "https://example.com:x", "https://[::1]/", "https://exa\"mple.com").forEach { assertNull(it, OrbitPagePasskeys.pageOf(it)) }
    }

    @Test fun `a page signs the client data browsers write`() {
        val b64 = OrbitWebAuthn::b64
        val origin = "https://login.example.com"
        val create = JSONObject().put("challenge", b64("c1".toByteArray())).put("rp", JSONObject().put("name", "Example"))
            .put("user", JSONObject().put("id", b64("u".toByteArray())).put("name", "me")).toString()
        val created = OrbitWebAuthn.create(create, "example.com", origin, null, null, emptySet())
        val registration = JSONObject(created.responseJson).getJSONObject("response")
        val challenge = b64("c2".toByteArray())
        val saved = entry("a").copy(secret = created.privateKey, passkey = created.passkey)
        val response = JSONObject(OrbitWebAuthn.assert(JSONObject().put("challenge", challenge).toString(), saved, origin, null, null))
            .getJSONObject("response")
        val clientData = OrbitWebAuthn.unb64(response.getString("clientDataJSON"))
        assertEquals("{\"type\":\"webauthn.get\",\"challenge\":\"$challenge\",\"origin\":\"$origin\",\"crossOrigin\":false}", String(clientData))
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(OrbitWebAuthn.unb64(registration.getString("publicKey"))))
        assertTrue(Signature.getInstance("SHA256withECDSA").apply {
            initVerify(key)
            update(OrbitWebAuthn.unb64(response.getString("authenticatorData")))
            update(MessageDigest.getInstance("SHA-256").digest(clientData))
        }.verify(OrbitWebAuthn.unb64(response.getString("signature"))))
    }

    @Test fun `a site is told whether the user was checked for this sign-in`() {
        val create = JSONObject().put("challenge", "Yw").put("rp", JSONObject().put("name", "Example"))
            .put("user", JSONObject().put("id", "dQ").put("name", "me")).toString()
        val created = OrbitWebAuthn.create(create, "example.com", "https://example.com", null, null, emptySet())
        val saved = entry("a").copy(secret = created.privateKey, passkey = created.passkey)
        fun flags(checked: Boolean) = OrbitWebAuthn.unb64(
            JSONObject(OrbitWebAuthn.assert("{\"challenge\":\"Yw\"}", saved, "https://example.com", null, null, checked))
                .getJSONObject("response").getString("authenticatorData"))[32].toInt()
        assertEquals(0x0d, flags(checked = true))
        assertEquals(0x09, flags(checked = false))
        assertTrue(OrbitWebAuthn.needsUserCheck("{\"userVerification\":\"required\"}"))
        assertFalse(OrbitWebAuthn.needsUserCheck("{\"userVerification\":\"preferred\"}"))
        assertFalse(OrbitWebAuthn.needsUserCheck("{}"))
    }

    @Test fun `only the site's own and requested passkeys match`() {
        val all = listOf(entry("a", savedAt = 1), entry("b", savedAt = 2), entry("c", site = "other.com"))
        assertEquals(listOf("b", "a"), OrbitPagePasskeys.matching(all, "example.com", emptySet()).map { it.id })
        assertEquals(listOf("a"), OrbitPagePasskeys.matching(all, "example.com", setOf("cred-a", "cred-c")).map { it.id })
    }

    @Test fun `a passkey needs the user's permission`() {
        assertTrue(OrbitVault.needsConsent(entry("a")))
        assertFalse(OrbitVault.usableByOrbit(entry("a")))
        assertTrue(OrbitVault.usableByOrbit(entry("a", allowed = true)))
    }

    private fun takes(orbit: String, chat: String, e: OrbitVault.Entry, now: Long, always: Boolean = false, confirm: Boolean = false) =
        OrbitPasskeyGrants.take(orbit, chat, e, always, confirm, now)

    @Test fun `a yes for one sign-in works once, for that chat and passkey and for a while`() {
        val e = entry("once")
        val yes = OrbitPasskeyGrants.Taken.CONFIRMED
        val no = OrbitPasskeyGrants.Taken.NOT_PICKED
        OrbitPasskeyGrants.allowOnce("o1", "chat", e, now = 1_000)
        assertEquals(no, takes("o2", "chat", e, now = 1_000))
        assertEquals(no, takes("o1", "other task", e, now = 1_000))
        assertEquals(no, takes("o1", "chat", e.copy(savedAt = 9), now = 1_000))
        // Picking it does not make the yes last longer, nor turn it into more than one.
        OrbitPasskeyGrants.pick("o1", "chat", e, now = 1_000 + OrbitPasskeyGrants.VALID_MS)
        assertFalse(OrbitPasskeyGrants.allowedOnce("o1", "chat", e, now = 1_001 + OrbitPasskeyGrants.VALID_MS))
        OrbitPasskeyGrants.allowOnce("o1", "chat", e, now = 5_000)
        assertEquals(1, OrbitPasskeyGrants.openOnce(e, now = 5_001))
        assertEquals(yes, takes("o1", "chat", e, now = 5_001))
        assertEquals(no, takes("o1", "chat", e, now = 5_002))
        OrbitPasskeyGrants.pick("o1", "chat", e, now = 5_003)
        assertEquals(OrbitPasskeyGrants.Taken.NOT_ALLOWED, takes("o1", "chat", e, now = 5_003))
        assertEquals(0, OrbitPasskeyGrants.openOnce(e, now = 5_002))
        OrbitPasskeyGrants.allowOnce("o1", "chat", e, now = 6_000)
        OrbitPasskeyGrants.forget("o1", e.id)
        assertEquals(no, takes("o1", "chat", e, now = 6_001))
        OrbitPasskeyGrants.allowOnce("o1", "chat", e, now = 7_000)
        OrbitPasskeyGrants.forgetChat("chat")
        assertEquals(no, takes("o1", "chat", e, now = 7_001))
    }

    @Test fun `the last picked account is the one meant, and a pick alone allows nothing`() {
        val a = entry("pa")
        val b = entry("pb", allowed = true)
        // Allowed A once, went to B, then back to A: A it is, though its yes is older than B's pick.
        OrbitPasskeyGrants.allowOnce("o3", "chat", a, now = 1)
        OrbitPasskeyGrants.pick("o3", "chat", b, now = 2)
        assertEquals("pb", OrbitPasskeyGrants.picked("o3", "chat", listOf(a, b), now = 3)?.id)
        OrbitPasskeyGrants.pick("o3", "chat", a, now = 4)
        assertEquals("pa", OrbitPasskeyGrants.picked("o3", "chat", listOf(a, b), now = 5)?.id)
        assertNull(OrbitPasskeyGrants.picked("o3", "other task", listOf(a, b), now = 5))
    }

    @Test fun `always allowed, each sign-in still takes a pick and a site can want the user`() {
        val e = entry("always", allowed = true)
        OrbitPasskeyGrants.pick("o4", "chat", e, now = 1)
        assertEquals(OrbitPasskeyGrants.Taken.STANDING, takes("o4", "chat", e, now = 1, always = true))
        assertEquals(OrbitPasskeyGrants.Taken.NOT_PICKED, takes("o4", "chat", e, now = 1, always = true))
        // Refused for want of the user: the page cannot come back with a weaker request.
        OrbitPasskeyGrants.pick("o4", "chat", e, now = 2)
        assertEquals(OrbitPasskeyGrants.Taken.NEEDS_CONFIRMING, takes("o4", "chat", e, now = 2, always = true, confirm = true))
        assertEquals(OrbitPasskeyGrants.Taken.NOT_PICKED, takes("o4", "chat", e, now = 2, always = true))
        OrbitPasskeyGrants.pick("o4", "chat", e, now = 3)
        OrbitPasskeyGrants.unpick("o4", "chat", e.site)
        assertEquals(OrbitPasskeyGrants.Taken.NOT_PICKED, takes("o4", "chat", e, now = 3, always = true))
        OrbitPasskeyGrants.allowOnce("o4", "chat", e, now = 4)
        assertEquals(OrbitPasskeyGrants.Taken.CONFIRMED, takes("o4", "chat", e, now = 4, always = true, confirm = true))
    }

    @Test fun `Orbit never signs in with another account than the one it picked`() {
        val a = entry("a")
        val b = entry("b", allowed = true)
        val mayUse = { e: OrbitVault.Entry -> OrbitVault.usableByOrbit(e) }
        assertEquals("b", (OrbitPagePasskeys.chosen(listOf(a, b), b, mayUse) as OrbitPagePasskeys.Chosen.Use).entry.id)
        // A's yes was taken back and its pick with it: B, always allowed, does not step in.
        assertTrue(OrbitPagePasskeys.chosen(listOf(a, b), null, mayUse) is OrbitPagePasskeys.Chosen.NonePicked)
        assertTrue(OrbitPagePasskeys.chosen(listOf(a), b, mayUse) is OrbitPagePasskeys.Chosen.PickedNotAccepted)
        assertTrue(OrbitPagePasskeys.chosen(listOf(a, b), a, mayUse) is OrbitPagePasskeys.Chosen.Ask)
    }
}
