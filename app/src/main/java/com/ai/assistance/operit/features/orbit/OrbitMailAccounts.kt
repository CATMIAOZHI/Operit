package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The mail services Orbit can connect to. */
internal enum class OrbitMailProvider(val id: String, val label: String) {
    GMAIL("gmail", "Gmail"),
    OUTLOOK("outlook", "Outlook");

    companion object {
        fun of(id: String?): OrbitMailProvider? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Who Orbit signs in as with Google and Microsoft. For now these are Thunderbird's published desktop
 * clients (the git-credential-email project uses the same ones); once Orbit's own clients are
 * registered, only this object changes. Google is asked for what Thunderbird asks for with a mail
 * account (mail, contacts, calendar); Microsoft for mail, calendar and contacts on Graph alone, so one
 * token serves all three. `openid email` / `openid profile` only name the signed-in address. Everything
 * goes over HTTPS (port 443): Gmail's API and CalDAV/CardDAV for Google, Graph for Microsoft; the IMAP
 * and SMTP ports are closed on many networks.
 */
internal object OrbitMailClients {
    /**
     * [scope]: what the sign-in page asks the user for. [tokenScope]: what the code is redeemed for
     * (Microsoft gives a token for one resource at a time). [refreshScope]: what a mail refresh asks
     * for (Microsoft only), kept to what every saved sign-in was granted.
     */
    class Client(val clientId: String, val clientSecret: String?, val scope: String,
        val tokenScope: String = scope, val refreshScope: String = tokenScope)

    val gmail = Client(
        clientId = "406964657835-aq8lmia8j95dhl1a2bvharmfk3t1hgqj.apps.googleusercontent.com",
        // Thunderbird's installed-app secret, published in its source; Google does not treat it as secret.
        clientSecret = "kSmqreRr0qwBWJgbf5Y-PjSU",
        scope = "openid email https://mail.google.com/ https://www.googleapis.com/auth/carddav " +
            "https://www.googleapis.com/auth/calendar",
    )
    /**
     * Microsoft Graph: mail, calendars and contacts. A mailbox connected over IMAP before has not
     * allowed Graph mail; refreshing it fails, and it is shown as needing a new sign-in.
     */
    private const val GRAPH_SCOPE = "https://graph.microsoft.com/Mail.ReadWrite https://graph.microsoft.com/Mail.Send " +
        "https://graph.microsoft.com/Calendars.ReadWrite https://graph.microsoft.com/Contacts.Read " +
        "https://graph.microsoft.com/User.Read offline_access openid profile email"

    val outlook = Client(
        clientId = "9e5f94bc-e8a4-4e73-b8be-63364c29d753",
        clientSecret = null,
        scope = GRAPH_SCOPE,
    )

    const val GOOGLE_AUTH = "https://accounts.google.com/o/oauth2/v2/auth"
    const val GOOGLE_TOKEN = "https://oauth2.googleapis.com/token"
    const val GOOGLE_REVOKE = "https://oauth2.googleapis.com/revoke"
    const val MS_AUTH = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize"
    const val MS_DEVICE_CODE = "https://login.microsoftonline.com/common/oauth2/v2.0/devicecode"
    const val MS_TOKEN = "https://login.microsoftonline.com/common/oauth2/v2.0/token"
    /** Microsoft's tenant for personal accounts (outlook.com, hotmail.com). */
    const val MS_CONSUMER_TENANT = "9188040d-6c67-4c5b-b112-36a304b66dad"

    fun of(provider: OrbitMailProvider) = if (provider == OrbitMailProvider.GMAIL) gmail else outlook
}

/** A connected mailbox as the app shows it; its tokens never leave [OrbitMailAccounts]. */
internal data class OrbitMailAccount(
    val id: String,
    val provider: OrbitMailProvider,
    val email: String,
    val addedAt: Long,
    /** The sign-in stopped working (revoked, password changed); the user has to connect it again. */
    val needsSignIn: Boolean,
    /** A personal Microsoft account (outlook.com, hotmail.com). */
    val consumer: Boolean,
    /** Signed in in a way that also asked for calendar and contacts (not Outlook's code sign-in). */
    val calendar: Boolean,
    /** Other addresses of this mailbox the user can send from. The service names none to the app: the user adds them. */
    val aliases: List<String> = emptyList(),
) {
    /** How the model names this mailbox when the same address is on both services. */
    val qualified: String get() = "${provider.id}:$email"

    /** Whether [address] is this mailbox's own. */
    fun owns(address: String): Boolean = address.equals(email, true) || aliases.any { it.equals(address, true) }

    /** The one of this mailbox's own addresses that [address] names; throws with those it has. */
    fun sender(address: String): String = (listOf(email) + aliases).firstOrNull { it.equals(address.trim(), true) }
        ?: throw IllegalArgumentException("${address.trim()} is not an address $email can send from; it has: ${(listOf(email) + aliases).joinToString()}" +
            if (provider == OrbitMailProvider.OUTLOOK) ". The user adds Outlook aliases on Orbit's mail page: write a mail, From, Manage aliases" else "")

    /**
     * The alias to answer a mail from, written by [from] and sent [to] these (Cc and Bcc too): the one the user
     * wrote it from or, for mail that came in, got it at, so the main address is not given away. Null when the
     * main address is there as well, or none of them is the user's.
     */
    fun aliasFor(from: List<String>, to: List<String>): String? {
        val own = from.filter(::owns).ifEmpty { to.filter(::owns) }
        if (own.any { it.equals(email, true) }) return null
        return aliases.firstOrNull { alias -> own.any { it.equals(alias, true) } }
    }
}

/** Thrown when an account has to be connected again; the message says so in plain words. */
internal class OrbitMailSignInNeeded(message: String) : IllegalStateException(message)

/**
 * The mailboxes an Orbit is connected to, kept encrypted on this phone only (Android Keystore,
 * outside backups). Access tokens are refreshed here, straight with Google or Microsoft; no token is
 * ever returned to the model, written to a log or put in an error.
 */
internal object OrbitMailAccounts {
    private const val STORE = "mail"
    private const val MAX_ACCOUNTS = 10
    /** Refreshed this long before it runs out, so a slow request does not cross the end. */
    private const val REFRESH_MARGIN_MS = 3 * 60_000L
    /** Guards the stored list; never held across a network call. */
    private val lock = Mutex()
    /** One refresh per account at a time, so a refresh token Microsoft rotates is never used twice. */
    private val refreshing = ConcurrentHashMap<String, Mutex>()
    private val version = MutableStateFlow(0)
    /** For asking Google to revoke a removed sign-in, which nobody waits for. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Provider answers meaning the user has to sign in again; any other refusal leaves the account as it is. */
    private val SIGN_IN_AGAIN = setOf("invalid_grant", "interaction_required", "consent_required", "login_required")
    /** Provider error codes that may be shown; anything else is reported only by its HTTP status. */
    private val KNOWN_ERRORS = SIGN_IN_AGAIN + setOf(
        "invalid_client", "unauthorized_client", "invalid_request", "invalid_scope", "access_denied",
        "temporarily_unavailable", "server_error", "slow_down", "authorization_pending", "authorization_declined",
        "expired_token", "bad_verification_code",
    )

    /** Changes whenever an account is added, removed or needs signing in again. */
    val changes: StateFlow<Int> = version.asStateFlow()

    internal val http by lazy {
        OrbitNet.builder(OrbitNet.Feature.OTHER).followRedirects(false).followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS).build()
    }

    /** Tokens as a provider returned them. */
    class Tokens(val access: String, val refresh: String?, val expiresInSeconds: Long, val idToken: String?,
        /** What the provider granted, when it says. */
        val scope: String? = null)

    /** What a mail request needs: who signs in, with which token. */
    class Login(val account: OrbitMailAccount, val accessToken: String)

    private fun store(context: Context, orbitId: String) = OrbitSecretFile.forOrbit(context, orbitId, STORE)

    private fun readLocked(context: Context, orbitId: String): List<JSONObject> =
        (store(context, orbitId).read()?.let { JSONObject(it).optJSONArray("accounts") } ?: JSONArray())
            .let { array -> (0 until array.length()).map { array.getJSONObject(it) } }

    private fun writeLocked(context: Context, orbitId: String, accounts: List<JSONObject>) {
        if (accounts.isEmpty()) store(context, orbitId).delete()
        else store(context, orbitId).write(JSONObject().put("accounts", JSONArray(accounts)).toString())
        version.value++
    }

    private fun account(json: JSONObject): OrbitMailAccount? {
        val provider = OrbitMailProvider.of(json.optString("provider")) ?: return null
        return OrbitMailAccount(json.optString("id"), provider, json.optString("email"), json.optLong("added_at"),
            json.optBoolean("needs_sign_in"), json.optBoolean("consumer"), json.optBoolean("calendar"),
            json.optJSONArray("aliases")?.let { array -> (0 until array.length()).map { array.getString(it) } }.orEmpty())
    }

    /** Whether this Orbit has any mailbox, without decrypting anything (the store is deleted when empty). */
    suspend fun connected(context: Context, orbitId: String?): Boolean =
        orbitId != null && withContext(Dispatchers.IO) { store(context, orbitId).exists() }

    /**
     * Limits the accounts [list] (and so [pick] and [byId]) sees to one service, while a connector
     * package's tool runs: the Gmail package never reaches an Outlook mailbox.
     */
    class Scope(val provider: OrbitMailProvider) : kotlin.coroutines.AbstractCoroutineContextElement(Scope) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<Scope>
    }

