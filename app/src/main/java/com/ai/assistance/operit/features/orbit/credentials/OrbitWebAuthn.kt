package com.ai.assistance.operit.features.orbit.credentials

import com.ai.assistance.operit.features.orbit.OrbitVault
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * Passkeys as a platform authenticator (W3C WebAuthn level 3): ES256 keys (imported ones may be of
 * another kind Android can sign with, see [algorithmOf]), "none" attestation and a
 * sign counter that stays 0, as synced passkeys do. Every use is said to be by the user, checked (UP and
 * UV): they give their fingerprint or screen lock right then, or gave it when they let Orbit sign in for
 * them. Under a standing yes they may not be there; the user chose that Orbit then stands for them,
 * also where a site requires the check, and the card and the switch for it say so. The keys
 * can be backed up (BE) with the vault's own backup, but are not said to be backed up (BS): that
 * happens only when the user makes one.
 */
internal object OrbitWebAuthn {
    private const val UP = 0x01
    private const val UV = 0x04
    private const val BE = 0x08
    private const val AT = 0x40
    const val ES256 = -7

    /** How one COSE algorithm signs; [curve] is null for RSA. */
    private class Algorithm(val signature: String, val curve: String?)
    private val ALGORITHMS = mapOf(
        ES256 to Algorithm("SHA256withECDSA", "secp256r1"),
        -35 to Algorithm("SHA384withECDSA", "secp384r1"),
        -36 to Algorithm("SHA512withECDSA", "secp521r1"),
        -257 to Algorithm("SHA256withRSA", null),
    )
    private const val RS256 = -257
    private const val MIN_RSA_BITS = 2048
    private val curves: Map<Int, ECParameterSpec> by lazy {
        ALGORITHMS.mapNotNull { (alg, how) ->
            how.curve?.let { name ->
                alg to AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec(name)) }
                    .getParameterSpec(ECParameterSpec::class.java)
            }
        }.toMap()
    }

    /** Whether a passkey of the COSE algorithm [alg] can sign here. */
    fun signsWith(alg: Int): Boolean = alg in ALGORITHMS

    /**
     * The COSE algorithm a private key ([pkcs8]) signs with: ES256, ES384 or ES512 by its curve, or
     * RS256, the one RSA algorithm sites register passkeys with. Null for a key Android has nothing
     * to sign with (Ed25519 and others). Curves are compared part by part, since another curve of the
     * same size would sign wrongly.
     */
    fun algorithmOf(pkcs8: ByteArray): Int? {
        val spec = PKCS8EncodedKeySpec(pkcs8)
        runCatching { (KeyFactory.getInstance("EC").generatePrivate(spec) as ECPrivateKey).params }.getOrNull()?.let { p ->
            return curves.entries.firstOrNull { (_, c) ->
                p.curve == c.curve && p.generator == c.generator && p.order == c.order && p.cofactor == c.cofactor
            }?.key
        }
        return runCatching { (KeyFactory.getInstance("RSA").generatePrivate(spec) as RSAPrivateKey).modulus.bitLength() }
            .getOrNull()?.takeIf { it >= MIN_RSA_BITS }?.let { RS256 }
    }

    class Unsupported(message: String) : IllegalArgumentException(message)
    /** The site asked not to make a second passkey for an account this vault already has one for. */
    class Excluded : IllegalStateException("A passkey for this account is already saved")

    fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun unb64(text: String): ByteArray = Base64.getUrlDecoder().decode(text)
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** The rpId a request names, or [fallback] (the page's host) when it names none. */
    fun rpIdOf(requestJson: String, create: Boolean, fallback: String?): String? {
        val request = JSONObject(requestJson)
        val named = if (create) request.optJSONObject("rp")?.optString("id") else request.optString("rpId")
        return named?.takeIf { it.isNotBlank() }?.lowercase() ?: fallback?.lowercase()
    }

    /** Credential ids the request allows (get) or excludes (create); empty means any. */
    fun credentialIds(requestJson: String, key: String): Set<String> {
        val list = JSONObject(requestJson).optJSONArray(key) ?: return emptySet()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it)?.optString("id")?.takeIf { id -> id.isNotEmpty() } }
            .map { b64(unb64(it)) }.toSet()
    }

    /**
     * What the caller signs over: a browser hands its own hash of the page's client data, an app
     * gets client data built here for its signing key ([origin] `android:apk-key-hash:…`), and so does
     * a page in Orbit's own browser (no [packageName] and no hash), for its https [origin].
     */
    private fun clientData(type: String, requestJson: String, origin: String, packageName: String?,
        browserHash: ByteArray?): Pair<ByteArray, String> {
        val challenge = JSONObject(requestJson).getString("challenge")
        if (packageName == null && browserHash == null) {
            // Written exactly as browsers do: some sites compare the text instead of reading the JSON.
            require(origin.none { it == '"' || it == '\\' || it.code !in 0x21..0x7e }) { "Bad origin" }
            val text = "{\"type\":\"$type\",\"challenge\":\"${b64(unb64(challenge))}\",\"origin\":\"$origin\",\"crossOrigin\":false}"
            val bytes = text.toByteArray(Charsets.UTF_8)
            return sha256(bytes) to b64(bytes)
        }
        val json = JSONObject().put("type", type).put("challenge", challenge).put("origin", origin)
            .apply { if (packageName != null) put("androidPackageName", packageName) }.toString()
        val bytes = json.toByteArray(Charsets.UTF_8)
        // A browser puts its own client data in place of this one; it signs over its hash.
        return (browserHash ?: sha256(bytes)) to b64(bytes)
    }

    /** A new passkey: what to save and the registration response for the caller. */
    class Created(val passkey: OrbitVault.Passkey, val privateKey: String, val username: String, val responseJson: String)

    fun create(requestJson: String, rpId: String, origin: String, packageName: String?, browserHash: ByteArray?,
        saved: Set<String>): Created {
        val request = JSONObject(requestJson)
        val params = request.optJSONArray("pubKeyCredParams") ?: JSONArray()
        if (params.length() > 0 && (0 until params.length()).none { params.optJSONObject(it)?.optInt("alg") == ES256 }) {
            throw Unsupported("Only ES256 passkeys are supported")
        }
        if (credentialIds(requestJson, "excludeCredentials").any { it in saved }) throw Excluded()
        val user = request.getJSONObject("user")
        val userHandle = b64(unb64(user.getString("id")))
        require(unb64(userHandle).size in 1..64) { "Bad user id" }
        val username = user.optString("name")
        val displayName = user.optString("displayName").ifEmpty { username }
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), SecureRandom()) }.generateKeyPair()
        val credentialId = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val public = pair.public as ECPublicKey
        val cose = Cbor.map(listOf(
            Cbor.int(1) to Cbor.int(2), Cbor.int(3) to Cbor.int(ES256), Cbor.int(-1) to Cbor.int(1),
            Cbor.int(-2) to Cbor.bytes(coordinate(public.w.affineX)), Cbor.int(-3) to Cbor.bytes(coordinate(public.w.affineY)),
        ))
        val authData = ByteArrayOutputStream().apply {
            write(sha256(rpId.toByteArray(Charsets.UTF_8)))
            write(UP or UV or BE or AT)
            write(ByteArray(4))
            write(ByteArray(16))
            write(credentialId.size shr 8)
            write(credentialId.size and 0xff)
            write(credentialId)
            write(cose)
        }.toByteArray()
        val attestation = Cbor.map(listOf(
            Cbor.text("fmt") to Cbor.text("none"), Cbor.text("attStmt") to Cbor.map(emptyList()),
            Cbor.text("authData") to Cbor.bytes(authData),
        ))
        val (_, clientDataJson) = clientData("webauthn.create", requestJson, origin, packageName, browserHash)
        val id = b64(credentialId)
        val response = JSONObject().put("id", id).put("rawId", id).put("type", "public-key")
            .put("authenticatorAttachment", "platform")
            .put("response", JSONObject().put("clientDataJSON", clientDataJson).put("attestationObject", b64(attestation))
                .put("authenticatorData", b64(authData)).put("transports", JSONArray(listOf("internal", "hybrid")))
                .put("publicKeyAlgorithm", ES256).put("publicKey", b64(public.encoded)))
            .put("clientExtensionResults", JSONObject().put("credProps", JSONObject().put("rk", true)))
        return Created(OrbitVault.Passkey(id, userHandle, displayName.take(200)), b64(pair.private.encoded), username, response.toString())
    }

    /**
     * Signs a sign-in request with [entry]'s passkey and returns the assertion response for the caller.
     * [dataKeys]: also answers the PRF extension when the site asks; never on a page of Orbit's,
     * where it could read them.
     */
    fun assert(requestJson: String, entry: OrbitVault.Entry, origin: String, packageName: String?, browserHash: ByteArray?,
        dataKeys: Boolean = true): String {
        val passkey = checkNotNull(entry.passkey)
        val authData = sha256(entry.site.toByteArray(Charsets.UTF_8)) + byteArrayOf((UP or UV or BE).toByte()) + ByteArray(4)
        val (hash, clientDataJson) = clientData("webauthn.get", requestJson, origin, packageName, browserHash)
        val how = ALGORITHMS[passkey.alg] ?: throw Unsupported("Cannot sign with this passkey")
        val key = KeyFactory.getInstance(if (how.curve == null) "RSA" else "EC").generatePrivate(PKCS8EncodedKeySpec(unb64(entry.secret)))
        val signature = Signature.getInstance(how.signature).apply {
            initSign(key)
            update(authData)
            update(hash)
        }.sign()
        return JSONObject().put("id", passkey.credentialId).put("rawId", passkey.credentialId).put("type", "public-key")
            .put("authenticatorAttachment", "platform")
            .put("response", JSONObject().put("clientDataJSON", clientDataJson).put("authenticatorData", b64(authData))
                .put("signature", b64(signature)).put("userHandle", passkey.userHandle))
            .put("clientExtensionResults", JSONObject().apply {
                if (dataKeys) prf(requestJson, passkey)?.let { put("prf", it) }
            }).toString()
    }

    /** Whether the site asks for the keys it locks data with (the PRF extension) and [entry] could make them. */
    fun asksDataKeys(requestJson: String, entry: OrbitVault.Entry): Boolean = entry.passkey?.let { prf(requestJson, it) } != null

    /**
     * The PRF extension's answer: for each salt the site gives, the HMAC the passkey's secret makes of
     * it, always the same, which some sites encrypt data with. Null when the site did not ask, the
     * passkey has no such secret (only imported ones may), or the request cannot be read: the
     * sign-in itself goes on either way.
     */
    private fun prf(requestJson: String, passkey: OrbitVault.Passkey): JSONObject? = runCatching {
        if (passkey.extensions.isEmpty()) return null
        val asked = JSONObject(requestJson).optJSONObject("extensions")?.optJSONObject("prf") ?: return null
        // Salts for single passkeys only count when the site lists every one of those as allowed.
        val each = asked.optJSONObject("evalByCredential")
        if (each != null && each.length() > 0) {
            val allowed = credentialIds(requestJson, "allowCredentials")
            if (each.keys().asSequence().any { it !in allowed }) return null
        }
        val salts = each?.optJSONObject(passkey.credentialId) ?: asked.optJSONObject("eval") ?: return null
        val held = JSONObject(passkey.extensions).optJSONObject("hmacCredentials") ?: return null
        if (!held.optString("algorithm").equals("hmac-sha256", ignoreCase = true)) return null
        // Only real text counts: a JSON null must not be read as the word "null".
        fun text(o: JSONObject, name: String): String? = if (o.has(name) && !o.isNull(name)) o.get(name) as String else null
        // Every use here counts as one with the user checked, so it is that one of the two secrets.
        val secret = unb64(text(held, "credWithUV") ?: return null)
        // Data locked with a broken secret could never be opened elsewhere: no answer is better.
        if (secret.size != 32) return null
        fun answer(salt: String): String = b64(javax.crypto.Mac.getInstance("HmacSHA256").run {
            init(javax.crypto.spec.SecretKeySpec(secret, "HmacSHA256"))
            doFinal(sha256("WebAuthn PRF".toByteArray(Charsets.UTF_8) + byteArrayOf(0) + unb64(salt)))
        })
        val results = JSONObject().put("first", answer(text(salts, "first") ?: return null))
        text(salts, "second")?.let { results.put("second", answer(it)) }
        JSONObject().put("results", results)
    }.getOrNull()

    /** A P-256 coordinate as exactly 32 big-endian bytes. */
    private fun coordinate(value: BigInteger): ByteArray {
        val raw = value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        require(raw.size <= 32)
        return ByteArray(32 - raw.size) + raw
    }

    /** The small part of CBOR (RFC 8949) WebAuthn needs, in canonical form: callers list map keys in order. */
    internal object Cbor {
        private fun head(major: Int, value: Long): ByteArray = when {
            value < 24 -> byteArrayOf(((major shl 5) or value.toInt()).toByte())
            value < 0x100 -> byteArrayOf(((major shl 5) or 24).toByte(), value.toByte())
            value < 0x10000 -> byteArrayOf(((major shl 5) or 25).toByte(), (value shr 8).toByte(), value.toByte())
            else -> byteArrayOf(((major shl 5) or 26).toByte(), (value shr 24).toByte(), (value shr 16).toByte(),
                (value shr 8).toByte(), value.toByte())
        }
        fun int(value: Int): ByteArray = if (value >= 0) head(0, value.toLong()) else head(1, (-1L - value))
        fun bytes(value: ByteArray): ByteArray = head(2, value.size.toLong()) + value
        fun text(value: String): ByteArray = value.toByteArray(Charsets.UTF_8).let { head(3, it.size.toLong()) + it }
        fun map(pairs: List<Pair<ByteArray, ByteArray>>): ByteArray =
            pairs.fold(head(5, pairs.size.toLong())) { out, (k, v) -> out + k + v }
    }
}
