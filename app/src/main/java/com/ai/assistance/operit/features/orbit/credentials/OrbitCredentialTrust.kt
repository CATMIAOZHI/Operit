package com.ai.assistance.operit.features.orbit.credentials

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Who is asking for a login or passkey. A browser is trusted to name the website only when it is on
 * the same list of browsers Google Password Manager trusts, signed by the key listed there, or when
 * the user trusted it themselves (with their fingerprint), signed by exactly the keys it had then.
 * An app's passkey for a site needs the site to vouch for the app in its Digital Asset Links file.
 */
internal object OrbitCredentialTrust {
    @Volatile private var allowlistText: String? = null
    @Volatile private var browsers: Map<String, Set<String>>? = null
    /** Read and replaced only under [lock], so a browser taken back never comes back from an older read. */
    private var userBrowsers: Map<String, Set<String>>? = null
    private val lock = Any()
    private const val PREFS = "orbit_trusted_browsers"
    private const val KEY = "browsers"
    private val changed = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** Bumped whenever the user trusts a browser or takes it back, so the vault page reads the list again. */
    val changes: kotlinx.coroutines.flow.StateFlow<Int> = changed

    /** The listed browsers, in the form [androidx.credentials.provider.CallingAppInfo.getOrigin] reads. */
    fun allowlist(context: Context): String = allowlistText
        ?: context.resources.openRawResource(R.raw.orbit_privileged_browsers).bufferedReader().use { it.readText() }
            .also { allowlistText = it }

    /**
     * An allowlist naming only [packageName] with [certificates], for a browser the user trusted
     * whose current keys Orbit has already checked; it lets the phone hand over the page's address.
     */
    fun allowlistFor(packageName: String, certificates: List<String>): String = JSONObject().put("apps", JSONArray().put(
        JSONObject().put("type", "android").put("info", JSONObject().put("package_name", packageName)
            .put("signatures", JSONArray(certificates.distinct().map {
                JSONObject().put("build", "release").put("cert_fingerprint_sha256", it)
            }))))).toString()

    /** Release-build signers of each listed browser. */
    private fun browsers(context: Context): Map<String, Set<String>> = browsers ?: run {
        val apps = JSONObject(allowlist(context)).getJSONArray("apps")
        (0 until apps.length()).mapNotNull { i ->
            val info = apps.getJSONObject(i).takeIf { it.optString("type") == "android" }?.optJSONObject("info") ?: return@mapNotNull null
            val signatures = info.optJSONArray("signatures") ?: JSONArray()
            info.getString("package_name") to (0 until signatures.length()).map { signatures.getJSONObject(it) }
                .filter { it.optString("build") == "release" }
                .map { it.getString("cert_fingerprint_sha256").uppercase() }.toSet()
        }.toMap().also { browsers = it }
    }

    /** Browsers the user trusted themselves, with the keys each was signed with then. */
    fun userTrusted(context: Context): Map<String, Set<String>> = synchronized(lock) {
        userBrowsers ?: run {
            val text = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            runCatching {
                val o = JSONObject(text ?: "{}")
                o.keys().asSequence().associateWith { name ->
                    o.getJSONArray(name).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                }.filter { (name, signers) -> name.matches(OrbitVault.PACKAGE_NAME) && signers.isNotEmpty() }
            }.getOrDefault(emptyMap()).also { userBrowsers = it }
        }
    }

    /** Whether the user trusted [packageName] signed by exactly [signers] (its keys now). */
    fun userTrusts(context: Context, packageName: String, signers: Collection<String>): Boolean =
        signers.isNotEmpty() && userTrusted(context)[packageName] == signers.toSet()

    /**
     * Trusts [packageName] as a browser, signed by exactly [signers]: the keys shown to the user when
     * they agreed, which must still be its keys now. False when it changed or cannot be read.
     */
    fun trustBrowser(context: Context, packageName: String, signers: List<String>): Boolean = synchronized(lock) {
        if (signers.isEmpty() || !packageName.matches(OrbitVault.PACKAGE_NAME) || signers(context, packageName) != signers) {
            return@synchronized false
        }
        saveUserTrusted(context, userTrusted(context) + (packageName to signers.toSet()))
    }

    fun untrustBrowser(context: Context, packageName: String): Boolean = synchronized(lock) {
        saveUserTrusted(context, userTrusted(context) - packageName)
    }

