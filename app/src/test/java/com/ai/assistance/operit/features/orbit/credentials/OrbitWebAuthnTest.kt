package com.ai.assistance.operit.features.orbit.credentials

import com.ai.assistance.operit.features.orbit.OrbitVault
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

class OrbitWebAuthnTest {
    private val b64 = OrbitWebAuthn::b64
    private val createJson = JSONObject()
        .put("challenge", b64("challenge-1".toByteArray()))
        .put("rp", JSONObject().put("id", "example.com").put("name", "Example"))
        .put("user", JSONObject().put("id", b64("user-42".toByteArray())).put("name", "me@example.com").put("displayName", "Me"))
        .put("pubKeyCredParams", org.json.JSONArray().put(JSONObject().put("type", "public-key").put("alg", -7)))
        .toString()

    @Test fun `a new passkey signs a sign-in its public key verifies`() {
        val origin = "android:apk-key-hash:abc"
        val created = OrbitWebAuthn.create(createJson, "example.com", origin, "com.example", null, emptySet())
        assertEquals("me@example.com", created.username)
        val registration = JSONObject(created.responseJson).getJSONObject("response")
        val authData = OrbitWebAuthn.unb64(registration.getString("authenticatorData"))
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest("example.com".toByteArray()), authData.copyOfRange(0, 32))
        // UP, UV, BE and AT; counter 0; the credential id follows the zero AAGUID.
        assertEquals(0x4D, authData[32].toInt() and 0xff)
        val idLength = ((authData[53].toInt() and 0xff) shl 8) or (authData[54].toInt() and 0xff)
        assertEquals(created.passkey.credentialId, b64(authData.copyOfRange(55, 55 + idLength)))
        val clientData = JSONObject(String(OrbitWebAuthn.unb64(registration.getString("clientDataJSON"))))
        assertEquals("webauthn.create", clientData.getString("type"))
        assertEquals(origin, clientData.getString("origin"))

        val entry = OrbitVault.Entry("k1", OrbitVault.PASSKEY, "example.com", created.username, created.privateKey, emptyList(), "",
            0, source = OrbitVault.SOURCE_USER, passkey = created.passkey)
        val getJson = JSONObject().put("challenge", b64("challenge-2".toByteArray())).put("rpId", "example.com").toString()
        val assertion = JSONObject(OrbitWebAuthn.assert(getJson, entry, origin, "com.example", null)).getJSONObject("response")
        val signedData = OrbitWebAuthn.unb64(assertion.getString("authenticatorData"))
        val clientDataBytes = OrbitWebAuthn.unb64(assertion.getString("clientDataJSON"))
        val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(OrbitWebAuthn.unb64(registration.getString("publicKey"))))
        val verified = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(publicKey)
            update(signedData)
            update(MessageDigest.getInstance("SHA-256").digest(clientDataBytes))
        }.verify(OrbitWebAuthn.unb64(assertion.getString("signature")))
        assertTrue(verified)
        assertEquals(created.passkey.userHandle, assertion.getString("userHandle"))
    }

    @Test fun `a browser's own client data hash is what gets signed`() {
        val created = OrbitWebAuthn.create(createJson, "example.com", "https://example.com", null, ByteArray(32) { 1 }, emptySet())
        val entry = OrbitVault.Entry("k1", OrbitVault.PASSKEY, "example.com", "me", created.privateKey, emptyList(), "", 0,
            source = OrbitVault.SOURCE_USER, passkey = created.passkey)
        val hash = ByteArray(32) { 7 }
        val getJson = JSONObject().put("challenge", b64("c".toByteArray())).toString()
        val response = JSONObject(OrbitWebAuthn.assert(getJson, entry, "https://example.com", null, hash)).getJSONObject("response")
        val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(OrbitWebAuthn.unb64(
            JSONObject(created.responseJson).getJSONObject("response").getString("publicKey"))))
        assertTrue(Signature.getInstance("SHA256withECDSA").apply {
            initVerify(publicKey)
            update(OrbitWebAuthn.unb64(response.getString("authenticatorData")))
            update(hash)
        }.verify(OrbitWebAuthn.unb64(response.getString("signature"))))
    }

    @Test fun `an excluded account and an unsupported algorithm are refused`() {
        val first = OrbitWebAuthn.create(createJson, "example.com", "o", null, null, emptySet())
        val excluding = JSONObject(createJson).put("excludeCredentials",
            org.json.JSONArray().put(JSONObject().put("type", "public-key").put("id", first.passkey.credentialId))).toString()
        assertThrows(OrbitWebAuthn.Excluded::class.java) {
            OrbitWebAuthn.create(excluding, "example.com", "o", null, null, setOf(first.passkey.credentialId))
        }
        val rsaOnly = JSONObject(createJson).put("pubKeyCredParams",
            org.json.JSONArray().put(JSONObject().put("type", "public-key").put("alg", -257))).toString()
        assertThrows(OrbitWebAuthn.Unsupported::class.java) { OrbitWebAuthn.create(rsaOnly, "example.com", "o", null, null, emptySet()) }
    }

    @Test fun `passkeys fit only their own site and real sites`() {
        assertTrue(OrbitCredentialTrust.rpIdFits("example.com", "login.example.com"))
        assertEquals(false, OrbitCredentialTrust.rpIdFits("example.com", "example.org"))
        assertEquals(false, OrbitCredentialTrust.rpIdFits("co.uk", "shop.co.uk"))
        assertEquals(false, OrbitCredentialTrust.rpIdFits("evil-example.com", "example.com"))
    }

    @Test fun `asset links grant only get_login_creds to the listed app`() {
        val links = """[
            {"relation":["delegate_permission/common.handle_all_urls"],"target":{"namespace":"android_app","package_name":"a.b","sha256_cert_fingerprints":["AA"]}},
            {"relation":["delegate_permission/common.get_login_creds"],"target":{"namespace":"android_app","package_name":"c.d","sha256_cert_fingerprints":["bb:cc"]}},
            {"relation":["delegate_permission/common.get_login_creds"],"target":{"namespace":"web","site":"https://x.com"}}
        ]"""
        assertEquals(mapOf("c.d" to setOf("BB:CC")), OrbitCredentialTrust.parseLinks(links))
    }
}