    /** The accounts as last read (no tokens), with the store's [version] and file stamp then. */
    private class Snapshot(val version: Int, val stamp: Long, val accounts: List<OrbitMailAccount>)
    private val snapshots = ConcurrentHashMap<String, Snapshot>()

    /** The accounts last read, while nothing has changed since; null when they have to be read again. */
    fun cached(orbitId: String): List<OrbitMailAccount>? =
        snapshots[orbitId]?.takeIf { it.version == version.value }?.accounts

    /** Drops what was read for [orbitId], once that Orbit is deleted. */
    fun forgetCached(orbitId: String) { snapshots.remove(orbitId) }

    suspend fun list(context: Context, orbitId: String): List<OrbitMailAccount> {
        val only = kotlin.coroutines.coroutineContext[Scope]?.provider
        val all = withContext(Dispatchers.IO) {
            val file = store(context, orbitId)
            fun fresh(): List<OrbitMailAccount>? =
                snapshots[orbitId]?.takeIf { it.version == version.value && it.stamp == file.stamp() }?.accounts
            // Reused while no write went through here and the file itself is unchanged (a restore).
            fresh() ?: lock.withLock {
                // Another caller waiting on the lock may have read it meanwhile.
                fresh() ?: run {
                    val seen = version.value
                    val stamp = file.stamp()
                    readLocked(context, orbitId).mapNotNull(::account).also { snapshots[orbitId] = Snapshot(seen, stamp, it) }
                }
            }
        }
        return if (only == null) all else all.filter { it.provider == only }
    }

