package com.ai.assistance.operit.features.orbit

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Muse's Secure Vault for one Orbit: saved logins and API keys, kept encrypted outside backups.
 * Orbit asks with a card in the chat; the user taps it and types the value into a secure entry
 * sheet, and it goes straight into the store. Orbit only ever sees the site, the field names and
 * a masked user name. Using a value happens on the host, which fills it into a page of the same
 * site or adds it to a request for one of its hosts.
 */
internal object OrbitVault {
    const val LOGIN = "login"
    const val API_KEY = "api_key"
    const val OAUTH = "oauth"
    /**
     * A two-step verification key: [Entry.site] is its name (the issuer), [Entry.username] the
     * account, [Entry.secret] the Base32 key, [Entry.placement] its [OrbitTotp.Params] and
     * [Entry.apiHosts] the sites the user linked it to, where the host may fill its code. Orbit
     * only ever gets the current code.
     */
    const val TOTP = "totp"
    /**
     * A passkey made by a site or app, in Orbit's browser or through the phone's Credential Manager:
     * [Entry.site] is its relying party (rpId), [Entry.username] the account, [Entry.secret] the
     * private key (PKCS#8, base64url) and [Entry.passkey] the rest. It only signs; Orbit never sees
     * the key, and signs in with it only when the user allows it, once or always ([OrbitPasskeyGrants]).
     */
    const val PASSKEY = "passkey"
    const val MAX_ENTRIES = 2000
    /**
     * Most items one import may bring. Far more than the vault holds: what is already saved, or named
     * twice in the import, takes no room, and that is only known once each is looked at.
     */
    const val MAX_FOUND = 10 * MAX_ENTRIES
    /** Longest [Entry.note] kept. */
    const val MAX_NOTE = 10_000
    /** Plain-text size of one Orbit's vault file; an import of a whole password manager fits. */
    private const val MAX_STORE_BYTES = 8_000_000

    /** A login or two-step key saved from Orbit's own card in the chat. Orbit may use it. */
    const val SOURCE_ORBIT = ""
    /**
     * A login or two-step key the user brought (added by hand, imported or saved from another app),
     * and every passkey: only the user makes one.
     * Orbit may use it only once the user allows it ([Entry.orbitAllowed]).
     */
    const val SOURCE_USER = "user"

    data class Entry(
        val id: String,
        val kind: String,
        /** Login: the site's host. API key: the provider's name. */
        val site: String,
        val username: String,
        val secret: String,
        /** API key: the only hosts the key may be sent to. */
        val apiHosts: List<String>,
        /** API key: `bearer`, `header:<Name>` or `query:<param>`. */
        val placement: String,
        val savedAt: Long,
        /** Saved from a new-password card: that card's [Request.requestedAt]; 0 for any other save. */
        val card: Long = 0,
        /**
         * The environment variable the user let Orbit load it into in the terminal, for uses the
         * proxy or the browser cannot cover (signing, SDKs, a script that logs in). A login also
         * gets its user name as `<name>_USERNAME`. Empty when it stays out of the terminal.
         */
        val envName: String = "",
        /**
         * API key: the variable name its card asked for, allowed or not. Two keys for one service
         * (an id and a secret) are told apart by it, so saving one never replaces the other.
         */
        val slot: String = "",
        val oauth: OAuth? = null,
        /**
         * API key: the tool package that gets it as the environment variable [slot] when Orbit runs
         * that package. Only that package sees it, and only in this Orbit's chats. Empty otherwise.
         */
        val packageName: String = "",
        /**
         * The user chose "always allow" on a hook card: any of this Orbit's background checks
         * (hooks) may load this key as its variable without asking again. Survives saving the key again.
         */
        val hookAlways: Boolean = false,
        /** Two-step key: kept at the top of the two-step page. */
        val pinned: Boolean = false,
        /** Login or two-step key: [SOURCE_ORBIT] or [SOURCE_USER]. */
        val source: String = SOURCE_ORBIT,
        /** A [SOURCE_USER] login, two-step key or passkey the user let Orbit use from then on. */
        val orbitAllowed: Boolean = false,
        /**
         * A login saved from another app (not a website): that app's package, with [appSigners] the
         * fingerprints of its signing certificates: SHA-256, or SHA-512 when imported that way. Empty
         * when the import did not bring them: a package name alone could be anyone's, so the phone fills
         * such a login only once the user says the app is the real one ([trustApp]). [site] is then the
         * package name too.
         */
        val appPackage: String = "",
        val appSigners: List<String> = emptyList(),
        val passkey: Passkey? = null,
        /**
         * What the user wrote beside a login, two-step key or passkey, by hand or in the password
         * manager it came from. It may hold recovery codes: Orbit is never shown it or told it is there.
         */
        val note: String = "",
    )

    /** A passkey's public parts; its private key is [Entry.secret]. All ids are base64url without padding. */
    data class Passkey(
        val credentialId: String,
        val userHandle: String,
        val displayName: String,
        /** COSE algorithm; -7 is ES256. */
        val alg: Int = -7,
        /**
         * What an imported passkey carries besides its key, as the credential exchange's
         * `fido2Extensions` JSON; empty when nothing. Its PRF secrets are used where a site asks for
         * them ([com.ai.assistance.operit.features.orbit.credentials.OrbitWebAuthn]); the rest is only
         * kept, to leave with the passkey again. Secret like the key: never shown or logged.
         */
        val extensions: String = "",
    ) {
        /** It can make the keys some sites lock data with (the WebAuthn PRF extension), not only sign in. */
        val unlocksData get() = extensions.contains("\"hmacCredentials\"")

        // Kept out of any text made of an entry.
        override fun toString() = "Passkey($credentialId)"
    }

    /** Longest [Passkey.extensions] kept. */
    const val MAX_PASSKEY_EXTENSIONS = 100_000

    /** The user's own login, two-step key or passkey, which Orbit uses only with their OK. */
    fun needsConsent(e: Entry): Boolean =
        e.source == SOURCE_USER && (e.kind == LOGIN || e.kind == TOTP || e.kind == PASSKEY)

    /** Whether Orbit itself may use [e] (type it, get its code, load it into the terminal or a hook). */
    fun usableByOrbit(e: Entry): Boolean = !needsConsent(e) || e.orbitAllowed

    /** Thrown to Orbit for a login the user saved but has not let it use. */
    class NotAllowed(site: String) : IllegalStateException(
        "The user saved this login for $site themselves and has not let you use it yet. In the chat with the user, call " +
            "orbit_vault fill or env with this credential_id: it puts up a card where the user allows it once. " +
            "Do not ask for the password in chat.")

    fun requireUsable(e: Entry) {
        if (!usableByOrbit(e)) throw NotAllowed(e.site)
    }

    data class OAuth(
        val tokenUrl: String,
        val clientId: String,
        val scope: String,
        val refreshToken: String,
        /** Zero means the provider did not report an expiry. */
        val expiresAt: Long,
        /** Preserves the approved origin for token use and refresh validation. */
        val authorizationUrl: String = "",
    )

    /** What one card asks the user for. The value never passes through the request. */
    data class Request(
        val orbitId: String,
        /** The chat the card is in; Orbit hears there once the user saves. */
        val chatId: String,
        val kind: String,
        val site: String,
        val pageUrl: String,
        val usernameHint: String,
        val apiHosts: List<String>,
        val placement: String,
        /** Login: the user sets a new password (signing up or resetting), typed twice. */
        val newPassword: Boolean = false,
        /** New password: when the card was made, so it shows done once a password is saved after it. */
        val requestedAt: Long = 0,
        /** API key: the variable Orbit asks to load the key into; the user decides on the card. */
        val envName: String = "",
        /** Why Orbit needs the key itself, shown next to that choice. */
        val envReason: String = "",
        val authorizationUrl: String = "",
        val tokenUrl: String = "",
        val clientId: String = "",
        val scope: String = "",
        /** An update card: the saved entry it changes. Empty for a card that adds one. */
        val updateId: String = "",
        /** API key: the tool package that gets it as [envName]; it stays out of the terminal. */
        val packageName: String = "",
    )

    /** A shell variable name: letters, digits and underscores, not starting with a digit. */
    val ENV_NAME = Regex("[A-Z_][A-Z0-9_]{1,63}")
    /** A tool package name, as the package manager writes it. */
    val PACKAGE_NAME = Regex("[A-Za-z0-9_.-]{1,80}")
    /**
     * Shortest value that may go into the terminal: tool output is masked by matching the value, and
     * a shorter one (a PIN) would match ordinary text everywhere, so it could not be masked.
     */
    const val MIN_ENV_SECRET = 6

