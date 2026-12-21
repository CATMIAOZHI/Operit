package com.ai.assistance.operit.features.orbit.credentials

import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.OrbitTotp
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitCxfTest {
    private fun key(curve: String = "secp256r1", alg: String = "EC"): String {
        val gen = KeyPairGenerator.getInstance(alg)
        if (alg == "EC") gen.initialize(ECGenParameterSpec(curve)) else gen.initialize(2048)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(gen.generateKeyPair().private.encoded)
    }

    private val signer = (0 until 32).joinToString(":") { "%02X".format(it * 7) }

    private fun entries(privateKey: String) = listOf(
        OrbitVault.Entry("a", OrbitVault.LOGIN, "example.com", "me", "p@ss", emptyList(), "", 1_000_000, source = OrbitVault.SOURCE_USER),
        OrbitVault.Entry("b", OrbitVault.LOGIN, "com.example.app", "you", "secret", emptyList(), "", 2_000_000,
            source = OrbitVault.SOURCE_USER, appPackage = "com.example.app", appSigners = listOf(signer)),
        OrbitVault.Entry("c", OrbitVault.PASSKEY, "login.example.org", "me@x", privateKey, emptyList(), "", 3_000_000,
            source = OrbitVault.SOURCE_USER, passkey = OrbitVault.Passkey("Y3JlZA", "dXNlcg", "Me")),
        OrbitVault.Entry("d", OrbitVault.TOTP, "Example", "me", "JBSWY3DPEHPK3PXP", listOf("example.com"), "SHA256:8:60", 4_000_000),
        OrbitVault.Entry("e", OrbitVault.API_KEY, "openai", "", "sk-secret", listOf("api.openai.com"), "bearer", 5_000_000),
    )

    @Test
    fun whatOrbitGivesComesBackTheSame() {
        val privateKey = key()
        val json = OrbitCxf.build(entries(privateKey), OrbitCxf.TYPES, "orbit", "Rain", "com.rainy.orbit", 42)
        val root = JSONObject(json)
        assertEquals(1, root.getJSONObject("version").getInt("major"))
        // An API key is not one of the kinds a transfer carries.
        assertEquals(4, root.getJSONArray("accounts").getJSONObject(0).getJSONArray("items").length())

        val batch = OrbitCxf.parse(json)
        assertEquals(0, batch.skipped)
        assertEquals(listOf(
            OrbitCxf.Login("example.com", "me", "p@ss"),
            OrbitCxf.Login("com.example.app", "you", "secret", "com.example.app", listOf(signer)),
        ), batch.logins)
        val passkey = batch.passkeys.single()
        assertEquals("login.example.org", passkey.rpId)
        assertEquals("me@x", passkey.username)
        assertEquals(OrbitVault.Passkey("Y3JlZA", "dXNlcg", "Me"), passkey.passkey)
        assertEquals(privateKey, passkey.privateKey)
        assertEquals(listOf(OrbitCxf.Totp("Example", "me", "JBSWY3DPEHPK3PXP", OrbitTotp.Params("SHA256", 8, 60),
            listOf("example.com"))), batch.totps)
    }

    @Test
    fun onlyTheKindsAskedForLeave() {
        val json = OrbitCxf.build(entries(key()), setOf(OrbitCxf.PASSKEY), "orbit", "Rain", "com.rainy.orbit", 42)
        val batch = OrbitCxf.parse(json)
        assertTrue(batch.logins.isEmpty())
        assertTrue(batch.totps.isEmpty())
        assertEquals(1, batch.passkeys.size)
    }

    @Test
    fun twoStepKeysOrbitCannotRunAreLeftOut() {
        fun totp(algorithm: String, digits: Int = 6, period: Int = 30) = JSONObject().put("type", "totp")
            .put("secret", "jbsw y3dp ehpk 3pxp").put("algorithm", algorithm).put("digits", digits).put("period", period)
        val json = JSONObject().put("version", JSONObject().put("major", 1).put("minor", 0))
            .put("accounts", JSONArray().put(JSONObject().put("items", JSONArray().put(JSONObject().put("id", "x")
                .put("title", "GitHub").put("scope", JSONObject().put("urls",
                    // Only an https site is linked for filling codes.
                    JSONArray().put("http://plain.example.com").put("https://github.com/login")))
                .put("credentials", JSONArray()
                    // Kept, named by the item's title since it has no issuer.
                    .put(totp("sha1"))
                    // Another algorithm (the standard says to leave it out), a 4-digit code, a 1-second period.
                    .put(totp("md5")).put(totp("sha1", digits = 4)).put(totp("sha1", period = 1))
                    // A name carrying the key past where it is cut short.
                    .put(totp("sha1").put("issuer", "x".repeat(90) + "JBSWY3DPEHPK3PXP"))))))).toString()
        val batch = OrbitCxf.parse(json)
        assertEquals(listOf(OrbitCxf.Totp("GitHub", "", "JBSWY3DPEHPK3PXP", OrbitTotp.Params(), listOf("github.com"))), batch.totps)
        assertEquals(4, batch.skipped)
    }

    private fun exchange(vararg credentials: JSONObject, scope: JSONObject = JSONObject()) = JSONObject()
        .put("version", JSONObject().put("major", 0).put("minor", 0))
        .put("accounts", JSONArray().put(JSONObject().put("items", JSONArray().put(
            JSONObject().put("id", "x").put("scope", scope).put("credentials", JSONArray(credentials.toList())))))).toString()

    private fun passkey(key: String, extensions: JSONObject? = null) = JSONObject().put("type", "passkey")
        .put("credentialId", "Y3JlZA==").put("rpId", "Example.ORG").put("username", "me").put("userDisplayName", "Me")
        .put("userHandle", "dXNlcg").put("key", key).apply { extensions?.let { put("fido2Extensions", it) } }

    @Test
    fun whatOrbitCannotKeepIsCountedNotLost() {
        val batch = OrbitCxf.parse(exchange(
            // A passkey Orbit can use; padded base64 is taken too.
            passkey(key()),
            // A passkey with a PRF secret, one on another curve and an RSA one: Orbit could not sign with them.
            passkey(key(), JSONObject().put("hmacCredentials", JSONObject())),
            passkey(key("secp384r1")),
            passkey(key(alg = "RSA")),
            // A password written as plain strings, and one without a password.
            JSONObject().put("type", "basic-auth").put("username", "me").put("password", "pw"),
            JSONObject().put("type", "basic-auth").put("username", "me"),
            // A kind Orbit does not keep here.
            JSONObject().put("type", "credit-card").put("number", "4111"),
            scope = JSONObject().put("urls", JSONArray().put("https://www.example.org/login").put("ftp://example.org")),
        ))
        assertEquals(listOf(OrbitCxf.Login("example.org", "me", "pw")), batch.logins)
        assertEquals("example.org", batch.passkeys.single().rpId)
        assertEquals("Y3JlZA", batch.passkeys.single().passkey.credentialId)
        assertEquals(5, batch.skipped)
    }

    @Test(expected = OrbitCxf.NotExchange::class)
    fun somethingElseIsRefused() {
        OrbitCxf.parse("""{"version":{"major":2,"minor":0},"accounts":[]}""")
    }

    @Test
    fun aMissingPasswordIsNotTheWordNull() {
        val batch = OrbitCxf.parse(exchange(
            JSONObject().put("type", "basic-auth").put("username", "me").put("password", JSONObject.NULL),
            JSONObject().put("type", "basic-auth").put("username", "me").put("password", JSONObject().put("value", JSONObject.NULL)),
            scope = JSONObject().put("urls", JSONArray().put("https://example.org")),
        ))
        assertTrue(batch.logins.isEmpty())
        assertEquals(2, batch.skipped)
    }

    @Test(expected = OrbitCxf.TooMany::class)
    fun oneItemForThousandsOfSitesIsRefused() {
        val urls = JSONArray().apply { repeat(OrbitVault.MAX_ENTRIES + 1) { put("https://s$it.example.org") } }
        OrbitCxf.parse(exchange(
            JSONObject().put("type", "basic-auth").put("username", "me").put("password", "pw"),
            scope = JSONObject().put("urls", urls),
        ))
    }
}
