package com.ai.assistance.operit.features.orbit.credentials

import android.content.Context
import android.os.Build
import androidx.credentials.provider.CallingAppInfo
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitVault
import java.security.MessageDigest

/**
 * The app or website asking the phone's Credential Manager for a login or passkey. [host] is the
 * page's host when a trusted browser asks for a page, else null; [origin] is the WebAuthn origin.
 */
internal class OrbitCredentialCaller(
    val place: OrbitVault.LoginPlace,
    val host: String?,
    val origin: String,
    /** The app itself, when an app asks for its own sign-in (not a browser for a page). */
    val packageName: String?,
) {
    companion object {
        /** Null for Orbit itself, a browser not on the trusted list, or an address that is not https. */
        fun of(context: Context, info: CallingAppInfo): OrbitCredentialCaller? {
            // Orbit's own pages (its browser, used by the AI too) never get the phone's credentials.
            if (info.packageName == context.packageName) return null
            val origin = try {
                info.getOrigin(OrbitCredentialTrust.allowlist(context))
            } catch (e: Exception) {
                // A browser claiming a page while not on the list is not believed at all.
                return null
            }
            if (origin != null) {
                val uri = runCatching { java.net.URI(origin) }.getOrNull() ?: return null
                val host = uri.host?.lowercase()?.takeIf { uri.scheme == "https" } ?: return null
                val site = OrbitVault.loginSite(host) ?: return null
                return OrbitCredentialCaller(OrbitVault.LoginPlace(site), host, origin.trimEnd('/'), null)
            }
            // The keys the app is signed with now: all of them with several signers, else its current one.
            // Older keys in its rotation history do not count, so an old build cannot read what a new one saved.
            val signing = info.signingInfoCompat
            val certificates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && signing.hasMultipleSigners)
                signing.apkContentsSigners else listOfNotNull(signing.signingCertificateHistory.lastOrNull())
            val current = certificates.lastOrNull() ?: return null
            val signers = certificates.map(OrbitCredentialTrust::fingerprint).distinct().sorted()
            val keyHash = OrbitWebAuthn.b64(MessageDigest.getInstance("SHA-256").digest(current.toByteArray()))
            return OrbitCredentialCaller(OrbitVault.LoginPlace(info.packageName, info.packageName, signers), null,
                "android:apk-key-hash:$keyHash", info.packageName)
        }

        /** The Orbit whose vault the phone uses: the one in use, unless it is being deleted. */
        suspend fun orbit(context: Context): OrbitProfile? =
            OrbitPreferences.getInstance(context).current().active?.takeUnless { it.deleting }
    }

    /** Whether a passkey for [rpId] may be used or made here; for an app this reads the site's asset links. */
    suspend fun allowsRp(rpId: String): Boolean = if (host != null) OrbitCredentialTrust.rpIdFits(rpId, host)
        else OrbitCredentialTrust.appLinked(rpId, place.appPackage, place.appSigners)
}
