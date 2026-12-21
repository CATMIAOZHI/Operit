package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A connected account for any service connector; its secrets never leave [OrbitServiceAccounts]. */
internal data class OrbitServiceAccount(
    val id: String,
    val connectorId: String,
    /** User-visible account identifier (email, @username, host, workspace name). */
    val label: String,
    /** Secondary non-secret hint (server host, base URL, account name). */
    val subtitle: String,
    val addedAt: Long,
    /** Incremented on every save; approval cards pin this so reconnecting cannot redirect them. */
    val revision: Long = 1L,
    /** Auth failed (revoked token or changed password); the user must reconnect it. */
    val needsSignIn: Boolean,
    /** Non-secret settings such as IMAP/SMTP host, WebDAV URL, Cloudflare account id. */
    val config: Map<String, String>,
)

/** Atomic snapshot of an account and its decrypted secrets read together under one lock. */
internal data class OrbitLoadedServiceAccount(
    val account: OrbitServiceAccount,
    val secrets: Map<String, String>,
) {
    fun secret(key: String = "token"): String =
        secrets[key]?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("Saved credentials are missing; please reconnect in Settings → Connectors")
}

/** Thrown when a service connector account's credentials are rejected and must be updated. */
internal class OrbitServiceSignInNeeded(message: String) : IllegalStateException(message)

/**
 * Encrypted store of service connector accounts (IMAP/SMTP, GitHub, WebDAV, Cloudflare, Notion…)
 * kept on this phone only via Android Keystore, outside backups. Secrets stay here and are never
 * cached in snapshots, written to logs, or returned to the model.
 */
internal object OrbitServiceAccounts {
    private const val STORE = "connectors"
    const val MAX_PER_CONNECTOR = 10
    private const val MAX_TOTAL = 50

    private val lock = Mutex()
    private val version = MutableStateFlow(0)

    /** Changes whenever any service connector account is added, updated or removed. */
    val changes: StateFlow<Int> = version.asStateFlow()

    private class Snapshot(val version: Int, val stamp: Long, val accounts: List<OrbitServiceAccount>)
    private val snapshots = ConcurrentHashMap<String, Snapshot>()

    private fun store(context: Context, orbitId: String) = OrbitSecretFile.forOrbit(context, orbitId, STORE)

    private suspend fun isOrbitActive(context: Context, orbitId: String): Boolean {
        val orbit = OrbitPreferences.getInstance(context).current().orbits.firstOrNull { it.id == orbitId }
        return orbit != null && !orbit.deleting
    }

    private fun readLocked(context: Context, orbitId: String): List<JSONObject> =
        (store(context, orbitId).read()?.let { JSONObject(it).optJSONArray("accounts") } ?: JSONArray())
            .let { array -> (0 until array.length()).map { array.getJSONObject(it) } }

    private fun writeLocked(context: Context, orbitId: String, accounts: List<JSONObject>) {
        if (accounts.isEmpty()) store(context, orbitId).delete()
        else store(context, orbitId).write(JSONObject().put("accounts", JSONArray(accounts)).toString())
        version.value++
    }

