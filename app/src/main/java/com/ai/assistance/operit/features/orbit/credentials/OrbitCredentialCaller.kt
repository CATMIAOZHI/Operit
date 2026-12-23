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
        /** Null for Orbit itself, a browser not trusted (listed or by the user), or an address that is not https. */
        fun of(context: Context, info: CallingAppInfo): OrbitCredentialCaller? {
            // Orbit's own pages (its browser, used by the AI too) never get them this way: the browser
            // brings their passkey requests to the vault itself ([OrbitPagePasskeys]).
            if (info.packageName == context.packageName) return null
            // A browser claiming a page while not trusted is not believed at all.
            val origin = if (info.isOriginPopulated()) pageOrigin(context, info) ?: return null else null
            if (origin != null) {
                val uri = runCatching { java.net.URI(origin) }.getOrNull() ?: return null
                val host = uri.host?.lowercase()?.takeIf { uri.scheme == "https" } ?: return null
                val site = OrbitVault.loginSite(host) ?: return null
                return OrbitCredentialCaller(OrbitVault.LoginPlace(site), host, origin.trimEnd('/'), null)
            }
            // The keys the app is signed with now: all of them with several signers, else its current one.
            // Older keys in its rotation history do not count, so an old build cannot read what a new one saved.
            val certificates = currentCertificates(info)
            val current = certificates.lastOrNull() ?: return null
            val signers = certificates.map(OrbitCredentialTrust::fingerprint).distinct().sorted()
            val signers512 = certificates.map(OrbitCredentialTrust::fingerprint512).distinct().sorted()
            val keyHash = OrbitWebAuthn.b64(MessageDigest.getInstance("SHA-256").digest(current.toByteArray()))
            return OrbitCredentialCaller(OrbitVault.LoginPlace(info.packageName, info.packageName, signers, signers512), null,
                "android:apk-key-hash:$keyHash", info.packageName)
        }

        private fun currentCertificates(info: CallingAppInfo): List<android.content.pm.Signature> {
            val signing = info.signingInfoCompat
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && signing.hasMultipleSigners)
                signing.apkContentsSigners else listOfNotNull(signing.signingCertificateHistory.lastOrNull())
        }

        /**
         * The page a browser asks for: from a listed browser, or from one the user trusted whose keys
         * now are exactly the ones trusted (checked here; the phone is then handed a list naming only it).
         */
        private fun pageOrigin(context: Context, info: CallingAppInfo): String? {
            runCatching { info.getOrigin(OrbitCredentialTrust.allowlist(context)) }.getOrNull()?.let { return it }
            val signers = currentCertificates(info).map(OrbitCredentialTrust::fingerprint).distinct().sorted()
            if (!OrbitCredentialTrust.userTrusts(context, info.packageName, signers)) return null
            // Every key the phone may compare against (its whole history), since Orbit already checked the current ones.
            val signing = info.signingInfoCompat
            val all = (signing.signingCertificateHistory + (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                signing.hasMultipleSigners) signing.apkContentsSigners else emptyList())).map(OrbitCredentialTrust::fingerprint)
            return runCatching { info.getOrigin(OrbitCredentialTrust.allowlistFor(info.packageName, all)) }.getOrNull()
        }

        /** The Orbit whose vault the phone uses: the one in use, unless it is being deleted. */
        suspend fun orbit(context: Context): OrbitProfile? =
            OrbitPreferences.getInstance(context).current().active?.takeUnless { it.deleting }

        /**
         * The package of a browser asking for a web page that Orbit does not trust yet (not listed, not
         * trusted by the user), which the user may trust; null for anyone else.
         */
        fun untrustedBrowser(context: Context, info: CallingAppInfo): String? {
            if (info.packageName == context.packageName || !info.isOriginPopulated()) return null
            if (pageOrigin(context, info) != null) return null
            return info.packageName.takeIf { OrbitCredentialTrust.mayTrust(context, it) }
        }
    }

    /** Whether a passkey for [rpId] may be used or made here; for an app this reads the site's asset links. */
    suspend fun allowsRp(rpId: String): Boolean = if (host != null) OrbitCredentialTrust.rpIdFits(rpId, host)
        else OrbitCredentialTrust.appLinked(rpId, place.appPackage, place.appSigners)
}
