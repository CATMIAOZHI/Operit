package com.ai.assistance.operit.features.orbit.credentials

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitVault
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Who is asking for a login or passkey. A browser is trusted to name the website only when it is on
 * the same list of browsers Google Password Manager trusts, signed by the key listed there. An app's
 * passkey for a site needs the site to vouch for the app in its Digital Asset Links file.
 */
internal object OrbitCredentialTrust {
    @Volatile private var allowlistText: String? = null
    @Volatile private var browsers: Map<String, Set<String>>? = null

    /** The trusted browsers, in the form [androidx.credentials.provider.CallingAppInfo.getOrigin] reads. */
    fun allowlist(context: Context): String = allowlistText
        ?: context.resources.openRawResource(R.raw.orbit_privileged_browsers).bufferedReader().use { it.readText() }
            .also { allowlistText = it }

    /** Release-build signers of each trusted browser. */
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

    fun fingerprint(signature: Signature): String =
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString(":") { "%02X".format(it) }

    /**
     * The SHA-256 fingerprints of the certificates [packageName] is signed with now: all of them for
     * an app with several signers, else its current one. Empty when it is not installed.
     */
    fun signers(context: Context, packageName: String): List<String> = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo ?: return@runCatching emptyList()
            if (info.hasMultipleSigners()) info.apkContentsSigners.map(::fingerprint)
            else listOfNotNull(info.signingCertificateHistory?.lastOrNull()?.let(::fingerprint))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures?.map(::fingerprint).orEmpty()
        }
    }.getOrDefault(emptyList()).distinct().sorted()

    /** Whether [packageName] is a trusted browser, signed only by its listed keys, so its web addresses can be believed. */
    fun isTrustedBrowser(context: Context, packageName: String): Boolean {
        val listed = browsers(context)[packageName] ?: return false
        val actual = signers(context, packageName)
        return actual.isNotEmpty() && listed.containsAll(actual)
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
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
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