    /** Called under [lock]. */
    private fun saveUserTrusted(context: Context, map: Map<String, Set<String>>): Boolean {
        val o = JSONObject()
        map.forEach { (name, signers) -> o.put(name, JSONArray(signers.sorted())) }
        val ok = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, o.toString()).commit()
        if (ok) {
            userBrowsers = map
            changed.value++
        }
        return ok
    }

    /**
     * Whether [packageName] opens any web address (a browser), not only some sites' links: only such
     * an app is offered to be trusted as a browser.
     */
    fun isBrowserApp(context: Context, packageName: String): Boolean = runCatching {
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://orbit-browser-check.invalid/"))
            .addCategory(android.content.Intent.CATEGORY_BROWSABLE).setPackage(packageName)
        @Suppress("DEPRECATION")
        context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL).isNotEmpty()
    }.getOrDefault(false)

    /**
     * A browser that is neither listed nor trusted by the user yet (with [signers], its keys now),
     * which the user may choose to trust.
     */
    fun mayTrust(context: Context, packageName: String, signers: List<String> = signers(context, packageName)): Boolean =
        packageName != context.packageName && signers.isNotEmpty() && !isTrustedBrowser(context, packageName, signers) &&
            isBrowserApp(context, packageName)

    fun fingerprint(signature: Signature): String = hash(signature, "SHA-256")

    /** The SHA-512 one, which some password managers name an app's certificate by; see [OrbitVault.LoginPlace.appSigners512]. */
    fun fingerprint512(signature: Signature): String = hash(signature, "SHA-512")

    private fun hash(signature: Signature, algorithm: String): String =
        MessageDigest.getInstance(algorithm).digest(signature.toByteArray()).joinToString(":") { "%02X".format(it) }

    /**
     * The SHA-256 fingerprints of the certificates [packageName] is signed with now: all of them for
     * an app with several signers, else its current one. Empty when it is not installed.
     */
    fun signers(context: Context, packageName: String): List<String> =
        certificates(context, packageName).map(::fingerprint).distinct().sorted()

    /** The same certificates as [signers], as SHA-512 fingerprints. */
    fun signers512(context: Context, packageName: String): List<String> =
        certificates(context, packageName).map(::fingerprint512).distinct().sorted()

    private fun certificates(context: Context, packageName: String): List<Signature> = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo ?: return@runCatching emptyList()
            if (info.hasMultipleSigners()) info.apkContentsSigners.toList()
            else listOfNotNull(info.signingCertificateHistory?.lastOrNull())
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures?.toList().orEmpty()
        }
    }.getOrDefault(emptyList())

    /**
     * Whether [packageName] is a trusted browser, so its web addresses can be believed: signed only by
     * its listed keys, or by exactly the keys it had when the user trusted it. [signers]: its keys now.
     */
    fun isTrustedBrowser(context: Context, packageName: String, signers: List<String> = signers(context, packageName)): Boolean {
        if (signers.isEmpty()) return false
        browsers(context)[packageName]?.let { if (it.containsAll(signers)) return true }
        return userTrusts(context, packageName, signers)
    }
    /**
     * Whether a passkey for [rpId] may be used on a page at [host]: the same site or one of its
     * subdomains, and [rpId] is a real site (not a shared suffix such as `co.uk`).
     */
    fun rpIdFits(rpId: String, host: String): Boolean {
        val rp = rpId.lowercase()
        val h = host.lowercase()
        if (rp.isEmpty() || OrbitVault.loginSite(rp) == null) return false
        if (h != rp && !h.endsWith(".$rp")) return false
        return "https://$rp/".toHttpUrlOrNull()?.topPrivateDomain() != null
    }

    private val client by lazy {
        // Asset links must come from the site itself: no redirects.
        OrbitNet.builder(OrbitNet.Feature.OTHER).followRedirects(false).followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()
    }
    private class Links(val at: Long, val apps: Map<String, Set<String>>)
    private val links = ConcurrentHashMap<String, Links>()
    private const val LINKS_TTL_MS = 6 * 60 * 60_000L
    private const val MAX_LINKS_BYTES = 256 * 1024

    /**
     * Whether the site [rpId] lets the app [packageName], signed with one of [appSigners], use its
     * sign-in credentials (`delegate_permission/common.get_login_creds`). Cancelling the caller
     * cancels the request.
     */
    suspend fun appLinked(rpId: String, packageName: String, appSigners: List<String>): Boolean {
        if (OrbitVault.loginSite(rpId) == null || appSigners.isEmpty()) return false
        val now = System.currentTimeMillis()
        val apps = links[rpId]?.takeIf { now - it.at < LINKS_TTL_MS }?.apps ?: run {
            val fetched = fetchLinks(rpId) ?: return false
            if (links.size > 200) links.clear()
            links[rpId] = Links(now, fetched)
            fetched
        }
        // Every key the app is signed with must be listed.
        return apps[packageName]?.let { allowed -> allowed.containsAll(appSigners) } == true
    }

    private suspend fun fetchLinks(rpId: String): Map<String, Set<String>>? {
        val call = client.newCall(Request.Builder().url("https://$rpId/.well-known/assetlinks.json").build())
        return kotlinx.coroutines.suspendCancellableCoroutine { done ->
            done.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (done.isActive) done.resumeWith(Result.success(null))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val parsed = runCatching {
                        response.use {
                            check(it.code == 200)
                            val source = checkNotNull(it.body).source()
                            source.request(MAX_LINKS_BYTES + 1L)
                            check(source.buffer.size <= MAX_LINKS_BYTES)
                            parseLinks(source.buffer.readByteArray().toString(Charsets.UTF_8))
                        }
                    }.getOrNull()
                    if (done.isActive) done.resumeWith(Result.success(parsed))
                }
            })
        }
    }

    /** Each app the asset links file lets use the site's sign-in credentials, with its certificate fingerprints. */
    internal fun parseLinks(text: String): Map<String, Set<String>> {
        val statements = JSONArray(text)
        val apps = mutableMapOf<String, MutableSet<String>>()
        for (i in 0 until statements.length()) {
            val statement = statements.optJSONObject(i) ?: continue
            val relations = statement.optJSONArray("relation") ?: continue
            if ((0 until relations.length()).none { relations.optString(it) == "delegate_permission/common.get_login_creds" }) continue
            val target = statement.optJSONObject("target") ?: continue
            if (target.optString("namespace") != "android_app") continue
            val name = target.optString("package_name").takeIf { it.isNotEmpty() } ?: continue
            val prints = target.optJSONArray("sha256_cert_fingerprints") ?: continue
            apps.getOrPut(name) { mutableSetOf() } += (0 until prints.length()).map { prints.optString(it).uppercase() }
        }
        return apps
    }
}