    /**
     * Saves a mailbox that just signed in. The same address on the same service replaces the old
     * entry (signing in again), keeping its id; a refresh still running for the old sign-in is then
     * thrown away ("gen").
     */
    suspend fun save(context: Context, orbitId: String, provider: OrbitMailProvider, email: String, tokens: Tokens,
        consumer: Boolean, revokesBefore: Long = Long.MAX_VALUE, calendar: Boolean = true): OrbitMailAccount = withContext(Dispatchers.IO) {
        val refresh = tokens.refresh?.takeIf { it.isNotBlank() } ?: throw OrbitMailAuthError(OrbitMailAuthError.Kind.NO_REFRESH)
        lock.withLock {
            // A Gmail disconnect of this address after [revokesBefore] may have revoked these new tokens too.
            if (provider == OrbitMailProvider.GMAIL && (revokedAt[email.trim().lowercase()] ?: 0L) > revokesBefore) {
                throw OrbitMailAuthError(OrbitMailAuthError.Kind.BUSY)
            }
            val all = readLocked(context, orbitId)
            val same = all.firstOrNull { it.optString("provider") == provider.id && it.optString("email").equals(email, true) }
            if (same == null && all.size >= MAX_ACCOUNTS) throw OrbitMailAuthError(OrbitMailAuthError.Kind.TOO_MANY)
            val entry = JSONObject()
                .put("id", same?.optString("id") ?: UUID.randomUUID().toString())
                .put("gen", UUID.randomUUID().toString())
                .put("provider", provider.id).put("email", email)
                .put("added_at", same?.optLong("added_at") ?: System.currentTimeMillis())
                .put("consumer", consumer)
                // Microsoft keeps what the user allowed, so a later code sign-in still has calendar and contacts.
                .put("calendar", calendar || same?.optBoolean("calendar") == true)
                // An Outlook token from now on is a Graph one; older entries hold one for IMAP.
                .apply { if (provider == OrbitMailProvider.OUTLOOK) put("graph", true) }
                .putOpt("aliases", same?.optJSONArray("aliases"))
                .put("refresh_token", refresh).put("access_token", tokens.access)
                .put("expires_at", System.currentTimeMillis() + tokens.expiresInSeconds * 1000)
            writeLocked(context, orbitId, if (same == null) all + entry else all.map { if (it === same) entry else it })
            checkNotNull(account(entry))
        }
    }

