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
        if (alg == "EC") gen.initialize(ECGenParameterSpec(curve)) else if (alg == "RSA") gen.initialize(2048)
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

    @Test
    fun appPasswordsAreKeptHoweverTheAppIsNamed() {
        val hash512 = ByteArray(64) { (it * 3).toByte() }
        val signer512 = hash512.joinToString(":") { "%02X".format(it) }
        val b64 = Base64.getUrlEncoder().encodeToString(hash512)
        fun login(scope: JSONObject) = OrbitCxf.parse(exchange(
            JSONObject().put("type", "basic-auth").put("username", "me").put("password", "pw"), scope = scope))
        fun app(pkg: String, alg: String?, print: String = b64) = JSONObject().put("urls", JSONArray())
            .put("androidApps", JSONArray().put(JSONObject().put("bundleId", pkg).apply {
                alg?.let { put("certificate", JSONObject().put("hashAlg", it).put("fingerprint", print)) }
            }))
        fun url(url: String) = JSONObject().put("urls", JSONArray().put(url))
        val signed = listOf(OrbitCxf.Login("com.a", "me", "pw", "com.a", listOf(signer512)))
        val unsigned = listOf(OrbitCxf.Login("com.a", "me", "pw", "com.a"))
        assertEquals(signed, login(app("com.a", "sha512")).logins)
        assertEquals(signed, login(url("android://$b64@com.a/")).logins)
        // Without a usable certificate the password is still kept, only with no app to trust.
        assertEquals(unsigned, login(app("com.a", null)).logins)
        assertEquals(unsigned, login(app("com.a", "sha256")).logins)
        assertEquals(unsigned, login(url("androidapp://com.a")).logins)
        // Nothing says where it belongs.
        assertEquals(mapOf(OrbitCxf.Skip.NO_PLACE to 1), login(JSONObject()).skips)

        // Both kinds leave as they came.
        val saved = listOf(listOf(signer512), emptyList()).mapIndexed { i, signers ->
            OrbitVault.Entry("$i", OrbitVault.LOGIN, "com.a", "me", "pw", emptyList(), "", 1_000,
                source = OrbitVault.SOURCE_USER, appPackage = "com.a", appSigners = signers)
        }
        assertEquals(signed + unsigned,
            OrbitCxf.parse(OrbitCxf.build(saved, OrbitCxf.TYPES, "orbit", "Rain", "com.rainy.orbit", 42)).logins)

        // Offered only in the app with that very certificate, never on the package name alone.
        val place = OrbitVault.LoginPlace("com.a", "com.a", listOf(signer), listOf(signer512))
        assertEquals(listOf("0"), OrbitVault.loginsAt(saved, place).map { it.id })
        assertTrue(OrbitVault.loginsAt(saved, place.copy(appSigners512 = listOf(signer512.reversed()))).isEmpty())
        assertTrue(OrbitVault.loginsAt(saved, OrbitVault.LoginPlace("com.a", "com.a")).isEmpty())

        // The one without a certificate is listed for the user to confirm the app, unless it is there already.
        fun offered(entries: List<OrbitVault.Entry>, at: OrbitVault.LoginPlace) = OrbitVault.offeredAt(entries, at).map { it.id }
        assertEquals(listOf("0"), offered(saved, place))
        assertEquals(listOf("0", "1"), offered(listOf(saved[0], saved[1].copy(secret = "other", savedAt = 2_000)), place))
        // An app signed otherwise never gets the one that names its certificate.
        assertEquals(listOf("1"), offered(saved, place.copy(appSigners512 = listOf(signer512.reversed()))))
        assertTrue(offered(saved, OrbitVault.LoginPlace("com.b", "com.b", listOf(signer))).isEmpty())
        assertTrue(offered(saved, OrbitVault.LoginPlace("com.a", "com.a")).isEmpty())
        assertTrue(offered(saved, OrbitVault.LoginPlace("com.a")).isEmpty())
    }

    @Test
    fun anAppWithOnlySomeOfTheCertificatesGetsNothing() {
        fun print(size: Int, seed: Int) = ByteArray(size) { (it * seed).toByte() }
        fun hex(bytes: ByteArray) = bytes.joinToString(":") { "%02X".format(it) }
        fun certificate(bytes: ByteArray) = JSONObject().put("bundleId", "com.a").put("certificate", JSONObject()
            .put("hashAlg", "sha${bytes.size * 8}").put("fingerprint", Base64.getUrlEncoder().encodeToString(bytes)))
        // Certificate a named by its SHA-256, b by its SHA-512: both are kept.
        val a256 = print(32, 3)
        val a512 = print(64, 5)
        val b256 = print(32, 7)
        val b512 = print(64, 11)
        fun signers(vararg prints: ByteArray) = OrbitCxf.parse(exchange(
            JSONObject().put("type", "basic-auth").put("username", "me").put("password", "pw"),
            scope = JSONObject().put("androidApps", JSONArray(prints.map(::certificate))))).logins.single().appSigners
        assertEquals(setOf(hex(a256), hex(b512)), signers(a256, b512).toSet())

        fun offered(signers: List<String>, place: OrbitVault.LoginPlace) = OrbitVault.loginsAt(listOf(
            OrbitVault.Entry("x", OrbitVault.LOGIN, "com.a", "me", "pw", emptyList(), "", 1_000,
                source = OrbitVault.SOURCE_USER, appPackage = "com.a", appSigners = signers)), place).isNotEmpty()
        val onlyA = OrbitVault.LoginPlace("com.a", "com.a", listOf(hex(a256)), listOf(hex(a512)))
        val both = OrbitVault.LoginPlace("com.a", "com.a", listOf(hex(a256), hex(b256)), listOf(hex(a512), hex(b512)))
        assertEquals(false, offered(signers(a256, b512), onlyA))
        assertEquals(false, offered(signers(a256), both))
        // One certificate named both ways is still that one certificate.
        assertTrue(offered(signers(a256, a512), onlyA))
        assertTrue(offered(signers(a512, b512), both))
    }

    @Test
    fun aPasswordTooLongIsToldAsThat() {
        val batch = OrbitCxf.parse(exchange(
            JSONObject().put("type", "basic-auth").put("username", "me").put("password", "x".repeat(4001)),
            scope = JSONObject().put("urls", JSONArray().put("https://example.org")),
        ))
        assertEquals(mapOf(OrbitCxf.Skip.TOO_LONG to 1), batch.skips)
    }

    private fun passkey(key: String, extensions: JSONObject? = null) = JSONObject().put("type", "passkey")
        .put("credentialId", "Y3JlZA==").put("rpId", "Example.ORG").put("username", "me").put("userDisplayName", "Me")
        .put("userHandle", "dXNlcg").put("key", key).apply { extensions?.let { put("fido2Extensions", it) } }

    @Test
    fun whatOrbitCannotKeepIsCountedNotLost() {
        val batch = OrbitCxf.parse(exchange(
            // A passkey Orbit can use; padded base64 is taken too.
            passkey(key()),
            // Android has nothing to sign with an Ed25519 key.
            passkey(key(alg = "Ed25519")),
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
        assertEquals(mapOf(OrbitCxf.Skip.PASSKEY to 1, OrbitCxf.Skip.NO_PASSWORD to 1, OrbitCxf.Skip.OTHER to 1), batch.skips)
    }

    @Test
    fun otherKindsOfPasskeySignAsTheirSitesExpect() {
        val kinds = listOf(
            Triple("EC" to "secp384r1", -35, "SHA384withECDSA"),
            Triple("EC" to "secp521r1", -36, "SHA512withECDSA"),
            Triple("RSA" to "", -257, "SHA256withRSA"),
        )
        for ((kind, alg, signature) in kinds) {
            val gen = KeyPairGenerator.getInstance(kind.first)
            if (kind.first == "EC") gen.initialize(ECGenParameterSpec(kind.second)) else gen.initialize(2048)
            val pair = gen.generateKeyPair()
            val key = OrbitCxf.parse(exchange(passkey(OrbitWebAuthn.b64(pair.private.encoded)))).passkeys.single()
            assertEquals(alg, key.passkey.alg)
            val entry = OrbitVault.Entry("a", OrbitVault.PASSKEY, key.rpId, key.username, key.privateKey, emptyList(), "", 1_000,
                source = OrbitVault.SOURCE_USER, passkey = key.passkey)
            val hash = ByteArray(32) { 5 }
            val response = JSONObject(OrbitWebAuthn.assert("""{"challenge":"Y2hhbGxlbmdl"}""", entry, "https://example.org", null, hash))
                .getJSONObject("response")
            assertTrue(java.security.Signature.getInstance(signature).run {
                initVerify(pair.public)
                update(OrbitWebAuthn.unb64(response.getString("authenticatorData")))
                update(hash)
                verify(OrbitWebAuthn.unb64(response.getString("signature")))
            })
        }
        // Too weak for any site to have taken it.
        val weak = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair().private.encoded
        assertEquals(null, OrbitWebAuthn.algorithmOf(weak))
    }

    @Test
    fun aNoteStaysWithWhatItWasWrittenBeside() {
        val site = JSONObject().put("urls", JSONArray().put("https://example.org"))
        val login = JSONObject().put("type", "basic-auth").put("username", "me").put("password", "pw")
        fun note(text: String) = JSONObject().put("type", "note").put("content", JSONObject().put("fieldType", "string").put("value", text))

        // Written before or after the password, one or several; the passkey in the item is left without it.
        val both = OrbitCxf.parse(exchange(note("codes: 1 2"), login, passkey(key()), note("second"), scope = site))
        assertEquals("codes: 1 2\n\nsecond", both.logins.single().note)
        assertEquals("", both.passkeys.single().note)
        assertEquals(0, both.skipped)
        assertEquals("only", OrbitCxf.parse(exchange(passkey(key()), note("only"))).passkeys.single().note)

        // Too long: the password still comes. Beside nothing Orbit keeps: told about.
        val long = OrbitCxf.parse(exchange(login, note("x".repeat(OrbitVault.MAX_NOTE + 1)), scope = site))
        assertEquals("", long.logins.single().note)
        assertEquals(1, long.longNotes)
        assertEquals(mapOf(OrbitCxf.Skip.OTHER to 1), OrbitCxf.parse(exchange(note("alone"))).skips)

        // It is saved, and leaves only when asked for.
        val entry = OrbitVault.Entry("a", OrbitVault.LOGIN, "example.org", "me", "pw", emptyList(), "", 1_000,
            source = OrbitVault.SOURCE_USER, note = "codes")
        assertEquals(listOf(entry), OrbitVault.fromJson(OrbitVault.toJson(listOf(entry))))
        fun given(types: Set<String>) = OrbitCxf.build(listOf(entry), types, "orbit", "Rain", "com.rainy.orbit", 42)
        assertEquals("codes", OrbitCxf.parse(given(OrbitCxf.TYPES)).logins.single().note)
        assertTrue("codes" !in given(OrbitCxf.TYPES - OrbitCxf.NOTE))
    }

    @Test
    fun aPasskeyKeepsWhatItCarriesAndSignsWithIt() {
        // The CTAP/WebAuthn PRF answer: HMAC-SHA256(secret, SHA-256("WebAuthn PRF" || 0x00 || salt)).
        val secret = ByteArray(32) { it.toByte() }
        val other = ByteArray(32) { 9 }
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val extensions = JSONObject().put("hmacCredentials", JSONObject().put("algorithm", "hmac-sha256")
            .put("credWithUV", b64.encodeToString(secret)).put("credWithoutUV", b64.encodeToString(other)))
            .put("credBlob", "YmxvYg")
        val key = OrbitCxf.parse(exchange(passkey(key(), extensions))).passkeys.single()
        assertEquals("YmxvYg", JSONObject(key.passkey.extensions).getString("credBlob"))
        assertTrue(key.passkey.unlocksData)

        val entry = OrbitVault.Entry("a", OrbitVault.PASSKEY, key.rpId, key.username, key.privateKey, emptyList(), "", 1_000,
            source = OrbitVault.SOURCE_USER, passkey = key.passkey)
        // It is saved, and leaves again, with everything it came with.
        assertEquals(listOf(entry), OrbitVault.fromJson(OrbitVault.toJson(listOf(entry))))
        assertEquals(key, OrbitCxf.parse(OrbitCxf.build(listOf(entry), OrbitCxf.TYPES, "orbit", "Rain", "com.rainy.orbit", 42)).passkeys.single())

        val salt = "salt".toByteArray()
        fun results(prf: JSONObject?, of: OrbitVault.Entry = entry, listed: Boolean = false, dataKeys: Boolean = true): JSONObject {
            val request = JSONObject().put("challenge", "Y2hhbGxlbmdl").apply { prf?.let { put("extensions", JSONObject().put("prf", it)) } }
            if (listed) request.put("allowCredentials", JSONArray().put(JSONObject().put("type", "public-key").put("id", key.passkey.credentialId)))
            return JSONObject(OrbitWebAuthn.assert(request.toString(), of, "https://example.org", null, null, dataKeys))
                .getJSONObject("clientExtensionResults")
        }
        val expected = javax.crypto.Mac.getInstance("HmacSHA256").run {
            init(javax.crypto.spec.SecretKeySpec(secret, "HmacSHA256"))
            doFinal(java.security.MessageDigest.getInstance("SHA-256").digest("WebAuthn PRF\u0000".toByteArray() + salt))
        }
        val eval = JSONObject().put("first", b64.encodeToString(salt))
        assertEquals(b64.encodeToString(expected),
            results(JSONObject().put("eval", eval)).getJSONObject("prf").getJSONObject("results").getString("first"))
        // Salts for this very passkey go before the general ones, when the site lists it.
        val both = JSONObject().put("eval", JSONObject().put("first", "AAAA"))
            .put("evalByCredential", JSONObject().put(key.passkey.credentialId, eval))
        assertEquals(b64.encodeToString(expected), results(both, listed = true).getJSONObject("prf").getJSONObject("results").getString("first"))
        // Salts for a passkey the site does not list make the whole request a wrong one.
        assertEquals(0, results(both).length())
        // A secret of the wrong length would lock data nothing else could open.
        val short = JSONObject().put("hmacCredentials", JSONObject().put("algorithm", "hmac-sha256").put("credWithUV", "AAAA")).toString()
        assertEquals(0, results(JSONObject().put("eval", eval), entry.copy(passkey = key.passkey.copy(extensions = short))).length())
        // Never where Orbit itself drives the page.
        assertEquals(0, results(JSONObject().put("eval", eval), dataKeys = false).length())
        // Not asked, nothing to answer with, or a request that cannot be read: the sign-in still works.
        assertEquals(0, results(null).length())
        assertEquals(0, results(JSONObject().put("eval", eval), entry.copy(passkey = key.passkey.copy(extensions = ""))).length())
        assertEquals(0, results(JSONObject().put("eval", JSONObject().put("first", "*"))).length())
        assertEquals(0, results(JSONObject().put("eval", JSONObject().put("first", JSONObject.NULL))).length())

        // Brought again: nothing new, the data an earlier copy lacked, or a different one that is not taken.
        val bare = entry.copy(passkey = key.passkey.copy(extensions = ""))
        assertEquals(entry, OrbitVault.again(entry, bare))
        assertEquals(entry, OrbitVault.again(bare, entry))
        assertEquals(null, OrbitVault.again(entry, entry.copy(passkey = key.passkey.copy(extensions = "{}"))))

        // More than is kept costs only that data: the passkey and its PRF secrets stay.
        val fits = JSONObject().put("largeBlob", JSONObject().put("data", "x".repeat(OrbitVault.MAX_PASSKEY_EXTENSIONS - 100)))
        assertEquals(0, OrbitCxf.parse(exchange(passkey(key(), fits))).trimmedKeys)
        val big = OrbitCxf.parse(exchange(passkey(key(), JSONObject(extensions.toString())
            .put("largeBlob", JSONObject().put("data", "x".repeat(OrbitVault.MAX_PASSKEY_EXTENSIONS))))))
        assertEquals(1, big.trimmedKeys)
        assertEquals(0, big.skipped)
        val kept = JSONObject(big.passkeys.single().passkey.extensions)
        assertEquals(setOf("hmacCredentials"), kept.keys().asSequence().toSet())
        assertEquals(b64.encodeToString(secret), kept.getJSONObject("hmacCredentials").getString("credWithUV"))
    }

    @Test
    fun aNewerKeyFormIsKeptInTheOneAndroidReads() {
        val first = Base64.getUrlDecoder().decode(key())
        // The version follows the outer sequence's header; the newer form ends with the public key, [1].
        val at = if (first[1] >= 0) 2 else 2 + (first[1].toInt() and 0x7f)
        val body = first.copyOfRange(at, first.size).also { it[2] = 1 } + byteArrayOf(0x81.toByte(), 66, 0, 4) + ByteArray(64) { 7 }
        val second = byteArrayOf(0x30, 0x81.toByte(), body.size.toByte()) + body
        val encoder = Base64.getUrlEncoder().withoutPadding()
        assertEquals(encoder.encodeToString(first), OrbitCxf.parse(exchange(passkey(encoder.encodeToString(second)))).passkeys.single().privateKey)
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
