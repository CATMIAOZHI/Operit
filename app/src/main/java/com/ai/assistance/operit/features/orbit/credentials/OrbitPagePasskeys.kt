package com.ai.assistance.operit.features.orbit.credentials

import android.content.Context
import android.os.Build
import android.widget.Toast
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitAppLock
import com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.OrbitVaultUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Passkeys for the pages in Orbit's own browser, straight from its vault: the phone's sign-in sheet
 * takes no part, so they work whichever password service the phone uses.
 *
 * A page the user drives gets a sheet of Orbit's and their fingerprint each time ([forUser]). A page
 * Orbit drives gets a sign-in only with a passkey the user allowed it, once or always, and never a
 * new passkey ([forOrbit]).
 */
internal object OrbitPagePasskeys {
    sealed interface Answer {
        /** The WebAuthn response, as JSON. */
        class Done(val credential: String) : Answer
        /** Not one for this vault: the engine's own passkeys take the request. */
        object Elsewhere : Answer
        /** The page gets this DOMException. */
        class Refused(val name: String, val message: String) : Answer
    }

    /** A page's address as the engine saw it. */
    data class Page(val origin: String, val host: String)

    private val notAllowed = Answer.Refused("NotAllowedError", "The operation either timed out or was not allowed.")

    /**
     * The https page at [source], an origin or a whole address; null for anything else. Cut by hand:
     * an address may hold characters a strict parser refuses.
     */
    fun pageOf(source: String?): Page? {
        val rest = source?.takeIf { it.startsWith("https://", ignoreCase = true) }?.substring(8) ?: return null
        val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }.lowercase()
        val host = authority.substringBefore(':')
        if (host.isEmpty() || !host.all { it.isLetterOrDigit() && it.code < 0x80 || it == '.' || it == '-' }) return null
        val port = if (':' in authority) authority.substringAfter(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null else 443
        return Page("https://$host" + if (port == 443) "" else ":$port", host)
    }

    /** The saved passkeys a sign-in request on [rpId] can use; [allowed] ids empty means any. */
    fun matching(entries: List<OrbitVault.Entry>, rpId: String, allowed: Set<String>): List<OrbitVault.Entry> =
        entries.filter { it.kind == OrbitVault.PASSKEY && it.site == rpId && (allowed.isEmpty() || it.passkey?.credentialId in allowed) }
            .sortedByDescending { it.savedAt }