    /** Adds or removes [alias] as an address mailbox [id] can send from. */
    suspend fun setAlias(context: Context, orbitId: String, id: String, alias: String, there: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            val all = readLocked(context, orbitId)
            val json = all.firstOrNull { it.optString("id") == id } ?: error("That mailbox is no longer connected")
            val others = checkNotNull(account(json)).aliases.filterNot { it.equals(alias, true) }
            json.put("aliases", JSONArray(if (there) others + alias else others))
            writeLocked(context, orbitId, all)
        }
    }

    /**
     * Forgets a mailbox; it is gone once this returns. Google is then asked, in the background, to
     * revoke the sign-in; Microsoft has no such call.
     */
    suspend fun remove(context: Context, orbitId: String, id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val all = readLocked(context, orbitId)
            val gone = all.firstOrNull { it.optString("id") == id } ?: return@withLock null
            writeLocked(context, orbitId, all.filter { it !== gone })
            OrbitContactsBox.forget(orbitId, id)
            // Listed under the same lock that removed the mailbox, so signing the address in again always sees it.
            if (gone.optString("provider") == OrbitMailProvider.GMAIL.id) {
                val address = gone.optString("email").lowercase()
                revokedAt[address] = revokeCount.incrementAndGet()
                val job = background.launch {
                    runCatching { postJson(OrbitMailClients.GOOGLE_REVOKE, FormBody.Builder().add("token", gone.optString("refresh_token")).build()) }
                }
                revoking += job
                job.invokeOnCompletion { revoking.remove(job) }
            }
        }
    }

    /** Revokes still on their way to Google, every one: they would also undo a newer sign-in of their address. */
    private val revoking: MutableSet<kotlinx.coroutines.Job> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Counts Google revokes started; [revokedAt] has the count of each address's latest one. */
    private val revokeCount = java.util.concurrent.atomic.AtomicLong(0)
    private val revokedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Where the revoke count stands; [save] refuses a Gmail address revoked after it. */
    fun revokeMark(): Long = revokeCount.get()

    /**
     * Waits for the revokes on their way to Google to finish, so a new sign-in is not undone. One
     * that takes too long is left to finish (a request Google already has cannot be called back),
     * and the sign-in stops with [OrbitMailAuthError.Kind.BUSY].
     */
    suspend fun awaitRevokes() {
        val jobs = lock.withLock { revoking.toList() }
        if (jobs.isEmpty()) return
        kotlinx.coroutines.withTimeoutOrNull(REVOKE_WAIT_MS) { jobs.forEach { it.join() } }
            ?: throw OrbitMailAuthError(OrbitMailAuthError.Kind.BUSY)
    }

    private const val REVOKE_WAIT_MS = 20_000L

    /**
     * The account to use: the one named by [name] (an address, or "gmail:address" / "outlook:address"
     * when one address is on both; an alias names its mailbox), or the only one when [name] is blank.
     * Throws with a message the model can act on.
     */
    suspend fun pick(context: Context, orbitId: String, name: String?): OrbitMailAccount {
        val all = list(context, orbitId)
        check(all.isNotEmpty()) { "No mailbox is connected. Ask the user to connect Gmail or Outlook in Orbit settings → Connectors" }
        val names = all.joinToString { a -> if (all.count { it.email.equals(a.email, true) } > 1) a.qualified else a.email }
        val wanted = name?.trim().orEmpty()
        if (wanted.isEmpty()) {
            check(all.size == 1) { "Several mailboxes are connected; pass account (one of: $names)" }
            return all.single()
        }
        val provider = OrbitMailProvider.entries.firstOrNull { wanted.startsWith(it.id + ":", true) }
        val address = if (provider != null) wanted.substringAfter(':').trim() else wanted
        val there = all.filter { provider == null || it.provider == provider }
        val found = there.filter { it.email.equals(address, true) }.ifEmpty { there.filter { it.owns(address) } }
        check(found.size <= 1) { "$address belongs to several connected mailboxes; pass account as one of: $names" }
        return found.firstOrNull() ?: error("No connected mailbox $wanted; connected: $names")
    }

    /** The account with this id, as stored. */
    suspend fun byId(context: Context, orbitId: String, id: String): OrbitMailAccount =
        list(context, orbitId).firstOrNull { it.id == id } ?: error("That mailbox is no longer connected; nothing was sent")

    /** The stored entry of [accountId], checked to still be signed in. */
    private suspend fun current(context: Context, orbitId: String, accountId: String): Pair<OrbitMailAccount, JSONObject> =
        lock.withLock {
            val json = readLocked(context, orbitId).firstOrNull { it.optString("id") == accountId }
                ?: error("That mailbox is no longer connected")
            val account = checkNotNull(account(json))
            if (account.needsSignIn) throw signInNeeded(account)
            account to json
        }

    /**
     * A fresh access token for [accountId], refreshed with its provider when it is about to run out,
     * or when the mail server refused [refused] (unless another call already replaced it). The stored
     * list stays readable while the provider is asked, and a cancelled call stops the request.
     */
    suspend fun login(context: Context, orbitId: String, accountId: String, refused: String? = null): Login =
        withContext(Dispatchers.IO) {
            fun usable(json: JSONObject): String? = json.optString("access_token").takeIf {
                it.isNotEmpty() && it != refused && json.optLong("expires_at") - System.currentTimeMillis() > REFRESH_MARGIN_MS &&
                    // A stored Outlook token from before Graph is for IMAP: refreshed for Graph instead.
                    (json.optString("provider") != OrbitMailProvider.OUTLOOK.id || json.optBoolean("graph"))
            }
            current(context, orbitId, accountId).let { (account, json) -> usable(json)?.let { return@withContext Login(account, it) } }
            refreshing.getOrPut("$orbitId/$accountId") { Mutex() }.withLock {
                // Another call may have refreshed (or the user signed in again) while this one waited.
                val (account, json) = current(context, orbitId, accountId)
                usable(json)?.let { return@withLock Login(account, it) }
                val gen = json.optString("gen")
                val tokens = try {
                    refresh(account.provider, json.optString("refresh_token"))
                } catch (e: OrbitMailSignInNeeded) {
                    if (update(context, orbitId, accountId, gen) { it.put("needs_sign_in", true).remove("access_token") }) {
                        throw signInNeeded(account)
                    }
                    null
                }
                if (tokens != null && update(context, orbitId, accountId, gen) {
                        it.put("access_token", tokens.access)
                            .put("expires_at", System.currentTimeMillis() + tokens.expiresInSeconds * 1000)
                        if (account.provider == OrbitMailProvider.OUTLOOK) it.put("graph", true)
                        // Microsoft may hand out a new refresh token; the old one then stops working.
                        tokens.refresh?.takeIf { r -> r.isNotBlank() }?.let { r -> it.put("refresh_token", r) }
                    }) return@withLock Login(account, tokens.access)
                // The user signed in again meanwhile: that sign-in's token wins.
                val (now, fresh) = current(context, orbitId, accountId)
                Login(now, fresh.optString("access_token").takeIf { it.isNotEmpty() } ?: error("The mailbox was just signed in again; try again"))
            }
        }

    /** Changes the stored entry of [accountId] if it is still the sign-in [gen]; false otherwise. */
    private suspend fun update(context: Context, orbitId: String, accountId: String, gen: String,
        change: (JSONObject) -> Unit): Boolean = lock.withLock {
        val all = readLocked(context, orbitId)
        val json = all.firstOrNull { it.optString("id") == accountId && it.optString("gen") == gen } ?: return@withLock false
        change(json)
        writeLocked(context, orbitId, all)
        true
    }

    /**
     * The Microsoft Graph token of an Outlook account (mail, calendar, contacts): its sign-in asks
     * for Graph alone, so this is its one token, refreshed as [login] does.
     */
    suspend fun graphLogin(context: Context, orbitId: String, accountId: String, refused: String? = null): Login =
        login(context, orbitId, accountId, refused).also {
            check(it.account.provider == OrbitMailProvider.OUTLOOK) { "Not an Outlook account" }
        }

    private fun signInNeeded(account: OrbitMailAccount) = OrbitMailSignInNeeded(
        "${account.email} needs to be connected again: ask the user to open Orbit settings → Connectors and sign in again")

    /**
     * The provider refused [token] for [accountId] outright (not a refresh away): marks the account
     * as needing a sign-in, unless it was signed in again or refreshed since (its stored token is
     * another one; then the action may simply be tried again). Returns the error to report.
     */
    suspend fun refused(context: Context, orbitId: String, accountId: String, token: String): Exception =
        withContext(Dispatchers.IO) {
            // Read, compared and written under one lock, so a refresh that just stored a new token is kept.
            lock.withLock {
                val all = readLocked(context, orbitId)
                val json = all.firstOrNull { it.optString("id") == accountId }
                    ?: return@withLock OrbitMailSignInNeeded("That mailbox is no longer connected")
                val account = checkNotNull(account(json))
                if (account.needsSignIn) return@withLock signInNeeded(account)
                if (json.optString("access_token") != token) {
                    return@withLock IllegalStateException("${account.email} was just signed in again; try again")
                }
                json.put("needs_sign_in", true).remove("access_token")
                writeLocked(context, orbitId, all)
                signInNeeded(account)
            }
        }

    private suspend fun refresh(provider: OrbitMailProvider, refreshToken: String): Tokens {
        val client = OrbitMailClients.of(provider)
        val form = FormBody.Builder().add("grant_type", "refresh_token").add("client_id", client.clientId)
            .add("refresh_token", refreshToken)
        client.clientSecret?.let { form.add("client_secret", it) }
        if (provider == OrbitMailProvider.OUTLOOK) form.add("scope", client.refreshScope)
        val url = if (provider == OrbitMailProvider.GMAIL) OrbitMailClients.GOOGLE_TOKEN else OrbitMailClients.MS_TOKEN
        val tokens = tokenCall(url, form.build())
        // A sign-in from before Outlook moved to Graph has no Graph mail rights: only a new sign-in adds them.
        // No scope in the answer means the same rights as asked for.
        val granted = tokens.scope?.split(' ')?.filter { it.isNotBlank() }
        if (provider == OrbitMailProvider.OUTLOOK && granted != null &&
            granted.none { it.equals("Mail.ReadWrite", true) || it.endsWith("/Mail.ReadWrite", true) }
        ) {
            throw OrbitMailSignInNeeded("The sign-in does not cover mail over Graph")
        }
        return tokens
    }

    /**
     * Posts [form] and reads a small JSON answer: the HTTP status and the object (empty when
     * unreadable). The answer is read on OkHttp's thread before this returns, so cancelling the
     * coroutine cancels the whole request, body included.
     */
    internal suspend fun postJson(url: String, form: FormBody): Pair<Int, JSONObject> = suspendCancellableCoroutine { continuation ->
        val call: Call = http.newCall(Request.Builder().url(url).header("Accept", "application/json").post(form).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        val body = it.body?.source()?.let { source ->
                            source.request(65_537)
                            check(source.buffer.size <= 65_536) { "Sign-in response is too large" }
                            source.readUtf8()
                        }.orEmpty()
                        it.code to (runCatching { JSONObject(body) }.getOrNull() ?: JSONObject())
                    }
                }
                continuation.resumeWith(result)
            }
        })
    }

    /** A provider's error code when it is one of the known ones, never free text from the answer. */
    internal fun errorCode(json: JSONObject): String? = json.optString("error").takeIf { it in KNOWN_ERRORS }

    /**
     * Posts to a token endpoint. A refused grant (revoked, expired) becomes [OrbitMailSignInNeeded];
     * other failures say only what failed, never what was sent or returned.
     */
    internal suspend fun tokenCall(url: String, form: FormBody): Tokens {
        val (status, json) = postJson(url, form)
        if (status !in 200..299) {
            val error = errorCode(json)
            if (error in SIGN_IN_AGAIN) throw OrbitMailSignInNeeded("The sign-in was refused ($error)")
            throw IllegalStateException("Sign-in request failed (HTTP $status${if (error != null) ", $error" else ""})")
        }
        val access = json.optString("access_token")
        check(access.isNotEmpty()) { "Sign-in response had no access token" }
        return Tokens(access, json.optString("refresh_token").takeIf { it.isNotEmpty() },
            json.optLong("expires_in", 3600).coerceIn(60, 24 * 3600), json.optString("id_token").takeIf { it.isNotEmpty() },
            json.optString("scope").takeIf { it.isNotEmpty() })
    }
}
