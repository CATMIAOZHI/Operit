package com.ai.assistance.operit.features.orbit.credentials

import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.OrbitTotp
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * The FIDO Credential Exchange Format (CXF 1.0) for what Orbit's vault holds: website and app
 * passwords ("basic-auth"), passkeys, two-step keys and the notes beside them. Another password manager on the phone hands Orbit its
 * credentials in this form, and Orbit hands its own over in it. See
 * https://fidoalliance.org/specs/cx/cxf-v1.0-ps-errata-20260309.html
 */
internal object OrbitCxf {
    const val BASIC_AUTH = "basic-auth"
    const val PASSKEY = "passkey"
    const val TOTP = "totp"
    /** Text the user wrote beside an item's other credentials; it stays with them. */
    const val NOTE = "note"
    val TYPES = setOf(BASIC_AUTH, PASSKEY, TOTP, NOTE)

    /**
     * A password for a website ([site], a host) or for an app ([appPackage] signed by [appSigners];
     * none when the other side did not say, see [OrbitVault.Entry.appSigners]).
     */
    data class Login(
        val site: String,
        val username: String,
        val password: String,
        val appPackage: String = "",
        val appSigners: List<String> = emptyList(),
        val note: String = "",
    )

    /** A passkey: [rpId] as the site gave it, its private key [privateKey] (PKCS#8, base64url). */
    data class Key(val rpId: String, val username: String, val passkey: OrbitVault.Passkey, val privateKey: String, val note: String = "")

    /**
     * A two-step key: [name] the service it is for, the [account], its Base32 [secret], how its codes
     * are made, and the [sites] it may fill codes into.
     */
    data class Totp(val name: String, val account: String, val secret: String, val params: OrbitTotp.Params,
        val sites: List<String>, val note: String = "")

    /** Why an item is left out: what the user is told about it. */
    enum class Skip {
        /** A password naming no website or app Orbit can recognize. */
        NO_PLACE,
        /** A password item with no usable password in it. */
        NO_PASSWORD,
        /** A password or user name longer than the vault takes. */
        TOO_LONG,
        /** A passkey Orbit cannot sign with. */
        PASSKEY,
        /** A two-step key Orbit cannot make codes for. */
        TOTP,
        /** A kind Orbit does not keep here (cards, notes on their own). */
        OTHER,
    }

    /**
     * What one transfer brought. [skips] counts the items Orbit cannot keep, by reason. Kept without
     * all that came with them: [longNotes] items whose note is too long, and [trimmedKeys] passkeys
     * carrying more data than fits, which keep only their PRF secrets.
     */
    data class Batch(val logins: List<Login>, val passkeys: List<Key>, val skips: Map<Skip, Int>, val totps: List<Totp> = emptyList(),
        val longNotes: Int = 0, val trimmedKeys: Int = 0) {
        val skipped get() = skips.values.sum()
        val isEmpty get() = logins.isEmpty() && passkeys.isEmpty() && totps.isEmpty()
        val size get() = logins.size + passkeys.size + totps.size
        val hasNotes get() = logins.any { it.note.isNotEmpty() } || passkeys.any { it.note.isNotEmpty() } || totps.any { it.note.isNotEmpty() }
    }

    /** The data is not a credential exchange at all. */
    class NotExchange : IllegalArgumentException("Not a credential exchange")

    /** More items than one import may bring ([OrbitVault.MAX_FOUND]), or one for more sites than the vault holds; nothing is taken. */
    class TooMany : IllegalArgumentException("Too many credentials")