    private val pending = MutableStateFlow<Request?>(null)
    /** The entry sheet the Orbit page shows, opened from a card in the chat. */
    val request: StateFlow<Request?> = pending
    private val changes = MutableStateFlow(0)
    /** Bumped on every save or delete, so cards and lists read the vault again. */
    val version: StateFlow<Int> = changes
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val refreshLocks = ConcurrentHashMap<String, Mutex>()
    private class EntriesCache(val digest: ByteArray, val entries: List<Entry>)
    private val entriesCache = ConcurrentHashMap<String, EntriesCache>()
    private fun sha256(bytes: ByteArray): ByteArray = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun store(context: Context, orbitId: String) =
        OrbitSecretFile.forOrbit(context, orbitId, "vault", MAX_STORE_BYTES)
    private fun lock(orbitId: String) = locks.computeIfAbsent(orbitId) { Mutex() }
    private suspend fun requireActiveOrbit(context: Context, orbitId: String) {
        com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).requireModelOwner(orbitId)
    }

    /** https only; the host decides which pages and requests a value may reach. */
    fun httpsHost(url: String): String? = runCatching { Uri.parse(url.trim()) }.getOrNull()
        ?.takeIf { it.scheme.equals("https", true) }?.host?.lowercase()?.removePrefix("www.")?.takeIf { it.contains('.') }

    fun matchesHost(host: String, site: String): Boolean {
        val h = host.lowercase().removePrefix("www.")
        val s = site.lowercase().removePrefix("www.")
        return s.isNotEmpty() && (h == s || h.endsWith(".$s"))
    }

    /** OAuth grants exactly the listed API hosts; existing password/key site matching stays compatible. */
    fun permitsApiHost(kind: String, host: String, allowed: List<String>): Boolean =
        allowed.any { if (kind == OAUTH) host.equals(it, ignoreCase = true) else matchesHost(host, it) }

    fun masked(username: String): String = when {
        username.isBlank() -> ""
        username.contains('@') -> username.substringBefore('@').take(2) + "***@" + username.substringAfter('@')
        username.length <= 3 -> username.take(1) + "***"
        else -> username.take(2) + "***" + username.takeLast(1)
    }

    suspend fun entries(context: Context, orbitId: String): List<Entry> = withContext(Dispatchers.IO) {
        lock(orbitId).withLock { read(context, orbitId) }
    }

    private fun read(context: Context, orbitId: String): List<Entry> {
        val secretFile = store(context, orbitId)
        val rawBytes = secretFile.readRawBytes() ?: run {
            entriesCache.remove(orbitId)
            return emptyList()
        }
        val digest = sha256(rawBytes)
        entriesCache[orbitId]?.takeIf { java.security.MessageDigest.isEqual(it.digest, digest) }?.let { return it.entries }
        val parsed = fromJson(secretFile.decryptBytes(rawBytes))
        entriesCache[orbitId] = EntriesCache(digest, parsed)
        return parsed
    }

    internal fun fromJson(text: String): List<Entry> =
        JSONObject(text).optJSONArray("entries")?.let(::fromArray) ?: emptyList()

    private fun fromArray(array: JSONArray): List<Entry> {
        return (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            Entry(o.getString("id"), o.getString("kind"), o.getString("site"), o.optString("username"),
                o.getString("secret"),
                o.optJSONArray("apiHosts")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
                o.optString("placement"), o.optLong("savedAt"), o.optLong("card"), o.optString("envName"), o.optString("slot"),
                o.optJSONObject("oauth")?.let { auth ->
                    OAuth(auth.getString("tokenUrl"), auth.getString("clientId"), auth.optString("scope"),
                        auth.optString("refreshToken"), auth.optLong("expiresAt"), auth.optString("authorizationUrl"))
                }, o.optString("packageName"), o.optBoolean("hookAlways"), o.optBoolean("pinned"),
                // Two-step keys saved before their source was kept: one without a card was added by hand.
                if (o.getString("kind") == TOTP && !o.has("source") && o.optLong("card") == 0L) SOURCE_USER else o.optString("source"),
                o.optBoolean("orbitAllowed"), o.optString("appPackage"),
                o.optJSONArray("appSigners")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
                o.optJSONObject("passkey")?.let { p ->
                    Passkey(p.getString("credentialId"), p.optString("userHandle"), p.optString("displayName"), p.optInt("alg", -7),
                        p.optString("extensions"))
                }, o.optString("note"))
        }
    }

    /**
     * The vault's file as text. Written entry by entry: [VaultTooBig] as soon as it passes [maxBytes]
     * (as UTF-8), since an import can come to many times what the file holds.
     */
    internal fun toJson(entries: List<Entry>, maxBytes: Int = Int.MAX_VALUE): String {
        val out = StringBuilder("{\"entries\":[")
        var size = out.length + 2L
        entries.forEachIndexed { i, entry ->
            val one = entryJson(entry).toString()
            size += utf8Size(one) + (if (i > 0) 1 else 0)
            if (size > maxBytes) throw VaultTooBig()
            if (i > 0) out.append(',')
            out.append(one)
        }
        return out.append("]}").toString()
    }

    private fun utf8Size(text: String): Long {
        var size = 0L
        // Each half of a pair counts two of the four bytes the pair takes.
        for (c in text) size += if (c.code < 0x80) 1 else if (c.code < 0x800 || c.isSurrogate()) 2 else 3
        return size
    }

    private fun entryJson(it: Entry): JSONObject =
        JSONObject().put("id", it.id).put("kind", it.kind).put("site", it.site).put("username", it.username)
            .put("secret", it.secret).put("apiHosts", JSONArray(it.apiHosts)).put("placement", it.placement)
            .put("savedAt", it.savedAt).put("card", it.card).put("envName", it.envName).put("slot", it.slot)
            .apply { if (it.packageName.isNotEmpty()) put("packageName", it.packageName) }
            .apply { if (it.hookAlways) put("hookAlways", true) }
            .apply { if (it.pinned) put("pinned", true) }
            .apply { if (it.source.isNotEmpty() || it.kind == TOTP) put("source", it.source) }
            .apply { if (it.orbitAllowed) put("orbitAllowed", true) }
            .apply { if (it.appPackage.isNotEmpty()) put("appPackage", it.appPackage).put("appSigners", JSONArray(it.appSigners)) }
            .apply { it.passkey?.let { p ->
                put("passkey", JSONObject().put("credentialId", p.credentialId).put("userHandle", p.userHandle)
                    .put("displayName", p.displayName).put("alg", p.alg)
                    .apply { if (p.extensions.isNotEmpty()) put("extensions", p.extensions) })
            } }
            .apply { if (it.note.isNotEmpty()) put("note", it.note) }
            .apply { it.oauth?.let { auth ->
                put("oauth", JSONObject().put("tokenUrl", auth.tokenUrl).put("clientId", auth.clientId)
                    .put("authorizationUrl", auth.authorizationUrl)
                    .put("scope", auth.scope).put("refreshToken", auth.refreshToken).put("expiresAt", auth.expiresAt))
            } }

    private fun write(context: Context, orbitId: String, entries: List<Entry>) {
        val text = toJson(entries, MAX_STORE_BYTES)
        entriesCache.remove(orbitId)
        envCache.remove(orbitId)
        packageEnvCache.remove(orbitId)
        store(context, orbitId).write(text)
    }

    /**
     * Saves what the user typed. A second login for the same site and user name replaces the first,
     * except a new password: a change-password form still asks for the old one, so it stays until
     * Orbit deletes it. [allowEnv] is the user's choice on a key card that asked for a variable.
     */
    suspend fun save(context: Context, orbitId: String, request: Request, username: String, secret: String,
        allowEnv: Boolean = false): String =
        withContext(Dispatchers.IO) {
            require(secret.isNotEmpty() && secret.length <= 4000) { "Empty value" }
            // A package key is masked wherever it could turn up, which a very short one cannot be.
            require(request.packageName.isEmpty() || secret.length >= MIN_ENV_SECRET) { "Too short for a package key" }
            lock(orbitId).withLock {
                requireActiveOrbit(context, orbitId)
                val current = read(context, orbitId)
                val name = username.trim().take(200)
                // A login the user saved themselves stays theirs; the card's save goes beside it.
                val same = if (request.newPassword) null else current.firstOrNull {
                    it.kind == request.kind && it.site == request.site && it.source == SOURCE_ORBIT &&
                        (if (request.kind == API_KEY) it.slot == request.envName && it.packageName == request.packageName
                            else it.username == name)
                }
                // A key card that asked for a variable decides it; any other card keeps what was allowed.
                // A package's key goes to that package only, never into the terminal.
                val envName = when {
                    request.packageName.isNotEmpty() -> ""
                    request.kind == API_KEY && request.envName.isNotEmpty() ->
                        if (allowEnv && request.envName.matches(ENV_NAME) && secret.length >= MIN_ENV_SECRET) request.envName else ""
                    else -> same?.envName.orEmpty().takeIf { secret.length >= MIN_ENV_SECRET }.orEmpty()
                }
                val entry = Entry(same?.id ?: newId(current.mapTo(HashSet()) { it.id }), request.kind, request.site,
                    name, secret, if (request.packageName.isNotEmpty()) emptyList() else request.apiHosts,
                    request.placement, System.currentTimeMillis(),
                    card = if (request.newPassword) request.requestedAt else 0,
                    envName = envName,
                    slot = if (request.kind == API_KEY) request.envName else "",
                    packageName = if (request.kind == API_KEY) request.packageName else "",
                    hookAlways = same?.hookAlways == true, note = same?.note.orEmpty())
                val next = current.filterNot { it.id == entry.id } + entry
                require(next.size <= MAX_ENTRIES) { "The vault is full" }
                write(context, orbitId, next)
                changes.value++
                entry.id
            }
        }

    /**
     * Changes a saved login or key from an update card: a new [secret] (null keeps it), a new user
     * name for a login, and whether it may be loaded into the terminal as [envName] (empty: not).
     * Returns the saved entry, or null when it was deleted meanwhile.
     */
    suspend fun update(context: Context, orbitId: String, id: String, username: String?, secret: String?,
        envName: String): Entry? = withContext(Dispatchers.IO) {
        require(secret == null || secret.isNotEmpty() && secret.length <= 4000) { "Empty value" }
        require(envName.isEmpty() || envName.matches(ENV_NAME)) { "Bad variable name" }
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            val old = current.firstOrNull { it.id == id } ?: return@withLock null
            require(old.kind == LOGIN || old.kind == API_KEY) { "Only logins and API keys can be updated" }
            require(envName.isEmpty() || old.packageName.isEmpty()) { "A package's key stays out of the terminal" }
            require(envName.isEmpty() || (secret ?: old.secret).length >= MIN_ENV_SECRET) { "Too short for the terminal" }
            require(old.packageName.isEmpty() || (secret ?: old.secret).length >= MIN_ENV_SECRET) { "Too short for a package key" }
            val updated = old.copy(
                username = if (old.kind == LOGIN && username != null) username.trim().take(200) else old.username,
                secret = secret ?: old.secret,
                envName = envName,
                savedAt = System.currentTimeMillis(),
            )
            write(context, orbitId, current.map { if (it.id == id) updated else it })
            changes.value++
            updated
        }
    }

    /** A variable name for an entry that never asked for one, such as GITHUB_COM_PASSWORD. */
    fun defaultEnvName(entry: Entry): String {
        val base = entry.site.uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_').take(40)
            .let { if (it.isEmpty() || it[0].isDigit()) "X_$it" else it }
        return base + if (entry.kind == LOGIN) "_PASSWORD" else "_API_KEY"
    }

    /** Deletes entry [id] when [allow] agrees with it as it is now, checked under the same lock. */
    suspend fun delete(context: Context, orbitId: String, id: String, allow: (Entry) -> Boolean = { true }): Boolean =
        withContext(Dispatchers.IO) {
        lock(orbitId).withLock {
            val current = read(context, orbitId)
            if (current.none { it.id == id && allow(it) }) return@withLock false
            write(context, orbitId, current.filterNot { it.id == id })
            changes.value++
            true
        }
    }

    /** A short id no saved entry uses yet. */
    private fun newId(taken: Set<String>): String {
        while (true) {
            val id = UUID.randomUUID().toString().take(8)
            if (id !in taken) return id
        }
    }

    /** A login the user typed in or imported; [address] is a web address or a bare host. */
    data class UserLogin(val address: String, val username: String, val password: String, val note: String = "")

    /** The host a login is kept under, from a web address or a bare host; null when it is not a website. */
    fun loginSite(address: String): String? {
        val text = address.trim()
        if (text.isEmpty() || text.length > 2000) return null
        val uri = runCatching { java.net.URI(if (text.contains("://")) text else "https://$text") }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("https", "http")) return null
        val host = uri.host?.lowercase()?.trimEnd('.')?.removePrefix("www.") ?: return null
        return host.takeIf { it.contains('.') && it.length <= 200 && it.matches(LOGIN_HOST) }
    }
    private val LOGIN_HOST = Regex("[a-z0-9.-]+")

    /** [login] as it is saved, its address the site it is kept under. */
    private fun checkUserLogin(login: UserLogin): UserLogin {
        val site = loginSite(login.address) ?: throw IllegalArgumentException("Not a website")
        val name = login.username.trim()
        require(name.length <= 200) { "User name too long" }
        require(login.password.isNotEmpty() && login.password.length <= 4000) { "Empty value" }
        val note = login.note.trim()
        require(note.length <= MAX_NOTE) { "Note too long" }
        return UserLogin(site, name, login.password, note)
    }

    /**
     * Saves a login the user added by hand. The same site, user name and password already saved
     * is kept, the note written now added to its own; [NoteTooLong] when both do not fit. Orbit may
     * not use it until the user allows it.
     */
    suspend fun saveUserLogin(context: Context, orbitId: String, login: UserLogin): String = withContext(Dispatchers.IO) {
        val (site, name, secret, note) = checkUserLogin(login)
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            current.firstOrNull { it.kind == LOGIN && it.appPackage.isEmpty() && it.site == site && it.username == name && it.secret == secret }
                ?.let { old ->
                    val both = joinNotes(old.note, note) ?: throw NoteTooLong()
                    if (both != old.note) {
                        write(context, orbitId, current.map { if (it.id == old.id) it.copy(note = both) else it })
                        changes.value++
                    }
                    return@withLock old.id
                }
            if (current.size >= MAX_ENTRIES) throw VaultFull(0)
            val entry = Entry(newId(current.mapTo(HashSet()) { it.id }), LOGIN, site, name, secret, emptyList(), "",
                System.currentTimeMillis(), source = SOURCE_USER, note = note)
            write(context, orbitId, current + entry)
            changes.value++
            entry.id
        }
    }

    /**
     * The user changed a saved login on its page: its site, user name, password and note. Who saved it and
     * whether Orbit may use it stay as they were. Null when it was deleted meanwhile.
     */
    suspend fun editLogin(context: Context, orbitId: String, id: String, login: UserLogin): Entry? = withContext(Dispatchers.IO) {
        val (_, name, secret, note) = checkUserLogin(login.copy(address = "https://example.com"))
        val site = loginSite(login.address)
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            val old = current.firstOrNull { it.id == id } ?: return@withLock null
            require(old.kind == LOGIN) { "Only logins are edited here" }
            // Another app's login stays bound to that app; a website's must stay a website.
            require(old.appPackage.isNotEmpty() || site != null) { "Not a website" }
            val updated = old.copy(site = if (old.appPackage.isNotEmpty()) old.site else site!!, username = name, secret = secret, note = note,
                // A password too short to be masked cannot stay in the terminal.
                envName = old.envName.takeIf { secret.length >= MIN_ENV_SECRET }.orEmpty(),
                hookAlways = old.hookAlways && secret.length >= MIN_ENV_SECRET,
                savedAt = System.currentTimeMillis())
            write(context, orbitId, current.map { if (it.id == id) updated else it })
            changes.value++
            updated
        }
    }

    /** Lets Orbit use a login, two-step key or passkey the user saved, or stops it; false when it is gone or not one. */
    suspend fun setOrbitAllowed(context: Context, orbitId: String, id: String, on: Boolean): Boolean = withContext(Dispatchers.IO) {
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            if (current.none { it.id == id && needsConsent(it) }) return@withLock false
            write(context, orbitId, current.map { if (it.id == id) it.copy(orbitAllowed = on) else it })
            changes.value++
            // Stopped, a yes for one use still open ends too.
            if (!on) OrbitPasskeyGrants.forget(orbitId, id)
            true
        }
    }

    /**
     * Lets Orbit use the user's own login, two-step key or passkey [id] from an approval card, only if it is still exactly the
     * one the card showed: saved at [savedAt] (editing it or a new password from the phone changes
     * that). Checked and written under one lock. False when it changed or is gone.
     */
    suspend fun allowIfUnchanged(context: Context, orbitId: String, id: String, savedAt: Long): Boolean = withContext(Dispatchers.IO) {
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            val entry = current.firstOrNull { it.id == id }
            if (entry == null || !needsConsent(entry) || entry.savedAt != savedAt) return@withLock false
            if (!entry.orbitAllowed) {
                write(context, orbitId, current.map { if (it.id == id) it.copy(orbitAllowed = true) else it })
                changes.value++
            }
            true
        }
    }

    /**
     * Saves the logins of an export from another password manager, all or none. One already saved
     * (same site, user name and password) only gets its note; one that is not a website or has no password
     * is counted [ImportResult.invalid]. Orbit may not use any of them until the user allows it.
     */
    suspend fun importLogins(context: Context, orbitId: String, logins: List<UserLogin>): ImportResult =
        withContext(Dispatchers.IO) {
            val checked = logins.mapNotNull { runCatching { checkUserLogin(it) }.getOrNull() }
            val now = System.currentTimeMillis()
            merge(context, orbitId, logins.size - checked.size, checked.map { (site, name, secret, note) ->
                Entry(NEW_ID, LOGIN, site, name, secret, emptyList(), "", now, source = SOURCE_USER, note = note)
            })
        }

    /** An id for an entry about to be merged in: it gets its own there. */
    private const val NEW_ID = "new"

    /**
     * Brings [incoming] into the vault by the rules of [Merge], all or none. [backup]: it is a whole
     * vault being restored.
     */
    private suspend fun merge(context: Context, orbitId: String, invalid: Int, incoming: List<Entry>, backup: Boolean = false): ImportResult =
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val merge = Merge(read(context, orbitId), incoming.takeIf { backup })
            incoming.forEach(merge::add)
            if (merge.changed.isNotEmpty()) {
                write(context, orbitId, merge.all)
                changes.value++
            }
            ImportResult(merge.changed.size, merge.same, merge.taken, invalid, merge.changed.toList(), merge.renamed, merge.lostNotes)
        }

    /**
     * One import coming into a vault, entry by entry. What is already saved is not added again, only
     * given the note or passkey data it lacked; a different note is added to the one there. A two-step
     * key whose name and account another key has
     * is added under a numbered name, since either may be the one the site takes; anything else whose
     * place holds a different value is counted [taken] and left as saved. Only what is really added
     * needs room: [VaultFull] is thrown at the first entry that has none.
     *
     * [backup] is a whole vault being restored: one two-step key it holds under several names comes
     * back under each, and no number is given that would take a name it has.
     */
    internal class Merge(current: List<Entry>, backup: List<Entry>? = null) {
        val all = current.toMutableList()
        /** Entries added, or completed with something they lacked. */
        val changed = LinkedHashSet<String>()
        var same = 0
            private set
        var taken = 0
            private set
        var renamed = 0
            private set
        /** Notes that did not fit beside the one already there, and were left out. */
        var lostNotes = 0
            private set
        private val before = current.size
        private val ids = current.mapTo(HashSet()) { it.id }
        // Looked up by key, so bringing a full vault into a full vault stays quick.
        private val logins = HashMap<List<Any?>, Int>()
        /**
         * Logins saved before that are bound to an app's signers, without them: the same import again
         * finds the ones it brought unsigned and the user has bound since.
         */
        private val bound = HashMap<List<Any?>, Int>()
        private val places = HashMap<List<Any?>, Int>()
        private val codes = HashMap<List<Any?>, Int>()
        private val numbers = HashMap<List<Any?>, Int>()
        private val byName = backup != null
        private val reserved = backup.orEmpty().filter { it.kind == TOTP }.mapTo(HashSet()) { placeKey(it) }
        /**
         * Two-step keys that had a number before the restore, by [aliasKey]: a backup restored again
         * finds the ones it numbered. Each is found once, since long names can share a key here.
         */
        private val aliases = HashMap<List<Any?>, ArrayDeque<Int>>()

        init {
            all.forEachIndexed { at, e ->
                index(at, e)
                if (e.kind == LOGIN && e.appSigners.isNotEmpty()) bound.putIfAbsent(loginKey(e.copy(appSigners = emptyList())), at)
                if (backup != null && e.kind == TOTP && placeKey(e) !in reserved) {
                    NUMBERED.matchEntire(e.site)?.destructured?.let { (name, number) ->
                        aliases.getOrPut(aliasKey(e, name, number.length)) { ArrayDeque() } += at
                    }
                }
            }
        }

        private fun index(at: Int, e: Entry) {
            if (e.kind == LOGIN) logins.putIfAbsent(loginKey(e), at)
            if (e.kind == TOTP) codes.putIfAbsent(codeKey(e), at)
            placeKey(e)?.let { places.putIfAbsent(it, at) }
        }

        private fun loginKey(e: Entry) = listOf(e.site, e.username, e.secret, e.appPackage, e.appSigners.sorted())
        /** The same key making codes another way (its length, period or algorithm) is another key. */
        private fun codeKey(e: Entry) = listOf(e.secret, e.placement)
        private fun aliasKey(e: Entry, name: String, digits: Int): List<Any?> = codeKey(e) + placeKey(e.copy(site = name)) + digits

        fun add(e: Entry) {
            val place = placeKey(e)
            val held = place?.let(places::get)
            val at = when {
                e.kind == LOGIN -> loginKey(e).let { logins[it] ?: bound[it] }
                e.kind != TOTP -> held
                held != null && codeKey(all[held]) == codeKey(e) -> held
                !byName -> codes[codeKey(e)]
                // Restored before under a number, since its name was in use then too.
                held != null -> (1..4).firstNotNullOfOrNull { aliases[aliasKey(e, cut(e.site, it), it)]?.removeFirstOrNull() }
                else -> null
            }
            if (at != null) return again(at, e)
            if (all.size >= MAX_ENTRIES) throw VaultFull(MAX_ENTRIES - before)
            val id = e.id.takeIf { it != NEW_ID && it !in ids } ?: newId(ids)
            ids += id
            val saved = e.copy(id = id, site = if (held == null) e.site else numbered(e).also { renamed++ })
            index(all.size, saved)
            all += saved
            changed += id
        }

        private fun again(at: Int, e: Entry) {
            val old = all[at]
            val note = notes(old.note, e.note)
            val merged = again(old, e, note ?: old.note)
            when {
                merged == null -> taken++
                merged == old -> same++
                else -> {
                    all[at] = merged
                    if (!changed.add(old.id)) same++
                }
            }
            if (merged != null && note == null) lostNotes++
        }

        // One item for many sites brings the same note to each of them, and one login listed many times
        // brings many notes to one: each is worked out once.
        private var lastNotes: Triple<String, String, String?>? = null
        private var lastSaved: Pair<String, Set<String>>? = null
        private fun notes(saved: String, more: String): String? {
            if (saved.isEmpty() || more.isEmpty()) return joinNotes(saved, more)
            lastNotes?.takeIf { it.first == saved && it.second == more }?.let { return it.third }
            val held = lastSaved?.takeIf { it.first == saved } ?: (saved to paragraphs(saved)).also { lastSaved = it }
            return joinNotes(saved, more, held.second).also { lastNotes = Triple(saved, more, it) }
        }

        /** [name] cut to have room for a number of [digits] digits. */
        private fun cut(name: String, digits: Int) = name.take(OrbitTotp.MAX_NAME - digits - 3).trimEnd()

        /** The name of [e] with the first number that makes its place free: "GitHub (2)". */
        private fun numbered(e: Entry): String {
            var n = 2
            // The vault holds far fewer than five digits' worth of names.
            for (digits in 1..4) {
                val name = cut(e.site, digits)
                // Counted by the name as cut: long names may differ only in what is cut off.
                val counted = placeKey(e.copy(site = name)).orEmpty() + digits
                n = maxOf(n, numbers[counted] ?: 0)
                while ("$n".length == digits) {
                    val free = "$name ($n)"
                    n++
                    if (placeKey(e.copy(site = free)).let { it in places || it in reserved }) continue
                    numbers[counted] = n
                    return free
                }
                numbers[counted] = n
            }
            error("No free name")
        }
    }
    private val NUMBERED = Regex("(.*) \\(([1-9][0-9]{0,3})\\)", RegexOption.DOT_MATCHES_ALL)

    /** Where a login from the phone's sign-in screens belongs: a website's host, or an app and its signers. */
    data class LoginPlace(val site: String, val appPackage: String = "", val appSigners: List<String> = emptyList(),
        /** The same certificates as [appSigners], hashed with SHA-512: some imported logins only have those. */
        val appSigners512: List<String> = emptyList()) {
        val isApp get() = appPackage.isNotEmpty()
    }

    /**
     * Saved logins (any source) the phone may offer at [place]: a site and its subdomains, or the same
     * app signed by exactly the same certificates (a different signer is a different app).
     */
    fun loginsAt(entries: List<Entry>, place: LoginPlace): List<Entry> = entries.filter {
        it.kind == LOGIN && if (place.isApp) sameApp(it, place) else it.appPackage.isEmpty() && matchesHost(place.site, it.site)
    }

    /** An imported app login that does not say how the real app is signed; see [Entry.appSigners]. */
    fun appUnconfirmed(e: Entry): Boolean = e.kind == LOGIN && e.appPackage.isNotEmpty() && e.appSigners.isEmpty()

    /**
     * What the phone lists at [place], newest first: [loginsAt], then this app's [appUnconfirmed]
     * logins, which are filled only after the user says the app is the real one ([trustApp]). One of
     * those that is also saved with the app's signers is not listed twice.
     */
    fun offeredAt(entries: List<Entry>, place: LoginPlace): List<Entry> {
        val known = loginsAt(entries, place)
        val unconfirmed = if (!place.isApp || place.appSigners.isEmpty()) emptyList()
            else entries.filter { appUnconfirmed(it) && it.appPackage == place.appPackage }
        val names = if (unconfirmed.isEmpty()) emptySet() else known.mapTo(HashSet()) { it.username to it.secret }
        return known.sortedByDescending { it.savedAt } +
            unconfirmed.filterNot { (it.username to it.secret) in names }.sortedByDescending { it.savedAt }
    }

    /**
     * The user said the app at [place] is the real one when they picked [picked] there: that login and
     * the app's other [appUnconfirmed] ones are bound to the certificates it is signed with, and are
     * filled from then on like any other. False, with nothing saved, when [picked] changed or is gone.
     */
    suspend fun trustApp(context: Context, orbitId: String, place: LoginPlace, picked: Entry): Boolean = withContext(Dispatchers.IO) {
        require(validApp(place)) { "Bad place" }
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            val ids = offeredAt(current, place).filter(::appUnconfirmed).mapTo(HashSet()) { it.id }
            if (picked.id !in ids || picked !in current) return@withLock false
            write(context, orbitId, current.map { if (it.id in ids) it.copy(appSigners = place.appSigners) else it })
            changes.value++
            true
        }
    }

    private fun validApp(place: LoginPlace) = place.isApp && place.appPackage.matches(PACKAGE_NAME) &&
        place.appSigners.isNotEmpty() && place.appSigners.all { it.matches(SIGNER) }

    /**
     * The login names every certificate the app has (all of them in one of the two hashes) and no
     * other. One certificate may be named in both; a set only partly covered never matches.
     */
    private fun sameApp(e: Entry, place: LoginPlace): Boolean {
        if (e.appPackage != place.appPackage || e.appSigners.isEmpty()) return false
        fun covers(all: List<String>) = all.isNotEmpty() && e.appSigners.containsAll(all)
        return (covers(place.appSigners) || covers(place.appSigners512)) &&
            e.appSigners.all { it in place.appSigners || it in place.appSigners512 }
    }

    /**
     * Saves a login the user signed in with in another app or browser, offered by the phone's save
     * prompt. The same user at the same place gets its password changed; otherwise it is added as
     * the user's own, which Orbit may not use until allowed. One an import already brought for this
     * app, only without its signers, is bound to them instead of being saved a second time.
     */
    suspend fun saveFromPhone(context: Context, orbitId: String, place: LoginPlace, username: String, password: String): String =
        withContext(Dispatchers.IO) {
            val name = username.trim()
            require(name.length <= 200 && password.isNotEmpty() && password.length <= 4000) { "Bad login" }
            require(if (place.isApp) validApp(place) else loginSite(place.site) == place.site) { "Bad place" }
            lock(orbitId).withLock {
                requireActiveOrbit(context, orbitId)
                val current = read(context, orbitId)
                val here = current.filter {
                    it.kind == LOGIN && it.username == name &&
                        (if (place.isApp) sameApp(it, place) else it.appPackage.isEmpty() && it.site == place.site)
                }
                here.firstOrNull { it.secret == password }?.let { return@withLock it.id }
                val imported = if (!place.isApp) null else current.firstOrNull {
                    appUnconfirmed(it) && it.appPackage == place.appPackage && it.username == name && it.secret == password
                }
                val mine = here.firstOrNull { it.source == SOURCE_USER }
                val entry = imported?.copy(appSigners = place.appSigners)
                    ?: mine?.copy(secret = password, savedAt = System.currentTimeMillis(),
                    envName = mine.envName.takeIf { password.length >= MIN_ENV_SECRET }.orEmpty(),
                    hookAlways = mine.hookAlways && password.length >= MIN_ENV_SECRET)
                    ?: run {
                        if (current.size >= MAX_ENTRIES) throw VaultFull(0)
                        Entry(newId(current.mapTo(HashSet()) { it.id }), LOGIN, if (place.isApp) place.appPackage else place.site,
                            name, password, emptyList(), "", System.currentTimeMillis(), source = SOURCE_USER,
                            appPackage = place.appPackage, appSigners = place.appSigners)
                    }
                write(context, orbitId, current.filterNot { it.id == entry.id } + entry)
                changes.value++
                entry.id
            }
        }

    /**
     * Saves a passkey a site or app just made with the user's OK; see [PASSKEY]. An earlier passkey
     * for the same account stays: the site may still turn the new one down, and the user deletes the
     * old one when they no longer need it. Refused with [PasskeyExcluded] when it is one the site
     * asked not to duplicate ([excluded]), checked under the lock.
     */
    suspend fun savePasskey(context: Context, orbitId: String, rpId: String, username: String, passkey: Passkey,
        privateKey: String, excluded: Set<String> = emptySet()): String = withContext(Dispatchers.IO) {
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            if (current.any { it.kind == PASSKEY && it.site == rpId && it.passkey?.credentialId in excluded }) throw PasskeyExcluded()
            if (current.size >= MAX_ENTRIES) throw VaultFull(0)
            val entry = Entry(newId(current.mapTo(HashSet()) { it.id }), PASSKEY, rpId, username.take(200),
                privateKey, emptyList(), "", System.currentTimeMillis(), source = SOURCE_USER, passkey = passkey)
            check(restorable(entry)) { "Bad passkey" }
            write(context, orbitId, current + entry)
            changes.value++
            entry.id
        }
    }

    class PasskeyExcluded : IllegalStateException("A passkey for this account is already saved")

    suspend fun saveOAuth(context: Context, request: Request, tokens: OrbitOAuthProtocol.Tokens): String =
        withContext(Dispatchers.IO) {
            require(request.kind == OAUTH)
            OrbitOAuthProtocol.validate(request)
            lock(request.orbitId).withLock {
                requireActiveOrbit(context, request.orbitId)
                val current = read(context, request.orbitId)
                val same = current.firstOrNull {
                    it.kind == OAUTH && it.site == request.site && it.oauth?.clientId == request.clientId
                }
                val entry = Entry(same?.id ?: UUID.randomUUID().toString().take(8), OAUTH, request.site,
                    "", tokens.accessToken, request.apiHosts, "bearer", System.currentTimeMillis(),
                    card = request.requestedAt,
                    oauth = OAuth(request.tokenUrl, request.clientId, tokens.scope ?: request.scope,
                        tokens.refreshToken.orEmpty(), tokens.expiresAt, request.authorizationUrl))
                val next = current.filterNot { it.id == entry.id } + entry
                require(next.size <= MAX_ENTRIES) { "The vault is full" }
                write(context, request.orbitId, next)
                changes.value++
                entry.id
            }
        }

    /**
     * Saves a two-step key the user added, from the two-step page or from Orbit's card ([card] is
     * that card's [Request.requestedAt], 0 otherwise). A different key already saved under the same
     * name and account is replaced only with [replace]; otherwise [TotpExists] lets the user decide.
     * One added without a card is the user's own, so Orbit asks before using it.
     */
    suspend fun saveTotp(context: Context, orbitId: String, name: String, account: String, parsed: OrbitTotp.Parsed,
        card: Long = 0, replace: Boolean = false, sites: List<String> = emptyList()): String = withContext(Dispatchers.IO) {
        val (site, user, key) = checkTotp(name, account, parsed.secret, sites)
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            val same = current.firstOrNull { it.kind == TOTP && it.site.equals(site, true) && it.username == user }
            if (same != null && !replace && (same.secret != key || same.placement != parsed.params.encode())) throw TotpExists()
            // Added by hand again with the same key: nothing changes about who may use it.
            val kept = same?.takeIf { card == 0L && it.secret == key }
            // Saving again keeps the sites it was linked to and its place at the top.
            val entry = Entry(same?.id ?: UUID.randomUUID().toString().take(8), TOTP, site, user, key,
                sites.ifEmpty { same?.apiHosts.orEmpty() }, parsed.params.encode(), System.currentTimeMillis(), card = card,
                pinned = same?.pinned == true,
                source = kept?.source ?: if (card == 0L) SOURCE_USER else SOURCE_ORBIT, orbitAllowed = kept?.orbitAllowed == true,
                note = same?.note.orEmpty())
            val next = current.filterNot { it.id == entry.id } + entry
            require(next.size <= MAX_ENTRIES) { "The vault is full" }
            write(context, orbitId, next)
            changes.value++
            entry.id
        }
    }

    /** Name, account and key as saved; throws when the key would show through the name or account. */
    private fun checkTotp(name: String, account: String, secret: String, sites: List<String>): Triple<String, String, String> {
        val site = name.trim().take(OrbitTotp.MAX_NAME)
        require(site.isNotEmpty()) { "Missing name" }
        val key = checkNotNull(OrbitTotp.normalizeKey(secret)) { "Bad key" }
        val user = account.trim().take(OrbitTotp.MAX_NAME)
        require(sites.size <= OrbitTotp.MAX_SITES && sites.all { OrbitTotp.siteHosts(it) == listOf(it) }) { "Bad site" }
        // The name and account are shown to Orbit and in lists; the key must never be in them.
        if (listOf(site, user).any { OrbitTotp.containsKey(it, key) || it.contains("otpauth", true) }) throw TotpNameHasKey()
        return Triple(site, user, key)
    }

    /**
     * The user's edit of a two-step key on the phone: its name, account, key, code settings, linked
     * sites and note. It keeps its id, so cards and Orbit still find it. Another key already saved
     * under the new name and account stops it with [TotpExists]. Null when it was deleted meanwhile.
     */
    suspend fun updateTotp(context: Context, orbitId: String, id: String, name: String, account: String,
        secret: String, params: OrbitTotp.Params, sites: List<String>, note: String): Entry? = withContext(Dispatchers.IO) {
        val (site, user, key) = checkTotp(name, account, secret, sites)
        val written = note.trim()
        require(written.length <= MAX_NOTE) { "Note too long" }
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            val old = current.firstOrNull { it.id == id && it.kind == TOTP } ?: return@withLock null
            if (current.any { it.id != id && it.kind == TOTP && it.site.equals(site, true) && it.username == user }) throw TotpExists()
            val updated = old.copy(site = site, username = user, secret = key, placement = params.encode(), apiHosts = sites,
                note = written, savedAt = System.currentTimeMillis())
            write(context, orbitId, current.map { if (it.id == id) updated else it })
            changes.value++
            updated
        }
    }

    /** Keeps a two-step key at the top of its page, or not; false when it is gone. */
    suspend fun setPinned(context: Context, orbitId: String, id: String, on: Boolean): Boolean = withContext(Dispatchers.IO) {
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            if (current.none { it.id == id }) return@withLock false
            write(context, orbitId, current.map { if (it.id == id) it.copy(pinned = on) else it })
            changes.value++
            true
        }
    }

    /** One account of an import, already named; see [saveTotps]. */
    data class TotpImport(val name: String, val account: String, val parsed: OrbitTotp.Parsed)

    /**
     * How an import went: [added] new entries and ones completed with a note or passkey data, [same]
     * already here, [renamed] two-step keys numbered for their name was in use, [taken] places already held by a
     * different saved value, [invalid] accounts that cannot be saved (a name that carries the key),
     * [lostNotes] notes too long to add to the one already there.
     */
    data class ImportResult(val added: Int, val same: Int, val taken: Int, val invalid: Int = 0, val ids: List<String> = emptyList(),
        val renamed: Int = 0, val lostNotes: Int = 0)

    /** The import does not fit; nothing was saved. [room] is how many more entries fit. */
    class VaultFull(val room: Int) : IllegalStateException("The vault is full")

    /** The entries fit in number, but their notes and data are more than the vault's file holds; nothing was saved. */
    class VaultTooBig : IllegalStateException("Too much for the vault")

    /** The login is saved already with a note of its own, and both notes together are too long. */
    class NoteTooLong : IllegalStateException("The notes together are too long")

    /**
     * Saves many two-step keys at once (an export from another authenticator), all or none. A key
     * already saved is skipped; one whose name and account another key already uses gets a numbered name.
     * [card] is Orbit's add card the import came from, 0 otherwise: then the keys are the user's own.
     */
    suspend fun saveTotps(context: Context, orbitId: String, items: List<TotpImport>, card: Long = 0): ImportResult =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val checked = items.mapNotNull { item ->
                runCatching { checkTotp(item.name, item.account, item.parsed.secret, emptyList()) }.getOrNull()
                    ?.let { (site, user, key) ->
                        Entry(NEW_ID, TOTP, site, user, key, emptyList(), item.parsed.params.encode(), now, card = card,
                            source = if (card == 0L) SOURCE_USER else SOURCE_ORBIT)
                    }
            }
            merge(context, orbitId, items.size - checked.size, checked)
        }

    /**
     * This Orbit's whole vault, sealed with the user's own [password]; see [OrbitVaultBackup].
     * A vault too big for a backup to be read back fails here instead of on the new phone.
     */
    suspend fun exportBackup(context: Context, orbitId: String, password: CharArray): ByteArray = withContext(Dispatchers.IO) {
        val entries = lock(orbitId).withLock { read(context, orbitId) }
        OrbitVaultBackup.seal(toJson(entries), password).also { check(it.size <= OrbitVaultBackup.MAX_BYTES) { "Too large" } }
    }

    private val PLACEMENT = Regex("(header|query):[A-Za-z0-9_-]{1,60}")
    /** A certificate's SHA-256 fingerprint, as Android and asset links write it, or its SHA-512 one in the same form. */
    val SIGNER = Regex("([0-9A-F]{2}:){31}(([0-9A-F]{2}:){32})?[0-9A-F]{2}")
    private val B64URL = Regex("[A-Za-z0-9_-]{1,4000}")

    /**
     * An entry as this app saves it, by the same rules saving uses; a backup holding anything else
     * is refused whole.
     */
    private fun restorable(e: Entry): Boolean =
        e.id.isNotBlank() && e.id.length <= 64 && e.site.isNotBlank() && e.site.length <= 200 && e.username.length <= 200 &&
            e.secret.isNotEmpty() && e.secret.length <= (if (e.kind == OAUTH) 16_000 else 4_000) &&
            e.note.length <= MAX_NOTE &&
            (e.oauth?.refreshToken?.length ?: 0) <= 16_000 &&
            // Only a login or a terminal key goes into the terminal, and only when long enough to be masked there.
            (e.envName.isEmpty() || e.envName.matches(ENV_NAME) && (e.kind == LOGIN || e.kind == API_KEY) &&
                e.packageName.isEmpty() && e.secret.length >= MIN_ENV_SECRET) &&
            (e.packageName.isEmpty() || e.kind == API_KEY && e.packageName.matches(PACKAGE_NAME)) &&
            // Only a login, a two-step key or a passkey (which always is) can be the user's own and be let in for Orbit.
            (e.source == SOURCE_ORBIT && e.kind != PASSKEY || needsConsent(e)) &&
            (!e.orbitAllowed || needsConsent(e)) &&
            // Another app's login: the user's own, bound to that app's package and signers (none known for some imported ones).
            (e.appPackage.isEmpty() && e.appSigners.isEmpty() ||
                e.kind == LOGIN && e.source == SOURCE_USER && e.appPackage.matches(PACKAGE_NAME) && e.site == e.appPackage &&
                e.appSigners.all { it.matches(SIGNER) }) &&
            (e.passkey == null) == (e.kind != PASSKEY) &&
            when (e.kind) {
                LOGIN -> e.oauth == null
                PASSKEY -> e.oauth == null && e.passkey!!.let { p ->
                    p.credentialId.matches(B64URL) && p.userHandle.matches(B64URL) && p.displayName.length <= 200 &&
                        com.ai.assistance.operit.features.orbit.credentials.OrbitWebAuthn.signsWith(p.alg) &&
                        (p.extensions.isEmpty() || p.extensions.length <= MAX_PASSKEY_EXTENSIONS &&
                            runCatching { JSONObject(p.extensions) }.isSuccess)
                } && e.secret.matches(B64URL) && loginSite(e.site) == e.site.removePrefix("www.")
                API_KEY -> e.oauth == null && (e.placement == "bearer" || e.placement.matches(PLACEMENT)) &&
                    !e.placement.equals("header:host", true) &&
                    // A package's key: its variable, no hosts, and long enough to be masked in its output.
                    (e.packageName.isEmpty() || e.slot.matches(ENV_NAME) && e.apiHosts.isEmpty() && e.secret.length >= MIN_ENV_SECRET)
                OAUTH -> e.oauth != null
                TOTP -> e.oauth == null && OrbitTotp.decodeParams(e.placement).encode() == e.placement &&
                    runCatching { checkTotp(e.site, e.username, e.secret, e.apiHosts) }.getOrNull()
                        ?.let { (site, user, key) -> site == e.site && user == e.username && key == e.secret } == true
                else -> false
            }

    /**
     * The place [e] takes, as saving it does; two entries with the same key would replace each other:
     * an API key by its service, variable and package, an OAuth login by its service and client, a
     * two-step key by name (any case) and account. Null for a login: logins keep earlier passwords
     * beside new ones, so they never clash.
     */
    private fun placeKey(e: Entry): List<Any?>? = when (e.kind) {
        API_KEY -> listOf(e.kind, e.site, e.slot, e.packageName)
        OAUTH -> listOf(e.kind, e.site, e.oauth?.clientId)
        PASSKEY -> listOf(e.kind, e.site, e.passkey?.credentialId)
        // Each character folded the way equals(ignoreCase = true) compares it, as saving a two-step key does.
        TOTP -> listOf(e.kind, e.site.map { Character.toLowerCase(Character.toUpperCase(it)) }.joinToString(""), e.username)
        else -> null
    }

    /**
     * What saving [new] over [old], in the same place, comes to: [old] itself when it brings nothing
     * new, [old] with the [note] or passkey data it lacked, or null when the two are different keys.
     */
    internal fun again(old: Entry, new: Entry, note: String = joinNotes(old.note, new.note) ?: old.note): Entry? {
        if (old.secret != new.secret) return null
        val had = old.passkey?.extensions.orEmpty()
        val has = new.passkey?.extensions.orEmpty()
        if (had.isNotEmpty() && has.isNotEmpty() && had != has) return null
        return old.copy(note = note, passkey = if (had.isEmpty() && has.isNotEmpty()) old.passkey?.copy(extensions = has) else old.passkey)
    }

    private fun paragraphs(note: String): Set<String> = note.split("\n\n").toHashSet()

    /** The note [saved] (its paragraphs [held]) with [more] after it, once each; null when both do not fit. */
    internal fun joinNotes(saved: String, more: String, held: Set<String>? = null): String? {
        if (more.isEmpty() || more == saved) return saved
        if (saved.isEmpty()) return more
        // Every paragraph of it is there already: the same import again.
        if ((held ?: paragraphs(saved)).containsAll(more.split("\n\n"))) return saved
        return if (saved.length + 2 + more.length > MAX_NOTE) null else saved + "\n\n" + more
    }

    /**
     * Restores a backup from [exportBackup] into this Orbit's vault, all or none, by the rules of
     * [Merge]; ids are made new where they clash. Throws [OrbitVaultBackup.WrongPassword], or
     * [OrbitVaultBackup.NotBackup] when the opened file is not a whole, valid vault.
     */
    suspend fun importBackup(context: Context, orbitId: String, bytes: ByteArray, password: CharArray): ImportResult =
        withContext(Dispatchers.IO) {
            val text = OrbitVaultBackup.open(bytes, password)
            val incoming = runCatching {
                fromArray(checkNotNull(JSONObject(text).optJSONArray("entries")))
            }.getOrNull()?.takeIf { list -> list.all(::restorable) } ?: throw OrbitVaultBackup.NotBackup()
            merge(context, orbitId, 0, incoming.map { it.copy(card = 0) }, backup = true)
        }

    /** Another key is saved under this name and account; saving would make its codes stop working. */
    class TotpExists : IllegalStateException("A different key is saved under this name")

    /**
     * Saves what another password manager handed over through the phone's credential transfer
     * ([com.ai.assistance.operit.features.orbit.credentials.OrbitCxf]), all or none: passwords and
     * passkeys and two-step keys as the user's own (Orbit may not use the passwords and codes until
     * allowed), by the rules of [Merge]. What this vault cannot keep is counted [ImportResult.invalid]
     * with those the transfer already left out.
     */
    suspend fun importExchange(context: Context, orbitId: String, batch: com.ai.assistance.operit.features.orbit.credentials.OrbitCxf.Batch): ImportResult =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val made = batch.logins.map {
                Entry(NEW_ID, LOGIN, it.site, it.username, it.password, emptyList(), "", now, source = SOURCE_USER,
                    appPackage = it.appPackage, appSigners = it.appSigners, note = it.note)
            } + batch.passkeys.map {
                Entry(NEW_ID, PASSKEY, it.rpId, it.username, it.privateKey, emptyList(), "", now, source = SOURCE_USER,
                    passkey = it.passkey, note = it.note)
            } + batch.totps.map {
                // Even allowed, Orbit only ever gets its current code.
                Entry(NEW_ID, TOTP, it.name, it.account, it.secret, it.sites, it.params.encode(), now, source = SOURCE_USER, note = it.note)
            }
            val incoming = made.filter(::restorable)
            merge(context, orbitId, batch.skipped + made.size - incoming.size, incoming)
        }

    class TotpNameHasKey : IllegalArgumentException("The name or account contains the key")

    /** The current code of a two-step key and the seconds it stays valid. */
    fun totpCode(entry: Entry, timeMillis: Long = System.currentTimeMillis()): Pair<String, Int> {
        require(entry.kind == TOTP) { "Not a two-step key" }
        val params = OrbitTotp.decodeParams(entry.placement)
        return OrbitTotp.code(entry.secret, params, timeMillis) to OrbitTotp.secondsLeft(params, timeMillis)
    }

    /** One rotation per credential. Network waits never hold the vault's read/save/delete lock. */
    suspend fun forHttp(context: Context, orbitId: String, id: String, rejectedToken: String? = null): Entry = withContext(Dispatchers.IO) {
        refreshLocks.computeIfAbsent("$orbitId/$id") { Mutex() }.withLock {
            val entry = lock(orbitId).withLock { read(context, orbitId).firstOrNull { it.id == id } }
                ?: error("Credential was deleted; use list")
            val auth = entry.oauth ?: return@withLock entry
            OrbitOAuthProtocol.validateEndpoints(auth.authorizationUrl, auth.tokenUrl)
            // A 401 can reveal expiry when a provider did not give expires_in. Another caller may already have refreshed it.
            if (rejectedToken != null && rejectedToken != entry.secret) return@withLock entry
            if (rejectedToken == null && !OrbitOAuthProtocol.needsRefresh(auth.expiresAt)) return@withLock entry
            check(auth.refreshToken.isNotEmpty()) {
                "OAuth login expired and the provider supplied no refresh token. Use request_oauth to reconnect."
            }
            val tokens = OrbitOAuth.refresh(auth)
            // The provider may have rotated its refresh token already; finish saving even if the API task was cancelled.
            withContext(kotlinx.coroutines.NonCancellable) {
                lock(orbitId).withLock update@ {
                    requireActiveOrbit(context, orbitId)
                    val current = read(context, orbitId)
                    val latest = current.firstOrNull { it.id == id } ?: error("Credential was deleted; use list")
                    // Deletion or a new user authorization wins over an older refresh response.
                    if (latest != entry) return@update latest
                    val updated = entry.copy(secret = tokens.accessToken, oauth = auth.copy(
                        refreshToken = tokens.refreshToken ?: auth.refreshToken,
                        scope = tokens.scope ?: auth.scope, expiresAt = tokens.expiresAt))
                    write(context, orbitId, current.map { if (it.id == id) updated else it })
                    changes.value++
                    updated
                }
            }
        }
    }

    /** A tap on a card in the chat: shows its entry sheet. */
    fun open(request: Request) {
        pending.value = request
    }

    /** The sheet closed, saved or not. */
    fun close(request: Request) {
        pending.compareAndSet(request, null)
    }

    /** True when a login for [site], or that provider's key for [slot] (its variable name), is already saved. */
    fun has(entries: List<Entry>, kind: String, site: String, slot: String = "", packageName: String = ""): Boolean =
        entries.any { it.kind == kind && it.site.equals(site, true) &&
            (kind != API_KEY || it.slot == slot && it.packageName == packageName) }

    /** True when this new-password card itself was filled in (and that password is still saved). */
    fun newPasswordSaved(entries: List<Entry>, request: Request): Boolean = request.requestedAt > 0 &&
        entries.any { it.kind == LOGIN && it.site.equals(request.site, true) && it.card == request.requestedAt }

    /**
     * After a new password [saved] for a user: the password saved before any new-password card (the
     * newest such), and the earlier new passwords for that user. Whether the site took one of those
     * is known only from what the site said, so none of them is called current.
     */
    fun earlierPasswords(entries: List<Entry>, saved: Entry): Pair<Entry?, List<Entry>> {
        val others = entries.filter { it.id != saved.id && it.kind == LOGIN && it.site == saved.site && it.username == saved.username }
        val current = others.filter { it.card == 0L }.maxByOrNull { it.savedAt }
        return current to others.filter { it.card != 0L }.sortedBy { it.savedAt }
    }

    /**
     * True when [text] carries any saved value, so it must not be sent or stored. A login the user
     * has not let Orbit use is left out, so Orbit cannot test guesses of it here; a two-step key is
     * too long to guess, and so is a passkey's.
     */
    suspend fun containsSecret(context: Context, orbitId: String, text: String): Boolean =
        entries(context, orbitId).filter { it.kind != LOGIN || usableByOrbit(it) }.any { e ->
            listOf(e.secret, e.oauth?.refreshToken.orEmpty()).any { it.length >= 4 && text.contains(it) }
        }

    private class EnvCache(
        val version: Int,
        val secrets: List<String>,
    ) {
        // Compiled lazily outside the vault lock so large secret sets never block vault reads/writes/deletes.
        val redactor: OrbitVaultRedactor by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            OrbitVaultRedactor.compile(secrets)
        }
    }
    private val envCache = ConcurrentHashMap<String, EnvCache>()
    /** Turns "always allow for hooks" on or off for one entry; false when it is gone. */
    suspend fun setHookAlways(context: Context, orbitId: String, id: String, on: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            lock(orbitId).withLock {
                requireActiveOrbit(context, orbitId)
                val current = read(context, orbitId)
                if (current.none { it.id == id }) return@withLock false
                write(context, orbitId, current.map { if (it.id == id) it.copy(hookAlways = on) else it })
                changes.value++
                true
            }
        }

    private class PackageEnvCache(val version: Int, val byPackage: Map<String, List<Entry>>)
    private val packageEnvCache = ConcurrentHashMap<String, PackageEnvCache>()

    /** Deletes the vault file and clears all in-memory caches under the same lock so no concurrent read repopulates them. */
    suspend fun deleteForOrbit(context: Context, orbitId: String) = withContext(Dispatchers.IO) {
        lock(orbitId).withLock {
            store(context, orbitId).delete()
            entriesCache.remove(orbitId)
            envCache.remove(orbitId)
            packageEnvCache.remove(orbitId)
            changes.value++
        }
    }

    /**
     * The keys saved for tool package [packageName], by variable name, which the package reads as
     * its environment when this Orbit runs it. Kept in memory until the vault changes.
     */
    suspend fun packageEnv(context: Context, orbitId: String, packageName: String, use: Boolean = false): Map<String, String> {
        val now = changes.value
        val all = packageEnvCache[orbitId]?.takeIf { it.version == now }?.byPackage
            ?: withContext(Dispatchers.IO) {
                lock(orbitId).withLock {
                    val lockedVersion = changes.value
                    packageEnvCache[orbitId]?.takeIf { it.version == lockedVersion }?.byPackage
                        ?: read(context, orbitId)
                            .filter { it.kind == API_KEY && it.packageName.isNotEmpty() && it.slot.isNotEmpty() }
                            .groupBy { it.packageName }
                            .mapValues { (_, list) -> list.sortedBy { it.savedAt } }
                            .also {
                                // Values from before a change are never read again; do not keep them around.
                                packageEnvCache.entries.removeIf { e -> e.value.version != lockedVersion }
                                packageEnvCache[orbitId] = PackageEnvCache(lockedVersion, it)
                            }
                }
            }
        val keys = all[packageName].orEmpty()
        // [use]: the package is being run with these keys, as opposed to checking which it has.
        if (use) keys.forEach { OrbitVaultUsage.record(context, orbitId, it, OrbitVaultUsage.pack(packageName)) }
        return keys.associate { it.slot to it.secret }
    }

    /**
     * The keys the user let into the terminal, which can turn up in a command's output; a tool's
     * output is masked with [redact] before Orbit reads it. A soft guard against seeing one by accident.
     */
    private suspend fun envCacheEntry(context: Context, orbitId: String): EnvCache {
        val now = changes.value
        return envCache[orbitId]?.takeIf { it.version == now }
            ?: withContext(Dispatchers.IO) {
                lock(orbitId).withLock {
                    val lockedVersion = changes.value
                    envCache[orbitId]?.takeIf { it.version == lockedVersion }
                        // A package's key can show up in that package's output too.
                        ?: run {
                            val secrets = read(context, orbitId)
                            .filter { it.envName.isNotEmpty() || it.packageName.isNotEmpty() }
                            // A login's user name goes into the terminal with it; it is masked too when long enough.
                            .flatMap { listOf(it.secret) + if (it.kind == LOGIN) listOf(it.username) else emptyList() }
                            .filter { it.length >= MIN_ENV_SECRET }.distinct()
                            val entry = EnvCache(lockedVersion, secrets)
                            envCache.entries.removeIf { e -> e.value.version != lockedVersion }
                            envCache[orbitId] = entry
                            entry
                        }
                }
            }
    }

    suspend fun envKeys(context: Context, orbitId: String): List<String> =
        envCacheEntry(context, orbitId).secrets

    /** Compiled redactor for [envKeys], cached under the same vault lock and cleared on write/delete. */
    internal suspend fun envRedactor(context: Context, orbitId: String): OrbitVaultRedactor? {
        val entry = envCacheEntry(context, orbitId)
        if (entry.secrets.isEmpty()) return null
        return withContext(Dispatchers.IO) { entry.redactor }.takeUnless { it.isEmpty }
    }

    /** Request-scoped compiled redactor (never stored globally) for reusing across body and headers. */
    internal fun redactor(secrets: Collection<String>): OrbitVaultRedactor =
        OrbitVaultRedactor.compile(secrets)

    /** Masks each value and the escaped forms a page or snapshot may show it in. */
    fun redact(text: String, secrets: Collection<String>, maxChars: Int = Int.MAX_VALUE): String =
        OrbitVaultRedactor.redact(text, secrets, maxChars)

    /**
     * [redact] for raw bytes (a response of any type): each form of a value is masked where it appears.
     * Masking a very short value can make the bytes grow; past [maxSize] it stops with [TooLarge].
     */
    fun redact(bytes: ByteArray, secrets: Collection<String>, maxSize: Int = Int.MAX_VALUE): ByteArray =
        OrbitVaultRedactor.redact(bytes, secrets, maxSize)

    class TooLarge : IllegalStateException("Too large after masking")
}
