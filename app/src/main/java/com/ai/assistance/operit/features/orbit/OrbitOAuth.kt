package com.ai.assistance.operit.features.orbit

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsService
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.features.orbit.credentials.OrbitCredentialTrust
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal object OrbitOAuth {
    private const val PENDING_MS = 10 * 60_000L
    private val pendingLock = Mutex()
    private val client by lazy {
        OrbitNet.builder(OrbitNet.Feature.OTHER).followRedirects(false).followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS).build()
    }

    fun redirectUri(context: Context) = "${context.packageName}.orbit-oauth://callback/oauth2"
    private fun store(context: Context, orbitId: String) = OrbitSecretFile.forOrbit(context, orbitId, "oauth")

    private val finishedState = MutableStateFlow<String?>(null)

    /** The state of the last authorization that ended (connected or declined), so its sheet can close. */
    val finished: StateFlow<String?> = finishedState.asStateFlow()

    /** A started authorization: its page, and the state its callback has to bring back. */
    class Started(val url: String, val state: String)

    /**
     * Called only when the user chooses how to sign in. Pending verifier/state survive an ordinary
     * process restart; the callback comes back through [OrbitOAuthCallbackActivity] or a paste.
     */
    suspend fun prepare(context: Context, request: OrbitVault.Request): Started {
        OrbitOAuthProtocol.validate(request)
        val state = OrbitOAuthProtocol.random()
        val verifier = OrbitOAuthProtocol.random()
        val url = OrbitOAuthProtocol.authorizationUrl(request, redirectUri(context), state, verifier)
        withContext(Dispatchers.IO) {
            pendingLock.withLock {
                check(OrbitPreferences.getInstance(context).current().orbitForChat(request.chatId)?.id == request.orbitId)
                store(context, request.orbitId).write(JSONObject()
                    .put("state", state).put("verifier", verifier).put("created_at", System.currentTimeMillis())
                    .put("request", OrbitChatCards.vault(request)).toString())
            }
        }
        return Started(url, state)
    }

    /**
     * Opens a prepared authorization in a Custom Tab: of the default browser, else of another that
     * has them (Orbit's own, when it is the default, has none), else as a page of Orbit's browser.
     */
    suspend fun open(context: Context, started: Started) {
        val url = Uri.parse(started.url)
        val browser = withContext(Dispatchers.IO) {
            CustomTabsClient.getPackageName(context, null)
                ?: context.packageManager.queryIntentServices(Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION), 0)
                    .mapNotNull { it.serviceInfo?.packageName }.distinct()
                    // A real browser, not an app that opens only its own site's links.
                    .firstOrNull { OrbitCredentialTrust.isBrowserApp(context, it) }
                ?: context.packageName
        }
        CustomTabsIntent.Builder().setShowTitle(true).build().apply {
            intent.setPackage(browser)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }.launchUrl(context, url)
    }

    /** null is a user cancellation. Invalid, expired and already-used callbacks never exchange a code. */
    suspend fun complete(context: Context, callback: Uri): Boolean? = withContext(Dispatchers.IO) {
        val redirect = Uri.parse(redirectUri(context))
        require(callback.scheme == redirect.scheme && callback.host == redirect.host && callback.path == redirect.path &&
            callback.port == -1 && callback.userInfo == null && callback.fragment == null) { "Invalid OAuth callback" }
        val state = callback.getQueryParameter("state").orEmpty()
        require(state.length == 43 && callback.getQueryParameters("state").size == 1) { "Invalid OAuth state" }
        val pending = pendingLock.withLock {
            val settings = OrbitPreferences.getInstance(context).current()
            var found: Pair<OrbitVault.Request, String>? = null
            for (orbit in settings.orbits) {
                val file = store(context, orbit.id)
                val json = file.read()?.let(::JSONObject) ?: continue
                val age = System.currentTimeMillis() - json.optLong("created_at")
                if (age !in 0..PENDING_MS) { file.delete(); continue }
                if (json.optString("state") != state) continue
                // Single use, including an explicit provider cancellation.
                file.delete()
                val request = OrbitChatCards.vaultRequest(json.getJSONObject("request")) ?: break
                check(request.orbitId == orbit.id && settings.orbitForChat(request.chatId)?.id == orbit.id)
                found = request to json.getString("verifier")
                break
            }
            checkNotNull(found) { "OAuth session expired; tap the card again" }
        }
        val (request, verifier) = pending
        if (callback.getQueryParameter("error") == "access_denied") {
            finishedState.value = state
            return@withContext null
        }
        check(callback.getQueryParameter("error") == null) { OrbitOAuthProtocol.UNSUPPORTED }
        val code = callback.getQueryParameter("code").orEmpty()
        require(code.isNotEmpty() && code.length <= 8000 && callback.getQueryParameters("code").size == 1)
        val tokens = exchange(request.tokenUrl, FormBody.Builder()
            .add("grant_type", "authorization_code").add("client_id", request.clientId)
            .add("code", code).add("redirect_uri", redirectUri(context)).add("code_verifier", verifier).build())
        val orbit = OrbitPreferences.getInstance(context).current().orbitForChat(request.chatId)
        check(orbit != null && orbit.id == request.orbitId && !orbit.deleting) { "Orbit no longer exists" }
        val id = OrbitVault.saveOAuth(context, request, tokens)
        OrbitVaultNotice.send(context, checkNotNull(orbit), request, id)
        finishedState.value = state
        true
    }

    /** Called on IO under the credential's refresh lock, so token rotation cannot race another request. */
    fun refresh(auth: OrbitVault.OAuth): OrbitOAuthProtocol.Tokens = try {
        OrbitOAuthProtocol.validateEndpoints(auth.authorizationUrl, auth.tokenUrl)
        exchange(auth.tokenUrl, FormBody.Builder().add("grant_type", "refresh_token")
            .add("client_id", auth.clientId).add("refresh_token", auth.refreshToken).build())
    } catch (e: Exception) {
        // Never propagate a provider response or a request containing a token.
        throw IllegalStateException("OAuth refresh failed. Try again later, or use request_oauth to reconnect. " +
            OrbitOAuthProtocol.UNSUPPORTED)
    }

    private fun exchange(url: String, form: FormBody): OrbitOAuthProtocol.Tokens {
        val request = Request.Builder().url(OrbitOAuthProtocol.endpoint(url))
            .header("Accept", "application/json").post(form).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "OAuth token exchange failed. ${OrbitOAuthProtocol.UNSUPPORTED}" }
            val source = checkNotNull(response.body).source()
            // A bounded body also avoids storing enormous provider responses in memory.
            source.request(65_537)
            require(source.buffer.size <= 65_536) { "OAuth token response is too large" }
            return OrbitOAuthProtocol.tokens(JSONObject(source.readUtf8()))
        }
    }
}
