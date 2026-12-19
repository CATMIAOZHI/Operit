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
    const val MAX_ENTRIES = 100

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
    )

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

    private fun store(context: Context, orbitId: String) = OrbitSecretFile.forOrbit(context, orbitId, "vault")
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

    private fun fromJson(text: String): List<Entry> {
        val array = JSONObject(text).optJSONArray("entries") ?: return emptyList()
        return (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            Entry(o.getString("id"), o.getString("kind"), o.getString("site"), o.optString("username"),
                o.getString("secret"),
                o.optJSONArray("apiHosts")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
                o.optString("placement"), o.optLong("savedAt"), o.optLong("card"), o.optString("envName"), o.optString("slot"),
                o.optJSONObject("oauth")?.let { auth ->
                    OAuth(auth.getString("tokenUrl"), auth.getString("clientId"), auth.optString("scope"),
                        auth.optString("refreshToken"), auth.optLong("expiresAt"), auth.optString("authorizationUrl"))
                }, o.optString("packageName"), o.optBoolean("hookAlways"), o.optBoolean("pinned"))
        }
    }

    private fun toJson(entries: List<Entry>): String =
        JSONObject().put("entries", JSONArray().apply {
            entries.forEach {
                put(JSONObject().put("id", it.id).put("kind", it.kind).put("site", it.site).put("username", it.username)
                    .put("secret", it.secret).put("apiHosts", JSONArray(it.apiHosts)).put("placement", it.placement)
                    .put("savedAt", it.savedAt).put("card", it.card).put("envName", it.envName).put("slot", it.slot)
                    .apply { if (it.packageName.isNotEmpty()) put("packageName", it.packageName) }
                    .apply { if (it.hookAlways) put("hookAlways", true) }
                    .apply { if (it.pinned) put("pinned", true) }
                    .apply { it.oauth?.let { auth ->
                        put("oauth", JSONObject().put("tokenUrl", auth.tokenUrl).put("clientId", auth.clientId)
                            .put("authorizationUrl", auth.authorizationUrl)
                            .put("scope", auth.scope).put("refreshToken", auth.refreshToken).put("expiresAt", auth.expiresAt))
                    } })
            }
        }).toString()

    private fun write(context: Context, orbitId: String, entries: List<Entry>) {
        entriesCache.remove(orbitId)
        envCache.remove(orbitId)
        packageEnvCache.remove(orbitId)
        store(context, orbitId).write(toJson(entries))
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
                val same = if (request.newPassword) null else current.firstOrNull {
                    it.kind == request.kind && it.site == request.site &&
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
                val entry = Entry(same?.id ?: UUID.randomUUID().toString().take(8), request.kind, request.site,
                    name, secret, if (request.packageName.isNotEmpty()) emptyList() else request.apiHosts,
                    request.placement, System.currentTimeMillis(),
                    card = if (request.newPassword) request.requestedAt else 0,
                    envName = envName,
                    slot = if (request.kind == API_KEY) request.envName else "",
                    packageName = if (request.kind == API_KEY) request.packageName else "",
                    hookAlways = same?.hookAlways == true)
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
     */
    suspend fun saveTotp(context: Context, orbitId: String, name: String, account: String, parsed: OrbitTotp.Parsed,
        card: Long = 0, replace: Boolean = false, sites: List<String> = emptyList()): String = withContext(Dispatchers.IO) {
        val (site, user, key) = checkTotp(name, account, parsed.secret, sites)
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            val same = current.firstOrNull { it.kind == TOTP && it.site.equals(site, true) && it.username == user }
            if (same != null && !replace && (same.secret != key || same.placement != parsed.params.encode())) throw TotpExists()
            // Saving again keeps the sites it was linked to and its place at the top.
            val entry = Entry(same?.id ?: UUID.randomUUID().toString().take(8), TOTP, site, user, key,
                sites.ifEmpty { same?.apiHosts.orEmpty() }, parsed.params.encode(), System.currentTimeMillis(), card = card,
                pinned = same?.pinned == true)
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
     * The user's edit of a two-step key on the phone: its name, account, key, code settings and
     * linked sites. It keeps its id, so cards and Orbit still find it. Another key already saved
     * under the new name and account stops it with [TotpExists]. Null when it was deleted meanwhile.
     */
    suspend fun updateTotp(context: Context, orbitId: String, id: String, name: String, account: String,
        secret: String, params: OrbitTotp.Params, sites: List<String>): Entry? = withContext(Dispatchers.IO) {
        val (site, user, key) = checkTotp(name, account, secret, sites)
        lock(orbitId).withLock {
            requireActiveOrbit(context, orbitId)
            val current = read(context, orbitId)
            val old = current.firstOrNull { it.id == id && it.kind == TOTP } ?: return@withLock null
            if (current.any { it.id != id && it.kind == TOTP && it.site.equals(site, true) && it.username == user }) throw TotpExists()
            val updated = old.copy(site = site, username = user, secret = key, placement = params.encode(), apiHosts = sites,
                savedAt = System.currentTimeMillis())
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
     * How an import went: [added] new entries, [same] already here, [taken] places already held by a
     * different saved value, [invalid] accounts that cannot be saved (a name that carries the key).
     */
    data class ImportResult(val added: Int, val same: Int, val taken: Int, val invalid: Int = 0, val ids: List<String> = emptyList())

    /** The import does not fit; nothing was saved. [room] is how many more entries fit. */
    class VaultFull(val room: Int) : IllegalStateException("The vault is full")

    /**
     * Saves many two-step keys at once (an export from another authenticator), all or none. A key
     * already saved is skipped, and so is one whose name and account another key already uses.
     * [card] is Orbit's add card the import came from, 0 otherwise.
     */
    suspend fun saveTotps(context: Context, orbitId: String, items: List<TotpImport>, card: Long = 0): ImportResult =
        withContext(Dispatchers.IO) {
            val checked = items.mapNotNull { item ->
                runCatching { checkTotp(item.name, item.account, item.parsed.secret, emptyList()) }.getOrNull()
                    ?.let { (site, user, key) -> Triple(site, user, key) to item.parsed.params }
            }
            val invalid = items.size - checked.size
            lock(orbitId).withLock {
                requireActiveOrbit(context, orbitId)
                val current = read(context, orbitId)
                val keys = current.filter { it.kind == TOTP }.map { it.secret }.toMutableSet()
                val names = current.filter { it.kind == TOTP }.map { it.site.lowercase() to it.username }.toMutableSet()
                var same = 0
                var taken = 0
                val now = System.currentTimeMillis()
                val added = mutableListOf<Entry>()
                for ((who, params) in checked) {
                    val (site, user, key) = who
                    when {
                        key in keys -> same++
                        (site.lowercase() to user) in names -> taken++
                        else -> {
                            if (current.size + added.size >= MAX_ENTRIES) throw VaultFull(MAX_ENTRIES - current.size)
                            keys += key
                            names += site.lowercase() to user
                            added += Entry(UUID.randomUUID().toString().take(8), TOTP, site, user, key, emptyList(),
                                params.encode(), now, card = card)
                        }
                    }
                }
                if (added.isNotEmpty()) {
                    write(context, orbitId, current + added)
                    changes.value++
                }
                ImportResult(added.size, same, taken, invalid, added.map { it.id })
            }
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

    /**
     * An entry as this app saves it, by the same rules saving uses; a backup holding anything else
     * is refused whole.
     */
    private fun restorable(e: Entry): Boolean =
        e.id.isNotBlank() && e.id.length <= 64 && e.site.isNotBlank() && e.site.length <= 200 && e.username.length <= 200 &&
            e.secret.isNotEmpty() && e.secret.length <= (if (e.kind == OAUTH) 16_000 else 4_000) &&
            (e.oauth?.refreshToken?.length ?: 0) <= 16_000 &&
            // Only a login or a terminal key goes into the terminal, and only when long enough to be masked there.
            (e.envName.isEmpty() || e.envName.matches(ENV_NAME) && (e.kind == LOGIN || e.kind == API_KEY) &&
                e.packageName.isEmpty() && e.secret.length >= MIN_ENV_SECRET) &&
            (e.packageName.isEmpty() || e.kind == API_KEY && e.packageName.matches(PACKAGE_NAME)) &&
            when (e.kind) {
                LOGIN -> e.oauth == null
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
     * Whether [a] and [b] would take the same place, as saving them does: an API key by its service,
     * variable and package, an OAuth login by its service and client, a two-step key by name and
     * account. Logins keep earlier passwords beside new ones, so they never clash.
     */
    private fun samePlace(a: Entry, b: Entry): Boolean = a.kind == b.kind && when (a.kind) {
        API_KEY -> a.site == b.site && a.slot == b.slot && a.packageName == b.packageName
        OAUTH -> a.site == b.site && a.oauth?.clientId == b.oauth?.clientId
        TOTP -> a.site.equals(b.site, true) && a.username == b.username
        else -> false
    }

    /**
     * Restores a backup from [exportBackup] into this Orbit's vault, all or none. An entry already
     * here is skipped, and so is one that would take the place of a different saved one; ids are
     * made new where they clash. Throws [OrbitVaultBackup.WrongPassword], or
     * [OrbitVaultBackup.NotBackup] when the opened file is not a whole, valid vault.
     */
    suspend fun importBackup(context: Context, orbitId: String, bytes: ByteArray, password: CharArray): ImportResult =
        withContext(Dispatchers.IO) {
            val text = OrbitVaultBackup.open(bytes, password)
            val incoming = runCatching {
                check(JSONObject(text).optJSONArray("entries") != null)
                fromJson(text)
            }.getOrNull()?.takeIf { list -> list.all(::restorable) } ?: throw OrbitVaultBackup.NotBackup()
            lock(orbitId).withLock {
                requireActiveOrbit(context, orbitId)
                val current = read(context, orbitId)
                val all = current.toMutableList()
                val ids = current.map { it.id }.toMutableSet()
                var same = 0
                var taken = 0
                var added = 0
                for (e in incoming) {
                    val place = all.filter { samePlace(it, e) }
                    when {
                        all.any { it.kind == e.kind && it.site == e.site && it.username == e.username && it.secret == e.secret &&
                            (e.kind == LOGIN || samePlace(it, e)) } -> same++
                        place.isNotEmpty() -> taken++
                        else -> {
                            if (all.size >= MAX_ENTRIES) throw VaultFull(MAX_ENTRIES - current.size)
                            val id = e.id.takeIf { it !in ids } ?: UUID.randomUUID().toString().take(8)
                            ids += id
                            all += e.copy(id = id, card = 0)
                            added++
                        }
                    }
                }
                if (added > 0) {
                    write(context, orbitId, all)
                    changes.value++
                }
                ImportResult(added, same, taken)
            }
        }

    /** Another key is saved under this name and account; saving would make its codes stop working. */
    class TotpExists : IllegalStateException("A different key is saved under this name")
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

    /** True when [text] carries any saved value, so it must not be sent or stored. */
    suspend fun containsSecret(context: Context, orbitId: String, text: String): Boolean =
        entries(context, orbitId).any { e ->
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