    /** Whether this phone can check the user strongly enough for a page to use the vault's passkeys. */
    fun userCanBeChecked(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && OrbitAppLock.deviceSecure(context)

    /** The site the request is for; null when it is not one [page] may use. */
    private fun siteOf(request: String, create: Boolean, page: Page): String? =
        runCatching { OrbitWebAuthn.rpIdOf(request, create, page.host) }.getOrNull()
            ?.takeIf { OrbitCredentialTrust.rpIdFits(it, page.host) }

    /**
     * A request on a page the user drives and sees; [stillWanted] is false once the page moved on.
     * [ownTab]: a tab the user opened. One Orbit opened and handed over may still hold what Orbit put
     * into it, so the keys a site locks data with are not given there.
     */
    suspend fun forUser(context: Context, orbit: OrbitProfile, page: Page, request: String, create: Boolean,
        ownTab: Boolean, stillWanted: () -> Boolean): Answer {
        if (!userCanBeChecked(context)) return Answer.Elsewhere
        val site = siteOf(request, create, page) ?: return Answer.Elsewhere
        return if (create) createForUser(context, orbit, page, site, request, stillWanted)
        else signInForUser(context, orbit, page, site, request, ownTab, stillWanted)
    }

    private suspend fun signInForUser(context: Context, orbit: OrbitProfile, page: Page, site: String, request: String,
        ownTab: Boolean, stillWanted: () -> Boolean): Answer {
        val allowed = runCatching { OrbitWebAuthn.credentialIds(request, "allowCredentials") }.getOrNull() ?: return Answer.Elsewhere
        val matches = matching(OrbitVault.entries(context, orbit.id), site, allowed)
        if (matches.isEmpty()) return Answer.Elsewhere
        val ask = OrbitPagePasskeyPrompt.Ask(orbit, site, matches, newAccount = null)
        val entry = when (val choice = OrbitPagePasskeyPrompt.ask(context, ask, stillWanted)) {
            is OrbitPagePasskeyPrompt.Choice.Use -> choice.entry
            OrbitPagePasskeyPrompt.Choice.Elsewhere -> return Answer.Elsewhere
            else -> return notAllowed
        }
        // Read again after the check: the entry may have gone meanwhile.
        if (!stillWanted() || !stillThere(context, orbit, entry)) return notAllowed
        val (signed, locked) = withContext(Dispatchers.Default) {
            OrbitWebAuthn.assert(request, entry, page.origin, null, null, dataKeys = ownTab) to
                (!ownTab && OrbitWebAuthn.asksDataKeys(request, entry))
        }
        // Signed in, yet the site's locked data stays shut here: the user is told what does open it.
        if (locked) toast(context, context.getString(R.string.orbit_page_passkey_data_locked), Toast.LENGTH_LONG)
        return Answer.Done(signed)
    }

    private suspend fun createForUser(context: Context, orbit: OrbitProfile, page: Page, site: String, request: String,
        stillWanted: () -> Boolean): Answer {
        val json = JSONObject(request)
        // A security key was asked for, not a passkey on this phone.
        if (json.optJSONObject("authenticatorSelection")?.optString("authenticatorAttachment") == "cross-platform") return Answer.Elsewhere
        val excluded = runCatching { OrbitWebAuthn.credentialIds(request, "excludeCredentials") }.getOrNull() ?: return Answer.Elsewhere
        val algorithms = json.optJSONArray("pubKeyCredParams")
        if (algorithms != null && algorithms.length() > 0 &&
            (0 until algorithms.length()).none { algorithms.optJSONObject(it)?.optInt("alg") == OrbitWebAuthn.ES256 }) return Answer.Elsewhere
        val account = json.optJSONObject("user")?.let { it.optString("name").ifBlank { it.optString("displayName") } }.orEmpty()
        val ask = OrbitPagePasskeyPrompt.Ask(orbit, site, emptyList(), newAccount = account.take(200))
        when (OrbitPagePasskeyPrompt.ask(context, ask, stillWanted)) {
            OrbitPagePasskeyPrompt.Choice.Create -> Unit
            OrbitPagePasskeyPrompt.Choice.Elsewhere -> return Answer.Elsewhere
            else -> return notAllowed
        }
        if (!stillWanted()) return notAllowed
        return try {
            val saved = OrbitVault.entries(context, orbit.id).filter { it.kind == OrbitVault.PASSKEY && it.site == site }
                .mapNotNull { it.passkey?.credentialId }.toSet()
            val created = withContext(Dispatchers.Default) { OrbitWebAuthn.create(request, site, page.origin, null, null, saved) }
            OrbitVault.savePasskey(context, orbit.id, site, created.username, created.passkey, created.privateKey, excluded)
            toast(context, context.getString(R.string.orbit_page_passkey_saved, orbit.name))
            Answer.Done(created.responseJson)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is OrbitWebAuthn.Excluded || e is OrbitVault.PasskeyExcluded) {
                toast(context, context.getString(R.string.orbit_page_passkey_exists))
                Answer.Refused("InvalidStateError", "A passkey for this account is already saved.")
            } else {
                toast(context, context.getString(R.string.orbit_page_passkey_failed))
                Answer.Refused("UnknownError", "The passkey could not be saved.")
            }
        }
    }

    /** What a page Orbit drives gets, and what Orbit is told about it with the page. */
    class ForOrbit(val answer: Answer, val note: String)