    private const val MAX_NAME = 200
    private const val MAX_SECRET = 4000
    /** An app is signed by one certificate, a few after key rotation; more means the data is broken. */
    private const val MAX_SIGNERS = 8
    /** A two-step key's name or account longer than this is broken data, not a name to shorten. */
    private const val MAX_TOTP_TEXT = 400
    /** The same limit [OrbitVault.loginSite] has for an address. */
    private const val MAX_URL = 2000
    /** A SHA-512 hash in base64 is 88 characters; anything much longer is not decoded at all. */
    private const val MAX_HASH_TEXT = 100
    /** An app written as an address: Google's `android://<certificate hash>@<package>/`, and `androidapp://<package>`. */
    private val ANDROID_URL = Regex("android://([^@/]*)@([^@/]+)/?", RegexOption.IGNORE_CASE)
    private val ANDROID_APP_URL = Regex("androidapp://([^@/]+)/?", RegexOption.IGNORE_CASE)
    private val B64URL = Regex("[A-Za-z0-9_-]{1,4000}")

    fun parse(json: String): Batch {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: throw NotExchange()
        // Version 1.0 is the standard; 0.0 is what some exporters wrote before it, laid out the same.
        root.optJSONObject("version")?.let { if (it.optInt("major", 1) !in 0..1) throw NotExchange() }
        val accounts = root.optJSONArray("accounts") ?: throw NotExchange()
        val logins = mutableListOf<Login>()
        val passkeys = mutableListOf<Key>()
        val totps = mutableListOf<Totp>()
        var longNotes = 0
        var trimmedKeys = 0
        val skips = java.util.EnumMap<Skip, Int>(Skip::class.java)
        fun skip(why: Skip) { skips[why] = (skips[why] ?: 0) + 1 }
        fun count() = logins.size + passkeys.size + totps.size
        for (account in objects(accounts)) {
            for (item in objects(account.optJSONArray("items"))) {
                val firstLogin = logins.size
                val firstKey = passkeys.size
                val firstTotp = totps.size
                val notes = mutableListOf<String>()
                // Counted as joined; past the limit nothing more is held.
                var noteCount = 0
                var noteLength = 0L
                // The sites and apps an item is for, read once for all its credentials.
                val places by lazy(LazyThreadSafetyMode.NONE) { places(item.optJSONObject("scope")) }
                // A two-step key fills codes only into https sites, as one added by hand; at most a few.
                val totpSites by lazy(LazyThreadSafetyMode.NONE) {
                    strings(item.optJSONObject("scope")?.optJSONArray("urls")).asSequence()
                        .filter { it.startsWith("https://", ignoreCase = true) }
                        // The real host, as a browser reads it (user info and ports left out), then the two-step rules.
                        .mapNotNull(OrbitVault::loginSite)
                        .filter { OrbitTotp.siteHosts(it) == listOf(it) }
                        .distinct().take(OrbitTotp.MAX_SITES).toList()
                }
                val totpTitle by lazy(LazyThreadSafetyMode.NONE) { text(item, "title").trim().takeIf { it.length <= MAX_TOTP_TEXT }.orEmpty() }
                for (credential in objects(item.optJSONArray("credentials"))) {
                    when (text(credential, "type")) {
                        BASIC_AUTH -> {
                            val found = logins(credential, places)
                            if (found.isEmpty()) skip(when {
                                field(credential, "password").isEmpty() -> Skip.NO_PASSWORD
                                places.size == 0 -> Skip.NO_PLACE
                                else -> Skip.TOO_LONG
                            })
                            // Checked before adding: one item for thousands of sites cannot fill memory.
                            if (count() + found.size > OrbitVault.MAX_FOUND) throw TooMany()
                            logins += found
                        }
                        PASSKEY -> passkey(credential)?.let {
                            if (count() >= OrbitVault.MAX_FOUND) throw TooMany()
                            val held = credential.optJSONObject("fido2Extensions")
                            // Too much data never costs the passkey itself, nor the secrets sites lock data with.
                            val extensions = extensions(held) ?: run {
                                trimmedKeys++
                                held?.optJSONObject("hmacCredentials")?.let { secrets -> extensions(JSONObject().put("hmacCredentials", secrets)) }.orEmpty()
                            }
                            passkeys += it.copy(passkey = it.passkey.copy(extensions = extensions))
                        } ?: skip(Skip.PASSKEY)
                        TOTP -> totp(credential, totpTitle, totpSites)?.let {
                            if (count() >= OrbitVault.MAX_FOUND) throw TooMany()
                            totps += it
                        } ?: skip(Skip.TOTP)
                        NOTE -> field(credential, "content").trim().takeIf { it.isNotEmpty() }?.let {
                            noteLength += it.length + (if (noteCount++ > 0) 2 else 0)
                            if (noteLength <= OrbitVault.MAX_NOTE) notes += it
                        }
                        // Kinds Orbit does not keep here (cards and others) are told about, not lost quietly.
                        else -> skip(Skip.OTHER)
                    }
                }
                if (noteCount == 0) continue
                // The item's notes go with its password, else its passkey, else its two-step key.
                val note = if (noteLength > OrbitVault.MAX_NOTE) "" else notes.joinToString("\n\n")
                when {
                    count() == firstLogin + firstKey + firstTotp -> repeat(noteCount) { skip(Skip.OTHER) }
                    note.isEmpty() -> longNotes++
                    logins.size > firstLogin -> for (i in firstLogin until logins.size) logins[i] = logins[i].copy(note = note)
                    passkeys.size > firstKey -> for (i in firstKey until passkeys.size) passkeys[i] = passkeys[i].copy(note = note)
                    else -> for (i in firstTotp until totps.size) totps[i] = totps[i].copy(note = note)
                }
            }
        }
        return Batch(logins, passkeys, skips, totps, longNotes, trimmedKeys)
    }