    private fun readStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.optString(k)
        }
        return out
    }

    private fun toAccount(json: JSONObject): OrbitServiceAccount? {
        val id = json.optString("id").trim()
        val connectorId = json.optString("connector_id").trim()
        val label = json.optString("label").trim()
        if (id.isEmpty() || connectorId.isEmpty() || label.isEmpty()) return null
        return OrbitServiceAccount(
            id = id,
            connectorId = connectorId,
            label = label,
            subtitle = json.optString("subtitle").trim(),
            addedAt = json.optLong("added_at"),
            revision = json.optLong("revision", 1L).coerceAtLeast(1L),
            needsSignIn = json.optBoolean("needs_sign_in"),
            config = readStringMap(json.optJSONObject("config")),
        )
    }

    /** Fast existence check without decrypting. */
    suspend fun connected(context: Context, orbitId: String?): Boolean =
        orbitId != null && withContext(Dispatchers.IO) { store(context, orbitId).exists() }

    /** Accounts as last read (no secrets), while unchanged; null if not yet read. */
    fun cached(orbitId: String, connectorId: String? = null): List<OrbitServiceAccount>? {
        val list = snapshots[orbitId]?.takeIf { it.version == version.value }?.accounts ?: return null
        return if (connectorId == null) list else list.filter { it.connectorId == connectorId }
    }

    /** Drops cached metadata for [orbitId] when that Orbit is deleted. */
    fun forgetCached(orbitId: String) {
        snapshots.remove(orbitId)
    }

    /** Deletes the store and clears cached metadata under [lock], preventing delete/write races. */
    suspend fun deleteForOrbit(context: Context, orbitId: String) {
        withContext(Dispatchers.IO) {
            lock.withLock {
                store(context, orbitId).delete()
                snapshots.remove(orbitId)
                version.value++
            }
        }
    }

    suspend fun list(context: Context, orbitId: String, connectorId: String? = null): List<OrbitServiceAccount> {
        val all = withContext(Dispatchers.IO) {
            if (!isOrbitActive(context, orbitId)) return@withContext emptyList()
            val file = store(context, orbitId)
            fun fresh(): List<OrbitServiceAccount>? =
                snapshots[orbitId]?.takeIf { it.version == version.value && it.stamp == file.stamp() }?.accounts
            fresh() ?: lock.withLock {
                fresh() ?: run {
                    if (!isOrbitActive(context, orbitId)) return@withLock emptyList()
                    val seen = version.value
                    val stamp = file.stamp()
                    readLocked(context, orbitId).mapNotNull(::toAccount).also {
                        snapshots[orbitId] = Snapshot(seen, stamp, it)
                    }
                }
            }
        }
        return if (connectorId == null) all else all.filter { it.connectorId == connectorId }
    }

    /** Chooses one account of [connectorId]: the only one when [wanted] is blank, else by id or label. */
    suspend fun pick(context: Context, orbitId: String, connectorId: String, wanted: String?): OrbitServiceAccount {
        val accounts = list(context, orbitId, connectorId)
        val connectorName = OrbitConnectorCatalog.byId(connectorId)?.name ?: connectorId
        check(accounts.isNotEmpty()) {
            "$connectorName is not connected. Place its card with orbit_connectors action=request_connect connector=$connectorId."
        }
        val query = wanted?.trim().orEmpty()
        if (query.isEmpty()) {
            if (accounts.size == 1) return accounts[0]
            throw IllegalArgumentException(
                "Several $connectorName accounts are connected (${accounts.joinToString { it.label }}); name which one in account"
            )
        }
        return accounts.firstOrNull { it.id == query }
            ?: accounts.firstOrNull { it.label.equals(query, ignoreCase = true) }
            ?: throw IllegalArgumentException(
                "No $connectorName account matches \"$query\". Connected: ${accounts.joinToString { it.label }}"
            )
    }

    suspend fun byId(context: Context, orbitId: String, connectorId: String, accountId: String): OrbitServiceAccount =
        list(context, orbitId, connectorId).firstOrNull { it.id == accountId }
            ?: throw IllegalStateException("That account is no longer connected")

    /**
     * Atomically loads [accountId]'s config and decrypted secrets under [lock]. When
     * [expectedRevision] is set (for approved cards), rejects any account modified since the card
     * was created so reconnecting cannot redirect an already-approved action.
     */
    suspend fun loadWithSecrets(
        context: Context,
        orbitId: String,
        connectorId: String,
        accountId: String,
        expectedRevision: Long? = null,
    ): OrbitLoadedServiceAccount = withContext(Dispatchers.IO) {
        lock.withLock {
            check(isOrbitActive(context, orbitId)) { "Orbit is no longer active" }
            val entry = readLocked(context, orbitId).firstOrNull {
                it.optString("id") == accountId && it.optString("connector_id") == connectorId
            } ?: throw IllegalStateException("That account is no longer connected")
            val account = toAccount(entry) ?: throw IllegalStateException("That account is no longer connected")
            if (expectedRevision != null && account.revision != expectedRevision) {
                throw IllegalStateException(
                    "This account was reconnected or changed after the approval card was created; ask Orbit to request it again"
                )
            }
            val secrets = readStringMap(entry.optJSONObject("secrets"))
            OrbitLoadedServiceAccount(account, secrets)
        }
    }

    /**
     * Saves a new account or updates an existing one matched by [replaceId] (for reconnects) or exact
     * [identityKey] (for new connections). Distinct identities never silently overwrite each other.
     */
    suspend fun save(
        context: Context,
        orbitId: String,
        connectorId: String,
        label: String,
        subtitle: String,
        config: Map<String, String>,
        secrets: Map<String, String>,
        replaceId: String? = null,
        identityKey: String? = null,
    ): OrbitServiceAccount {
        val cleanLabel = label.trim()
        require(cleanLabel.isNotEmpty()) { "Account label is required" }
        require(secrets.values.all { it.isNotEmpty() }) { "Credentials cannot be empty" }
        val cleanIdentity = identityKey?.trim().orEmpty()
        return withContext(Dispatchers.IO) {
            lock.withLock {
                check(isOrbitActive(context, orbitId)) { "Orbit is no longer active" }
                val entries = readLocked(context, orbitId).toMutableList()
                val existingIndex = if (replaceId != null) {
                    val byIdIdx = entries.indexOfFirst {
                        it.optString("connector_id") == connectorId && it.optString("id") == replaceId
                    }
                    check(byIdIdx >= 0) { "The account being reconnected was removed; add it as a new account instead" }
                    if (cleanIdentity.isNotEmpty()) {
                        val idClash = entries.indexOfFirst {
                            it.optString("connector_id") == connectorId &&
                                it.optString("id") != replaceId &&
                                it.optString("identity_key") == cleanIdentity
                        }
                        require(idClash < 0) { "This account is already connected under another entry" }
                    }
                    byIdIdx
                } else if (cleanIdentity.isNotEmpty()) {
                    entries.indexOfFirst { entry ->
                        entry.optString("connector_id") == connectorId &&
                            entry.optString("identity_key") == cleanIdentity
                    }
                } else {
                    entries.indexOfFirst { entry ->
                        entry.optString("connector_id") == connectorId &&
                            entry.optString("identity_key").isEmpty() &&
                            entry.optString("label").equals(cleanLabel, ignoreCase = true)
                    }
                }
                if (existingIndex < 0) {
                    val sameCount = entries.count { it.optString("connector_id") == connectorId }
                    check(sameCount < MAX_PER_CONNECTOR) { "At most $MAX_PER_CONNECTOR accounts per connector" }
                    check(entries.size < MAX_TOTAL) { "At most $MAX_TOTAL connector accounts can be saved" }
                }
                fun labelTakenByOther(candidate: String): Boolean = entries.indices.any { i ->
                    i != existingIndex &&
                        entries[i].optString("connector_id") == connectorId &&
                        entries[i].optString("label").equals(candidate, ignoreCase = true)
                }
                val existingLabel = if (existingIndex >= 0) entries[existingIndex].optString("label").trim() else ""
                val finalLabel = when {
                    !labelTakenByOther(cleanLabel) -> cleanLabel
                    existingLabel.isNotEmpty() && !labelTakenByOther(existingLabel) -> existingLabel
                    else -> {
                        var suffix = 2
                        var candidate = "$cleanLabel (#$suffix)"
                        while (labelTakenByOther(candidate)) {
                            suffix++
                            candidate = "$cleanLabel (#$suffix)"
                        }
                        candidate
                    }
                }
                val id = if (existingIndex >= 0) entries[existingIndex].optString("id") else UUID.randomUUID().toString()
                val addedAt = if (existingIndex >= 0) entries[existingIndex].optLong("added_at") else System.currentTimeMillis()
                val nextRevision = if (existingIndex >= 0) {
                    entries[existingIndex].optLong("revision", 1L).coerceAtLeast(1L) + 1L
                } else 1L
                val json = JSONObject()
                    .put("id", id)
                    .put("connector_id", connectorId)
                    .put("label", finalLabel)
                    .put("subtitle", subtitle.trim())
                    .put("added_at", addedAt)
                    .put("revision", nextRevision)
                    .put("needs_sign_in", false)
                    .put("config", JSONObject(config))
                    .put("secrets", JSONObject(secrets))
                if (cleanIdentity.isNotEmpty()) json.put("identity_key", cleanIdentity)
                if (existingIndex >= 0) entries[existingIndex] = json else entries += json
                writeLocked(context, orbitId, entries)
                toAccount(json)!!
            }
        }
    }

    /**
     * Replaces the secrets of an account whose service renewed them by itself. The account stays the
     * same one, so its revision stays and open approval cards keep working. False when it changed or
     * was removed since [revision].
     */
    suspend fun renewSecrets(
        context: Context,
        orbitId: String,
        accountId: String,
        revision: Long,
        secrets: Map<String, String>,
    ): Boolean {
        require(secrets.isNotEmpty() && secrets.values.all { it.isNotEmpty() }) { "Credentials cannot be empty" }
        return withContext(Dispatchers.IO) {
            lock.withLock {
                if (!isOrbitActive(context, orbitId)) return@withLock false
                val entries = readLocked(context, orbitId).toMutableList()
                val idx = entries.indexOfFirst { it.optString("id") == accountId }
                if (idx < 0 || entries[idx].optLong("revision", 1L).coerceAtLeast(1L) != revision) return@withLock false
                entries[idx].put("secrets", JSONObject(secrets))
                writeLocked(context, orbitId, entries)
                true
            }
        }
    }

    /** Marks [accountId] as needing reconnection after a 401 / auth failure. */
    suspend fun markNeedsSignIn(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long? = null,
    ) {
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (!isOrbitActive(context, orbitId)) return@withLock
                val entries = readLocked(context, orbitId).toMutableList()
                val idx = entries.indexOfFirst { it.optString("id") == accountId }
                if (idx < 0 || entries[idx].optBoolean("needs_sign_in")) return@withLock
                val currentRev = entries[idx].optLong("revision", 1L).coerceAtLeast(1L)
                if (expectedRevision != null && currentRev != expectedRevision) return@withLock
                entries[idx].put("needs_sign_in", true)
                writeLocked(context, orbitId, entries)
            }
        }
    }

    suspend fun remove(context: Context, orbitId: String, accountId: String) {
        withContext(Dispatchers.IO) {
            lock.withLock {
                val entries = readLocked(context, orbitId)
                val kept = entries.filterNot { it.optString("id") == accountId }
                if (kept.size != entries.size) writeLocked(context, orbitId, kept)
            }
        }
    }
}