    /**
     * A request on a page that [chatId] (Orbit, or a [subagent] of it) drives: no sheet opens. It is signed
     * when the user allowed one of the matching passkeys; otherwise the page is refused and Orbit told
     * what to do. [stillWanted] is false once the page moved on or that chat no longer drives it.
     */
    suspend fun forOrbit(context: Context, orbit: OrbitProfile, chatId: String, page: Page, request: String, create: Boolean,
        subagent: Boolean, stillWanted: () -> Boolean): ForOrbit {
        fun refused(note: String) = ForOrbit(notAllowed, note)
        val site = siteOf(request, create, page) ?: return refused("the page asked for a passkey of a site it may not use; refused")
        if (create) return refused("$site wants to create a passkey; refused, as only the user can make one. If they want it, " +
            "call orbit_browser_handoff on this page so they press the button themselves; it is then saved in the vault")
        val allowed = runCatching { OrbitWebAuthn.credentialIds(request, "allowCredentials") }.getOrNull()
            ?: return refused("$site sent a passkey request that cannot be read; refused")
        val saved = matching(OrbitVault.entries(context, orbit.id), site, emptySet())
        val matches = matching(saved, site, allowed)
        if (matches.isEmpty()) return refused("$site asked for a passkey, but the vault has none that fits; refused. " +
            "Sign in another way, or call orbit_browser_handoff so the user signs in here")
        fun listed(entries: List<OrbitVault.Entry>) = entries.take(MAX_LISTED).joinToString("; ") {
            "credential_id ${it.id}" + (OrbitVault.masked(it.username).takeIf { name -> name.isNotEmpty() }?.let { name -> " ($name)" } ?: "")
        }
        fun mayUse(e: OrbitVault.Entry) = OrbitVault.usableByOrbit(e) || OrbitPasskeyGrants.allowedOnce(orbit.id, chatId, e)
        val entry = when (val choice = chosen(matches, OrbitPasskeyGrants.picked(orbit.id, chatId, saved), ::mayUse)) {
            is Chosen.Use -> choice.entry
            // Never another account than the one picked: signing in as somebody else is worse than not signing in.
            is Chosen.PickedNotAccepted -> return refused("$site does not accept the account you picked (credential_id ${choice.picked.id}) here; " +
                "refused. It accepts ${listed(matches)}. If one of them is right, call orbit_vault use_passkey with it, then press the page's passkey button again")
            is Chosen.Ask -> return refused("$site asked for a passkey, and the user has not let you use it for this sign-in; refused. " +
                "Call orbit_vault use_passkey with ${listed(listOf(choice.picked))}; once they allow it, press the page's passkey button again")
            Chosen.NonePicked -> return refused("$site asked for a passkey, but you have not said which account to use; refused. Call orbit_vault " +
                "use_passkey with the one you mean (${listed(matches)}), then press the page's passkey button again")
        }
        if (!stillWanted()) return refused(MOVED_ON)
        val always = OrbitVault.usableByOrbit(entry)
        // Used up before signing, so each sign-in was meant by Orbit and a yes for one is never shared.
        when (OrbitPasskeyGrants.take(orbit.id, chatId, entry, always)) {
            OrbitPasskeyGrants.Taken.SIGN -> Unit
            OrbitPasskeyGrants.Taken.NOT_PICKED -> return refused("$site asked for a passkey again before you picked the account again; refused. " +
                "If it still needs one, call orbit_vault use_passkey with credential_id ${entry.id} first")
            OrbitPasskeyGrants.Taken.NOT_ALLOWED -> return refused("$site: the user's permission for one passkey sign-in " +
                "is already used; call orbit_vault use_passkey with credential_id ${entry.id} to ask again")
        }
        // Being let in to sign in is not being let in to the keys a site locks the user's data with.
        val (signed, locked) = withContext(Dispatchers.Default) {
            OrbitWebAuthn.assert(request, entry, page.origin, null, null, dataKeys = false) to OrbitWebAuthn.asksDataKeys(request, entry)
        }
        OrbitVaultUsage.record(context, orbit.id, entry, if (subagent) OrbitVaultUsage.SUBAGENT else OrbitVaultUsage.BROWSER)
        return ForOrbit(Answer.Done(signed), "$site was given the vault's passkey (credential_id ${entry.id})" +
            (if (always) "" else "; the user's permission was for this one sign-in and is now used") +
            (if (locked) "; it also asked for the key that unlocks the user's encrypted data, which is never given in your tabs, " +
                "handed over or not. If the page needs it, the user has to sign in to $site in a browser tab they open themselves" else ""))
    }

    private const val MAX_LISTED = 5
    private const val MOVED_ON = "the page moved on, or the user took over, before its passkey request was answered; refused"

    /** Which passkey a request Orbit may answer by itself is signed with, or why none is. */
    sealed interface Chosen {
        class Use(val entry: OrbitVault.Entry) : Chosen
        /** The page takes only other accounts than the [picked] one. */
        class PickedNotAccepted(val picked: OrbitVault.Entry) : Chosen
        /** The user has not allowed the [picked] one, or no longer does. */
        class Ask(val picked: OrbitVault.Entry) : Chosen
        /** No account was picked, or not any more: none is guessed, as that could sign in as somebody else. */
        object NonePicked : Chosen
    }

    /** The [picked] account and no other, when the page accepts it ([matches]) and the user allows it. */
    fun chosen(matches: List<OrbitVault.Entry>, picked: OrbitVault.Entry?, mayUse: (OrbitVault.Entry) -> Boolean): Chosen = when {
        picked == null -> Chosen.NonePicked
        matches.none { it.id == picked.id } -> Chosen.PickedNotAccepted(picked)
        mayUse(picked) -> Chosen.Use(picked)
        else -> Chosen.Ask(picked)
    }

    private suspend fun stillThere(context: Context, orbit: OrbitProfile, entry: OrbitVault.Entry): Boolean =
        OrbitVault.entries(context, orbit.id).any {
            it.id == entry.id && it.savedAt == entry.savedAt && it.passkey == entry.passkey && it.site == entry.site
        }

    private suspend fun toast(context: Context, text: String, length: Int = Toast.LENGTH_SHORT) = withContext(Dispatchers.Main) {
        Toast.makeText(context.applicationContext, text, length).show()
    }
}