    /**
     * A two-step key Orbit can make codes for; null for another algorithm (the standard says to leave
     * those out), code length or period, or a key that is not Base32. Named by its issuer, else the
     * item's title, else its first site.
     */
    private fun totp(credential: JSONObject, title: String, sites: List<String>): Totp? {
        val secret = OrbitTotp.normalizeKey(text(credential, "secret")) ?: return null
        val algorithm = when (text(credential, "algorithm").lowercase()) {
            "sha1" -> "SHA1"
            "sha256" -> "SHA256"
            "sha512" -> "SHA512"
            else -> return null
        }
        val digits = number(credential, "digits", 6)?.takeIf { it in 6..8 } ?: return null
        val period = number(credential, "period", 30)?.takeIf { it in 10..300 } ?: return null
        val issuer = text(credential, "issuer").trim()
        val name = listOf(issuer.takeIf { it.length <= MAX_TOTP_TEXT }.orEmpty(), title, sites.firstOrNull().orEmpty())
            .firstOrNull { it.isNotEmpty() } ?: return null
        val account = text(credential, "username").trim()
        if (account.length > MAX_TOTP_TEXT) return null
        // Checked whole, before shortening: a cut-off key in the name would no longer be found.
        if (listOf(name, account).any { OrbitTotp.containsKey(it, secret) || it.contains("otpauth", true) }) return null
        return Totp(name.take(OrbitTotp.MAX_NAME), account.take(OrbitTotp.MAX_NAME), secret,
            OrbitTotp.Params(algorithm, digits, period), sites)
    }

    /** A whole number; [default] when absent, null when it is something else. */
    private fun number(o: JSONObject, name: String, default: Int): Int? = when (val v = o.opt(name)) {
        null -> default
        is Int -> v
        is Long -> v.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        else -> null
    }

    /**
     * Where an item's passwords belong: website hosts, and apps with the certificates they are signed
     * by. The certificate is optional in the standard: an app without a usable one has none here.
     */
    private class Places(val sites: List<String>, val apps: Map<String, List<String>>) {
        val size get() = sites.size + apps.size
    }

    private fun places(scope: JSONObject?): Places {
        val urls = strings(scope?.optJSONArray("urls"))
        val androidApps = objects(scope?.optJSONArray("androidApps"))
        // Far more places than a vault holds means the data is broken; nothing is expanded.
        if (urls.size + androidApps.size > OrbitVault.MAX_ENTRIES * 4) throw TooMany()
        val sites = urls.mapNotNull(OrbitVault::loginSite).distinct()
        val named = androidApps.map { app ->
            val certificate = app.optJSONObject("certificate")
            val algorithm = certificate?.let { text(it, "hashAlg") }.orEmpty()
            val size = when {
                algorithm.equals("sha256", ignoreCase = true) || algorithm.equals("sha-256", ignoreCase = true) -> SHA256_BYTES
                algorithm.equals("sha512", ignoreCase = true) || algorithm.equals("sha-512", ignoreCase = true) -> SHA512_BYTES
                else -> null
            }
            text(app, "bundleId").trim() to
                if (certificate == null || size == null) null else signer(text(certificate, "fingerprint"), size)
        } + urls.filter { it.length <= MAX_URL }.mapNotNull { url ->
            ANDROID_URL.matchEntire(url.trim())?.destructured?.let { (hash, pkg) ->
                pkg to signer(hash, SHA512_BYTES, SHA256_BYTES)
            } ?: ANDROID_APP_URL.matchEntire(url.trim())?.let { it.groupValues[1] to null }
        }
        val apps = named.filter { (pkg, _) -> pkg.matches(OrbitVault.PACKAGE_NAME) }
            .groupBy({ it.first }, { it.second })
            // Every certificate named is kept, whichever way it is hashed: leaving one out would let an
            // app signed by only the others have the password.
            .mapValues { (_, found) -> found.filterNotNull().distinct().sorted() }
            .filterValues { it.size <= MAX_SIGNERS }
        return Places(sites, apps)
    }

    private const val SHA256_BYTES = 32
    private const val SHA512_BYTES = 64

    /** A certificate hash of one of [sizes] bytes as [OrbitVault.SIGNER] writes it; null when it is not one. */
    private fun signer(hash: String, vararg sizes: Int): String? =
        hash.takeIf { it.length <= MAX_HASH_TEXT }?.let(::decode)?.takeIf { it.size in sizes }
            ?.joinToString(":") { "%02X".format(it) }

    /** One password, kept once for each website and app it is for; empty when it fits none. */
    private fun logins(credential: JSONObject, places: Places): List<Login> {
        val username = field(credential, "username").trim()
        val password = field(credential, "password")
        if (password.isEmpty() || password.length > MAX_SECRET || username.length > MAX_NAME) return emptyList()
        if (places.size > OrbitVault.MAX_ENTRIES) throw TooMany()
        return places.sites.map { Login(it, username, password) } +
            places.apps.map { (pkg, signers) -> Login(pkg, username, password, pkg, signers) }
    }

    private fun passkey(credential: JSONObject): Key? {
        val rpId = text(credential, "rpId").trim().lowercase()
        if (rpId.isEmpty() || OrbitVault.loginSite(rpId) != rpId.removePrefix("www.")) return null
        val credentialId = b64url(text(credential, "credentialId")) ?: return null
        val userHandle = b64url(text(credential, "userHandle")) ?: return null
        val key = b64url(text(credential, "key"))?.let { encode(readableKey(Base64.getUrlDecoder().decode(it))) } ?: return null
        // The format does not name the algorithm; the key itself tells it.
        val alg = OrbitWebAuthn.algorithmOf(Base64.getUrlDecoder().decode(key)) ?: return null
        val username = text(credential, "username").trim()
        if (username.length > MAX_NAME) return null
        val displayName = text(credential, "userDisplayName").trim().take(MAX_NAME)
        return Key(rpId, username, OrbitVault.Passkey(credentialId, userHandle, displayName, alg), key)
    }

    /**
     * What a passkey carries besides its key (PRF secrets and the like), kept with it since some sites
     * encrypt data with it; empty when nothing, null when too much. Names are put in order, so the
     * same data always reads the same. Measured while copied: too much is never written out whole.
     */
    private fun extensions(held: JSONObject?): String? {
        if (held == null || held.length() == 0) return ""
        var room = OrbitVault.MAX_PASSKEY_EXTENSIONS
        fun take(size: Int) { room -= size; check(room >= 0) }
        // Everything counts for at least the room it takes when written.
        fun copy(value: Any?, depth: Int): Any? = when (value) {
            is JSONObject -> {
                check(depth < MAX_DEPTH && value.length() <= room)
                take(2)
                JSONObject().also { out ->
                    value.keys().asSequence().sorted().forEach { name ->
                        take(name.length + 3)
                        out.put(name, copy(value.opt(name), depth + 1))
                    }
                }
            }
            is JSONArray -> {
                check(depth < MAX_DEPTH)
                take(2)
                JSONArray().also { out -> for (i in 0 until value.length()) out.put(copy(value.opt(i), depth + 1)) }
            }
            is String -> value.also { take(it.length + 2) }
            else -> value.also { take(1) }
        }
        return runCatching { copy(held, 0).toString() }.getOrNull()?.takeIf { it.length <= OrbitVault.MAX_PASSKEY_EXTENSIONS }
    }
    /** The format nests passkey data two deep; far more is broken data. */
    private const val MAX_DEPTH = 20

    /**
     * PKCS#8 has a second version (RFC 5958) that adds the public key at its end, which Android
     * refuses. Written as the first version: the algorithm and the private key, without the rest.
     * Anything else is given back as it is.
     */
    private fun readableKey(der: ByteArray): ByteArray {
        fun byte(at: Int) = der[at].toInt() and 0xff
        /** Where the value of the element at [at] begins and ends, inside [end]; its length takes at most two more bytes. */
        fun span(at: Int, end: Int): IntRange {
            check(byte(at + 1) != 0x80)
            val more = byte(at + 1).let { if (it < 0x80) 0 else it and 0x7f }
            check(more <= 2)
            val length = if (more == 0) byte(at + 1) else (0 until more).fold(0) { n, i -> (n shl 8) or byte(at + 2 + i) }
            val start = at + 2 + more
            check(start + length <= end)
            return start until start + length
        }
        return runCatching {
            val whole = span(0, der.size)
            check(whole.last + 1 == der.size)
            val version = whole.first
            if (byte(0) != 0x30 || byte(version) != 0x02 || byte(version + 1) != 1 || byte(version + 2) != 1) return der
            val algorithm = version + 3
            val key = span(algorithm, der.size).last + 1
            check(byte(algorithm) == 0x30 && byte(key) == 0x04)
            val body = byteArrayOf(2, 1, 0) + der.copyOfRange(algorithm, span(key, der.size).last + 1)
            val length = when {
                body.size < 0x80 -> byteArrayOf(body.size.toByte())
                body.size < 0x100 -> byteArrayOf(0x81.toByte(), body.size.toByte())
                else -> byteArrayOf(0x82.toByte(), (body.size shr 8).toByte(), body.size.toByte())
            }
            byteArrayOf(0x30) + length + body
        }.getOrDefault(der)
    }

    /**
     * The vault [entries] of the requested [types], as one CXF account named [accountName]. Website
     * passwords carry their site, app passwords their app and its certificates; notes leave only
     * when they were asked for too.
     */
    fun build(entries: List<OrbitVault.Entry>, types: Set<String>, accountId: String, accountName: String,
        exporterRpId: String, nowSeconds: Long): String {
        val items = JSONArray()
        for (e in entries) {
            val item = JSONObject().put("id", encode(e.id.toByteArray())).put("title", e.site)
                .put("creationAt", e.savedAt / 1000).put("modifiedAt", e.savedAt / 1000)
            when {
                e.kind == OrbitVault.LOGIN && BASIC_AUTH in types -> {
                    val scope = JSONObject()
                    if (e.appPackage.isEmpty()) {
                        scope.put("urls", JSONArray().put("https://${e.site}")).put("androidApps", JSONArray())
                    } else {
                        val apps = JSONArray()
                        e.appSigners.forEach { signer ->
                            val bytes = signer.split(':').map { it.toInt(16).toByte() }.toByteArray()
                            apps.put(JSONObject().put("bundleId", e.appPackage).put("name", e.appPackage)
                                .put("certificate", JSONObject().put("fingerprint", encode(bytes))
                                    .put("hashAlg", if (bytes.size == SHA512_BYTES) "sha512" else "sha256")))
                        }
                        if (e.appSigners.isEmpty()) apps.put(JSONObject().put("bundleId", e.appPackage).put("name", e.appPackage))
                        scope.put("urls", JSONArray()).put("androidApps", apps)
                    }
                    item.put("scope", scope).put("credentials", JSONArray().put(JSONObject().put("type", BASIC_AUTH)
                        .put("username", JSONObject().put("fieldType", "string").put("value", e.username))
                        .put("password", JSONObject().put("fieldType", "concealed-string").put("value", e.secret))))
                }
                e.kind == OrbitVault.PASSKEY && PASSKEY in types && e.passkey != null -> {
                    val p = e.passkey
                    item.put("scope", JSONObject().put("urls", JSONArray().put("https://${e.site}")).put("androidApps", JSONArray()))
                        .put("credentials", JSONArray().put(JSONObject().put("type", PASSKEY)
                            .put("credentialId", p.credentialId).put("rpId", e.site).put("username", e.username)
                            .put("userDisplayName", p.displayName.ifEmpty { e.username }).put("userHandle", p.userHandle)
                            .put("key", e.secret)
                            .apply { if (p.extensions.isNotEmpty()) put("fido2Extensions", JSONObject(p.extensions)) }))
                }
                e.kind == OrbitVault.TOTP && TOTP in types -> {
                    val p = OrbitTotp.decodeParams(e.placement)
                    item.put("scope", JSONObject().put("urls", JSONArray(e.apiHosts.map { "https://$it" })).put("androidApps", JSONArray()))
                        .put("credentials", JSONArray().put(JSONObject().put("type", TOTP)
                            .put("secret", e.secret).put("period", p.period).put("digits", p.digits)
                            .put("algorithm", p.algorithm.lowercase()).put("issuer", e.site).put("username", e.username)))
                }
                else -> continue
            }
            if (NOTE in types && e.note.isNotEmpty()) item.getJSONArray("credentials").put(JSONObject().put("type", NOTE)
                .put("content", JSONObject().put("fieldType", "string").put("value", e.note)))
            items.put(item)
        }
        val account = JSONObject().put("id", encode(accountId.toByteArray())).put("username", "").put("email", "")
            .put("fullName", accountName).put("collections", JSONArray()).put("items", items)
        return JSONObject().put("version", JSONObject().put("major", 1).put("minor", 0))
            .put("exporterRpId", exporterRpId).put("exporterDisplayName", "Orbit").put("timestamp", nowSeconds)
            .put("accounts", JSONArray().put(account)).toString()
    }

    /** A field as CXF writes it ({"fieldType", "value"}), or a plain string; anything else is empty. */
    private fun field(o: JSONObject, name: String): String = when (val v = o.opt(name)) {
        is JSONObject -> v.opt("value") as? String ?: ""
        else -> v as? String ?: ""
    }

    /** A string value; a JSON null or a number is empty, never the text "null". */
    private fun text(o: JSONObject, name: String): String = o.opt(name) as? String ?: ""

    private fun objects(array: JSONArray?): List<JSONObject> =
        if (array == null) emptyList() else (0 until array.length()).mapNotNull { array.optJSONObject(it) }

    private fun strings(array: JSONArray?): List<String> =
        if (array == null) emptyList() else (0 until array.length()).mapNotNull { (array.opt(it) as? String)?.takeIf(String::isNotBlank) }

    private fun decode(text: String): ByteArray? =
        runCatching { Base64.getUrlDecoder().decode(text.trim().replace('+', '-').replace('/', '_').trimEnd('=')) }.getOrNull()

    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** [text] as unpadded base64url, whichever base64 it came in; null when it is not base64 or empty. */
    private fun b64url(text: String): String? = decode(text)?.takeIf { it.isNotEmpty() }?.let(::encode)?.takeIf { it.matches(B64URL) }
}
